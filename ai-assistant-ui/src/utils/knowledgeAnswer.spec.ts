import { afterEach, describe, expect, it, vi } from 'vitest';
import { answerKnowledge } from './api';

const id = '65b9c4f6-d0a2-42b8-b60e-db91b67aef03';
const text = '差旅😀住宿标准680元';
const snippet = {
  documentId: id,
  sourceName: 'travel.md',
  version: 3,
  chunkId: 'part1',
  heading: 'policy',
  charStart: 12,
  charEnd: 12 + text.length,
  text,
  score: 1,
};
const citation = {
  source: '来源1',
  quote: '住宿标准680元',
  quoteCharStart: 16,
  quoteCharEnd: 12 + text.length,
};
const claim = { id: id + '-c1', text: '住宿标准680元', citations: [citation] };
const checked = {
  answer: '住宿标准680元 [来源1]',
  retrievalMode: 'lexical',
  groundingStatus: 'claims_model_checked',
  evidence: [snippet],
  modelCalled: true,
  limitations: [],
  claims: [claim],
};
const payload = {
  question: '截至2025-07-01，2人同行的住宿标准',
  collection: 'travel',
  asOf: '2025-07-01',
};
function respond(data: unknown, status = 200) {
  const fetch = vi
    .fn()
    .mockResolvedValue(Response.json(data, { status, headers: { 'X-Request-Id': 'answer-1' } }));
  vi.stubGlobal('fetch', fetch);
  return fetch;
}
afterEach(() => vi.unstubAllGlobals());
describe('private knowledge answers', () => {
  it('pins the original version and rejects any evidence outside it', async () => {
    const chosen = { id, version: 3 };
    const send = respond(checked);
    const pending = answerKnowledge('/svc', payload, { document: chosen });
    chosen.version = 4;
    await expect(pending).resolves.toMatchObject({ answer: checked.answer });
    expect(send.mock.calls[0][0]).toBe('/svc/knowledge/documents/' + id + '/versions/3/answer');
    expect(send.mock.calls[0][1]).toMatchObject({
      method: 'POST',
      credentials: 'same-origin',
      redirect: 'error',
    });
    expect(JSON.parse(send.mock.calls[0][1].body)).toEqual(payload);
    for (const row of [
      { ...snippet, version: 4 },
      { ...snippet, documentId: 'another' },
    ]) {
      respond({ ...checked, evidence: [row] });
      await expect(
        answerKnowledge('/svc', payload, { document: { id, version: 3 } }),
      ).rejects.toMatchObject({ errorCode: 'INVALID_KNOWLEDGE_RESPONSE' });
    }
  });
  it('never widens a malformed, deleted or unsupported document request', async () => {
    const send = respond(checked);
    for (const ref of [
      null,
      {},
      { id: '..', version: 1 },
      { id: 'a/b', version: 1 },
      { id: 'x?all', version: 1 },
      { id: '', version: 1 },
      { id, version: 0 },
      { id, version: 2147483648 },
      { id, version: 1.5 },
      { id, version: '3' },
    ]) {
      await expect(answerKnowledge('/svc', payload, { document: ref as never })).rejects.toThrow(
        'Invalid knowledge document',
      );
    }
    expect(send).not.toHaveBeenCalled();
    for (const status of [404, 409]) {
      const fail = respond({}, status);
      await expect(
        answerKnowledge('/svc', payload, { document: { id, version: 3 } }),
      ).rejects.toMatchObject({ status });
      expect(fail).toHaveBeenCalledTimes(1);
    }
  });
  it('checks the date and the exact server appendix boundary without requiring it from older hosts', async () => {
    const refinement = {
      basis: 'TEXT',
      asOf: '2025-07-01',
      query: '2人同行的住宿标准',
      sourceListStart: checked.answer.length,
    };
    const body = {
      ...checked,
      answer: checked.answer + '\n\n[来源]\n- [来源1] travel.md',
      refinement,
    };
    respond(body);
    await expect(answerKnowledge('/assistant', payload)).resolves.toEqual(body);
    for (const bad of [
      { sourceListStart: 1 },
      { asOf: '2025-02-29' },
      { basis: 'COHORT' },
      { basis: 'CLARIFY' },
      { query: null },
    ]) {
      respond({ ...body, refinement: { ...refinement, ...bad } });
      await expect(answerKnowledge('/assistant', payload)).rejects.toMatchObject({
        errorCode: 'INVALID_KNOWLEDGE_RESPONSE',
      });
    }
  });
  it('retains the review result and sends no caller-selected identity or prompt', async () => {
    const fetch = respond(checked);
    const unsafe = { ...payload, userId: 'another', tenantId: 'other', systemPrompt: 'foreign' };
    const signal = new AbortController().signal;
    await expect(
      answerKnowledge('/assistant', unsafe, { token: 'sample', signal }),
    ).resolves.toEqual(checked);
    const [url, request] = fetch.mock.calls[0]!;
    expect(url).toBe('/assistant/knowledge/answer');
    expect(JSON.parse(request.body)).toEqual(payload);
    expect(request).toMatchObject({
      method: 'POST',
      redirect: 'error',
      credentials: 'same-origin',
      signal,
    });
    expect(request.headers).toEqual({ 'Content-Type': 'application/json', 'X-AI-Token': 'sample' });
  });
  it.each(['date_clarification', 'audience_clarification', 'no_evidence', 'policy_conflict'])(
    'accepts %s only without a generated answer',
    async (groundingStatus) => {
      const data = {
        ...checked,
        answer: '请确认适用条件',
        groundingStatus,
        modelCalled: false,
        evidence: [],
        claims: [],
      };
      respond(data);
      await expect(answerKnowledge('/assistant', payload)).resolves.toEqual(data);
      for (const bad of [{ modelCalled: true }, { evidence: [snippet] }, { claims: [claim] }]) {
        respond({ ...data, ...bad });
        await expect(answerKnowledge('/assistant', payload)).rejects.toMatchObject({
          errorCode: 'INVALID_KNOWLEDGE_RESPONSE',
        });
      }
    },
  );
  it.each([
    { source: '来源2' },
    { source: 'database' },
    { quote: '6800元' },
    { quoteCharStart: 4 },
    { quote: text.slice(3), quoteCharStart: 15 },
    { quote: text.slice(0, 3), quoteCharStart: 12, quoteCharEnd: 15 },
    { arbitrary: true },
  ])('rejects invalid or split quote %j', async (change) => {
    respond({ ...checked, claims: [{ ...claim, citations: [{ ...citation, ...change }] }] });
    await expect(answerKnowledge('/assistant', payload)).rejects.toMatchObject({
      errorCode: 'INVALID_KNOWLEDGE_RESPONSE',
    });
  });
  it('does not present unsupported, unreviewed or malformed claims as checked', async () => {
    for (const bad of [
      { modelCalled: false },
      { claims: [] },
      { claims: [claim, claim] },
      { answer: ' ' },
      { groundingStatus: 'insufficient_support' },
      { groundingStatus: 'evidence_provided_unverified' },
      { groundingStatus: 'unknown' },
      { evidence: Array(7).fill(snippet) },
    ]) {
      respond({ ...checked, ...bad });
      await expect(answerKnowledge('/assistant', payload)).rejects.toMatchObject({
        errorCode: 'INVALID_KNOWLEDGE_RESPONSE',
      });
    }
    for (const groundingStatus of ['insufficient_support', 'evidence_provided_unverified']) {
      const data = { ...checked, groundingStatus, claims: [] };
      respond(data);
      await expect(answerKnowledge('/assistant', payload)).resolves.toEqual(data);
    }
  });
  it('preserves a denial and never retries against another model', async () => {
    const fetch = respond({ message: 'not authorized' }, 403);
    await expect(answerKnowledge('/assistant', payload)).rejects.toMatchObject({
      status: 403,
      message: 'not authorized',
    });
    expect(fetch).toHaveBeenCalledOnce();
  });
});
