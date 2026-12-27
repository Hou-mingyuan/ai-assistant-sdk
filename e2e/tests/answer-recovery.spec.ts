import { expect, test, type Page } from '@playwright/test'

test.use({ locale: 'en-US' })

const question = '核对这笔预算金额，按字段列出。'
const partial = '预算金额: 503.01'
const corrected = '预算金额: 508.21'
const followUp = '沿用已核实的信息，整理成表格。'
const frame = (text: string) => 'data: ' + text + '\r\n\r\n'

async function open(page: Page, origin: string, replies: { body: string; hold?: boolean }[]) {
  const requests: Record<string, unknown>[] = []
  const sockets: string[] = []
  await page.routeWebSocket('**/ai-assistant/ws', async (socket) => {
    sockets.push(socket.url())
    await socket.close()
  })
  await page.route('**/*', (route) => {
    const request = route.request()
    const url = new URL(request.url())
    if (url.origin !== origin) return route.abort()
    if (url.pathname === '/ai-assistant/models') {
      return route.fulfill({ json: { success: true, models: ['demo'], defaultModel: 'demo' } })
    }
    if (url.pathname === '/ai-assistant/stream' && request.method() === 'POST') {
      const reply = replies[requests.length]
      requests.push(request.postDataJSON())
      if (!reply) return route.abort()
      return route.fulfill({
        contentType: 'text/event-stream; charset=utf-8',
        headers: reply.hold ? { 'x-hold-for-stop': '1' } : undefined,
        body: reply.body,
      })
    }
    return url.pathname.startsWith('/ai-assistant/') ? route.abort() : route.continue()
  })
  await page.goto('/?form-review')
  await page.evaluate(() => {
    document.querySelector('#app')!.insertAdjacentHTML(
      'afterend',
      '<form id="expense" data-ai-fillable><label>预算金额<input name="amount" type="number" step="0.01"></label></form>',
    )
  })
  await page.locator('.ai-fab').press('Enter')
  const input = page.locator('.ai-footer-textarea')
  async function send(text: string) {
    await input.fill(text)
    await input.press('Enter')
    await expect(input).toHaveValue('')
  }
  return { requests, sockets, send, amount: page.locator('#expense input') }
}

// route.fulfill delivers a whole body. Re-chunk only the marked response in the
// browser, splitting UTF-8 and CRLF, and keep its reader pending until Stop.
async function holdUntilStop(page: Page) {
  return page.evaluateHandle(() => {
    const state = { aborted: false }
    const fetch = window.fetch.bind(window)
    window.fetch = async (input, init) => {
      const response = await fetch(input, init)
      if (!response.headers.has('x-hold-for-stop')) return response
      const bytes = new Uint8Array(await response.arrayBuffer())
      const body = new ReadableStream<Uint8Array>({
        start(controller) {
          for (const byte of bytes) controller.enqueue(Uint8Array.of(byte))
          init?.signal?.addEventListener(
            'abort',
            () => {
              state.aborted = true
              controller.error(new DOMException('Stopped', 'AbortError'))
            },
            { once: true },
          )
        },
      })
      return new Response(body, { headers: { 'Content-Type': 'text/event-stream' } })
    }
    return state
  })
}

for (const width of [390, 1280]) {
  test.describe('answer recovery at ' + width, () => {
    test.use({ viewport: { width, height: 812 } })

    test('stop after visible chunks keeps only completed context', async ({ page, baseURL }) => {
      const opening = '请核实 6 月的人数。'
      const verified = '6 月共 429 人。'
      const { requests, sockets, send, amount } = await open(page, new URL(baseURL!).origin, [
        { body: frame(verified) },
        { body: frame('预算金额: 50') + frame('3.01'), hold: true },
        { body: frame(verified) },
      ])
      const state = await holdUntilStop(page)
      const replies = page.locator('.ai-msg.assistant')
      await send(opening)
      await expect(replies.first().locator('.ai-msg-form-fill')).toBeVisible()
      await send(question)
      const stopped = replies.nth(1)
      await expect(stopped.locator('.ai-bubble')).toHaveText(partial)
      await expect(stopped.locator('.ai-msg-form-fill')).toHaveCount(0)
      const stop = stopped.getByRole('button', { name: 'Stop', exact: true })
      await expect(stop).toBeInViewport()
      await stop.click()
      await expect(stopped.getByRole('status')).toContainText(/stopped.*incomplete/i)
      expect(await state.evaluate((s) => s.aborted)).toBe(true)
      await state.dispose()
      await expect(stopped.locator('.ai-bubble')).toHaveText(partial)
      await expect(stopped.locator('.ai-msg-form-fill')).toHaveCount(0)
      await expect(amount).toHaveValue('')
      expect(requests).toHaveLength(2)
      expect(requests[0].sessionId).toEqual(expect.any(String))
      expect(requests[1].sessionId).toBe(requests[0].sessionId)

      await send(followUp)
      await expect(replies.nth(2).locator('.ai-bubble')).toHaveText(verified)
      expect(requests.map((r) => r.text)).toEqual([opening, question, followUp])
      expect(requests[2]).not.toHaveProperty('sessionId')
      expect(requests[2].history).toEqual([
        { role: 'user', content: opening },
        { role: 'assistant', content: verified },
      ])
      expect(sockets).toEqual([])
    })

    test('retry an unfinished SSE event before reviewing the corrected form', async ({
      page,
      baseURL,
    }) => {
      const { requests, sockets, send, amount } = await open(page, new URL(baseURL!).origin, [
        { body: frame(partial) + 'data: unfinished-tail\r\n' },
        {
          body: frame('<thi') + frame('nk>private-note</think>') + frame(corrected) + frame('[DONE]'),
        },
        { body: frame('已整理。') },
      ])
      await send(question)
      const reply = page.locator('.ai-msg.assistant').first()
      await expect(reply.getByRole('status')).toContainText(/interrupted.*incomplete/i)
      await expect(reply.locator('.ai-bubble')).toHaveText(partial)
      await expect(reply.locator('.ai-msg-form-fill')).toHaveCount(0)
      await expect(amount).toHaveValue('')
      expect(requests).toHaveLength(1)
      expect(requests[0].sessionId).toEqual(expect.any(String))
      await reply.getByRole('button', { name: 'Retry', exact: true }).click()
      await expect(reply.locator('.ai-bubble')).toHaveText(corrected)
      await expect(page.locator('.ai-panel')).not.toContainText(/unfinished-tail|private-note|503\.01/)
      await expect(reply.locator('.ai-answer-interrupted')).toHaveCount(0)
      expect(requests.map((r) => r.text)).toEqual([question, question])
      expect(requests[1]).not.toHaveProperty('sessionId')
      expect(requests[1].history).toEqual([])

      await reply.locator('.ai-msg-form-fill').click()
      const preview = page.locator('.ai-form-fill-dialog')
      await expect(preview.locator('.ai-form-fill-editor')).toHaveValue('508.21')
      await preview.locator('tbody').getByRole('checkbox').check()
      await expect(amount).toHaveValue('')
      await preview.locator('.ai-form-fill-btn-primary').click()
      await expect(amount).toHaveValue('508.21')
      await send(followUp)
      await expect(page.locator('.ai-msg.assistant').nth(1)).toContainText('已整理。')
      expect(requests.map((r) => r.text)).toEqual([question, question, followUp])
      expect(requests[2]).not.toHaveProperty('sessionId')
      expect(requests[2].history).toEqual([
        { role: 'user', content: question },
        { role: 'assistant', content: corrected },
      ])
      expect(sockets).toEqual([])
    })
  })
}
