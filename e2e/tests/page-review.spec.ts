import { expect, test, type Page } from '@playwright/test'

const firstQuestion = '请分析当前页面的出差申请，几人同行，住几晚？'
const excluded =
  /HIDDEN-DEMO|COLLAPSED-DEMO|ARIA-DEMO|SCRIPT-DEMO|QUERY-DEMO|FRAGMENT-DEMO|内部备注|项目经理|PRIVATE-DRAFT/

async function open(page: Page, query = '') {
  const sent: Record<string, unknown>[] = []
  await page.route('**/ai-assistant/models*', (route) =>
    route.fulfill({ json: { success: true, models: ['demo'], defaultModel: 'demo' } }),
  )
  await page.route('**/ai-assistant/stream', (route) => {
    sent.push(route.request().postDataJSON())
    return route.fulfill({
      contentType: 'text/event-stream',
      body: 'data: 仅本轮结果 ' + sent.length + '\n\ndata: [DONE]\n\n',
    })
  })
  await page.goto('/page-review.html' + query)
  await page.locator('#internal').fill('PRIVATE-DRAFT')
  await page.locator('#ask').click()
  const draft = page.locator('.ai-footer-textarea')
  await expect(draft).toHaveValue(firstQuestion)
  await expect(draft).toBeFocused()
  expect(sent).toHaveLength(0)
  return {
    draft,
    sent,
    editor: page.locator('.ai-page-review-body textarea'),
    approve: page.locator('.ai-page-approve'),
    card: page.locator('.ai-page-review'),
  }
}

for (const width of [320, 390, 1220]) {
  test('share only the edited attachment at ' + width, async ({ page }) => {
    await page.setViewportSize({ width, height: width < 400 ? 640 : 780 })
    const { draft, sent, editor, approve, card } = await open(
      page,
      '?ref=QUERY-DEMO' + (width === 390 ? '#dark' : '#FRAGMENT-DEMO'),
    )
    await draft.press('Enter')
    await expect(editor).toBeFocused()
    await expect(page.locator('.ai-footer .ai-send')).toBeDisabled()
    const text = await editor.inputValue()
    expect(text).toContain('2,160.00 元')
    expect(text).toContain('3 人同行，住 2 晚')
    expect(text).not.toMatch(excluded)
    expect(await card.evaluate((el) => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
    await expect(approve).toBeInViewport()
    const changed = '苏州\n3 人同行，住 2 晚'
    await editor.fill(changed)
    await editor.press('Enter')
    expect(sent).toHaveLength(0)
    await editor.fill(changed)
    await approve.click()
    await expect(draft).toBeFocused()
    await expect(card).toContainText('已附')
    expect(sent).toHaveLength(0)
    await draft.press('Enter')
    await expect(page.locator('.ai-assistant-card-main')).toContainText('仅本轮结果 1')
    expect(sent).toHaveLength(1)
    expect(sent[0].text).toBe(firstQuestion)
    expect(sent[0].pageContext).toBe(changed)
    expect(sent[0]).not.toHaveProperty('sessionId')
    expect(JSON.stringify(sent[0])).not.toMatch(/2,160|PRIVATE|DEMO/)
    await draft.fill('另一个不相关的问题')
    await draft.press('Enter')
    await expect(page.locator('.ai-assistant-card-main').last()).toContainText('仅本轮结果 2')
    expect(sent).toHaveLength(2)
    expect(sent[1]).not.toHaveProperty('pageContext')
    expect(JSON.stringify(sent[1])).not.toMatch(/苏州|3 人|仅本轮结果 1/)
    expect(await page.evaluate(() => JSON.stringify(localStorage))).not.toMatch(
      /苏州|仅本轮结果 1|PRIVATE-DRAFT/,
    )
  })
}
test('a changed page and a changed URL require fresh review before submission', async ({
  page,
}) => {
  await page.setViewportSize({ width: 1280, height: 800 })
  const { draft, sent, editor, approve } = await open(page)
  await page.locator('.ai-page-review-toggle').click()
  await approve.click()
  await page.locator('#change').click()
  await draft.press('Enter')
  await expect(page.locator('.ai-page-changed')).toBeVisible()
  await expect(editor).toHaveValue(/2,340\.00/)
  await approve.click()
  await page.evaluate(() => window.history.pushState({}, '', '/page-review.html?ref=QUERY-DEMO'))
  await draft.press('Enter')
  await expect(page.locator('.ai-page-changed')).toBeVisible()
  expect(sent).toHaveLength(0)
  await approve.click()
  await page.locator('.ai-page-remove').click()
  await expect(draft).toHaveValue(firstQuestion)
  await draft.press('Enter')
  await expect.poll(() => sent.length).toBe(1)
  expect(sent[0]).not.toHaveProperty('pageContext')
})
test('a missing selector never expands to the whole page', async ({ page }) => {
  const { draft, sent, approve } = await open(page, '?missing')
  await draft.press('Enter')
  await expect(page.locator('.ai-page-review-body')).toContainText('没有找到')
  await expect(approve).toHaveCount(0)
  await page.locator('.ai-page-skip').click()
  expect(sent).toHaveLength(0)
  await draft.press('Enter')
  await expect.poll(() => sent.length).toBe(1)
  expect(sent[0]).not.toHaveProperty('pageContext')
})
test('host suggestions do not replace drafts and Escape only dismisses review', async ({
  page,
}) => {
  await page.setViewportSize({ width: 1280, height: 800 })
  const { draft, sent, editor } = await open(page)
  await draft.fill('保留我自己的草稿')
  await page.locator('#ask').click()
  await expect(draft).toHaveValue('保留我自己的草稿')
  await page.locator('.ai-page-review-toggle').click()
  await editor.press('Escape')
  await expect(editor).toHaveCount(0)
  await expect(draft).toHaveValue('保留我自己的草稿')
  await expect(draft).toBeFocused()
  expect(sent).toHaveLength(0)
})
