import { test, expect } from '@playwright/test'

test('discovers, persists and uses the client provider through the backend relay', async ({ page }) => {
  await page.route('**/ai-assistant/models/discover', async route => {
    expect(route.request().headers()['x-ai-upstream-key']).toBe('test-only-key')
    await route.fulfill({ json: { success: true, models: ['test-model'], defaultModel: 'test-model' } })
  })
  let requests = 0
  await page.route('**/ai-assistant/stream', async route => {
    requests++
    expect(route.request().headers()['x-ai-upstream-model']).toBe('test-model')
    expect(route.request().postDataJSON().text).toBe('test question')
    await route.fulfill({ contentType: 'text/event-stream', body: 'data: test response\n\ndata: [DONE]\n\n' })
  })
  await page.goto('/')
  await page.locator('.ai-fab').click()
  await page.locator('.ai-header-settings').click()
  await page.locator('.ai-settings-more').click()
  await page.locator('.ai-settings-model-config').click()
  await page.locator('.ai-prov-add-btn').click()
  await page.locator('.ai-conn-preset-pill.is-custom').click()
  await page.locator('.ai-prov-name-field input').fill('Test provider')
  await page.locator('label.ai-prov-field').filter({ hasText: 'Base URL' }).locator('input').fill('https://example.com/v1')
  await page.locator('.ai-conn-secret-wrap input').fill('test-only-key')
  await page.locator('.ai-conn-mini-btn').click()
  await expect(page.locator('.ai-conn-chip')).toHaveText('test-model')
  await page.locator('.ai-conn-btn-primary').click()
  await page.locator('.ai-settings-close').click()
  await expect(page.locator('.ai-composer-model-name')).toHaveText('test-model')
  await page.locator('textarea.ai-footer-textarea').fill('test question')
  await page.locator('.ai-send').click()
  await expect(page.locator('.ai-msg.assistant')).toContainText('test response')
  await page.locator('.ai-msg-regenerate').click()
  await expect.poll(() => requests).toBe(2)
  await expect(page.locator('.ai-msg.user')).toHaveCount(1)
  await page.reload()
  await page.locator('.ai-fab').click()
  await expect(page.locator('.ai-composer-model-name')).toHaveText('test-model')
})
