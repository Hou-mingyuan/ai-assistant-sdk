import { expect, test, type Locator, type Page } from '@playwright/test'

test.use({ locale: 'en-US' })

const original = 'Orders for 2 people in East for July 2025'
const revised = original.replace('East', 'West')
const firstQuestion = '/db ' + original
const secondQuestion = '/db ' + revised
const publicQuestion = 'Remember the name of our public project.'
const publicAnswer = 'The public project is called Beacon.'
const publicDraft = 'Please repeat the name of the public project we discussed earlier.'

// Same multiline data frame as the compatibility /stream endpoint.
// All amounts are strings so that the test never rounds cents itself.
const result = [
  '| Account | Order total | Net paid | Orders | Region |',
  '| --- | --- | --- | --- | --- |',
  '| Cedar &#124; Books | 429.00 | 503.01 | 01 | East |',
  '| Juniper | 55.99 | -10.00 | 04 | East |',
  '| Oak | 678.40 | 0.00 | 03 | East |',
  '| Willow | 387.00 | 383.00 | 02 | East |',
  '| Linden | 235.50 | 195.00 | 11 | East |',
  '| Maple | 9007199254740992.01 | 23.01 | 12 | East |',
  '| Birch | 21.00 | 17.00 | 09 | East |',
].join('\n')

const corrected = '| Account | Net paid |\n| --- | --- |\n| Pine | 74.03 |'

function frame(content: string) {
  return content.split('\n').map((line) => 'data: ' + line).join('\n') + '\n\n'
}

async function open(
  page: Page,
  reply: (text: string) => string,
  { persistHistory = false }: { persistHistory?: boolean } = {},
) {
  const requests: Array<Record<string, unknown>> = []
  await page.route('**/ai-assistant/models*', (route) =>
    route.fulfill({ json: { success: true, models: ['demo-local'], defaultModel: 'demo-local' } }),
  )
  await page.route('**/ai-assistant/stream', async (route) => {
    const payload = route.request().postDataJSON()
    requests.push(payload)
    await route.fulfill({
      status: 200,
      contentType: 'text/event-stream; charset=utf-8',
      body: reply(payload.text),
    })
  })
  await page.goto(persistHistory ? '/?persist-history' : '/')
  await page.locator('.ai-fab').press('Enter')
  const input = page.locator('.ai-footer-textarea')
  await expect(input).toBeVisible()
  return { input, requests }
}

async function send(input: Locator, text: string) {
  await input.fill(text)
  await input.press('Enter')
  await expect(input).toHaveValue('')
}

async function expectContained(content: Locator) {
  // Only the table's own scroller may expand horizontally.
  await expect.poll(() => content.evaluate((element) => {
    const panel = element.closest<HTMLElement>('.ai-panel')!
    const body = panel.querySelector<HTMLElement>('.ai-body')!
    const root = document.documentElement
    const rect = element.getBoundingClientRect()
    return Math.max(
      root.scrollWidth - root.clientWidth,
      panel.scrollWidth - panel.clientWidth,
      body.scrollWidth - body.clientWidth,
      element.scrollWidth - element.clientWidth,
      rect.right - root.clientWidth,
      -rect.left,
    )
  })).toBeLessThanOrEqual(1)
}

for (const width of [360, 1280]) {
  test.describe('Database replies at ' + width + 'px', () => {
    test.use({ viewport: { width, height: 812 } })

    test('keeps exact amounts, selection and local search across table and detail views', async ({ page }) => {
      const { input, requests } = await open(page, () => frame(result))
      await send(input, firstQuestion)
      const card = page.locator('.ai-db-result')
      const table = card.getByRole('button', { name: 'Table', exact: true })
      const details = card.getByRole('button', { name: 'Details', exact: true })
      await expect(width === 360 ? details : table).toHaveAttribute('aria-pressed', 'true')
      await expectContained(card)
      await details.click()
      const fields = card.locator('dd')
      await expect(fields).toHaveText(['Cedar | Books', '429.00', '503.01', '01', 'East'])
      await table.click()
      const grid = card.getByRole('table')
      await expect(grid.getByRole('columnheader')).toHaveText([
        'Account', 'Order total', 'Net paid', 'Orders', 'Region',
      ])
      await expect(grid.locator('tbody tr')).toHaveCount(5)
      await expect(grid.locator('tbody tr').first().locator('td')).toHaveText([
        'Cedar | Books', '429.00', '503.01', '01', 'East',
      ])
      await expectContained(card)
      if (width === 360) {
        const scroll = card.locator('.ai-db-grid')
        const firstCell = grid.locator('tbody td').first()
        const x = await firstCell.evaluate((cell) => cell.getBoundingClientRect().left)
        await scroll.evaluate((el) => { el.scrollLeft = el.scrollWidth })
        await expect.poll(() => scroll.evaluate((el) => el.scrollLeft)).toBeGreaterThan(0)
        await expect.poll(() => firstCell.evaluate(
          (cell, before) => Math.abs(cell.getBoundingClientRect().left - before),
          x,
        )).toBeLessThanOrEqual(1)
      }
      await card.getByRole('button', { name: 'Next page' }).click()
      await expect(grid.locator('tbody tr')).toHaveCount(2)
      await grid.getByRole('button', { name: /Maple/ }).press('Enter')
      await expect(details).toBeFocused()
      await expect(fields).toHaveText(['Maple', '9007199254740992.01', '23.01', '12', 'East'])
      await expectContained(card)
      await card.getByRole('button', { name: 'Next record' }).click()
      await expect(fields.first()).toHaveText('Birch')
      await expect(card.getByRole('button', { name: 'Next record' })).toBeDisabled()
      await table.click()
      await expect(grid.locator('tbody tr')).toHaveCount(2)
      await expect(grid).toContainText('Maple')
      const find = card.getByRole('textbox', { name: 'Find in these results' })
      await find.fill('junIPer')
      await expect(grid.locator('tbody tr')).toHaveCount(1)
      await expect(grid).toContainText('-10.00')
      await find.fill('no-such-account')
      await expect(card.getByText('No matches')).toBeVisible()
      await find.press('Escape')
      await expect(find).toBeFocused()
      await expect(find).toHaveValue('')
      await expect(grid.locator('tbody tr')).toHaveCount(5)
      await expect(card.getByRole('button', { name: 'Previous page' })).toBeDisabled()
      expect(requests).toHaveLength(1)
      const stored = await page.evaluate(() => JSON.stringify(window.localStorage))
      for (const value of [original, 'Cedar', '429.00', '503.01']) expect(stored).not.toContain(value)
    })

    test('revises only on confirmation without replacing the draft, prior result or public history', async ({ page }) => {
      const { input, requests } = await open(
        page,
        (text) => {
          if (text === firstQuestion) return frame(result)
          if (text === secondQuestion) return frame(corrected)
          return frame(publicAnswer)
        },
        { persistHistory: true },
      )
      await send(input, publicQuestion)
      await expect(page.locator('.ai-msg.assistant').last()).toContainText(publicAnswer)
      await input.fill(firstQuestion)
      await expect(page.locator('.ai-suggestion')).toHaveCount(0)
      await input.press('Enter')
      const results = page.locator('.ai-db-result')
      await expect(results).toHaveCount(1)
      await input.fill(publicDraft)
      const trigger = page.getByRole('button', { name: 'Revise query', exact: true })
      await trigger.press('Enter')
      const editor = page.getByRole('textbox', { name: 'Edit database question' })
      await expect(editor).toBeFocused()
      await expect(input).toBeHidden()
      await expect(editor).toHaveValue(original)
      await expectContained(page.locator('.ai-db-edit'))
      await editor.fill('Discard this edit')
      await editor.press('Escape')
      await expect(editor).toHaveCount(0)
      await expect(trigger).toBeFocused()
      await expect(input).toHaveValue(publicDraft)
      expect(requests).toHaveLength(2)

      await trigger.click()
      await expect(editor).toHaveValue(original)
      await editor.fill(revised)
      await editor.dispatchEvent('keydown', { key: 'Enter', isComposing: true })
      await expect(editor).toHaveValue(revised)
      expect(requests).toHaveLength(2)
      await page.getByRole('button', { name: 'Run query', exact: true }).click()
      await expect(results).toHaveCount(2)
      await expect(results.first()).toContainText('429.00')
      await expect(results.last()).toContainText('74.03')
      await expect(input).toHaveValue(publicDraft)
      expect(requests.map((r) => r.text)).toEqual([publicQuestion, firstQuestion, secondQuestion])
      for (const request of requests.slice(1)) {
        for (const key of ['history', 'sessionId', 'pageContext', 'webSearch']) {
          expect(request).not.toHaveProperty(key)
        }
      }

      await input.press('Enter')
      await expect(page.locator('.ai-msg.assistant')).toHaveCount(4)
      await expect(page.locator('.ai-msg.assistant').last()).toContainText(publicAnswer)
      expect(requests[3].history).toEqual([
        { role: 'user', content: publicQuestion },
        { role: 'assistant', content: publicAnswer },
      ])
      // The prompt can be saved before the final reply. Wait for the whole public transcript.
      await expect.poll(() => page.evaluate(() => {
        const sessions = JSON.parse(window.localStorage.getItem('ai-assistant-sessions') ?? '[]')
        return sessions.flatMap((session: { messages: { content: string }[] }) =>
          session.messages.map((message) => message.content),
        )
      })).toEqual([publicQuestion, publicAnswer, publicDraft, publicAnswer])
      const stored = await page.evaluate(() => JSON.stringify(window.localStorage))
      expect(stored).toContain(publicDraft)
      for (const value of [original, revised, 'Cedar', '429.00', '503.01', 'Pine', '74.03']) {
        expect(JSON.stringify(requests[3])).not.toContain(value)
        expect(stored).not.toContain(value)
      }
      await page.reload()
      await expect(input).toBeVisible()
      await expect(page.locator('.ai-msg.user')).toHaveCount(2)
      await expect(page.locator('.ai-msg.user').first()).toContainText(publicQuestion)
      await expect(page.locator('.ai-msg.user').last()).toContainText(publicDraft)
      await expect(page.locator('.ai-msg.assistant')).toHaveCount(2)
      await expect(results).toHaveCount(0)
      expect(requests).toHaveLength(4)
    })
  })
}

test('a late permission failure discards all rows and retry preserves subsequent chat', async ({ page }) => {
  let denied = true
  const { input, requests } = await open(page, (text) => {
    if (text !== firstQuestion) return frame(publicAnswer)
    if (denied) return frame(result) + frame('[DATABASE_PERMISSION_ERROR] Access revoked internal-detail')
    return frame(result)
  })
  await send(input, firstQuestion)
  const retry = page.getByRole('button', { name: 'Retry', exact: true })
  await expect(retry).toBeVisible()
  await expect(page.locator('.ai-msg.assistant')).toContainText('sign-in or permissions have changed')
  await expect(page.locator('.ai-panel')).not.toContainText('internal-detail')
  await expect(page.locator('.ai-db-result')).toHaveCount(0)
  await expect(page.locator('.ai-panel')).not.toContainText('Cedar')
  await send(input, publicQuestion)
  await expect(page.locator('.ai-msg.assistant').last()).toContainText(publicAnswer)
  denied = false
  await retry.click()
  await expect(page.locator('.ai-db-result')).toHaveCount(1)
  await expect(page.locator('.ai-msg.assistant')).toHaveCount(3)
  await expect(page.locator('.ai-msg.assistant').nth(1)).toContainText(publicAnswer)
  expect(requests.map((r) => r.text)).toEqual([firstQuestion, publicQuestion, firstQuestion])
})
