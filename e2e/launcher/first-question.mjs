// Only the packaged local demo backend handles the model and stream requests.
import { chromium } from '@playwright/test'
import { createHash } from 'node:crypto'
import { readFileSync, realpathSync } from 'node:fs'
import { resolve, join, sep } from 'node:path'
import assert from 'node:assert/strict'

const [, , path, archive, port, screenshot] = process.argv
assert.match(port, /^[1-9]\d{0,4}$/)
const root = realpathSync(path)
const installed = join(root, 'node_modules/@ai-assistant/vue')
assert.equal(realpathSync(installed), installed)
const lock = JSON.parse(readFileSync(join(root, 'package-lock.json')))
const tgz = readFileSync(archive)
assert.equal(
    lock.packages['node_modules/@ai-assistant/vue'].integrity,
    'sha512-' + createHash('sha512').update(tgz).digest('base64'),
)
const app = readFileSync(join(root, 'src/App.vue'))
const appSha256 = createHash('sha256').update(app).digest('hex')
const dist = realpathSync(join(root, 'dist'))
assert(dist.startsWith(root + sep))
const origin = 'http://127.0.0.1:' + port
const browser = await chromium.launch({
    headless: true,
    chromiumSandbox: true,
    args: ['--no-proxy-server'],
})
const trace = []
const text = '你好，你能帮我做什么？'
try {
    const page = await browser.newPage({
        viewport: { width: 1140, height: 780 },
        serviceWorkers: 'block',
        locale: 'zh-CN',
        reducedMotion: 'reduce',
    })
    const errors = []
    page.setDefaultTimeout(12000)
    page.on('pageerror', (error) => errors.push(error.name))
    await page.route('**/*', async (route) => {
        const request = route.request(),
            url = new URL(request.url())
        const key = request.method() + ' ' + url.pathname
        const stop = () => {
            errors.push(key)
            return route.abort()
        }
        if (url.origin !== origin || url.search || url.username || url.password) return stop()
        if (key === 'GET /ai-assistant/models' || key === 'POST /ai-assistant/stream') {
            if (key.startsWith('POST ') && request.postDataJSON().text !== text) return stop()
            trace.push(key)
            return route.continue()
        }
        if (
            request.method() !== 'GET' ||
            (url.pathname !== '/' && !/^\/assets\/[\w.-]+$/.test(url.pathname))
        )
            return stop()
        const file = realpathSync(
            resolve(dist, url.pathname === '/' ? 'index.html' : url.pathname.slice(1)),
        )
        if (!file.startsWith(dist + sep)) return stop()
        return route.fulfill({
            path: file,
            headers: { 'Content-Security-Policy': "connect-src 'self'" },
        })
    })
    await page.goto(origin)
    const button = page.getByRole('button', { name: '问小助手' })
    await button.waitFor()
    assert.deepEqual(trace, [])
    assert.equal(await page.locator('.ai-assistant-wrapper').count(), 0)
    const [response] = await Promise.all([
        page.waitForResponse(origin + '/ai-assistant/models'),
        button.click(),
    ])
    assert.equal(response.status(), 200)
    const input = page.locator('.ai-footer-textarea')
    await input.fill(text)
    const [stream] = await Promise.all([
        page.waitForResponse(origin + '/ai-assistant/stream'),
        input.press('Enter'),
    ])
    assert.equal(stream.status(), 200)
    assert.match(stream.headers()['content-type'], /^text\/event-stream/i)
    const answer = page
        .locator('.ai-assistant-card-main')
        .filter({ hasText: text })
        .filter({ hasText: '[DEMO MODE' })
    await answer.waitFor()
    assert.equal(await answer.count(), 1)
    assert.deepEqual(trace, ['GET /ai-assistant/models', 'POST /ai-assistant/stream'])
    assert.deepEqual(errors, [])
    if (screenshot) await page.screenshot({ path: resolve(screenshot) })
    console.log(JSON.stringify({ appSha256, trace, visibleEcho: true, errors }))
} finally {
    await browser.close()
}
