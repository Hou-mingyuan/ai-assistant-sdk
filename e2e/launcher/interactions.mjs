// Runs on the Vite output of an isolated tarball consumer. All requests are intercepted.
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { readFileSync, realpathSync } from 'node:fs'
import { resolve, join, sep } from 'node:path'
import { chromium } from '@playwright/test'

const root = realpathSync(process.argv[2])
const dist = realpathSync(join(root, 'dist'))
const pkg = 'node_modules/@ai-assistant/vue'
const installed = join(root, pkg)
assert.equal(realpathSync(installed), installed)
const version = JSON.parse(readFileSync(join(installed, 'package.json'))).version
const bytes = readFileSync(join(root, '..', 'ai-assistant-vue-' + version + '.tgz'))
const lock = JSON.parse(readFileSync(join(root, 'package-lock.json')))
assert.equal(
    lock.packages[pkg].integrity,
    'sha512-' + createHash('sha512').update(bytes).digest('base64'),
)
const build = JSON.parse(readFileSync(join(dist, '.vite/manifest.json')))
const index = build['index.html']
const view = index.dynamicImports.map((k) => build[k]).find((m) => m.name?.startsWith('launcherView'))
assert.ok(view?.isDynamicEntry && view.css?.length)
assert(!view.css.some((name) => index.css?.includes(name)))
const rich = Object.values(build).find((m) => m.name?.startsWith('useAiMarkdownRenderer'))
const demo = 'http://127.0.0.1:45678'
const browser = await chromium.launch({
    headless: true,
    chromiumSandbox: true,
    args: ['--no-proxy-server'],
})
const shotDir = process.argv[3]
const receipt = []
const message =
    '这笔 **餐补** 按天核对。\n\n![核对附件](https://files.example.invalid/guide.png)\n\n<img src="https://files.example.invalid/pixel.png" alt="demo">\n\n<button type="submit">不要执行</button>\n\n~~~js\nconst nights = 2\n~~~'
const data =
    message
        .split('\n')
        .map((l) => 'data: ' + l)
        .join('\n') + '\n\ndata: [DONE]\n\n'
function gate() {
    let release
    const promise = new Promise((ok) => {
        release = ok
    })
    return { promise, release }
}

async function exercise(kind, width) {
    const page = await browser.newPage({
        viewport: { width, height: width < 480 ? 670 : 820 },
        locale: 'zh-CN',
        serviceWorkers: 'block',
        reducedMotion: 'reduce',
    })
    const errors = [],
        calls = [],
        posts = [],
        assets = [],
        outside = []
    const viewGate = gate(),
        richGate = gate()
    let failed = false,
        manualRefresh = false
    const q = (selector) => page.locator(selector)
    const loader = q('.assistant-loader-fab'),
        input = q('.ai-footer-textarea')
    const shot = (label) =>
        shotDir
            ? page.screenshot({ path: resolve(shotDir, 'entry-' + width + '-' + label + '.png') })
            : Promise.resolve()
    page.setDefaultTimeout(9500)
    page.on('pageerror', (error) => errors.push(error.name))
    await page.route('**/*', async (route) => {
        const req = route.request(),
            url = new URL(req.url())
        if (url.origin !== demo) {
            outside.push(url.hostname)
            return route.abort()
        }
        if (req.method() === 'GET' && url.pathname === '/ai-assistant/models') {
            calls.push('models')
            return route.fulfill({
                json: { success: true, models: ['fixture'], defaultModel: 'fixture' },
            })
        }
        if (req.method() === 'POST' && url.pathname === '/ai-assistant/stream') {
            calls.push('stream')
            posts.push(req.postDataJSON())
            return route.fulfill({
                status: 200,
                contentType: 'text/event-stream; charset=utf-8',
                body: data,
            })
        }
        if (
            req.method() !== 'GET' ||
            (url.pathname !== '/' && !/^\/assets\/[\w.-]+$/.test(url.pathname))
        ) {
            errors.push('unexpected route')
            return route.abort()
        }
        const path = url.pathname === '/' ? 'index.html' : url.pathname.slice(1)
        const file = realpathSync(resolve(dist, path))
        assert(file.startsWith(dist + sep))
        assets.push(path)
        if (path === view.file) {
            if (kind === 'cancel') await viewGate.promise
            if (kind === 'retry' && !failed) {
                failed = true
                return route.fulfill({ status: 503, contentType: 'text/javascript', body: '' })
            }
        }
        if (kind === 'content' && rich && path === rich.file) await richGate.promise
        return route.fulfill({
            path: file,
            headers: { 'Content-Security-Policy': "connect-src 'self'" },
        })
    })
    try {
        await page.goto(demo)
        await loader.waitFor()
        assert(!assets.includes(view.file))
        assert(!view.css.some((name) => assets.includes(name)))
        assert.deepEqual(calls, [])
        if (kind === 'warm') {
            const background = () => loader.evaluate((el) => getComputedStyle(el).backgroundImage)
            const initial = await background()
            await page.evaluate(() => {
                window.dispatchEvent(
                    new CustomEvent('ai-assistant-theme-change', { detail: { theme: 'forest' } }),
                )
            })
            const updated = await background()
            assert.notEqual(updated, initial)
            assert.match(updated, /rgb\(6, 95, 70\)/)
            assert(!assets.includes(view.file))
            await loader.focus()
            await page.waitForFunction(
                (file) => performance.getEntriesByType('resource').some((e) => e.name.endsWith(file)),
                view.file,
            )
            assert.deepEqual(calls, [])
            assert.equal(await q('.ai-assistant-wrapper').count(), 0)
        }
        await page.keyboard.press('Control+/')
        if (kind === 'cancel') {
            const status = q('.assistant-launch-status')
            await status.waitFor()
            assert.equal(await loader.getAttribute('aria-busy'), 'true')
            const box = await status.boundingBox()
            assert(box.x >= 0 && box.x + box.width <= width + 1)
            await shot('slow')
            if (width < 480) await status.getByRole('button', { name: '取消' }).click()
            else await page.keyboard.press('Escape')
            await status.waitFor({ state: 'hidden' })
            assert(await loader.evaluate((b) => b === document.activeElement))
            viewGate.release()
            await page.waitForTimeout(320)
            assert.deepEqual(calls, [])
            assert.equal(await q('.ai-assistant-wrapper').count(), 0)
            await loader.click()
        }
        if (kind === 'retry') {
            const status = q('.assistant-launch-status')
            await status.getByRole('button', { name: '重试' }).waitFor()
            assert.equal(await q('.ai-assistant-wrapper').count(), 0)
            assert.deepEqual(calls, [])
            await shot('retry')
            await status.getByRole('button', { name: '重试' }).click()
            await page.waitForFunction(() =>
                document.querySelector('.ai-footer-textarea, [data-assistant-reload]'),
            )
            if (await q('[data-assistant-reload]').count()) {
                manualRefresh = true
                assert.equal(calls.length, 0)
                assert.match(await status.innerText(), /未保存/)
                await shot('confirm')
                await status.getByRole('button', { name: '返回编辑' }).click()
                assert.equal(await q('[data-assistant-reload]').count(), 0)
                assert.deepEqual(calls, [])
                await loader.click()
                await page.waitForFunction(() =>
                    document.querySelector('.ai-footer-textarea, [data-assistant-reload]'),
                )
                if (await q('[data-assistant-reload]').count()) {
                    await Promise.all([
                        page.waitForEvent('load'),
                        q('[data-assistant-reload]').click(),
                    ])
                    await loader.waitFor()
                    assert.deepEqual(calls, [])
                    assert.equal(await q('.ai-assistant-wrapper').count(), 0)
                    await page.keyboard.press('Control+/')
                }
            }
        }
        await input.waitFor()
        await page.waitForFunction(
            () => document.activeElement === document.querySelector('.ai-footer-textarea'),
        )
        assert.equal(await q('.ai-assistant-wrapper').count(), 1)
        assert.equal(await loader.count(), 0)
        assert(view.css.every((name) => assets.includes(name)))
        assert.equal(posts.length, 0)
        if (kind === 'content') {
            assert(rich, 'expected a separate formatting module')
            assert(!assets.includes(rich.file))
            await input.fill('核对这次出差的餐补')
            await input.press('Enter')
            const answer = q('.ai-assistant-card-main').last()
            await answer.filter({ hasText: '按天核对' }).waitFor()
            assert.equal(await answer.locator('script,img,iframe,form,button').count(), 0)
            assert.equal(await answer.locator('strong').count(), 0)
            await shot('plain')
            richGate.release()
            await answer.locator('strong').filter({ hasText: '餐补' }).waitFor()
            assert.equal(await answer.locator('img,iframe,form,button[type=submit]').count(), 0)
            const link = answer.getByRole('link', { name: /files\.example\.invalid/ })
            assert.equal(await link.getAttribute('href'), 'https://files.example.invalid/guide.png')
            assert.match(await link.getAttribute('rel'), /noreferrer/)
            await answer.locator('pre code').waitFor()
            await shot('ready')
            assert.equal(posts.length, 1)
            assert.equal(posts[0].text, '核对这次出差的餐补')
        }
        assert.deepEqual(outside, [])
        assert.deepEqual(errors, [])
        receipt.push({
            kind,
            width,
            manualRefresh,
            loads: assets.filter((x) => x === view.file).length,
            posts: posts.length,
            externalRequests: outside.length,
        })
    } catch (error) {
        console.error(
            JSON.stringify({
                kind,
                width,
                calls,
                errors,
                outside,
                loads: assets.filter((x) => x === view.file).length,
            }),
        )
        await shot('failure-' + kind)
        throw error
    } finally {
        viewGate.release()
        richGate.release()
        await page.close()
    }
}
try {
    for (const [kind, width] of [
        ['cancel', 1280],
        ['cancel', 320],
        ['warm', 1080],
        ['content', 390],
        ['content', 1280],
        ['retry', 360],
    ]) {
        await exercise(kind, width)
    }
    console.log(
        JSON.stringify(
            {
                sdkVersion: version,
                chromium: browser.version(),
                tarball: createHash('sha256').update(bytes).digest('hex'),
                receipt,
            },
            null,
            2,
        ),
    )
} finally {
    await browser.close()
}
