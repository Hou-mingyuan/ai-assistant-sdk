import { expect, test, type Page } from '@playwright/test'

const question = '这份月报里的净收入是多少？'
async function start(page: Page, width: number, height: number) {
  await page.setViewportSize({ width, height })
  const remote: string[] = []
  page.on('request', (r) => {
    const url = new URL(r.url())
    if (!['localhost', '127.0.0.1'].includes(url.hostname) && /^https?:/.test(url.protocol))
      remote.push(url.origin)
  })
  await page.goto('/document-question.html' + (width === 390 ? '#dark' : ''))
  await page.locator('#ask').click()
  const prompt = page.locator('.ai-kb-footer textarea')
  const scope = page.locator('.ai-kb-pick-toggle')
  await expect(prompt).toHaveValue(question)
  await expect(prompt).toBeFocused()
  await expect(scope).toContainText('华东分部')
  await expect(scope).toContainText('v3')
  await expect(page.locator('.ai-kb-intro')).toBeInViewport({ ratio: 0.99 })
  const results = page.locator('.ai-kb-answer')
  await expect(results).toHaveCount(0)
  return { prompt, scope, results, remote }
}
for (const [width, height] of [
  [320, 640],
  [390, 784],
  [1280, 820],
] as const) {
  test(
    'pick one source and switch without losing the unsent draft at ' + width,
    async ({ page }) => {
      const { prompt, scope, results, remote } = await start(page, width, height)
      await prompt.press('Enter')
      await expect(results).toHaveCount(1)
      await expect(results.last()).toContainText('226.20')
      await expect(results.last()).not.toContainText('170.50')
      await expect(page.locator('.ai-kb-cite')).toHaveCount(0)
      await page.locator('.ai-kb-source summary').first().click()
      await expect(page.locator('.ai-kb-source[open] .ai-kb-excerpt')).toContainText('226.20')
      await prompt.fill('本月净收入是多少？')
      await scope.click()
      const filter = page.locator('.ai-kb-pick-search input')
      await expect(filter).toBeFocused()
      await filter.fill('华南')
      await expect(page.locator('.ai-kb-pick-files button')).toHaveCount(1)
      await filter.press('Escape')
      await expect(scope).toBeFocused()
      await expect(prompt).toHaveValue('本月净收入是多少？')
      await scope.click()
      await filter.fill('华南')
      await expect(page.locator('.ai-kb-pick-files button')).toHaveCount(1)
      await filter.press('Enter')
      await expect(scope).toContainText('华南分部')
      await expect(prompt).toHaveValue('本月净收入是多少？')
      await expect(results).toHaveCount(1)
      await prompt.press('Enter')
      await expect(results).toHaveCount(2)
      await expect(results.last()).toContainText('170.50')
      await expect(results.last()).not.toContainText('226.20')
      await expect(page.locator('.ai-kb-turn-doc').last()).toContainText('华南分部')
      expect(
        await page.locator('.ai-panel').evaluate((e) => e.scrollWidth - e.clientWidth),
      ).toBeLessThanOrEqual(1)
      expect(
        await page.evaluate(() => document.documentElement.scrollWidth - innerWidth),
      ).toBeLessThanOrEqual(1)
      expect(remote).toEqual([])
    },
  )
}
for (const width of [320, 1280]) {
  test('inspect the table unit and edit a withheld answer at ' + width, async ({ page }) => {
    const { prompt, scope, results, remote } = await start(page, width, width === 320 ? 640 : 820)
    const date = page.locator('.ai-kb-footer input[type=date]')
    await date.fill('2026-07-01')
    const sent: string[] = []
    await page.exposeFunction('recordTableQuery', (body: string) => sent.push(body))
    await page.evaluate(() => {
      const fetchDemo = window.fetch
      let pending = true
      window.fetch = async (input, init) => {
        const response = await fetchDemo(input, init)
        if (init?.method !== 'POST') return response
        const body = JSON.parse(String(init.body))
        const record = (window as Window & {
          recordTableQuery: (body: string) => Promise<number>
        }).recordTableQuery
        await record(JSON.stringify([String(input), body]))
        if (!pending) return response
        pending = false
        const value = await response.json()
        const table = '单位：万元\n项目 | 本月\n净收入 | 226.20'
        const answer = '回答中的金额单位与表格不一致，已隐藏本次回答。请展开原文核对表头和单位，或指定要查的行和年份。'
        return Response.json({
          ...value,
          answer,
          claims: [],
          evidence: [{ ...value.evidence[0], text: table, charEnd: table.length }],
          groundingStatus: 'insufficient_support',
          refinement: { query: body.question, basis: 'EXPLICIT', asOf: body.asOf },
        })
      }
    })
    await prompt.press('Enter')
    await expect(results).toContainText('请展开原文')
    await expect(results).not.toContainText('226.20')
    await expect(page.locator('.ai-kb-state')).toContainText('证据不足')
    await expect(page.locator('.ai-kb-cite')).toHaveCount(0)
    await page.locator('.ai-kb-source summary').click()
    await expect(page.locator('.ai-kb-source[open] .ai-kb-excerpt')).toContainText('单位：万元')
    await page.locator('.ai-kb-actions button').first().click()
    await expect(prompt).toHaveValue(question)
    await expect(date).toHaveValue('2026-07-01')
    await expect(scope).toContainText('v3')
    expect(sent).toHaveLength(1)
    await prompt.fill('按原表单位回答，本月净收入是多少？')
    await prompt.press('Enter')
    await expect(results.last()).toContainText('226.20 万元')
    expect(sent).toHaveLength(2)
    const [url, body] = JSON.parse(sent[1])
    expect(url).toBe(JSON.parse(sent[0])[0])
    expect(url).toContain('/versions/3/answer')
    expect(body.asOf).toBe('2026-07-01')
    expect(remote).toEqual([])
  })

  test('retry only on request after a truncated document answer at ' + width, async ({ page }) => {
    const { prompt, scope, results, remote } = await start(page, width, width === 320 ? 640 : 820)
    const date = page.locator('.ai-kb-footer input[type=date]')
    await date.fill('2026-07-01')
    const sent: string[] = []
    await page.exposeFunction('recordDocumentRequest', (payload: string) => sent.push(payload))
    await page.evaluate(() => {
      const offline = window.fetch
      let first = true
      window.fetch = async (input, init) => {
        if (init?.method === 'POST') {
          const record = (window as Window & {
            recordDocumentRequest: (payload: string) => Promise<number>
          }).recordDocumentRequest
          await record(JSON.stringify([String(input), JSON.parse(String(init.body))]))
          if (first) {
            first = false
            return Response.json(
              { errorCode: 'KNOWLEDGE_OUTPUT_LIMIT', message: 'partial-private' },
              { status: 502 },
            )
          }
        }
        return offline(input, init)
      }
    })
    await prompt.press('Enter')
    const hint = page.locator('.ai-kb-hint')
    await expect(hint).toContainText('已保留问题')
    await expect(page.locator('.ai-panel')).not.toContainText('partial-private')
    await expect(results).toHaveCount(0)
    await expect(scope).toContainText('v3')
    await expect(prompt).toHaveValue(question)
    await expect(date).toHaveValue('2026-07-01')
    const retry = hint.getByRole('button')
    await expect(retry).toBeInViewport({ ratio: 0.99 })
    expect(sent).toHaveLength(1)
    const [url, body] = JSON.parse(sent[0])
    expect(url).toContain('/versions/3/answer')
    expect(body).toEqual({ question, collection: 'monthly', asOf: '2026-07-01' })
    await retry.click()
    await expect(results).toHaveCount(1)
    await expect(results).toContainText('226.20')
    await expect(hint).toHaveCount(0)
    expect(sent).toEqual([sent[0], sent[0]])
    expect(remote).toEqual([])
  })
}

test('preserve explicit selection and require a new version after the report changes', async ({
  page,
}) => {
  const { prompt, scope, results } = await start(page, 1280, 840)
  await page.locator('#revise').click()
  await prompt.press('Enter')
  await expect(page.locator('.ai-kb-hint')).toContainText('版本已变化')
  await expect(page.locator('.ai-kb-footer .ai-send')).toBeDisabled()
  await expect(prompt).toHaveValue(question)
  await expect(scope).toContainText('v3')
  await expect(results).toHaveCount(0)
  await scope.click()
  await page.locator('.ai-kb-pick-files button').filter({ hasText: '华东分部' }).click()
  await expect(scope).toContainText('v4')
  await expect(results).toHaveCount(0)
  await prompt.press('Enter')
  await expect(results).toContainText('220.20')
  await expect(results).not.toContainText('226.20')
})
test('a host button cannot overwrite an existing document question', async ({ page }) => {
  const { prompt, scope, results } = await start(page, 1280, 840)
  await prompt.fill('这是手写的问题')
  await page.locator('#south').click()
  await expect(prompt).toBeVisible()
  await expect(prompt).toHaveValue('这是手写的问题')
  await page.locator('#ask').click()
  await expect(page.locator('#status')).toContainText('请先处理当前草稿')
  await expect(prompt).toHaveValue('这是手写的问题')
  await expect(scope).toContainText('华东分部')
  await expect(results).toHaveCount(0)
  await page.locator('.ai-close').click()
  await expect(page.locator('.ai-panel')).toHaveCount(0)
  await page.locator('#ask').click()
  await expect(scope).toContainText('华南分部')
  await expect(prompt).toHaveValue(question)
  await expect(results).toHaveCount(0)
  expect(await page.evaluate(() => JSON.stringify(localStorage))).not.toContain('这是手写的问题')
})
