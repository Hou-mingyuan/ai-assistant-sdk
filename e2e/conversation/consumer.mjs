// Copied into the installed, standalone Vue consumer by verify.py.
import { createRenderer, h } from 'vue'
import { useAiAssistant } from '@ai-assistant/vue/core'
import { readFileSync } from 'node:fs'
import assert from 'node:assert/strict'

const [, , port, path] = process.argv
assert.match(port, /^[1-9]\d{0,4}$/)
const turns = JSON.parse(readFileSync(path, 'utf8'))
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
let assistant
const app = renderer.createApp({
    setup() {
        assistant = useAiAssistant({ rememberChat: true })
        return () => h('div')
    },
})
app.provide('ai-assistant-options', {
    baseUrl: 'http://127.0.0.1:' + port + '/ai-assistant',
    tenantId: 'synthetic',
})
app.mount({})
try {
    for (const [index, turn] of turns.entries()) {
        if (turn.clear) assistant.clearConversation()
        if (index % 2) await assistant.stream(turn.question, { separate: !!turn.separate })
        else await assistant.chat(turn.question, { separate: !!turn.separate })
        assert.equal(assistant.error.value, '', 'Transport error at turn ' + (index + 1))
        assert.equal(
            assistant.result.value,
            turn.answer,
            'Unexpected Vue answer at turn ' + (index + 1),
        )
    }
    assert.equal(assistant.history.value.length, 1)
    console.log('CONVERSATION_VUE_OK')
} finally {
    app.unmount()
}
