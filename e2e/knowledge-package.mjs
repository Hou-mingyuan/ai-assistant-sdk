// Run only against the loopback test host in KnowledgeLifecycleHttpTest.
import assert from 'node:assert/strict';
import { createHash, randomUUID } from 'node:crypto';
import { readFileSync, realpathSync } from 'node:fs';
import { fileURLToPath, pathToFileURL } from 'node:url';
import * as sdk from '@ai-assistant/vue/core';

const port = process.argv[2];
assert.match(port, /^[1-9]\d{0,4}$/);
const base = 'http://127.0.0.1:' + port + '/helper';
const lock = JSON.parse(readFileSync(new URL('package-lock.json', import.meta.url)));
const pkg = lock.packages['node_modules/@ai-assistant/vue'];
const tgz = readFileSync(new URL(`ai-assistant-vue-${pkg.version}.tgz`, import.meta.url));
assert.equal(pkg.integrity, 'sha512-' + createHash('sha512').update(tgz).digest('base64'));
const installed = fileURLToPath(new URL('node_modules/@ai-assistant/vue/dist/core.mjs', import.meta.url));
assert.equal(realpathSync(installed), installed);
assert.equal(fileURLToPath(import.meta.resolve('@ai-assistant/vue/core')), installed);
const collection = 'kb-' + randomUUID();
// The Java launcher owns the overall deadline; each HTTP request gets its own timeout.
const requestSignal = () => AbortSignal.timeout(20000);
const options = () => ({ token: 'local-fixture', signal: requestSignal(), collection });
const file = value => new File(['ROOM-210 上海住宿 ' + value + ' 元'], 'policy.txt', {type: 'text/plain'});
const query = asOf => sdk.searchKnowledge(base, { query: 'ROOM-210', limit: 3, collection, asOf }, options());
await assert.rejects(sdk.fetchKnowledgeCapabilities(base, {signal: requestSignal()}), e => e instanceof sdk.AiAssistantApiError && e.status === 401);
assert.equal((await sdk.fetchKnowledgeCapabilities(base, options())).privatePerUser, true);
const policy = {key: 'stay', effectiveFrom: '2025-07-01', effectiveUntil: '2025-08-01'};
const first = await sdk.uploadKnowledgeDocument(base, file(500), {...options(), policy});
assert.deepEqual((await query('2025-08-01')).evidence, []);
const second = await sdk.uploadKnowledgeDocument(base, file(680), {...options(), policy, replaceId:first.id});
assert.equal(second.version, first.version + 1);
assert.deepEqual(await sdk.listKnowledgeDocuments(base, collection, options()), [second]);
const [hit] = (await query('2025-07-01')).evidence;
assert.equal(hit.documentId, first.id);
assert.equal(hit.version, second.version);
assert.equal(hit.text, 'ROOM-210 上海住宿 680 元');
const ask = (question, asOf) => sdk.answerKnowledge(base, {collection, question, asOf}, options());
// The installed package must use the versioned endpoint, including on errors. An older
// host or a stale selection must never cause a fallback to collection-wide answers.
const askFile = (document, question, name = collection) => sdk.answerKnowledge(
  base, {collection: name, question, asOf: '2025-07-01'}, {...options(), document},
);
const status = code => error => error instanceof sdk.AiAssistantApiError && error.status === code;
const scopedQuestion = '2人同行的上海住宿 ROOM-210';
await assert.rejects(askFile(first, scopedQuestion), status(409));
await assert.rejects(askFile(second, scopedQuestion, 'other-' + randomUUID()), status(404));
const scopedAnswer = await askFile(second, scopedQuestion);
assert.equal(scopedAnswer.refinement.query, scopedQuestion);
assert.equal(scopedAnswer.refinement.asOf, '2025-07-01');
assert.equal(scopedAnswer.modelCalled, true);
assert.deepEqual(scopedAnswer.evidence.map(e => [e.documentId, e.version, e.text]),
  [[second.id, second.version, hit.text]]);
const scopedRange = await askFile(second, '昨天到今天的' + scopedQuestion);
assert.equal(scopedRange.groundingStatus, 'date_clarification');
assert.equal(scopedRange.modelCalled, false);
assert.deepEqual(scopedRange.evidence, []);
assert.ok(scopedRange.refinement.query.includes('2人同行'));
const clarification = await ask('昨天到今天的住宿标准', '2025-07-01');
assert.equal(clarification.groundingStatus,'date_clarification');
assert.equal(clarification.modelCalled,false);
assert.equal(clarification.refinement.query,'住宿标准');
assert.equal(clarification.refinement.basis,'CLARIFY');
assert.deepEqual(clarification.evidence,[]);
for (const window of [
  '本月1日到15日', '七月一日至三日', '今年5月到7月', '上周到这周',
  '周一到周五', '7/1 到 7/3', '昨天下午到今天上午', '2025年7月1日至同月3日',
  '近两年', '去年第三季度至今年一季度', '今年元旦至今', '７／１～７／３',
]) {
  const pending = await ask(window + '，2人3晚的上海住宿 ROOM-210', '2025-07-01');
  assert.equal(pending.groundingStatus,'date_clarification');
  assert.equal(pending.modelCalled,false);
  assert.equal(pending.refinement.query,'2人3晚的上海住宿 ROOM-210');
  assert.equal(pending.refinement.asOf ?? null, null);
  assert.deepEqual(pending.evidence,[]);
}
const answer = await ask('截至2025-07-01，2人同行的上海住宿 ROOM-210');
assert.equal(answer.groundingStatus,'evidence_provided_unverified');
assert.equal(answer.modelCalled,true);
assert.equal(answer.evidence[0].documentId, first.id);
assert.equal(answer.evidence[0].version, second.version);
assert.equal(answer.evidence[0].text, hit.text);
assert.equal(answer.refinement.query,'2人同行的上海住宿 ROOM-210');
assert.equal(answer.refinement.asOf,'2025-07-01');
const conditions = '14日内报销，2人同行，3天2晚的上海住宿 ROOM-210 按1.5倍核算';
const confirmed = await ask('按2025年7月1日，' + conditions);
assert.equal(confirmed.groundingStatus, 'evidence_provided_unverified');
assert.equal(confirmed.refinement.query, conditions);
assert.equal(confirmed.refinement.asOf, '2025-07-01');
assert.equal(confirmed.evidence[0].documentId, first.id);
for (const question of ['那上个月呢？','那7月1号到3号呢？','那么，7/1至7/3呢？','那前两天呢？']) {
  const result = await ask(question, '2025-07-01');
  assert.equal(result.groundingStatus,'date_clarification');
  assert.equal(result.modelCalled,false);
  assert.equal(result.refinement.query,'');
  assert.equal(result.refinement.asOf ?? null,null);
  assert.deepEqual(result.evidence,[]);
}
// A related title must not substitute for a missing or partial identifier.
for (const id of ['ROOM-211','ROOM-21','ROOM-210-PLUS']) {
  const absent = await ask('截至2025-07-01，2人同行的上海住宿 ' + id);
  assert.equal(absent.groundingStatus,'no_evidence');
  assert.equal(absent.modelCalled,false);
  assert.deepEqual(absent.evidence,[]);
  assert.ok(!absent.answer.includes('680'));
}
// One trip code covers two expense types, employee cohorts and policy years.
// Derive the year from the server's business calendar, not the consumer's clock.
const lodging='试用期员工去上海出差，2人同行3晚，住宿标准 TRIP-710';
const meal=lodging.replace('住宿','餐补');
const staff=meal.replace('试用期员工','正式员工').replace('2人','14人');
const current='按今年的新制度，'+staff;
const probe=await ask(current);
assert.equal(probe.groundingStatus,'no_evidence');
assert.equal(probe.refinement.basis,'COHORT');
const year=probe.refinement.effectiveYear;
assert.ok(Number.isInteger(year));
const fixed=(year-1)+'-07-01';
const start=year+'-01-01';
const documents=[];
async function addTravel(text,key,audience,effectiveFrom,effectiveUntil) {
  const policy={key,audience,effectiveFrom,effectiveUntil};
  const source=new File([text],key+'.txt',{type:'text/plain'});
  const doc=await sdk.uploadKnowledgeDocument(base,source,{...options(),policy});
  documents.push(doc);
  return {text,id:doc.id};
}
const turns=[
  {question:lodging,asOf:fixed,source:await addTravel('TRIP-710 试用期员工去上海出差，2人同行3晚，住宿标准为每晚680元。','hotel','probation',fixed)},
  {question:meal,asOf:fixed,source:await addTravel('TRIP-710 伙食补助费为每天70元。','food','probation',fixed)},
  {question:staff,asOf:fixed,source:await addTravel('TRIP-710 正式员工餐补为每天85元。','staff','permanent',fixed,start)},
  {question:current,source:await addTravel('TRIP-710 正式员工餐补为每天95元。','staff','permanent',start)},
];
await addTravel('TRIP-711 试用期员工去上海出差，2人同行3晚，餐补标准为每天300元。','other','probation',fixed);
for(const {question,asOf,source} of turns) {
  const result=await ask(question,asOf);
  assert.equal(result.groundingStatus,'evidence_provided_unverified');
  assert.equal(result.refinement.query,asOf?question:staff);
  if(asOf) assert.equal(result.refinement.asOf,asOf);
  else assert.equal(result.refinement.effectiveYear,year);
  assert.deepEqual(result.evidence.map(e=>({text:e.text,id:e.documentId})),[source]);
}
const absent=await ask(meal.replace('餐补','市内交通费'),fixed);
assert.equal(absent.groundingStatus,'no_evidence');
assert.equal(absent.modelCalled,false);
assert.deepEqual(absent.evidence,[]);
if (process.argv[3]) {
  const {checkWidget}=await import(pathToFileURL(process.argv[3]).href);
  await checkWidget(base,collection,turns);
}
for(const doc of documents) await sdk.deleteKnowledgeDocument(base,doc.id,collection,options());
await sdk.deleteKnowledgeDocument(base, first.id, collection, options());
await assert.rejects(askFile(second, scopedQuestion), status(404));
const missing = await ask('ROOM-210','2025-07-01');
assert.equal(missing.groundingStatus,'no_evidence');
assert.equal(missing.modelCalled,false);
assert.deepEqual((await query('2025-07-01')).evidence, []);
const enqueue = value => sdk.submitKnowledgeIngestion(base, file(value), {...options(), idempotencyKey:collection});
let job = await enqueue(800);
assert.equal((await enqueue(800)).id, job.id);
await assert.rejects(enqueue(810), e => e instanceof sdk.AiAssistantApiError && e.status === 409);
for (let i=0; i<120 && ['queued','parsing','indexing'].includes(job.state); i++) {
  await new Promise(resolve => setTimeout(resolve, 40));
  job = await sdk.getKnowledgeIngestion(base, job.id, options());
}
assert.equal(job.state, 'succeeded');
assert.equal(job.document.collection, collection);
assert.deepEqual(await sdk.listKnowledgeIngestions(base, collection, options()), [job]);
assert.equal((await sdk.cancelKnowledgeIngestion(base,job.id,options())).state,'succeeded');
assert.equal((await query('2025-07-01')).evidence[0].text, 'ROOM-210 上海住宿 800 元');
await sdk.deleteKnowledgeDocument(base, job.document.id, collection, options());
assert.deepEqual(await sdk.listKnowledgeDocuments(base, collection, options()), []);
console.log('KNOWLEDGE_PACKAGE_OK',createHash('sha256').update(tgz).digest('hex'));
