import { chromium } from '@playwright/test';
import { build } from 'vite';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFileSync, realpathSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';

const [port, documentId, versionArgument] = process.argv.slice(2);
assert.match(port, /^[1-9]\d{0,4}$/);
assert.match(documentId, /^[a-f\d-]{36}$/);
assert.match(versionArgument, /^[1-9]\d*$/);
const version = Number(versionArgument);
const origin = 'http://127.0.0.1:' + port;
const answerPath = '/helper/knowledge/answer';
const lock = JSON.parse(readFileSync('package-lock.json', 'utf8'));
const installed = lock.packages['node_modules/@ai-assistant/vue'];
const tarball = readFileSync(`ai-assistant-vue-${installed.version}.tgz`);
assert.equal(installed.integrity, 'sha512-' + createHash('sha512').update(tarball).digest('base64'));
const pkg = resolve('node_modules/@ai-assistant/vue');
assert.equal(realpathSync(pkg), pkg);
const quote = '上海住宿上限每晚680元。';
const source = '🐾 合成政策 KB-CITE-120。 ' + quote;
const question = 'KB-CITE-120 上海住宿';
const collection = 'citation-fixture';
const asOf = '2025-07-01';

writeFileSync(
    'citation-widget.html',
    `<!doctype html><html lang="zh"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<link rel="icon" href="data:,"><div id="app"></div><script type="module">
import {createApp} from 'vue';
import {AiAssistant} from '@ai-assistant/vue/core';
import '@ai-assistant/vue/dist/style.css';
const app=createApp(AiAssistant);
app.provide('ai-assistant-options', {locale:'zh',baseUrl:'/helper',accessToken:'local-fixture',
    persistHistory:true,knowledge:{collection:'citation-fixture',label:'合成引用验收',scopeKey:'fixed'}});
app.mount('#app');
</script></html>`,
);
await build({
    configFile: false,
    logLevel: 'silent',
    build: {
        outDir: 'citation-widget-dist',
        rollupOptions: { input: resolve('citation-widget.html'), external: ['mermaid'] },
    },
});

const browser = await chromium.launch({
    headless: true,
    chromiumSandbox: true,
    args: ['--no-proxy-server'],
});
try {
    const unauthenticated = await fetch(origin + answerPath, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ collection, question, asOf }),
        redirect: 'error',
        signal: AbortSignal.timeout(6000),
    });
    assert.equal(unauthenticated.status, 401);
    await unauthenticated.arrayBuffer();
    for (const stale of [false, true]) {
        const page = await browser.newPage({ reducedMotion: 'reduce' });
        try {
            page.setDefaultTimeout(6500);
            const problems = [];
            const requests = [];
            page.on('pageerror', e => problems.push(e.message));
            await page.route('**/*', route => {
                const request = route.request();
                const url = new URL(request.url());
                if (url.origin === origin) {
                    if (request.method() === 'GET' &&
                        (url.pathname === '/' || /^\/assets\/[\w.-]+$/.test(url.pathname))) {
                        return route.fulfill({
                            path: resolve('citation-widget-dist',
                                url.pathname === '/' ? 'citation-widget.html' : url.pathname.slice(1)),
                        });
                    }
                    if (request.method() === 'GET' && url.pathname === '/helper/models') {
                        return route.continue();
                    }
                    if (request.method() === 'POST' && url.pathname === answerPath) {
                        requests.push(request);
                        return route.continue();
                    }
                }
                problems.push('unexpected browser request: ' + url.pathname);
                return route.abort();
            });

            await page.goto(origin);
            await page.locator('.ai-fab').press('Enter');
            await page.locator('.ai-knowledge-toggle').click();
            await page.locator('.ai-kb-footer textarea').fill(question);
            await page.locator('.ai-kb-calendar input').fill(asOf);
            const waiting = page.waitForResponse(r =>
                r.url() === origin + answerPath && r.request().method() === 'POST');
            await page.locator('.ai-kb-footer .ai-send').click();
            const response = await waiting;
            // Replacing source evidence makes the in-flight answer retryable, not a partial success.
            assert.equal(response.status(), stale ? 503 : 200);
            const result = await response.json();
            if (stale) {
                await page.locator('.ai-kb-hint button').waitFor();
                assert.equal(await page.locator('.ai-kb-hint button').innerText(), '重试');
                assert.equal(await page.locator('.ai-kb-state.checked, .ai-kb-source mark, .ai-kb-cite').count(), 0);
                assert.equal(await page.locator('.ai-kb-turn').count(), 0);
                assert.ok(!JSON.stringify(result).includes(quote));
                for (const field of ['answer', 'claims', 'evidence', 'groundingStatus']) {
                    assert.ok(!Object.hasOwn(result, field));
                }
            } else {
                await page.locator('.ai-kb-state.checked').waitFor();
                assert.equal(result.groundingStatus, 'claims_model_checked');
                assert.equal(result.modelCalled, true);
                const [evidence] = result.evidence;
                const citation = result.claims[0].citations[0];
                assert.equal(evidence.documentId, documentId);
                assert.equal(evidence.version, version);
                assert.equal(evidence.text, source);
                assert.equal(citation.source, '来源1');
                assert.equal(citation.quote, quote);
                const start = source.indexOf(quote);
                assert.equal(start, Array.from(source.slice(0, start)).length + 1);
                assert.equal(citation.quoteCharStart, evidence.charStart + start);
                assert.equal(citation.quoteCharEnd, citation.quoteCharStart + quote.length);
                const link = page.locator('.ai-kb-answer .ai-kb-cite');
                assert.equal(await link.count(), 1);
                assert.ok((await link.getAttribute('aria-label')).includes(evidence.sourceName));
                await link.press('Enter');
                const activeQuote = page.locator('.ai-kb-source mark[data-current]');
                await activeQuote.waitFor();
                assert.equal(await activeQuote.innerText(), quote);
                assert.ok(await activeQuote.evaluate(el => el === document.activeElement));
                assert.equal(await page.locator('.ai-kb-source mark').count(), 1);
                assert.equal(await page.locator('.ai-kb-source mark').innerText(), quote);
                assert.equal(await page.locator('.ai-kb-source p').innerText(), source);
                assert.match(await page.locator('.ai-kb-active-source').innerText(), new RegExp('v' + version + '\\b'));
                assert.equal(await page.locator('.ai-kb-source summary').isVisible(), false);
                await page.keyboard.press('Escape');
                assert.ok(await link.evaluate(el => el === document.activeElement));
                assert.equal(await page.locator('.ai-kb-source[open]').count(), 0);
                await page.setViewportSize({ width: 360, height: 740 });
                await link.click();
                await activeQuote.waitFor();
                assert.ok(await page.locator('.ai-kb-body').evaluate(el => el.scrollWidth <= el.clientWidth + 1));
                await page.locator('.ai-kb-return').click();
                assert.equal(await page.locator('.ai-kb-source[open]').count(), 0);
                // The original manual disclosure remains available for context.
                await page.locator('.ai-kb-source summary').click();
                assert.match(await page.locator('.ai-kb-locator').innerText(), new RegExp('v' + version + '\\b'));
                assert.equal(await page.locator('.ai-kb-source mark').innerText(), quote);
                await page.locator('.ai-knowledge-toggle').click();
                await page.locator('.ai-knowledge-toggle').click();
                await page.locator('.ai-kb-footer textarea').waitFor();
                assert.equal(await page.locator('.ai-kb-turn').count(), 0);
            }
            assert.equal(requests.length, 1);
            assert.equal(requests[0].headers()['x-ai-token'], 'local-fixture');
            assert.deepEqual(requests[0].postDataJSON(), { collection, question, asOf });
            const storage = await page.evaluate(() => JSON.stringify([localStorage, sessionStorage]));
            assert.ok(!storage.includes('KB-CITE-120') && !storage.includes(quote));
            assert.deepEqual(problems, []);
        } finally {
            await page.close();
        }
    }
} finally {
    await browser.close();
}
console.log('KNOWLEDGE_CITATION_WIDGET_OK', createHash('sha256').update(tarball).digest('hex'));
