// Run from the installed consumer. A minimal Vue renderer uses the real plugin
// and lifecycle, while the synthetic transport deliberately ignores abort.
import assert from 'node:assert/strict'
import { createRenderer, h, reactive } from 'vue'

const renderer = createRenderer({
    createElement: () => ({}),
    createText: () => ({}),
    createComment: () => ({}),
    patchProp() {},
    insert() {},
    remove() {},
    setText() {},
    setElementText() {},
    parentNode() {},
    nextSibling() {},
})

for (const entry of ['@ai-assistant/vue', '@ai-assistant/vue/core']) {
    const { default: plugin, useAiAssistant } = await import(entry)
    const options = reactive({
        baseUrl: '/fixture',
        tenantId: 'north',
        accessToken: 'demo-a',
        scopeKey: 'first',
    })
    let sdk
    const app = renderer
        .createApp({
            setup() {
                sdk = useAiAssistant({ rememberChat: true })
                return () => h('div')
            },
        })
        .use(plugin, options)
    app.mount({})
    const savedFetch = globalThis.fetch
    const events = []
    globalThis.fetch = (url, init) =>
        new Promise((resolve) => {
            const finish = (result) => resolve(Response.json({ success: true, result }))
            events.push({ url, init, finish })
        })
    try {
        const upload = sdk.upload(new File(['fixture'], 'sample.txt'))
        assert.equal(events[0].init.headers['X-Tenant-Id'], 'north')
        events[0].finish('previous')
        await upload
        assert.equal(sdk.result.value, 'previous')
        options.tenantId = 'south'
        options.accessToken = 'demo-b'
        assert.equal(sdk.result.value, '')

        const slow = sdk.chat('查库：7月订单')
        assert.equal(events[1].init.headers['X-Tenant-Id'], 'south')
        assert.equal(events[1].init.headers['X-AI-Token'], 'demo-b')
        options.scopeKey = 'second'
        assert.ok(events[1].init.signal.aborted && !sdk.loading.value)
        const pending = sdk.summarize('summarize')
        events[1].finish('stale')
        await slow
        assert.ok(sdk.loading.value && sdk.result.value === '')
        sdk.cancel()
        assert.ok(events[2].init.signal.aborted && !sdk.loading.value)
        const fresh = sdk.chat('new question')
        events[3].finish('current')
        await fresh
        events[2].finish('cancelled')
        await pending
        assert.equal(sdk.result.value, 'current')
        assert.ok(!sdk.loading.value && !sdk.error.value)
        const follow = sdk.chat('那上个月呢？')
        assert.deepEqual(JSON.parse(events[4].init.body).history, [
            { role: 'user', content: 'new question' },
            { role: 'assistant', content: 'current' },
        ])
        events[4].finish('follow up')
        await follow
        const oneOff = sdk.chat('separate', { separate: true })
        assert.ok(!('history' in JSON.parse(events[5].init.body)))
        events[5].finish('not for history')
        await oneOff
        assert.equal(sdk.history.value.length, 2)
        sdk.clearConversation()
        assert.equal(sdk.history.value.length, 0)
        assert.equal(sdk.result.value, '')
        console.log('Verified multi-turn and separate questions:', entry)
        console.log('Verified login changes, scoped uploads and cancellation:', entry)
    } finally {
        globalThis.fetch = savedFetch
        app.unmount()
    }
}
