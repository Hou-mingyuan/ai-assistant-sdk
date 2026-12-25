import { test, expect, type Page, type Route } from '@playwright/test'

const models = (route: Route, name = 'local') =>
  route.fulfill({ json: { success: true, models: [name], defaultModel: name } })
const answer = (route: Route, text: string) =>
  route.fulfill({ contentType: 'text/event-stream', body: 'data: ' + text + '\n\n' })

async function show(page: Page, path = '/login.html') {
  await page.goto(path)
  await page.locator('.ai-fab').press('Enter')
  const input = page.locator('.ai-footer-textarea')
  await expect(input).toBeVisible()
  return input
}

test('the new login owns the model, draft, request and history, even after an out-of-order response', async ({
  page,
}) => {
  const queries: Array<Record<string, unknown>> = []
  const tenants: Array<string> = []
  let release!: () => void
  const waitForOld = new Promise<void>((done) => {
    release = done
  })
  await page.addInitScript(() => {
    localStorage.setItem(
      'ai-assistant-history',
      JSON.stringify([{ role: 'user', content: 'unrelated history' }]),
    )
    localStorage.setItem('ai-assistant.prompt-history.v1', JSON.stringify(['unrelated recall']))
    localStorage.setItem(
      'ai-assistant-connection-config-v1',
      JSON.stringify({ mode: 'backend', backendBaseUrl: '/legacy', backendToken: 'previous' }),
    )
  })
  await page.route('**/ai-assistant/models', async (route) => {
    const tenant = route.request().headers()['x-tenant-id']
    tenants.push(tenant)
    if (tenant === 'north') await waitForOld
    await models(route, tenant + '-model')
  })
  await page.route('**/ai-assistant/stream', async (route) => {
    const request = route.request()
    const headers = request.headers()
    const tenant = headers['x-tenant-id']
    expect(headers['x-ai-token']).toBe('synthetic-' + tenant)
    queries.push(request.postDataJSON())
    await answer(route, tenant + ' private reply')
  })
  const input = await show(page)
  await expect.poll(() => tenants).toEqual(['north'])
  await expect(page.locator('.ai-panel')).not.toContainText('unrelated history')
  await input.press('ArrowUp')
  await expect(input).toHaveValue('')
  await input.fill('north question')
  await input.press('Enter')
  await expect(page.locator('.ai-msg.assistant')).toContainText('north private reply')
  await input.fill('north draft')
  const oldResponse = page.waitForResponse(
    (r) => r.url().endsWith('/models') && r.request().headers()['x-tenant-id'] === 'north',
  )
  await page.locator('#change-login').dispatchEvent('click')
  await expect(page.locator('.ai-composer-model-name')).toHaveText('south-model')
  release()
  await (await oldResponse).finished()
  await expect(input).toHaveValue('')
  await input.press('ArrowUp')
  await expect(input).toHaveValue('')
  await expect(page.locator('.ai-msg')).toHaveCount(0)
  await input.fill('south question')
  await input.press('Enter')
  await expect(page.locator('.ai-msg.assistant')).toContainText('south private reply')
  expect(queries).toHaveLength(2)
  expect(queries[1].sessionId).not.toBe(queries[0].sessionId)
  expect(JSON.stringify(queries[1])).not.toMatch(/north|first-login|second-login|unrelated/)
  expect(queries[1].model).toBe('south-model')
  expect(tenants).toEqual(['north', 'south'])
  const storage = await page.evaluate(() => JSON.stringify(localStorage))
  expect(storage).not.toMatch(/north|south|second-login/)
  expect(storage).toContain('unrelated history')
})

test('a host action can reopen the panel before the old closing transition finishes', async ({
  page,
}) => {
  await page.route('**/ai-assistant/models', (route) => models(route))
  await page.route('**/ai-assistant/stream', (route) => answer(route, 'ready'))
  const input = await show(page, '/login.html?manual')
  await input.fill('question')
  await input.press('Enter')
  await expect(page.locator('.ai-msg.assistant')).toContainText('ready')
  // The document mousedown closes the panel. The host click immediately reopens it.
  await page.locator('#open').click()
  await expect(page.locator('.ai-panel')).toHaveCount(1)
  await input.fill('another question')
  await expect(page.locator('.ai-send')).toBeInViewport()
  await page.locator('.ai-send').click({ timeout: 3500 })
  await expect(page.locator('.ai-msg.assistant')).toHaveCount(2)
})

test('cookie rotation invalidates the preview and closes the old confirmation dialog', async ({
  page,
}) => {
  await page.route('**/ai-assistant/models', (route) => models(route))
  const input = await show(page, '/login.html?cookie')
  await input.fill('/fill City: Shanghai')
  await input.press('Enter')
  await expect(page.locator('.ai-form-fill-dialog')).toBeVisible()
  await page.locator('#change-login').dispatchEvent('click')
  await expect(page.locator('.ai-form-fill-dialog')).toHaveCount(0)
  await expect(page.locator('#expense input')).toHaveValue('')
  await expect(input).toHaveValue('')
})

test('a host can stop a pending file transfer and immediately ask with the new identity', async ({
  page,
}) => {
  let release!: () => void
  const waitForOld = new Promise<void>((done) => {
    release = done
  })
  await page.route('**/ai-assistant/file/summarize', async (route) => {
    await waitForOld
    await route.fulfill({ json: { success: true, result: 'stale' } })
  })
  await page.route('**/ai-assistant/chat', async (route) => {
    expect(route.request().headers()['x-tenant-id']).toBe('south')
    expect(route.request().headers()['x-ai-token']).toBe('synthetic-south')
    await route.fulfill({ json: { success: true, result: 'fresh' } })
  })
  await page.goto('/login.html')
  const upload = page.waitForRequest('**/ai-assistant/file/summarize')
  await page.locator('#file').click()
  expect((await upload).headers()['x-tenant-id']).toBe('north')
  await expect(page.locator('#status')).toHaveText('pending')
  await page.locator('#cancel').click()
  await expect(page.locator('#status')).toHaveText('ready')
  await page.locator('#change-login').click()
  await page.locator('#ask').click()
  await expect(page.locator('#reply')).toHaveText('fresh')
  release()
  await expect(page.locator('#status')).toHaveText('ready')
  await expect(page.locator('#reply')).toHaveText('fresh')
})

test('the custom element clears cookies-only account state when scope-key rotates', async ({
  page,
}) => {
  await page.route('**/ai-assistant/models', (route) => models(route))
  await page.route('**/ai-assistant/stream', (route) => answer(route, 'first private reply'))
  await page.goto('/wc.html')
  const widget = page.locator('ai-assistant')
  await widget.evaluate((node) => {
    node.setAttribute('scope-key', 'a')
    node.removeAttribute('tenant-id')
  })
  await widget.locator('.ai-fab').press('Enter')
  const input = widget.locator('.ai-footer-textarea')
  await input.fill('first question')
  await input.press('Enter')
  await expect(widget.locator('.ai-msg.assistant')).toContainText('first private reply')
  await input.fill('private draft')
  await widget.evaluate((node) => node.setAttribute('scope-key', 'b'))
  await expect(widget.locator('.ai-msg')).toHaveCount(0)
  await expect(input).toHaveValue('')
})
