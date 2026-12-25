import { expect, test, type Page } from '@playwright/test'

const opening = '试用期的 2 人去上海出差 3 晚，只核对住宿费。'
const first = '两人同行，上海，3 晚，核对住宿费。'
const follow = ['那餐补呢？', '上个月呢', '只看华东', '按客户', '前十名']
const draft = '请把上一条回答整理成表格。'

test('editing a separate question preserves isolation, the new draft and any pending attachment', async ({
  page,
}) => {
  const { input, send, requests } = await open(page)
  await send(opening)
  await input.fill('单独核对另一个城市')
  await page.locator('.ai-context-switch').click()
  await input.press('Enter')
  await expect(page.locator('.ai-msg.assistant').last()).toContainText('答复 1')
  await input.fill('这个草稿仍要保留')
  await page
    .locator('.ai-footer input[type=file]')
    .setInputFiles({
      name: 'pending.txt',
      mimeType: 'text/plain',
      buffer: Buffer.from('pending document'),
    })
  await expect(page.locator('.ai-pending-file')).toContainText('pending.txt')
  await page.locator('.ai-msg-edit').last().click()
  const editor = page.locator('.ai-edit-textarea')
  await editor.fill('单独核对杭州')
  await editor.dispatchEvent('keydown', { key: 'Enter', isComposing: true })
  expect(requests).toHaveLength(2)
  await expect(editor).toHaveValue('单独核对杭州')
  await page.locator('.ai-edit-confirm').click()
  await expect.poll(() => requests.length).toBe(3)
  expect(requests[2].text).toBe('单独核对杭州')
  expect(requests[2]).not.toHaveProperty('history')
  expect(requests[2]).not.toHaveProperty('sessionId')
  await expect(input).toHaveValue('这个草稿仍要保留')
  await expect(page.locator('.ai-pending-file')).toContainText('pending.txt')
})

test('a file question is edited against the original document, never the next draft file', async ({
  page,
}) => {
  const seen: string[] = []
  await page.route('**/ai-assistant/file/summarize', async (route) => {
    seen.push(route.request().postDataBuffer()!.toString('utf8'))
    await route.fulfill({ json: { success: true, result: 'document answer ' + seen.length } })
  })
  const { input, requests } = await open(page)
  const picker = page.locator('.ai-footer input[type=file]')
  await picker.setInputFiles({
    name: 'first.txt',
    mimeType: 'text/plain',
    buffer: Buffer.from('FIRST_DOC'),
  })
  await input.fill('Original file question')
  await input.press('Enter')
  await expect(page.locator('.ai-msg.assistant')).toContainText('document answer 1')
  await picker.setInputFiles({
    name: 'next.txt',
    mimeType: 'text/plain',
    buffer: Buffer.from('NEXT_DOC'),
  })
  await input.fill('unrelated draft')
  await page.locator('.ai-msg-edit').click()
  const editor = page.locator('.ai-edit-textarea')
  await expect(editor).toHaveValue('Original file question')
  await editor.fill('Updated file question')
  await editor.press('Enter')
  await expect(page.locator('.ai-msg.assistant')).toContainText('document answer 2')
  expect(seen).toHaveLength(2)
  expect(seen[1]).toContain('Updated file question')
  expect(seen[1]).toContain('FIRST_DOC')
  expect(seen[1]).not.toContain('NEXT_DOC')
  expect(requests).toHaveLength(0)
  await expect(input).toHaveValue('unrelated draft')
  await expect(page.locator('.ai-pending-file')).toContainText('next.txt')
})
function event(text: string) {
  return (
    text
      .split('\n')
      .map((s) => 'data: ' + s)
      .join('\n') + '\n\n'
  )
}

async function open(
  page: Page,
  respond: (text: string, index: number) => string = (_, i) => event(i === 0 ? first : '答复 ' + i),
) {
  const requests: Array<Record<string, any>> = []
  await page.route('**/ai-assistant/models*', (route) =>
    route.fulfill({ json: { success: true, models: ['demo'], defaultModel: 'demo' } }),
  )
  await page.route('**/ai-assistant/stream', async (route) => {
    const payload = route.request().postDataJSON()
    requests.push(payload)
    await route.fulfill({
      contentType: 'text/event-stream',
      body: respond(payload.text, requests.length - 1),
    })
  })
  await page.goto('/login.html')
  await page.locator('.ai-fab').press('Enter')
  const input = page.locator('.ai-footer-textarea')
  await expect(input).toBeVisible()
  async function send(text: string) {
    const next = requests.length + 1
    await input.fill(text)
    await input.press('Enter')
    await expect.poll(() => requests.length).toBe(next)
    await expect(page.locator('.ai-msg-stop')).toHaveCount(0)
    await expect(input).toHaveValue('')
    return requests.at(-1)!
  }
  return { input, send, requests }
}

test('five short follow-ups keep dates, counts and filters without collecting new page text', async ({
  page,
}) => {
  const { send } = await open(page)
  const prior = await send(opening)
  expect(prior.history).toBeUndefined()
  const expected = [
    { role: 'user', content: opening },
    { role: 'assistant', content: first },
  ]
  for (const [i, text] of follow.entries()) {
    const request = await send(text)
    expect(request.history).toEqual(expected)
    expect(request.sessionId).toBe(prior.sessionId)
    expect(request).not.toHaveProperty('pageContext')
    expect(request.text).toBe(text)
    expected.push(
      { role: 'user', content: text },
      { role: 'assistant', content: '答复 ' + (i + 1) },
    )
  }
})

for (const width of [360, 1280]) {
  test(
    'review exactly what will be sent and keep the draft when detaching at ' + width,
    async ({ page }) => {
      await page.setViewportSize({ width, height: 760 })
      const { input, send, requests } = await open(page)
      await send(opening)
      await input.fill(draft)
      const preview = page.locator('.ai-context-trigger')
      await preview.press('Enter')
      const list = page.locator('.ai-context-list')
      await expect(list).toContainText(opening)
      await expect(list).toContainText(first)
      await expect(list).not.toContainText(draft)
      await expect(input).toHaveValue(draft)
      await expect(page.locator('.ai-send')).toBeInViewport()
      expect(
        await page.locator('.ai-panel').evaluate((el) => el.scrollWidth - el.clientWidth),
      ).toBeLessThanOrEqual(1)
      expect(requests).toHaveLength(1)
      await page.keyboard.press('Escape')
      await expect(list).toHaveCount(0)
      await expect(input).toBeVisible()
      await page.locator('.ai-context-switch').click()
      await expect(input).toHaveValue(draft)
      expect(requests).toHaveLength(1)
      await input.press('Enter')
      await expect.poll(() => requests.length).toBe(2)
      expect(requests[1]).not.toHaveProperty('history')
      expect(requests[1]).not.toHaveProperty('sessionId')
      await expect(page.locator('.ai-msg-stop')).toHaveCount(0)
      await page.locator('.ai-msg-regenerate').last().click()
      await expect.poll(() => requests.length).toBe(3)
      expect(requests[2]).not.toHaveProperty('history')
      expect(requests[2]).not.toHaveProperty('sessionId')
      await expect(page.locator('.ai-msg-stop')).toHaveCount(0)
      const again = await send('沿用上文，改成4人')
      expect(again.history).toEqual([
        { role: 'user', content: opening },
        { role: 'assistant', content: first },
      ])
    },
  )
}

test('shortcuts reuse the prior response without auto-sending and never carry a failed or database turn', async ({
  page,
}) => {
  const { input, send, requests } = await open(page, (text, i) => {
    if (text.startsWith('查库'))
      return event('| 客户 | 金额 |\n| --- | --- |\n| 私有客户 | 590.45 |')
    if (text === '失败回合') return event('[SERVICE_ERROR] synthetic failure')
    return event(i === 0 ? first : 'answer ' + i)
  })
  await send(opening)
  await page.locator('.ai-suggestion').first().click()
  expect(requests).toHaveLength(1)
  const prompt = await input.inputValue()
  const shortcut = await send(prompt)
  expect(shortcut.history).toEqual([
    { role: 'user', content: opening },
    { role: 'assistant', content: first },
  ])
  const query = await send('查库：私有客户订单')
  expect(query).not.toHaveProperty('history')
  expect(query).not.toHaveProperty('sessionId')
  await send('失败回合')
  await input.fill('请继续精简上一条回答')
  await page.locator('.ai-context-trigger').click()
  const list = page.locator('.ai-context-list')
  await expect(list).toContainText(opening)
  await expect(list).not.toContainText(/私有客户|590.45|失败回合|synthetic failure/)
  const next = await send('请继续精简上一条回答')
  expect(next.history).toHaveLength(4)
  expect(JSON.stringify(next)).not.toMatch(/私有客户|590.45|失败回合|synthetic failure/)
})

test('the previous login cannot supply the preview, history or the next follow-up', async ({
  page,
}) => {
  const { input, send } = await open(page)
  const old = await send(opening)
  await input.fill('那餐补呢？')
  await page.locator('.ai-context-trigger').click()
  await expect(page.locator('.ai-context-list')).toContainText('上海')
  await page.locator('#change-login').dispatchEvent('click')
  await expect(page.locator('.ai-context-list')).toHaveCount(0)
  await expect(input).toHaveValue('')
  const fresh = await send('那餐补呢？')
  expect(fresh).not.toHaveProperty('history')
  expect(fresh.sessionId).not.toBe(old.sessionId)
})
