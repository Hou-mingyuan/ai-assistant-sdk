// From an isolated, installed-tarball project. No external network or model.
import assert from 'node:assert/strict'
import { chromium } from '@playwright/test'
import { createHash } from 'node:crypto'
import { createServer } from 'node:http'
import {
    readFileSync,
    writeFileSync,
    realpathSync,
    existsSync,
    mkdtempSync,
    unlinkSync,
    rmdirSync,
} from 'node:fs'
import { join } from 'node:path'
import { pathToFileURL } from 'node:url'
import { gzipSync } from 'node:zlib'

const consumer = realpathSync(process.argv[2])
const n = Number(process.argv[3] || 20)
if (
    process.argv.length > 5 ||
    (process.argv[4] !== undefined && process.argv[4] !== '--shared-vue')
) {
    throw new Error('Usage: node e2e/launcher/benchmark.mjs <consumer> [iterations] [--shared-vue]')
}
if (!Number.isInteger(n) || n < 2 || n > 100) throw Error('Use 2 to 100 iterations')
const sdk = join(consumer, 'node_modules/@ai-assistant/vue')
assert.equal(realpathSync(sdk), sdk)
const pkg = JSON.parse(readFileSync(join(sdk, 'package.json'), 'utf8'))
const vite = await import(pathToFileURL(join(consumer, 'node_modules/vite/dist/node/index.js')))
const tgz = readFileSync(join(consumer, 'ai-assistant-vue-' + pkg.version + '.tgz'))
const lock = JSON.parse(readFileSync(join(consumer, 'package-lock.json')))
assert.equal(
    lock.packages['node_modules/@ai-assistant/vue'].integrity,
    'sha512-' + createHash('sha512').update(tgz).digest('base64'),
)
const options =
    "{baseUrl:'/local',locale:'zh',persistHistory:false,persistPanelState:false,persistFabPosition:false}"
const host =
    [
        "import {createApp,h} from 'vue'",
        "const main=createApp({render(){return h('main',[h('h1','苏州差旅'),h('button',{id:'open',type:'button',class:'assistant-loader-fab'},'问小助手')])}})",
        "main.mount('#host')",
        "const button=document.getElementById('open')",
        "button.addEventListener('click',()=>{window.start=performance.now();requestAnimationFrame(function check(){const el=document.querySelector('.ai-footer-textarea'); if(el && document.activeElement===el && !el.disabled && !el.readOnly && el.getBoundingClientRect().width){window.inputAt=performance.now()}else{requestAnimationFrame(check)}})})",
        'const options=' + options,
    ].join('\n') + '\n'
const setup =
    [
        'const widget=createApp(AiAssistant)',
        "widget.provide('ai-assistant-options',options)",
        "const shell=document.createElement('div')",
        'document.body.appendChild(shell)',
        'const panel=widget.mount(shell)',
    ].join('\n') + '\n'
const app = {
    control: '',
    eager: [
        "import {AiAssistant} from '@ai-assistant/vue/core'",
        "import '@ai-assistant/vue/dist/style.css'",
        setup,
        "button.addEventListener('click',()=>{panel.isOpen=true})",
    ].join('\n'),
    manual: [
        'let pending,imports',
        "const load=()=>imports??=Promise.all([import('@ai-assistant/vue/core'),import('@ai-assistant/vue/dist/style.css')])",
        'window.preload=()=>load().then(()=>true)',
        'async function prepare(){',
        'const [{AiAssistant}]=await load()',
        setup,
        'return panel',
        '}',
        "button.addEventListener('click',async()=>{const panel=await(pending??=prepare());panel.isOpen=true})",
    ].join('\n'),
}
const shared = process.argv.includes('--shared-vue')
assert.ok(pkg.exports['./launcher'], 'Install the launcher-enabled SDK tarball')
{
    app.launcher = [
        "import {createAssistantLauncher} from '@ai-assistant/vue/launcher'",
        'const launcher=createAssistantLauncher(options)',
        "button.addEventListener('click',()=>launcher.open())",
        'window.preload=()=>launcher.preload()',
    ].join('\n')
}
const files = new Map()
if (shared) {
    const runtime = readFileSync(
        join(consumer, 'node_modules/vue/dist/vue.runtime.esm-browser.prod.js'),
    )
    files.set('/shared/vue.js', { plain: runtime.length, gzip: gzipSync(runtime, { level: 9 }) })
}
const html =
    '<!doctype html><html lang="zh"><meta charset=utf-8><meta name="viewport" content="width=device-width,initial-scale=1"><body><div id="host"></div><script type=module src="./main.mjs"></script></body></html>'
for (const [key, entry] of Object.entries(app)) {
    const root = mkdtempSync(join(consumer, 'launch-test-'))
    try {
        writeFileSync(
            join(root, 'index.html'),
            shared
                ? html.replace(
                      '<body>',
                      '<script type="importmap">{"imports":{"vue":"/shared/vue.js"}}</script><body>',
                  )
                : html,
        )

        writeFileSync(
            join(root, 'main.mjs'),
            host + entry + '\nrequestAnimationFrame(()=>{window.hostReady=performance.now()})',
        )
        const compiled = await vite.build({
            root,
            base: '/' + key + '/',
            configFile: false,
            publicDir: false,
            envFile: false,
            logLevel: 'silent',
            build: {
                write: false,
                target: 'es2021',
                rollupOptions: { external: shared ? ['mermaid', 'vue'] : ['mermaid'] },
            },
        })
        for (const out of compiled.output) {
            const bytes = Buffer.from(out.type === 'chunk' ? out.code : out.source)
            const path = '/' + key + '/' + out.fileName
            files.set(path, { gzip: gzipSync(bytes, { level: 9 }), plain: bytes.length })
        }
        assert(files.has('/' + key + '/index.html'))
    } finally {
        for (const name of ['index.html', 'main.mjs']) {
            const p = join(root, name)
            if (existsSync(p)) unlinkSync(p)
        }
        rmdirSync(root)
    }
}
const server = createServer((req, res) => {
    const path = req.url
    if (path === '/favicon.ico') {
        res.writeHead(204)
        res.end()
        return
    }
    if (path === '/local/models') {
        res.writeHead(200, { 'Content-Type': 'application/json' })
        res.end(JSON.stringify({ success: true, models: ['test'], defaultModel: 'test' }))
        return
    }
    const asset = files.get(path)
    if (!asset) {
        res.writeHead(404)
        res.end()
        return
    }
    res.setHeader(
        'Content-Type',
        path.endsWith('.js')
            ? 'text/javascript'
            : path.endsWith('.css')
              ? 'text/css'
              : 'text/html;charset=utf-8',
    )
    res.setHeader('Cache-Control', 'no-store')
    res.setHeader('Content-Encoding', 'gzip')
    res.setHeader('Content-Length', asset.gzip.length)
    res.end(asset.gzip)
})
await new Promise((ok, no) => {
    server.once('error', no)
    server.listen(0, '127.0.0.1', ok)
})
const origin = 'http://127.0.0.1:' + server.address().port
let browser
const quantile = (xs, f) => [...xs].sort((a, b) => a - b)[Math.ceil(xs.length * f) - 1]
const stats = (xs) =>
    xs.length
        ? { p50: +quantile(xs, 0.5).toFixed(2), p95: +quantile(xs, 0.95).toFixed(2) }
        : undefined
const report = {
    sdk: pkg.version,
    iterations: n,
    sharedVue: shared,
    tarball: createHash('sha256').update(tgz).digest('hex'),
    scope: 'same-host JS and CSS response bodies; localhost gzip 9; no simulated bandwidth',
    modes: {},
}
try {
    browser = await chromium.launch({
        headless: true,
        chromiumSandbox: true,
        args: ['--no-proxy-server'],
    })
    report.chromium = browser.version()
    const names = Object.keys(app)
    const results = new Map(
        names.map((key) => [
            key,
            { host: [], open: [], warm: [], bytes: [], raw: [], models: [], transfers: [] },
        ]),
    )
    async function run(key, preheated = false, intent = false) {
        const page = await browser.newPage({
            viewport: { width: 1200, height: 780 },
            reducedMotion: 'reduce',
        })
        const r = results.get(key)
        const errors = [],
            assets = []
        let count = 0
        try {
            page.setDefaultTimeout(15000)
            page.on('pageerror', (e) => errors.push(e.message))
            await page.route('**/*', (route) => {
                const u = new URL(route.request().url())
                if (u.origin !== origin) {
                    errors.push('external request')
                    return route.abort()
                }
                if (u.pathname === '/local/models') count++
                if (/\.(js|css)$/.test(u.pathname)) assets.push(u.pathname)
                return route.continue()
            })
            await page.goto(origin + '/' + key + '/index.html')
            await page.waitForFunction(() => window.hostReady > 0)
            await page.waitForTimeout(90)
            const start = [...assets]
            const hostTime = await page.evaluate(() => window.hostReady)
            const bytes = start.reduce((size, path) => size + files.get(path).gzip.length, 0)
            const raw = start.reduce((size, path) => size + files.get(path).plain, 0)
            if (key === 'launcher' || key === 'manual') {
                assert.equal(count, 0)
                assert(!start.some((v) => v.endsWith('.css')))
            }
            if (!preheated && !intent) {
                r.host.push(hostTime)
                r.bytes.push(bytes)
                r.raw.push(raw)
                r.models.push(count)
            }
            if (key !== 'control') {
                if (intent) {
                    assert.equal(await page.evaluate(() => window.preload()), true)
                    assert.equal(count, 0)
                }
                await page.evaluate(() => document.getElementById('open').click())
                await page.waitForFunction(() => window.inputAt > 0)
                const ready = await page.evaluate(() => window.inputAt - window.start)
                const initialTotal = assets.reduce(
                    (size, path) => size + files.get(path).gzip.length,
                    0,
                )
                const field = page.locator('.ai-footer-textarea')
                await field.fill('三人同行两晚')
                assert.equal(await field.inputValue(), '三人同行两晚')
                assert.equal(await page.locator('.ai-assistant-wrapper').count(), 1)
                if (!preheated) {
                    ;(intent ? r.warm : r.open).push(ready)
                    r.transfers.push(initialTotal)
                }
            }
            assert.deepEqual(errors, [])
        } finally {
            await page.close()
        }
    }
    for (const key of names) await run(key, true)
    for (let index = 0; index < n; index++) {
        for (let j = 0; j < names.length; j++) await run(names[(index + j) % names.length])
        for (const key of index % 2 === 0 ? ['manual', 'launcher'] : ['launcher', 'manual'])
            await run(key, false, true)
    }
    for (const key of names) {
        const r = results.get(key)
        assert.equal(new Set(r.bytes).size, 1, 'The initial graph must be stable')
        report.modes[key] = {
            beforeOpenGzip: r.bytes[0],
            beforeOpenRaw: r.raw[0],
            addedGzip: r.bytes[0] - results.get('control').bytes[0],
            modelsBeforeOpen: Math.max(...r.models),
            afterOpenGzip: r.transfers.length ? Math.max(...r.transfers) : undefined,
            hostReadyMs: stats(r.host),
            clickToInputMs: stats(r.open),
            afterPreloadMs: stats(r.warm),
            samplesMs: { ready: r.host, click: r.open, preloaded: r.warm },
        }
    }
    {
        const { eager, launcher } = report.modes
        assert(launcher.addedGzip > 0 && launcher.addedGzip < eager.addedGzip)
        assert.equal(launcher.samplesMs.click.length, n)
        assert.equal(launcher.samplesMs.preloaded.length, n)
        report.initialAddedRatio = +(eager.addedGzip / launcher.addedGzip).toFixed(2)
    }
    console.log(JSON.stringify(report, null, 2))
} finally {
    if (browser) await browser.close()
    await new Promise((ok) => server.close(ok))
}
