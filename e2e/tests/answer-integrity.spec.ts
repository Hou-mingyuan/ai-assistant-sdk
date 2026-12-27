import { expect, test, type Locator, type Page } from '@playwright/test'

// The main fixture uses the SDK's English defaults. The document launcher sets zh.
test.use({ locale: 'en-US' })

// Keep the local Vite fixture reachable, but never forward an unmocked SDK call.
test.beforeEach(async ({ page, baseURL }) => {
  const origin = new URL(baseURL!).origin
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url())
    if (url.origin !== origin || url.pathname.startsWith('/ai-assistant/')) return route.abort()
    return route.continue()
  })
})

function stream(...parts: string[]) {
  return {
    contentType: 'text/event-stream; charset=utf-8',
    body: [...parts, '[DONE]'].map((part) => 'data: ' + part + '\n\n').join(''),
  }
}

type Reply = ReturnType<typeof stream> | { status: number; json: { error: string } }

async function openChat(page: Page, replies: Reply[], path = '/') {
  const sent: string[] = []
  await page.route('**/ai-assistant/models*', (route) =>
    route.fulfill({ json: { success: true, models: ['demo'], defaultModel: 'demo' } }),
  )
  await page.route('**/ai-assistant/stream', (route) => {
    const reply = replies[sent.length]
    sent.push(route.request().postDataJSON().text)
    return reply ? route.fulfill(reply) : route.abort()
  })
  await page.goto(path)
  await page.locator('.ai-fab').press('Enter')
  return { input: page.locator('.ai-footer-textarea'), sent }
}

async function send(input: Locator, text: string) {
  await input.fill(text)
  await input.press('Enter')
}

async function expectTurn(page: Page, question: string, answer: string) {
  await expect(page.locator('.ai-msg.user .ai-bubble')).toHaveText(question)
  await expect(page.locator('.ai-msg.assistant .ai-bubble')).toHaveText(answer)
  await expect(page.locator('.ai-msg-regenerate')).toBeVisible()
  await expect(page.locator('.ai-msg-error, .ai-error-badge, .ai-retry-btn')).toHaveCount(0)
}

const asOf = '2026-07-01'
const original = '请为 429 人的团队核对华东 6 月净收入。'
const edited = '请为 429 人的团队核对华东 6 月净收入，按万元列出。'
const mismatch = 'KNOWLEDGE_CITATION_MISMATCH'
const endpoint =
  '/ai-assistant/knowledge/documents/8f026c0d-e4ad-4fae-bf55-b1a61a798945/versions/3/answer'
const requestFor = (question: string) => ({
  path: endpoint,
  body: { question, collection: 'monthly', asOf },
})

type DocumentRequest = ReturnType<typeof requestFor>

async function openDocument(page: Page, status: number, code: string, failAt = 1) {
  await page.goto('/document-question.html' + (page.viewportSize()?.width === 390 ? '#dark' : ''))
  await page.locator('#ask').click()
  const input = page.locator('.ai-kb-footer textarea')
  const date = page.locator('.ai-kb-footer input[type=date]')
  const scope = page.locator('.ai-kb-pick-toggle')
  const hint = page.locator('.ai-kb-hint[role=status]')
  await expect(input).toHaveValue('这份月报里的净收入是多少？')
  await expect(scope).toContainText('华东分部')
  await expect(scope).toContainText('v3')

  // The document fixture handles fetch in-page. Only replace the designated POST.
  const sent: DocumentRequest[] = []
  await page.exposeFunction('recordAnswer', (request: DocumentRequest) => sent.push(request))
  await page.evaluate(
    ({ status, code, failAt }) => {
      const offline = window.fetch
      const record = (window as typeof window & {
        recordAnswer: (request: DocumentRequest) => Promise<number>
      }).recordAnswer
      window.fetch = async (input, init) => {
        if (init?.method === 'POST') {
          const path = new URL(String(input), location.href).pathname
          const count = await record({ path, body: JSON.parse(String(init.body)) })
          if (count === failAt) {
            return Response.json(
              {
                errorCode: code,
                message: 'private-diagnostic',
                answer: 'private-answer',
                evidence: [{ text: 'private-evidence' }],
              },
              { status },
            )
          }
        }
        return offline(input, init)
      }
    },
    { status, code, failAt },
  )
  return { input, date, scope, hint, sent }
}

for (const width of [390, 1280]) {
  test.describe('answer integrity at ' + width, () => {
    test.use({ viewport: { width, height: width === 390 ? 784 : 820 } })

    test('keep numbers in chat through split events, regeneration and edits', async ({ page }) => {
      const question = '429 人，人均 503.01 元。请复述人数和金额。'
      const revision = '请只复述人均金额 503.01 元。'
      const { input, sent } = await openChat(page, [
        stream('名单有 42', '9 人，人均 50', '3.01 元。'),
        stream('共 429 人，人均 503.01 元。'),
        stream('人均 503', '.01 元。'),
      ])
      await send(input, question)
      await expectTurn(page, question, '名单有 429 人，人均 503.01 元。')
      await page.locator('.ai-msg-regenerate').click()
      await expectTurn(page, question, '共 429 人，人均 503.01 元。')
      await page.locator('.ai-msg-edit').click()
      const editor = page.locator('.ai-edit-textarea')
      await expect(editor).toHaveValue(question)
      await editor.fill(revision)
      expect(sent).toEqual([question, question])
      await page.locator('.ai-edit-confirm').click()
      await expectTurn(page, revision, '人均 503.01 元。')
      expect(sent).toEqual([question, question, revision])
    })

    test('keep a successful explanation of WebSocket and HTTP', async ({ page }) => {
      const question = '这两种通信方式有什么区别？'
      const answer = 'WebSocket 支持双向通信，HTTP 常用于请求与响应。'
      const { input, sent } = await openChat(page, [
        stream('Web', 'Socket 支持双向通信，', 'HTTP 常用于请求与响应。'),
      ])
      await send(input, question)
      await expectTurn(page, question, answer)
      expect(sent).toEqual([question])
    })

    for (const failure of [429, 503, 'RATE_LIMITED'] as const) {
      test('retry ' + failure + ' only on request', async ({ page }) => {
        const question = '请复述这份月报的标题。'
        const answer = '华东分部月报。'
        const { input, sent } = await openChat(page, [
          failure === 'RATE_LIMITED'
            ? stream('[RATE_LIMITED] private-diagnostic')
            : { status: failure, json: { error: 'private-diagnostic' } },
          stream(answer),
        ])
        await send(input, question)
        const error = page.locator('.ai-msg-error')
        await expect(error).toContainText(failure === 503 ? /unavailable/i : /busy|rate limit/i)
        await expect(page.locator('.ai-panel')).not.toContainText(/private-|RATE_LIMITED/)
        const retry = error.getByRole('button', { name: 'Retry', exact: true })
        await expect(retry).toBeInViewport()
        expect(sent).toEqual([question])
        await retry.click()
        await expectTurn(page, question, answer)
        expect(sent).toEqual([question, question])
      })
    }

    test('withhold form actions after an interrupted answer until manual retry', async ({ page }) => {
      const question = '请核对报销金额。'
      const partial = '初算金额为 503.01 元，'
      const answer = '已核对，报销金额为 508.21 元。'
      const { input, sent } = await openChat(
        page,
        [stream(partial, '[LLM_ERROR] private-diagnostic'), stream(answer)],
        '/?form-review',
      )
      await send(input, question)
      const interrupted = page.locator('.ai-answer-interrupted')
      const form = page.locator('.ai-msg-form-fill')
      await expect(interrupted).toBeVisible()
      await expect(interrupted).toContainText(/interrupted|incomplete/i)
      await expect(page.locator('.ai-msg.assistant .ai-bubble')).toHaveText(partial)
      await expect(page.locator('.ai-panel')).not.toContainText(/private-|LLM_ERROR/)
      await expect(form).toHaveCount(0)
      await expect(page.locator('.ai-msg-regenerate')).toHaveCount(0)
      const retry = page.locator('.ai-retry-btn')
      await expect(retry).toBeInViewport()
      expect(sent).toEqual([question])
      await retry.click()
      await expectTurn(page, question, answer)
      await expect(interrupted).toHaveCount(0)
      await expect(form).toBeVisible()
      expect(sent).toEqual([question, question])
    })

    for (const code of [mismatch, 'BAD_GATEWAY']) {
      test('recover from document 502 with ' + code, async ({ page }) => {
        const { input, date, scope, hint, sent } = await openDocument(page, 502, code)
        await date.fill(asOf)
        await send(input, original)
        await expect(hint).toContainText(
          code === mismatch
            ? '引文和原文对不上，回答未展示。问题已保留，可修改后发送或重试。'
            : '暂时无法查询，请稍后重试。',
        )
        await expect(page.locator('.ai-panel')).not.toContainText(
          /private-|KNOWLEDGE_CITATION_MISMATCH|BAD_GATEWAY/,
        )
        await expect(
          page.locator('.ai-kb-turn, .ai-kb-answer, .ai-kb-cite, .ai-kb-source'),
        ).toHaveCount(0)
        await expect(input).toHaveValue(original)
        await expect(date).toHaveValue(asOf)
        await expect(scope).toContainText('华东分部')
        await expect(scope).toContainText('v3')
        await expect(page.locator('.ai-kb-party-toggle b')).toHaveText('429')
        const retry = hint.getByRole('button', { name: '重试', exact: true })
        await expect(retry).toBeInViewport({ ratio: 0.99 })
        expect(sent).toEqual([requestFor(original)])
        if (code === mismatch) {
          await input.fill(edited)
          await expect(hint).toHaveCount(0)
          expect(sent).toEqual([requestFor(original)])
          await page.locator('.ai-kb-footer .ai-send').click()
        } else {
          await retry.click()
        }
        await expect(page.locator('.ai-kb-answer')).toContainText('226.20 万元')
        await expect(hint).toHaveCount(0)
        expect(sent).toEqual([
          requestFor(original),
          requestFor(code === mismatch ? edited : original),
        ])
        await page.locator('.ai-kb-source summary').click()
        await expect(page.locator('.ai-kb-source[open] .ai-kb-excerpt')).toContainText('226.20 万元')
      })
    }

    const revoked = width === 390 ? 401 : 403
    test('clear prior answers and drafts on document ' + revoked, async ({ page }) => {
      const { input, date, scope, hint, sent } = await openDocument(page, revoked, mismatch, 2)
      await date.fill(asOf)
      await send(input, original)
      await expect(page.locator('.ai-kb-answer')).toContainText('226.20 万元')
      await expect(page.locator('.ai-kb-actions button').first()).toBeVisible()
      await date.fill(asOf)
      await send(input, edited)
      await expect(hint).toHaveText('登录或权限已变化，已清空本次问答。')
      await expect(hint.getByRole('button')).toHaveCount(0)
      await expect(
        page.locator('.ai-kb-actions, .ai-kb-turn, .ai-kb-source, .ai-kb-party-toggle'),
      ).toHaveCount(0)
      await expect(page.locator('.ai-panel')).not.toContainText(
        /429 人|226\.20|private-|KNOWLEDGE_CITATION_MISMATCH/,
      )
      await expect(scope).not.toContainText(/华东分部|v3/)
      await expect(input).toHaveValue('')
      await expect(date).toHaveValue('')
      await expect(page.locator('.ai-kb-footer .ai-send')).toBeDisabled()
      await input.press('Enter')
      await expect(input).toHaveValue('')
      expect(sent).toEqual([requestFor(original), requestFor(edited)])
    })
  })
}
