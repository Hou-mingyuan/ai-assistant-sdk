import { expect, test, type Page } from '@playwright/test'

// Intercept only the two lazy JS modules. Vite may append a hash or a query.
const launcher = /\/launcherView(?:[-.][\w-]+)*\.m?js$/i
const knowledge = /\/KnowledgeChat(?:[-.][\w-]+)*\.m?js$/i

async function openFixture(page: Page, file: 'page-review' | 'document-question') {
  const errors: string[] = []
  const sent: string[] = []
  const resources: string[] = []
  let navigations = 0
  page.on('pageerror', (e) => errors.push(e.name))
  page.on('framenavigated', (frame) => {
    if (frame === page.mainFrame()) navigations++
  })
  page.on('request', (r) => {
    const path = new URL(r.url()).pathname
    if (r.resourceType() === 'script' && (launcher.test(path) || knowledge.test(path))) {
      resources.push(launcher.test(path) ? 'launcher' : 'knowledge')
    }
  })
  await page.goto('/' + file + '.html')
  await page.exposeFunction('draftMethod', (method: string) => sent.push(method))
  await page.evaluate(() => {
    const original = window.fetch
    window.fetch = async (input, init) => {
      const method = init?.method ?? (input instanceof Request ? input.method : 'GET')
      if (method !== 'GET') {
        await (window as Window & { draftMethod: (m: string) => Promise<void> }).draftMethod(method)
        return Response.json({}, { status: 405 })
      }
      return original(input, init)
    }
  })
  const ask = page.locator('#ask')
  const status = page.locator('#status')
  const cancel = page.getByRole('button', { name: '取消打开' })
  return { ask, status, cancel, resources, check() {
    expect(errors).toEqual([])
    expect(sent).toEqual([])
    expect(navigations).toBe(1)
  } }
}

// Hold an actual dynamic import until the host has performed a newer action.
async function holdAsset(page: Page, pattern: RegExp) {
  let resume!: () => void
  const gate = new Promise<void>((resolve) => { resume = resolve })
  const requested = page.waitForRequest((r) => pattern.test(new URL(r.url()).pathname))
  await page.route((u) => pattern.test(u.pathname), async (route) => {
    await gate
    await route.continue()
  }, { times: 1 })
  return { requested, resume, async finish() {
    const file = await requested
    resume()
    const response = await file.response()
    expect(response?.ok()).toBe(true)
    await response!.finished()
  } }
}

for (const [change, expected] of [['south', '华南分部'], ['revise', 'v4']] as const) {
  test('ignore a pending report after ' + change + ' even when opening again immediately', async ({ page }) => {
    const gate = await holdAsset(page, knowledge)
    const { ask, status, check } = await openFixture(page, 'document-question')
    try {
      await page.evaluate(() => {
        const root = document.body
        // Both editors reuse the textarea style. Only the chat footer lacks ai-kb-footer.
        const chat = '.ai-footer:not(.ai-kb-footer)'
        new MutationObserver((records) => {
          for (const record of records) for (const node of record.addedNodes) {
            if (node instanceof Element && (node.matches(chat) || node.querySelector(chat))) {
              root.dataset.chatOpened = 'true'
            }
          }
        }).observe(root, { childList: true, subtree: true })
      })
      await ask.click()
      await gate.requested
      await page.locator('#' + change).click()
      await expect(status).toContainText('已取消打开')
      await ask.click()
      await expect(status).toContainText('正在打开')
      await gate.finish()
      await expect(page.locator('.ai-kb-pick-toggle')).toContainText(expected)
      await expect(page.locator('.ai-kb-footer textarea')).toBeFocused()
      await expect(status).toContainText(expected)
      await expect(page.locator('.ai-panel')).toHaveCount(1)
      expect(await page.locator('body').getAttribute('data-chat-opened')).toBeNull()
      check()
    } finally { gate.resume() }
  })
}

test('editing an amount cancels a slow page draft and leaves private notes in place', async ({ page }) => {
  const gate = await holdAsset(page, launcher)
  const { ask, status, check } = await openFixture(page, 'page-review')
  try {
    await page.locator('#internal').fill('保留这条手写备注')
    await ask.click()
    await gate.requested
    await page.locator('#change').click()
    await expect(status).toContainText('已取消打开')
    await gate.finish()
    await expect(page.locator('#change')).toBeFocused()
    await expect(page.locator('#internal')).toHaveValue('保留这条手写备注')
    await expect(page.locator('.ai-panel')).toHaveCount(0)
    check()
  } finally { gate.resume() }
})

async function session(page: Page) {
  const fixture = await openFixture(page, 'document-question')
  await page.addScriptTag({ type: 'module', url: '/src/draft-session.ts' })
  const input = page.locator('.ai-footer-textarea')
  await expect(input).toBeFocused()
  return { ...fixture, input, result: page.locator('#result'), kb: page.locator('.ai-kb-footer textarea') }
}

for (const action of ['write', 'close', 'login', 'collection'] as const) {
  test('a delayed document cannot undo a newer user action: ' + action, async ({ page }) => {
    const gate = await holdAsset(page, knowledge)
    const { input, result, kb, check } = await session(page)
    try {
      await page.locator('#offer').click()
      await gate.requested
      if (action === 'close') await page.locator('.ai-close').click()
      else {
        if (action === 'login') await page.locator('#login').click()
        if (action === 'collection') await page.locator('#change-collection').click()
        await input.fill('亲手写下的 3 人 2 晚')
      }
      await gate.finish()
      await expect(result).toHaveText(action === 'write' ? 'busy' : 'cancelled')
      await expect(kb).toHaveCount(0)
      if (action === 'close') await expect(page.locator('.ai-panel')).toHaveCount(0)
      else {
        await expect(input).toHaveValue('亲手写下的 3 人 2 晚')
        await expect(input).toBeFocused()
        await page.locator('#ordinary').click()
        await expect(result).toHaveText('busy')
        await expect(input).toHaveValue('亲手写下的 3 人 2 晚')
      }
      check()
    } finally { gate.resume() }
  })
}

test('typing while the knowledge button loads keeps the chat editor and focus', async ({ page }) => {
  const gate = await holdAsset(page, knowledge)
  const { input, kb, check } = await session(page)
  const toggle = page.locator('.ai-knowledge-toggle')
  try {
    await toggle.click()
    await gate.requested
    await expect(toggle).toHaveAttribute('aria-busy', 'true')
    await input.fill('手动输入的内容')
    await gate.finish()
    await expect(toggle).toHaveAttribute('aria-busy', 'false')
    await expect(input).toBeFocused()
    await expect(input).toHaveValue('手动输入的内容')
    await expect(kb).toHaveCount(0)
    await toggle.click()
    await expect(kb).toBeFocused()
    await toggle.click()
    await expect(input).toHaveValue('手动输入的内容')
    check()
  } finally { gate.resume() }
})

test('restoring a cached page leaves a pending offer cancelled and accepts a fresh selection', async ({ page }) => {
  const gate = await holdAsset(page, knowledge)
  const { ask, status, cancel, check } = await openFixture(page, 'document-question')
  try {
    await ask.click()
    await gate.requested
    // Playwright may disable BFCache. Replay the persisted lifecycle explicitly.
    await page.evaluate(() => {
      window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true }))
      window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true }))
    })
    await expect(ask).toBeEnabled()
    await expect(cancel).toBeHidden()
    await expect(status).toHaveAttribute('data-state', 'cancelled')
    await gate.finish()
    await expect(page.locator('[data-ai-assistant-auto-mount]')).toHaveCount(0)
    await page.locator('#south').click()
    await ask.click()
    await expect(page.locator('.ai-kb-pick-toggle')).toContainText('华南分部')
    await expect(page.locator('.ai-kb-footer textarea')).toBeFocused()
    await expect(page.locator('.ai-panel')).toHaveCount(1)
    check()
  } finally { gate.resume() }
})

test('a pending image blocks host drafts and premature sends until decoding finishes', async ({ page }) => {
  const { input, result, kb, check } = await session(page)
  await page.evaluate(() => {
    const read = FileReader.prototype.readAsDataURL
    FileReader.prototype.readAsDataURL = function (blob: Blob) {
      FileReader.prototype.readAsDataURL = read
      window.addEventListener('resumeImage', () => read.call(this, blob), { once: true })
    }
  })
  await page.locator('.ai-footer input[type=file]').setInputFiles({
    name: 'sample.png', mimeType: 'image/png',
    buffer: Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=', 'base64'),
  })
  await expect(page.locator('.ai-knowledge-toggle')).toBeDisabled()
  await page.locator('#offer').click()
  await expect(result).toHaveText('busy')
  await expect(kb).toHaveCount(0)
  await expect(input).toHaveValue('')
  await input.fill('等图片准备好再发')
  await expect(page.locator('.ai-footer .ai-send')).toBeDisabled()
  await input.press('Enter')
  await expect(input).toHaveValue('等图片准备好再发')
  await page.evaluate(() => window.dispatchEvent(new Event('resumeImage')))
  await expect(page.locator('.ai-pending-image-thumb')).toBeVisible()
  await expect(page.locator('.ai-footer .ai-send')).toBeEnabled()
  await expect(input).toHaveValue('等图片准备好再发')
  check()
})

test('knowledge toggle failure keeps the keyboard on the retry control', async ({ page }) => {
  await page.route((u) => knowledge.test(u.pathname), (r) => r.fulfill({ status: 503 }))
  const { input, kb, check } = await session(page)
  await input.fill('普通草稿')
  const toggle = page.locator('.ai-knowledge-toggle')
  await toggle.press('Enter')
  await expect(page.getByText(/未能打开知识库/)).toBeVisible()
  await expect(toggle).toBeFocused()
  await expect(toggle).toHaveAttribute('aria-busy', 'false')
  await expect(input).toHaveValue('普通草稿')
  await expect(kb).toHaveCount(0)
  check()
})

for (const [file, asset] of [
  ['page-review', 'launcher'],
  ['document-question', 'launcher'],
  ['document-question', 'knowledge'],
] as const) {
  test('show a recoverable ' + asset + ' failure on ' + file, async ({ page }) => {
    const match = asset === 'launcher' ? launcher : knowledge
    await page.route((url) => match.test(url.pathname), (route) =>
      route.fulfill({ status: 503, contentType: 'text/javascript', body: 'private-details' }),
    )
    const { ask, status, resources, check } = await openFixture(page, file)
    if (file === 'page-review') await page.locator('#internal').fill('keep my private notes')
    await ask.click()
    await expect(ask).toBeEnabled()
    expect(resources.filter((kind) => kind === asset)).toHaveLength(1)
    await expect(status).toContainText('未能打开')
    await expect(status).toContainText('重试')
    await expect(ask).toBeFocused()
    await expect(ask).toContainText('重试打开')
    await ask.press('Enter')
    await expect(status).toContainText('先保存')
    await expect(status).toContainText('刷新')
    await expect(ask).toBeFocused()
    await expect(status).not.toContainText(/当前草稿|private-details|\.js/)
    await expect(page.locator('.ai-panel, [data-ai-assistant-auto-mount]')).toHaveCount(0)
    if (file === 'page-review') await expect(page.locator('#internal')).toHaveValue('keep my private notes')
    check()
    // The user explicitly refreshes after saving. ESM can cache a failed import for the page lifetime.
    await page.unrouteAll({ behavior: 'wait' })
    await page.route('**/ai-assistant/models*', (route) => route.fulfill({ json: { success: true, models: ['demo'] } }))
    await page.reload()
    await expect(page.locator('.ai-panel')).toHaveCount(0)
    await ask.click()
    await expect(status).toHaveAttribute('data-state', 'ready')
    await expect(page.locator(file === 'page-review' ? '.ai-footer-textarea' : '.ai-kb-footer textarea')).toBeFocused()
  })
}

for (const [asset, match] of [['launcher', launcher], ['knowledge', knowledge]] as const) {
  test('cancel a pending ' + asset + ' without switching to a generic draft', async ({ page }) => {
    await page.setViewportSize({ width: asset === 'launcher' ? 320 : 1280, height: 800 })
    let release!: () => void
    const wait = new Promise<void>((done) => { release = done })
    await page.route((u) => match.test(u.pathname), async (route) => {
      await wait
      await route.continue()
    }, { times: 1 })
    const { ask, status, cancel, resources, check } = await openFixture(page, 'document-question')
    try {
      const requested = page.waitForRequest((r) => match.test(new URL(r.url()).pathname))
      await ask.click()
      await requested
      expect(resources).toContain(asset)
      await expect(page.locator('.ai-panel')).toHaveCount(0)
      await expect(ask).toBeDisabled()
      await expect(status).toContainText('正在打开')
      await expect(cancel).toBeInViewport()
      await cancel.click()
      await expect(ask).toBeFocused()
      await expect(status).toContainText('已取消')
      await expect(cancel).toBeHidden()
      await page.locator('#south').click()
      const loaded = page.waitForResponse((r) => match.test(new URL(r.url()).pathname))
      release()
      await (await loaded).finished()
      await expect(page.locator('[data-ai-assistant-auto-mount]')).toHaveCount(0)
      await expect(status).toContainText('已切换')
      await ask.click()
      await expect(page.locator('.ai-kb-footer textarea')).toHaveValue('这份月报里的净收入是多少？')
      await expect(page.locator('.ai-kb-pick-toggle')).toContainText('华南分部')
      await expect(page.locator('.ai-panel')).toHaveCount(1)
      check()
    } finally {
      release()
    }
  })
}
