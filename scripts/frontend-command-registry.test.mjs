import test from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { createRequire } from 'node:module'

const require = createRequire(new URL('../ai-assistant-ui/package.json', import.meta.url))
const ts = require('typescript')

test('the playground command palette registers unique command ids', async () => {
  const source = await readFile('ai-assistant-vue-playground/src/App.vue', 'utf8')
  const script = source.match(/<script setup lang="ts">([\s\S]*?)<\/script>/)[1]
  const ast = ts.createSourceFile('App.ts', script, ts.ScriptTarget.Latest, true)
  const ids = []
  function visit(node) {
    if (ts.isCallExpression(node) && node.expression.getText(ast) === 'useCommandPalette') {
      const commands = node.arguments[0].properties.find(p => p.name?.getText(ast) === 'commands')
      for (const command of commands.initializer.elements) {
        const id = command.properties.find(p => p.name?.getText(ast) === 'id')?.initializer
        assert.ok(id && ts.isStringLiteral(id), 'each playground command needs a stable ID')
        ids.push(id.text)
      }
    }
    ts.forEachChild(node, visit)
  }
  visit(ast)
  assert.ok(ids.length > 0)
  assert.equal(new Set(ids).size, ids.length, 'duplicate command palette ids')
})
