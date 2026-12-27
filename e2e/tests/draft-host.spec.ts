import { expect, test, type Locator } from '@playwright/test'

test.use({ locale: 'en-US', viewport: { width: 1280, height: 840 } })

test.beforeEach(async ({ page }) => {
  await page.route('**/ai-assistant/models*', (route) =>
    route.fulfill({ json: { success: true, models: ['local'], defaultModel: 'local' } }),
  )
})

async function checkHostKeys(host: Locator, editor: Locator, draft: string) {
  await host.click()
  await expect(host).toBeFocused()
  await expect(editor).toHaveValue(draft)
  // Observe ownership at the host, before a closing transition can mask a lost draft.
  await host.evaluate((el) => {
    const input = el as HTMLInputElement
    input.addEventListener('keydown', (event) => {
      const key = event.key.length === 1 ? event.key.toUpperCase() : event.key
      if (['Escape', 'L', 'N'].includes(key)) {
        input.setAttribute('data-host-key', event.defaultPrevented ? 'consumed' : key)
      }
    })
  })
  for (const key of ['Control+Shift+L', 'Meta+Shift+N', 'Escape']) {
    await host.press(key)
    await expect(host).toHaveAttribute('data-host-key', key.slice(key.lastIndexOf('+') + 1))
    await expect(host).toBeFocused()
    await expect(editor).toBeVisible()
    await expect(editor).toHaveValue(draft)
  }
}

test('checking a host field preserves a database edit until cancel or login change', async ({ page }) => {
  const original = 'Orders for 2 people in East for July 2025'
  const draft = original.replace('East', 'West')
  const sent: string[] = []
  await page.route('**/ai-assistant/stream', (route) => {
    sent.push(route.request().postDataJSON().text)
    return route.fulfill({
      contentType: 'text/event-stream',
      body: 'data: | Account | Region |\ndata: | --- | --- |\ndata: | Cedar | East |\n\n',
    })
  })
  await page.goto('/login.html')
  const host = page.locator('#expense input')
  await host.fill('Shanghai')
  await page.locator('.ai-fab').press('Enter')
  const input = page.locator('.ai-footer-textarea')
  await input.fill('/db ' + original)
  await input.press('Enter')
  const revise = page.getByRole('button', { name: 'Revise query', exact: true })
  const editor = page.getByRole('textbox', { name: 'Edit database question' })
  await expect(revise).toBeEnabled()
  await input.fill('Separate chat draft')
  await revise.click()
  await editor.fill(draft)
  await checkHostKeys(host, editor, draft)
  await expect(host).toHaveValue('Shanghai')
  await expect(page.locator('.ai-db-result')).toContainText('Cedar')
  await editor.press('Escape')
  await expect(revise).toBeFocused()
  await expect(input).toHaveValue('Separate chat draft')
  await revise.click()
  await expect(editor).toHaveValue(original)
  await editor.fill(draft)
  await page.locator('#change-login').click()
  await expect(editor).toHaveCount(0)
  await expect(input).toHaveValue('')
  await expect(page.locator('.ai-db-result')).toHaveCount(0)
  expect(sent).toEqual(['/db ' + original])
  expect(await page.evaluate(() => JSON.stringify(localStorage))).not.toMatch(/Cedar|Orders for 2 people/)
})

test('host shortcuts leave the selected document intact but an explicit 403 clears it', async ({ page }) => {
  await page.goto('/document-question.html')
  const posted: string[] = []
  await page.exposeFunction('recordDraftPost', (url: string) => posted.push(url))
  await page.evaluate(() => {
    // This fixture answers fetch locally. Keep its normal reads and simulate revoked access on POST.
    const note = document.createElement('input')
    note.id = 'host-note'
    document.querySelector('.workspace')!.prepend(note)
    const read = window.fetch
    window.fetch = async (input, init) => {
      if (init?.method !== 'POST') return read(input, init)
      await (window as Window & { recordDraftPost: (url: string) => Promise<number> })
        .recordDraftPost(String(input))
      return Response.json({}, { status: 403 })
    }
  })
  await page.locator('#ask').click()
  const editor = page.locator('.ai-kb-footer textarea')
  const date = page.locator('.ai-kb-footer input[type=date]')
  const scope = page.locator('.ai-kb-pick-toggle')
  const draft = '华东分部的退款金额是多少？'
  await expect(editor).toBeFocused()
  await editor.fill(draft)
  await date.fill('2026-07-01')
  await checkHostKeys(page.locator('#host-note'), editor, draft)
  await expect(scope).toContainText('华东分部')
  await expect(scope).toContainText('v3')
  await expect(date).toHaveValue('2026-07-01')
  expect(posted).toEqual([])
  await editor.press('Enter')
  await expect(page.locator('.ai-kb-hint')).toContainText('登录或权限已变化')
  await expect(editor).toHaveValue('')
  await expect(date).toHaveValue('')
  await expect(scope).toContainText('全部资料')
  expect(posted).toHaveLength(1)
  expect(posted[0]).toMatch(/\/documents\/[^/]+\/versions\/3\/answer$/)
})

for (const result of ['answer', 'clarify', 'denied'] as const) {
  test('a delayed ' + result + ' does not take focus from the business page', async ({ page }) => {
    await page.goto('/document-question.html')
    await page.evaluate((outcome) => {
      const host = document.createElement('input')
      host.id = 'host-note'
      document.querySelector('.workspace')!.prepend(host)
      const release = new Promise<void>(resolve => window.addEventListener('finish-answer', () => resolve(), { once: true }))
      const read = window.fetch
      window.fetch = async (input, init) => {
        if (init?.method !== 'POST') return read(input, init)
        await release
        if (outcome === 'denied') return Response.json({}, { status: 403 })
        if (outcome === 'clarify') return Response.json({
          answer: '请选择适用日期', modelCalled: false, retrievalMode: 'lexical',
          groundingStatus: 'date_clarification', evidence: [], limitations: [],
          refinement: { query: '2人同行的住宿标准', basis: 'CLARIFY' },
        })
        return read(input, init)
      }
    }, result)
    await page.locator('#ask').click()
    const field = page.locator('.ai-kb-footer textarea')
    const day = page.locator('.ai-kb-footer input[type=date]')
    const host = page.locator('#host-note')
    await expect(field).toBeFocused()
    if (result === 'clarify') {
      await day.fill('2025-07-01')
      await field.fill('昨天到今天的住宿标准，2人同行')
    }
    await field.press('Enter')
    await expect(page.locator('.ai-kb-pending')).toBeVisible()
    await host.fill('业务备注')
    await page.evaluate(() => window.dispatchEvent(new Event('finish-answer')))
    await expect(page.locator('.ai-kb-pending')).toHaveCount(0)
    if (result === 'denied') {
      await expect(page.locator('.ai-kb-hint')).toContainText('登录或权限已变化')
      await expect(page.locator('.ai-kb-pick-toggle')).toContainText('全部资料')
      await expect(field).toHaveValue('')
    } else if (result === 'clarify') {
      await expect(field).toHaveValue('2人同行的住宿标准')
      await expect(day).toHaveValue('')
      await expect(page.locator('.ai-kb-footer .ai-send')).toBeDisabled()
    } else {
      await expect(page.locator('.ai-kb-answer')).toContainText('226.20')
    }
    await expect(host).toBeFocused()
    await page.keyboard.press('Escape')
    await expect(field).toBeVisible()
    await expect(host).toHaveValue('业务备注')
  })
}

test('Escape keeps the unsent question and date when declining a replacement', async ({ page }) => {
  await page.goto('/document-question.html')
  await page.locator('#ask').click()
  const field = page.locator('.ai-kb-footer textarea')
  await expect(field).toBeFocused()
  await field.press('Enter')
  await expect(page.locator('.ai-kb-answer')).toContainText('226.20')
  await field.fill('新问题，3人同行')
  const day = page.locator('.ai-kb-footer input[type=date]')
  await day.fill('2026-07-02')
  await page.locator('.ai-kb-actions button').first().click()
  const choice = page.locator('.ai-kb-replace button').first()
  await expect(choice).toBeVisible()
  await page.keyboard.press('Escape')
  await expect(choice).toBeHidden()
  await expect(field).toBeFocused()
  await expect(field).toHaveValue('新问题，3人同行')
  await expect(day).toHaveValue('2026-07-02')
  await expect(page.locator('.ai-kb-turn')).toHaveCount(1)
  await expect(page.locator('.ai-kb-pick-toggle')).toContainText('华东分部')
  await page.locator('.ai-close').click()
  await expect(field).toHaveCount(0)
  await page.locator('.ai-fab').press('Enter')
  await page.locator('.ai-knowledge-toggle').click()
  await expect(field).toHaveValue('')
  await expect(day).toHaveValue('')
  await expect(page.locator('.ai-kb-turn')).toHaveCount(0)
})

test('global close discards an unconfirmed form preview, even after reopening', async ({ page }) => {
  await page.goto('/login.html')
  const city = page.locator('#expense input')
  await city.fill('Suzhou')
  await page.locator('.ai-fab').press('Enter')
  const input = page.locator('.ai-footer-textarea')
  await input.fill('/fill City: Shanghai')
  await input.press('Enter')
  const dialog = page.locator('.ai-form-fill-dialog')
  await expect(dialog).toBeFocused()
  await expect(city).toHaveValue('Suzhou')
  await page.keyboard.press('ControlOrMeta+/')
  await expect(page.locator('.ai-panel')).toHaveCount(0)
  await expect(dialog).toHaveCount(0)
  await expect(city).toHaveValue('Suzhou')
  await city.press('ControlOrMeta+/')
  await expect(input).toBeFocused()
  await expect(dialog).toHaveCount(0)
  await expect(city).toHaveValue('Suzhou')
  await expect(page.locator('.ai-form-fill-toast')).toHaveCount(0)
})

test('Escape exits a rename before the session drawer and restores the opener', async ({ page }) => {
  await page.goto('/')
  await page.locator('.ai-fab').press('Enter')
  const open = page.locator('.ai-header-sessions')
  await open.press('Enter')
  const name = page.locator('.ai-sessions-drawer-item-title').first()
  const original = await name.textContent()
  const rename = page.locator('.ai-sessions-drawer-item-actions').first().locator('button').nth(1)
  await rename.press('Enter')
  const editor = page.locator('.ai-sessions-drawer-rename-input')
  await editor.fill('Do not save this name')
  await editor.press('Escape')
  await expect(editor).toHaveCount(0)
  await expect(name).toHaveText(original!)
  await expect(rename).toBeFocused()
  await page.keyboard.press('Escape')
  await expect(page.locator('.ai-sessions-drawer')).toHaveCount(0)
  await expect(open).toBeFocused()
  await open.press('Enter')
  await expect(page.locator('.ai-sessions-drawer-input')).toBeFocused()
  await page.keyboard.press('ControlOrMeta+/')
  await expect(page.locator('.ai-sessions-drawer')).toHaveCount(0)
  await expect(page.locator('.ai-panel')).toHaveCount(0)
})

test('Escape dismisses the slash list and settings menu one level at a time', async ({ page }) => {
  await page.goto('/')
  await page.locator('.ai-fab').press('Enter')
  const input = page.locator('.ai-footer-textarea')
  await input.fill('/')
  await expect(page.locator('.ai-slash-popup')).toBeVisible()
  await input.press('Escape')
  await expect(page.locator('.ai-slash-popup')).toBeHidden()
  await expect(input).toBeFocused()
  await expect(input).toHaveValue('/')
  const settings = page.locator('.ai-header-settings')
  await settings.press('Enter')
  const more = page.locator('.ai-settings-more')
  await more.press('Enter')
  await page.locator('.ai-settings-model-config').press('Escape')
  await expect(page.locator('.ai-settings-more-menu')).toHaveCount(0)
  await expect(more).toBeFocused()
  await page.keyboard.press('Escape')
  await expect(page.locator('.ai-settings-sheet')).toBeHidden()
  await expect(settings).toBeFocused()
  await expect(input).toHaveValue('/')
})

test('Escape cancels editing an old chat message without closing the current draft', async ({ page }) => {
  await page.route('**/ai-assistant/stream', route => route.fulfill({
    contentType: 'text/event-stream', body: 'data: Original answer\n\ndata: [DONE]\n\n',
  }))
  await page.goto('/')
  await page.locator('.ai-fab').press('Enter')
  const input = page.locator('.ai-footer-textarea')
  await input.fill('Original message')
  await input.press('Enter')
  await expect(page.locator('.ai-msg.assistant')).toContainText('Original answer')
  await input.fill('Another idea')
  await page.locator('.ai-msg-edit').click()
  const edit = page.locator('.ai-edit-textarea')
  await edit.fill('Discard this change')
  await edit.press('Escape')
  await expect(edit).toHaveCount(0)
  await expect(page.locator('.ai-msg-edit')).toBeFocused()
  await expect(input).toHaveValue('Another idea')
  await expect(page.locator('.ai-msg.user')).toHaveText(/Original message/)
  await expect(page.locator('.ai-msg.assistant')).toHaveCount(1)
})

test('only the active layer consumes Escape, including the tools menu and a teleported preview', async ({ page }) => {
  await page.goto('/login.html')
  await page.evaluate(() => {
    let received = 0
    document.body.dataset.escapes = '0'
    document.addEventListener('keydown', event => {
      if (event.key === 'Escape' && !event.defaultPrevented) document.body.dataset.escapes = String(++received)
    })
  })
  await page.locator('.ai-fab').press('Enter')
  const host = page.locator('body')
  const input = page.locator('.ai-footer-textarea')
  await input.fill('/fill City: Shanghai')
  await input.press('Enter')
  await expect(page.locator('.ai-form-fill-dialog')).toBeFocused()
  await page.keyboard.press('Escape')
  await expect(input).toBeFocused()
  await expect(host).toHaveAttribute('data-escapes', '0')
  const tools = page.locator('.ai-tools-trigger')
  await tools.press('Enter')
  await expect(page.locator('.ai-tools-popover')).toBeVisible()
  await tools.press('Escape')
  await expect(page.locator('.ai-tools-popover')).toBeHidden()
  await expect(tools).toBeFocused()
  await tools.press('Escape')
  await expect(page.locator('.ai-panel')).toHaveCount(0)
  await expect(host).toHaveAttribute('data-escapes', '0')
  await page.locator('#expense input').press('Escape')
  await expect(host).toHaveAttribute('data-escapes', '1')
  await expect(page.locator('#expense input')).toHaveValue('')
})

test('saving a renamed session or moving it to pinned keeps focus in the drawer', async ({ page }) => {
  await page.goto('/')
  await page.locator('.ai-fab').press('Enter')
  await page.locator('.ai-new-session').click()
  const open = page.locator('.ai-header-sessions')
  await open.press('Enter')
  const actions = page.locator('.ai-sessions-drawer-item-actions').first()
  const rename = actions.locator('button').nth(1)
  await rename.press('Enter')
  const name = page.locator('.ai-sessions-drawer-rename-input')
  await name.fill('My draft')
  await name.press('Enter')
  await expect(page.locator('.ai-sessions-drawer-item-title').first()).toHaveText('My draft')
  await expect(rename).toBeFocused()
  await actions.locator('button').first().press('Enter')
  await expect(page.locator('.ai-sessions-drawer-item-pin')).toHaveCount(1)
  await expect(page.locator('.ai-sessions-drawer :focus')).toHaveCount(1)
  await actions.locator('.ai-sessions-drawer-item-delete').press('Enter')
  await expect(page.locator('.ai-sessions-drawer-item')).toHaveCount(1)
  await expect(page.locator('.ai-sessions-drawer :focus')).toHaveCount(1)
  await page.keyboard.press('Escape')
  await expect(open).toBeFocused()
})

test('closing during a synthetic clipboard read cancels it without a preview, write or stale error', async ({ page }) => {
  await page.goto('/login.html')
  await page.evaluate(() => {
    Object.defineProperty(navigator, 'clipboard', { configurable: true, value: {
      readText: async () => {
        document.body.dataset.read = 'started'
        await new Promise<void>(resolve => window.addEventListener('finish-read', () => resolve(), { once: true }))
        document.body.dataset.read = 'returned'
        return 'City: Shanghai'
      },
    } })
  })
  await page.locator('.ai-fab').press('Enter')
  await page.locator('.ai-tools-trigger').click()
  await page.locator('.ai-form-fill-trigger').click()
  await expect(page.locator('body')).toHaveAttribute('data-read', 'started')
  await page.keyboard.press('ControlOrMeta+/')
  await expect(page.locator('.ai-panel')).toHaveCount(0)
  await page.locator('.ai-fab').press('Enter')
  await expect(page.locator('.ai-footer-textarea')).toBeFocused()
  await page.evaluate(async () => {
    window.dispatchEvent(new Event('finish-read'))
    await new Promise<void>(resolve => requestAnimationFrame(() => requestAnimationFrame(() => resolve())))
  })
  await expect(page.locator('body')).toHaveAttribute('data-read', 'returned')
  expect(await page.locator('.ai-status-toast, .ai-form-fill-dialog').count()).toBe(0)
  await expect(page.locator('#expense input')).toHaveValue('')
})

test('Escape closes only the image preview and preserves the draft and attachment', async ({ page }) => {
  await page.goto('/')
  await page.locator('.ai-fab').press('Enter')
  const input = page.locator('.ai-footer-textarea')
  await input.fill('Keep this draft')
  await page.locator('.ai-footer input[type=file]').setInputFiles({
    name: 'pixel.png',
    mimeType: 'image/png',
    buffer: Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=', 'base64'),
  })
  const thumbnail = page.locator('.ai-pending-image-thumb')
  await thumbnail.click()
  const close = page.locator('.ai-image-lightbox-close')
  await expect(close).toBeFocused()
  await page.keyboard.press('Shift+Tab')
  await expect(close).toBeFocused()
  await page.keyboard.press('Escape')
  await expect(close).toHaveCount(0)
  const preview = page.locator('.ai-pending-image-preview')
  await expect(preview).toBeFocused()
  await preview.press('Enter')
  await expect(close).toBeFocused()
  await close.press('Enter')
  await expect(preview).toBeFocused()
  await expect(input).toHaveValue('Keep this draft')
  await expect(thumbnail).toBeVisible()
})
