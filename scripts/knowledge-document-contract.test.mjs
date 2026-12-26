import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { checkOpenApiTypeSync } from './openapi-type-sync-guard.mjs'

const spec = JSON.parse(readFileSync(new URL('../docs/api/openapi.json', import.meta.url)))
const schemas = spec.components.schemas
const operations = [
  ['capabilities', 'get', 200, 'KnowledgeCapabilities'],
  ['documents', 'get', 200, 'KnowledgeDocumentSummary'],
  ['documents', 'post', 201, 'KnowledgeDocumentSummary'],
  ['documents', 'post', 200, 'KnowledgeDocumentSummary'],
  ['documents/{id}', 'delete', 204],
  ['search', 'post', 200, 'KnowledgeSearchResult'],
  ['answer', 'post', 200, 'KnowledgeAnswerResult'],
  ['documents/{id}/versions/{version}/answer', 'post', 200, 'KnowledgeAnswerResult'],
  ['ingestions', 'get', 200, 'KnowledgeIngestionJob'],
  ['ingestions', 'post', 202, 'KnowledgeIngestionJob'],
  ['ingestions/{id}', 'get', 200, 'KnowledgeIngestionJob'],
  ['ingestions/{id}', 'delete', 200, 'KnowledgeIngestionJob'],
]

for (const [route, method, status, type] of operations) {
  test(`private knowledge ${method} ${route} returns ${status} and requires verified identity`, () => {
    const operation = spec.paths['/knowledge/' + route][method]
    assert.ok(operation.responses[401] && operation.responses[403])
    assert.ok(!operation.parameters.some(p => /user|tenant/i.test(p.name)))
    assert.ok(operation.responses[status])
    if (!type) return assert.equal(operation.responses[status].content, undefined)
    const schema = operation.responses[status].content['application/json'].schema
    const list = method === 'get' && (route === 'documents' || route === 'ingestions')
    if (list) assert.equal(schema.type, 'array')
    assert.equal((list ? schema.items : schema).$ref, '#/components/schemas/' + type)
  })
}

test('document questions require an explicit version and cannot widen to a collection', () => {
  const op = spec.paths['/knowledge/documents/{id}/versions/{version}/answer'].post
  const selected = op.parameters.filter(p => p.in === 'path')
  assert.deepEqual(selected.map(p => p.name), ['id', 'version'])
  assert.ok(selected.every(p => p.required))
  assert.equal(selected[1].schema.minimum, 1)
  assert.ok(op.responses[404] && op.responses[409])
  assert.equal(op.requestBody.content['application/json'].schema.$ref, '#/components/schemas/KnowledgeAnswerRequest')
})

test('metadata and ingestion state are available on the published wire contract', () => {
  for (const name of ['policyKey', 'effectiveFrom', 'effectiveUntil', 'policyAudience']) {
    assert.ok(schemas.KnowledgeUploadRequest.properties[name])
  }
  assert.deepEqual(schemas.KnowledgeIngestionJob.properties.state.enum,
    ['queued', 'parsing', 'indexing', 'succeeded', 'failed', 'cancelled'])
  assert.ok(schemas.KnowledgeEvidence.properties.location)
  assert.ok(schemas.KnowledgeSearchRequest.properties.asOf)
  assert.ok(spec.paths['/knowledge/ingestions'].post.parameters.some(p => p.name === 'Idempotency-Key'))
})

test('knowledge wire changes require both the snapshot and generated declarations', () => {
  for (const name of ['KnowledgeController', 'KnowledgeIngestionController', 'KnowledgeModels',
    'KnowledgePolicy', 'KnowledgeSourceStructure', 'KnowledgeAnswerController']) {
    const source = 'ai-assistant-server/src/main/java/com/aiassistant/knowledge/' + name + '.java'
    assert.equal(checkOpenApiTypeSync([source]).ok, false)
    assert.equal(checkOpenApiTypeSync([source, 'docs/api/openapi.json',
      'ai-assistant-ui/src/types/api-generated.d.ts']).ok, true)
  }
})
