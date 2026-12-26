// Runs in the disposable, installed-tarball consumer with KnowledgeLifecycleHttpTest.
// Only GET models and the expected knowledge answer routes reach the authenticated loopback host.
import { chromium } from "@playwright/test";
import { build } from "vite";
import assert from "node:assert/strict";
import { writeFileSync } from "node:fs";
import { resolve } from "node:path";

export async function checkWidget(base, collection, travel) {
    const { origin } = new URL(base);
    assert.match(origin, /^http:\/\/127\.0\.0\.1:\d+$/);
    assert.match(collection, /^kb-[a-f\d-]+$/);
    writeFileSync(
        "index.html",
        `<!doctype html><html lang="zh"><meta charset="utf-8">
    <meta name="viewport" content="width=device-width,initial-scale=1">
    <style>body{margin:0;background:#e9edf4}</style><div id="app"></div><script type="module">
    import {createApp} from 'vue';
    import {AiAssistant} from '@ai-assistant/vue/core';
    import '@ai-assistant/vue/dist/style.css';
    const app=createApp(AiAssistant);
    app.provide('ai-assistant-options',{locale:'zh',baseUrl:'/helper',accessToken:'local-fixture',
      persistHistory:true,knowledge:{collection:'${collection}',label:'差旅制度',scopeKey:'one'}});
    app.mount('#app');
    </script></html>`,
    );
    await build({
        configFile: false,
        logLevel: "silent",
        build: {
            outDir: "widget-dist",
            rollupOptions: { external: ["mermaid"] },
        },
    });
    const browser = await chromium.launch({
        headless: true,
        chromiumSandbox: true,
        args: ["--no-proxy-server"],
    });
    try {
        const page = await browser.newPage({
            reducedMotion: "reduce",
            viewport: { width: 1100, height: 790 },
        });
        page.setDefaultTimeout(6000);
        const errors = [],
            requests = [],
            focused = [];
        const selected = travel.at(-1);
        const selectedPath = '/helper/knowledge/documents/' + selected.source.id + '/versions/1/answer';
        page.on("pageerror", (e) => errors.push(e.message));
        await page.route("**/*", (route) => {
            const request = route.request(),
                url = new URL(request.url()),
                path = url.pathname;
            if (url.origin === origin) {
                if (
                    request.method() === "GET" &&
                    (path === "/" || /^\/assets\/[\w.-]+$/.test(path))
                ) {
                    return route.fulfill({
                        path: resolve(
                            "widget-dist",
                            path === "/" ? "index.html" : path.slice(1),
                        ),
                    });
                }
                if (request.method() === "GET" && path === "/helper/models")
                    return route.continue();
                if (
                    request.method() === "POST" &&
                    path === selectedPath
                ) {
                    focused.push(request.postDataJSON());
                    return route.continue();
                }
                if (
                    request.method() === "POST" &&
                    path === "/helper/knowledge/answer"
                ) {
                    requests.push(request.postDataJSON());
                    return route.continue();
                }
            }
            errors.push(path);
            return route.abort();
        });
        const get = (s) => page.locator(s);
        await page.goto(origin);
        await get(".ai-fab").press("Enter");
        const draft = "普通草稿保留";
        await get(".ai-footer-textarea").fill(draft);
        await get(".ai-knowledge-toggle").click();
        const input = get(".ai-kb-footer textarea"),
            date = get(".ai-kb-calendar input");
        const question = "截至2025-07-01，2人同行的上海住宿 ROOM-210";
        await input.fill(question);
        await date.fill("2025-06-30");
        await input.press("Enter");
        await get(".ai-kb-hint").waitFor();
        assert.equal(await input.inputValue(), "2人同行的上海住宿 ROOM-210");
        assert.equal(await date.inputValue(), "");
        assert.ok(await get(".ai-kb-footer .ai-send").isDisabled());
        await input.press("Enter");
        assert.equal(requests.length, 1);
        await date.fill("2025-07-01");
        await get(".ai-kb-footer .ai-send").click();
        await get(".ai-kb-source summary").click();
        assert.equal(
            await get(".ai-kb-source p").innerText(),
            "ROOM-210 上海住宿 680 元",
        );
        assert.equal(await get(".ai-kb-source mark").count(), 0);
        assert.equal(await get(".ai-kb-answer .ai-kb-cite").count(), 0);
        assert.deepEqual(requests, [
            { collection, question, asOf: "2025-06-30" },
            {
                collection,
                question: "2人同行的上海住宿 ROOM-210",
                asOf: "2025-07-01",
            },
        ]);
        await page.setViewportSize({ width: 360, height: 760 });
        await get(".ai-kb-actions button").last().click();
        assert.equal(await input.inputValue(), "2人同行的上海住宿 ROOM-210\n");
        assert.equal(await date.inputValue(), "2025-07-01");
        assert.equal(requests.length, 2);
        // A short follow-up must never reuse the previous explicit policy day
        // when the user has entered a range. No evidence is shown for this turn.
        const followUp = "上个月初到本月末，3位同行的上海住宿 ROOM-210";
        await input.fill(followUp);
        await input.press("Enter");
        const third = get(".ai-kb-turn").nth(2);
        await third.waitFor();
        assert.equal(await third.locator(".ai-kb-source").count(), 0);
        assert.equal(await date.inputValue(), "");
        assert.equal(await input.inputValue(), "3位同行的上海住宿 ROOM-210");
        assert.ok(await get(".ai-kb-footer .ai-send").isDisabled());
        assert.deepEqual(requests[2], { collection, question: followUp, asOf: "2025-07-01" });
        await input.press("Enter");
        assert.equal(requests.length, 3);
        await date.fill("2025-07-02");
        assert.equal(requests.length, 3);
        await get(".ai-kb-footer .ai-send").click();
        const fourth = get(".ai-kb-turn").nth(3);
        await fourth.locator(".ai-kb-source summary").click();
        assert.equal(await fourth.locator(".ai-kb-source p").innerText(), "ROOM-210 上海住宿 680 元");
        assert.deepEqual(requests[3], {
            collection,
            question: "3位同行的上海住宿 ROOM-210",
            asOf: "2025-07-02",
        });
        assert.equal(requests.length, 4);
        // These condition edits stay in the installed component until Send.
        // Only the reviewed question is transmitted. No previous answer or citations.
        await input.fill("那4人呢？");
        const suggestion = get(".ai-kb-suggestion");
        await suggestion.waitFor();
        assert.equal(await suggestion.locator("mark").innerText(), "4");
        assert.ok((await suggestion.innerText()).includes("2025-07-02"));
        assert.ok(!(await suggestion.innerText()).includes("680"));
        await input.press("Enter");
        assert.equal(requests.length, 4);
        await suggestion.locator(".ai-kb-use").press("Enter");
        assert.equal(await input.inputValue(), "4位同行的上海住宿 ROOM-210");
        assert.equal(await date.inputValue(), "2025-07-02");
        const party = get(".ai-kb-party-toggle");
        await party.click();
        await get(".ai-kb-party-plus").click();
        await page.keyboard.press("Escape");
        assert.ok(await party.evaluate((button) => document.activeElement === button));
        assert.equal(await input.inputValue(), "4位同行的上海住宿 ROOM-210");
        await party.click();
        const count = get(".ai-kb-party-editor input");
        await count.fill("5");
        await count.press("Enter");
        assert.equal(requests.length, 4);
        await input.press("Enter");
        await get(".ai-kb-turn").nth(4).locator(".ai-kb-source").waitFor();
        assert.deepEqual(requests[4], {
            collection, question: "5位同行的上海住宿 ROOM-210", asOf: "2025-07-02",
        });
        await input.fill("换成2025年7月3日");
        await suggestion.locator(".ai-kb-use").click();
        assert.equal(await input.inputValue(), "5位同行的上海住宿 ROOM-210");
        assert.equal(await date.inputValue(), "2025-07-03");
        assert.equal(requests.length, 5);
        await input.press("Enter");
        await get(".ai-kb-turn").nth(5).locator(".ai-kb-source").waitFor();
        assert.deepEqual(requests[5], {
            collection, question: "5位同行的上海住宿 ROOM-210", asOf: "2025-07-03",
        });
        assert.equal(requests.length, 6);
        const detailed = "14日内报销，2人同行，3天2晚的上海住宿 ROOM-210 按1.5倍核算";
        await date.fill("2025-06-30");
        await input.fill("周一到周五，" + detailed);
        await input.press("Enter");
        const seventh = get(".ai-kb-turn").nth(6);
        await seventh.waitFor();
        assert.equal(await seventh.locator(".ai-kb-source").count(), 0);
        assert.equal(await date.inputValue(), "");
        assert.equal(await input.inputValue(), detailed);
        assert.ok(await get(".ai-kb-footer .ai-send").isDisabled());
        assert.deepEqual(requests[6], {collection, question: "周一到周五，" + detailed, asOf: "2025-06-30"});
        await date.fill("2025-07-01");
        assert.equal(requests.length, 7);
        await input.press("Enter");
        const eighth = get(".ai-kb-turn").nth(7);
        await eighth.locator(".ai-kb-source summary").click();
        assert.equal(await eighth.locator(".ai-kb-source p").innerText(), "ROOM-210 上海住宿 680 元");
        assert.deepEqual(requests[7], {collection, question: detailed, asOf: "2025-07-01"});
        assert.equal(requests.length, 8);
        // A range-only follow-up must clear the day, but keep the reviewed topic.
        await date.fill("2025-07-01");
        await input.fill("那上个月呢？");
        await input.press("Enter");
        await get(".ai-kb-hint").filter({hasText: "上一问"}).waitFor();
        assert.equal(await input.inputValue(), detailed);
        assert.equal(await date.inputValue(), "");
        assert.ok(await get(".ai-kb-footer .ai-send").isDisabled());
        assert.deepEqual(requests[8], {collection, question: "那上个月呢？", asOf:"2025-07-01"});
        await date.fill("2025-07-04");
        assert.equal(requests.length, 9);
        await input.press("Enter");
        await get(".ai-kb-turn").last().locator(".ai-kb-source summary").waitFor();
        assert.deepEqual(requests[9], {collection, question: detailed, asOf:"2025-07-04"});
        assert.equal(requests.length, 10);
        // Review the exact edits before posting. History is capped at eight turns.
        const corrections = [
            ["那餐补呢？", ["餐补"]],
            ["换成正式员工，14位同行", ["正式员工", "14"]],
            ["按今年的新制度", ["按今年的新制度"]],
        ];
        for (const [index, { question, asOf, source }] of travel.entries()) {
            if (!index) {
                await input.fill(question);
                await date.fill(asOf);
            } else {
                const [short, changed] = corrections[index - 1];
                await input.fill(short);
                await suggestion.waitFor();
                assert.equal(await suggestion.locator("p").innerText(), question);
                assert.deepEqual(await suggestion.locator("mark").allTextContents(), changed);
                assert.ok(!(await suggestion.innerText()).includes("680"));
                await input.press("Enter");
                assert.ok(await suggestion.locator(".ai-kb-use").evaluate((el) => document.activeElement === el));
                await suggestion.locator(".ai-kb-use").click();
                assert.equal(await input.inputValue(), question);
                assert.equal(await date.inputValue(), asOf || "");
            }
            assert.equal(requests.length, 10 + index);
            const response = page.waitForResponse((res) =>
                new URL(res.url()).pathname === "/helper/knowledge/answer" && res.request().method() === "POST",
            );
            await input.press("Enter");
            const result = await (await response).json();
            assert.equal(result.groundingStatus, "evidence_provided_unverified");
            assert.deepEqual(result.evidence.map((row) => row.documentId), [source.id]);
            assert.deepEqual(requests[10 + index], {collection, question, ...(asOf ? {asOf} : {})});
            const last = get(".ai-kb-turn").last();
            await last.locator(".ai-kb-question").filter({hasText:question}).waitFor();
            assert.equal(await last.locator(".ai-kb-source").count(), 1);
            await last.locator(".ai-kb-source summary").click();
            assert.equal(await last.locator(".ai-kb-source p").innerText(), source.text);
            assert.equal(await input.inputValue(), "");
        }
        assert.equal(requests.length, 14);
        // Select the real source from the citation. A new question still requires a user action.
        await get('.ai-kb-turn').last().locator('.ai-kb-ask-file').click();
        await get('.ai-kb-pick-toggle').filter({hasText: 'v1'}).waitFor();
        await input.fill(selected.question);
        assert.deepEqual(focused, []);
        const versioned = page.waitForResponse((res) => new URL(res.url()).pathname === selectedPath);
        await input.press('Enter');
        const result = await (await versioned).json();
        assert.deepEqual(result.evidence.map(e => [e.documentId, e.version, e.text]),
            [[selected.source.id, 1, selected.source.text]]);
        await get('.ai-kb-turn').last().locator('.ai-kb-turn-doc').filter({hasText: 'v1'}).waitFor();
        assert.deepEqual(focused, [{collection, question: selected.question}]);
        assert.equal(requests.length, 14);
        assert.ok(await get(".ai-kb-footer").evaluate(
            (el) => el.scrollWidth <= el.clientWidth + 1,
        ));
        assert.ok(
            await get(".ai-panel").evaluate(
                (el) => el.scrollWidth <= el.clientWidth + 1,
            ),
        );
        await get(".ai-knowledge-toggle").click();
        assert.equal(await get(".ai-footer-textarea").inputValue(), draft);
        await get(".ai-knowledge-toggle").click();
        await input.waitFor();
        assert.equal(await get(".ai-kb-turn").count(), 0);
        assert.equal(await input.inputValue(), "");
        assert.ok(
            !/ROOM-210|TRIP-710|680 元|伙食补助|正式员工/.test(
                await page.evaluate(() => JSON.stringify(localStorage)),
            ),
        );
        assert.deepEqual(errors, []);
        console.error("KNOWLEDGE_WIDGET_OK", browser.version());
    } finally {
        await browser.close();
    }
}
