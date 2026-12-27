import { createAssistantLauncher } from '@ai-assistant/vue/launcher'
import type { KnowledgeDocument, KnowledgeAnswerResult } from '@ai-assistant/vue/core'
import { bindDraftEntry } from './draft-entry'

type Region = 'east' | 'south'
type Row = {
  label: string
  id: string
  version: number
  sales: number
  refund: number
  updated: boolean
}
const examples: Record<Region, Row> = {
  east: {
    label: '华东分部',
    id: '8f026c0d-e4ad-4fae-bf55-b1a61a798945',
    version: 3,
    sales: 23860,
    refund: 1240,
    updated: false,
  },
  south: {
    label: '华南分部',
    id: 'c70ef4bd-9903-4eee-b5b3-d91ea841e521',
    version: 1,
    sales: 17830,
    refund: 780,
    updated: false,
  },
}
const collection = 'monthly'
const question = '这份月报里的净收入是多少？'
let region: Region = 'east'
const dark = location.hash === '#dark'
document.documentElement.dataset.palette = dark ? 'dark' : 'light'
const get = (id: string) => document.getElementById(id)!
const btn = (id: string) => get(id) as HTMLButtonElement
const text = (id: string, value: string) => {
  get(id).textContent = value
}
const money = (value: number) => (value / 100).toFixed(2)
const label = (v: number) => money(v) + ' 万元'
const figures = (row: Row) =>
  row.label +
  ' 2026 年 6 月销售收入 ' +
  label(row.sales) +
  '，退款金额 ' +
  label(row.refund) +
  '，净收入 ' +
  label(row.sales - row.refund) +
  '。'
function summary(row: Row): KnowledgeDocument {
  return {
    id: row.id,
    collection,
    version: row.version,
    sourceName: row.label + ' · 6 月经营月报.pdf',
    createdAt: '2026-07-01T00:00:00Z',
    updatedAt: row.updated ? '2026-07-05T10:00:00Z' : '2026-07-01T00:00:00Z',
    extractedChars: figures(row).length,
    chunkCount: 1,
  }
}
function paint() {
  const r = examples[region],
    file = summary(r),
    net = r.sales - r.refund
  for (const key of ['east', 'south']) btn(key).setAttribute('aria-pressed', String(key === region))
  text('version', 'v' + r.version)
  text('filename', file.sourceName)
  text('metric', money(net))
  text('gross', label(r.sales))
  text('refund', '−' + label(r.refund))
  text('total', label(net))
  get('netBar').setAttribute('width', String((192 * net) / r.sales))
  text('share', ((net / r.sales) * 100).toFixed(1) + '%')
  btn('revise').disabled = r.updated
  text('revise', r.updated ? '更新完成' : '模拟报表更新')
}
for (const key of ['east', 'south'] as const) {
  btn(key).addEventListener('click', () => {
    region = key
    paint()
    entry.interrupt('已切换报表。助手里的草稿和选择仍然保留。', '已切换报表，已取消打开。请重新提问。')
  })
}
btn('revise').addEventListener('click', () => {
  const r = examples[region]
  if (r.updated) return
  r.version++
  r.updated = true
  r.refund += 600
  paint()
  const updated = r.label + '已更新到 v' + r.version + '。'
  entry.interrupt(updated + '旧版问题不会自动改用新版。', updated + '已取消打开，请核对新版后再提问。')
})

// A self-contained offline fixture. Never forward a question, token or document to a real host.
function demoAnswer(rows: Row[], ask: string): KnowledgeAnswerResult {
  const line = ask.includes('退款') ? '退款金额' : ask.includes('销售收入') ? '销售收入' : '净收入'
  const wanted = rows.filter(
    (r) => (!ask.includes('华东') && !ask.includes('华南')) || ask.includes(r.label.slice(0, 2)),
  )
  if (!wanted.length || !/收入|退款|金额|多少|销售|净额/.test(ask))
    return {
      answer:
        '选定资料中没有可支持这个问题的记录。请核对提问范围，或问净收入、销售收入和退款金额。',
      groundingStatus: 'no_evidence',
      modelCalled: false,
      evidence: [],
      retrievalMode: 'lexical',
      limitations: [],
    }
  const answer = wanted
    .map((r) => {
      const n = line === '退款金额' ? r.refund : line === '销售收入' ? r.sales : r.sales - r.refund
      return r.label + '的' + line + '为 ' + label(n) + '。'
    })
    .join('\n')
  const evidence = wanted.map((r) => {
    const s = summary(r)
    return {
      documentId: s.id,
      sourceName: s.sourceName,
      version: s.version,
      chunkId: 'net-income',
      heading: '经营摘要',
      score: 1,
      charStart: 0,
      charEnd: s.extractedChars,
      text: figures(r),
    }
  })
  return {
    answer,
    evidence,
    groundingStatus: 'evidence_provided_unverified',
    retrievalMode: 'lexical',
    modelCalled: true,
    limitations: ['本页模拟两份月报的金额核对，不会调用真实模型。'],
  }
}
window.fetch = async (input, init) => {
  const path = new URL(
    typeof input === 'string' ? input : input instanceof URL ? input.href : input.url,
    'https://offline.example.invalid/',
  ).pathname
  if (init?.signal?.aborted) throw new DOMException('Aborted', 'AbortError')
  if (path === '/ai-assistant/models')
    return Response.json({ success: true, models: ['local-demo'] })
  if (path === '/ai-assistant/knowledge/documents' && init?.method === 'GET') {
    return Response.json(Object.values(examples).map(summary))
  }
  const match = path.match(
    /^\/ai-assistant\/knowledge\/documents\/([a-z0-9-]+)\/versions\/(\d+)\/answer$/,
  )
  if (init?.method === 'POST' && (path === '/ai-assistant/knowledge/answer' || match)) {
    const body = JSON.parse(String(init.body)) as { question?: string; collection?: string }
    if (body.collection !== collection || !body.question) return Response.json({}, { status: 400 })
    const list = Object.values(examples)
    const row = match ? list.find((r) => r.id === match[1]) : undefined
    if (match && !row) return Response.json({}, { status: 404 })
    if (match && Number(match[2]) !== row?.version) return Response.json({}, { status: 409 })
    const response = demoAnswer(row ? [row] : list, body.question)
    return Response.json(response)
  }
  return Response.json({}, { status: 404 })
}
const launcher = createAssistantLauncher({
  locale: 'zh',
  theme: dark ? 'dark' : 'light',
  baseUrl: '/ai-assistant',
  knowledge: { collection, label: '经营月报', scopeKey: 'offline-only' },
  persistPanelState: false,
  persistFabPosition: false,
  persistHistory: false,
})
const entry = bindDraftEntry({
  open: (signal) => launcher.openKnowledgeDraftWithStatus(question, summary(examples[region]), signal),
  ready: () => {
    const file = summary(examples[region])
    return '已选 ' + file.sourceName + ' · v' + file.version + '，请检查后再发送。'
  },
  busy: '请先处理当前草稿，再选择报表。',
  invalid: '请重新选择报表，核对文件和版本后再提问。',
})
paint()
