import { beforeEach, afterEach, expect, it, vi } from 'vitest';
import {
  fetchKnowledgeCapabilities,
  listKnowledgeDocuments,
  uploadKnowledgeDocument,
  deleteKnowledgeDocument,
  searchKnowledge,
  listKnowledgeIngestions,
  getKnowledgeIngestion,
  cancelKnowledgeIngestion,
  submitKnowledgeIngestion,
} from './api';

const send = vi.fn();
const doc = {
  id: '13579bdf-0000-4000-8000-123456789012',
  collection: 'travel',
  sourceName: 'policy.md',
  version: 2,
  createdAt: '2026-01-01T00:00:00Z',
  updatedAt: '2026-01-01T00:00:00Z',
  extractedChars: 14,
  chunkCount: 1,
};
const job = {
  id: '2468ace0-1111-4000-8000-123456789012',
  collection: 'travel',
  sourceName: doc.sourceName,
  replaceId: null,
  state: 'succeeded',
  createdAt: doc.createdAt,
  updatedAt: doc.updatedAt,
  document: doc,
  failureCode: null,
};
const hit = {
  documentId: doc.id,
  version: 2,
  chunkId: 'chunk-1',
  sourceName: doc.sourceName,
  heading: '制度',
  charStart: 10,
  charEnd: 14,
  text: '上海🧳',
  score: 1,
};
const search = { query: '上海', retrievalMode: 'lexical', evidence: [hit], limitations: [] };
const file = new File(['上海🧳'], doc.sourceName);
const invalid = { errorCode: 'INVALID_KNOWLEDGE_RESPONSE', requestId: 'run-1' };
function reply(body: unknown, status = 200) {
  send.mockResolvedValueOnce(
    new Response(JSON.stringify(body), { status, headers: { 'X-Request-Id': 'run-1' } }),
  );
}
beforeEach(() => {
  vi.stubGlobal('fetch', send);
});
afterEach(() => {
  vi.unstubAllGlobals();
  send.mockReset();
});

it('rejects an answer to an earlier question without caching or automatically retrying it', async () => {
  reply(search);
  await expect(searchKnowledge('/ai', { query: '北京' })).rejects.toMatchObject(invalid);
  expect(send).toHaveBeenCalledTimes(1);
  reply({ ...search, query: '北京', evidence: [] });
  expect((await searchKnowledge('/ai', { query: '北京' })).evidence).toEqual([]);
});

it('compares the response with the query actually submitted even if a reactive form changes', async () => {
  reply(search);
  const query = { query: '上海' };
  const first = searchKnowledge('/ai', query);
  query.query = '北京';
  expect(await first).toEqual(search);
});

it('keeps network, validation and cancellation failures separate', async () => {
  const abort = new DOMException('Stopped', 'AbortError');
  send.mockResolvedValueOnce({
    ok: true,
    status: 200,
    json: async () => {
      throw abort;
    },
  });
  await expect(listKnowledgeDocuments('/ai')).rejects.toBe(abort);
  await expect(searchKnowledge('/ai', { query: 'q', collection: 'bad/path' })).rejects.toThrow(
    'collection',
  );
  const policy = { key: 'hotel', effectiveFrom: '2025-02-29' };
  await expect(uploadKnowledgeDocument('/ai', file, { policy })).rejects.toThrow('policy');
  expect(send).toHaveBeenCalledTimes(1);
});

it('does not treat a failure code as a queued task', async () => {
  reply({ ...job, state: 'queued', failureCode: 'upload_failed', document: null });
  await expect(getKnowledgeIngestion('/ai', job.id)).rejects.toMatchObject(invalid);
});

it.each([null, doc])(
  'preserves an uncertain commit without replaying the upload',
  async (document) => {
    const uncertain = { ...job, state: 'failed', failureCode: 'commit_uncertain', document };
    reply(uncertain);
    expect(await getKnowledgeIngestion('/ai', job.id)).toEqual(uncertain);
    expect(send).toHaveBeenCalledTimes(1);
  },
);

it('accepts located evidence and a new document with HTTP 201', async () => {
  const location = {
    truncated: false,
    spans: [
      {
        kind: 'SHEET_ROW',
        charStart: 10,
        charEnd: 14,
        sheetIndex: 0,
        sheetName: '标准',
        rowStart: 7,
        rowEnd: 7,
        columnStart: 1,
        columnEnd: 1,
      },
    ],
  };
  reply(doc, 201);
  expect(await uploadKnowledgeDocument('/ai', file, { collection: 'travel' })).toEqual(doc);
  reply({ ...search, evidence: [{ ...hit, location }] });
  const result = await searchKnowledge('/ai', { query: '上海' });
  expect(result.evidence[0].location).toEqual(location);
});

it('sends only declared search fields via same-origin credentials and keeps dates and positions', async () => {
  const signal = new AbortController().signal;
  const payload = {
    query: '上海',
    collection: 'travel',
    asOf: '2025-07-01',
    userId: 'other',
    tenantId: 'other',
    systemPrompt: 'ignored',
  };
  reply(search);
  expect(await searchKnowledge('/ai/', payload, { signal })).toEqual(search);
  const [url, init] = send.mock.calls[0];
  expect(url).toBe('/ai/knowledge/search');
  expect(init.credentials).toBe('same-origin');
  expect(init.redirect).toBe('error');
  expect(init.signal).toBe(signal);
  expect(init.headers).toEqual({ 'Content-Type': 'application/json' });
  expect(JSON.parse(init.body)).toEqual({
    query: '上海',
    collection: 'travel',
    asOf: '2025-07-01',
  });
});

it('uploads versioned policies as multipart and deletes only after an explicit request', async () => {
  const policy = { key: 'hotel', effectiveFrom: '2025-07-01', audience: 'probation' as const };
  reply({ ...doc, policy });
  await uploadKnowledgeDocument('/ai', file, { policy, collection: 'travel', replaceId: doc.id });
  const [, init] = send.mock.calls[0];
  expect(init.headers).not.toHaveProperty('Content-Type');
  expect(init.body.get('policyKey')).toBe('hotel');
  expect(init.body.get('policyAudience')).toBe('probation');
  expect(init.body.get('replaceId')).toBe(doc.id);
  expect(send).toHaveBeenCalledTimes(1);
  send.mockResolvedValueOnce(new Response(null, { status: 204 }));
  await deleteKnowledgeDocument('/ai', doc.id, 'travel');
  expect(send.mock.calls[1][0]).toBe('/ai/knowledge/documents/' + doc.id + '?collection=travel');
  expect(send.mock.calls[1][1].method).toBe('DELETE');
});

it('supports valid capabilities, scoped lists and completed jobs', async () => {
  const caps = {
    retrievalMode: 'lexical',
    storageMode: 'file',
    vectorSearch: false,
    reranking: false,
    persistent: true,
    privatePerUser: true,
    maxDocumentChars: 1000,
    maxDocumentsPerScope: 2,
    limitations: [],
  };
  reply(caps);
  reply([doc]);
  reply([job]);
  reply(job);
  expect(await fetchKnowledgeCapabilities('/ai')).toEqual(caps);
  expect(await listKnowledgeDocuments('/ai', 'travel')).toEqual([doc]);
  expect(await listKnowledgeIngestions('/ai', 'travel')).toEqual([job]);
  expect(await getKnowledgeIngestion('/ai', job.id)).toEqual(job);
});

it.each([
  [
    'wrong collection',
    [{ ...doc, collection: 'another' }],
    () => listKnowledgeDocuments('/ai', 'travel'),
  ],
  ['wrong job', { ...job, id: doc.id }, () => getKnowledgeIngestion('/ai', job.id)],
  ['missing document', { ...job, document: null }, () => getKnowledgeIngestion('/ai', job.id)],
  [
    'document before success',
    { ...job, state: 'queued' },
    () => getKnowledgeIngestion('/ai', job.id),
  ],
  [
    'different document collection',
    { ...job, document: { ...doc, collection: 'else' } },
    () => getKnowledgeIngestion('/ai', job.id),
  ],
  [
    'wrong replacement',
    doc,
    () => uploadKnowledgeDocument('/ai', file, { collection: 'travel', replaceId: job.id }),
  ],
  ['non-204 delete', {}, () => deleteKnowledgeDocument('/ai', doc.id)],
  ['malformed capabilities', { success: false }, () => fetchKnowledgeCapabilities('/ai')],
  [
    'offset mismatch without locator',
    { ...search, evidence: [{ ...hit, charEnd: 15 }] },
    () => searchKnowledge('/ai', { query: '上海' }),
  ],
  [
    'split surrogate',
    {
      ...search,
      evidence: [
        {
          ...hit,
          location: { truncated: false, spans: [{ kind: 'TEXT', charStart: 10, charEnd: 13 }] },
        },
      ],
    },
    () => searchKnowledge('/ai', { query: '上海' }),
  ],
] as const)('refuses %s even on HTTP 200', async (_, body, call) => {
  reply(body);
  await expect(call()).rejects.toMatchObject(invalid);
  expect(send).toHaveBeenCalledTimes(1);
});

it('distinguishes an accepted job from a successful synchronous upload', async () => {
  reply({ ...job, state: 'queued', document: null }, 202);
  await expect(
    uploadKnowledgeDocument('/ai', file, { collection: 'travel' }),
  ).rejects.toMatchObject(invalid);
  reply(job, 200);
  await expect(
    submitKnowledgeIngestion('/ai', file, { collection: 'travel' }),
  ).rejects.toMatchObject(invalid);
});

it('rejects malformed JSON without exposing response content', async () => {
  send.mockResolvedValueOnce(
    new Response('<html>private</html>', { headers: { 'X-Request-Id': 'run-1' } }),
  );
  await expect(listKnowledgeDocuments('/ai')).rejects.toMatchObject(invalid);
});

it.each(['.', '..', '  ', ''])(
  'rejects unsafe path segments %j before a destructive request',
  async (id) => {
    await expect(deleteKnowledgeDocument('/ai', id)).rejects.toThrow();
    await expect(cancelKnowledgeIngestion('/ai', id)).rejects.toThrow();
    expect(send).not.toHaveBeenCalled();
  },
);

it.each([401, 403, 404, 409, 413, 429, 503])(
  'preserves HTTP %i and does not retry',
  async (status) => {
    reply({ detail: 'unavailable' }, status);
    await expect(listKnowledgeDocuments('/ai')).rejects.toMatchObject({
      status,
      requestId: 'run-1',
    });
    expect(send).toHaveBeenCalledTimes(1);
  },
);
