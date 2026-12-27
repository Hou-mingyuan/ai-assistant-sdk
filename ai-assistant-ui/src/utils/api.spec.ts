import { describe, it, expect, vi, beforeEach } from 'vitest';
import { useStreamWithFallback } from '../composables/useStreamWithFallback';
import { wsStreamChat } from './wsChat';

vi.mock('./wsChat', () => ({ wsStreamChat: vi.fn() }));

const mockFetch = vi.fn();
const mockCreateObjectURL = vi.fn(() => 'blob:test-url');
const mockRevokeObjectURL = vi.fn();
vi.stubGlobal('fetch', mockFetch);
Object.defineProperty(URL, 'createObjectURL', {
  configurable: true,
  value: mockCreateObjectURL,
});
Object.defineProperty(URL, 'revokeObjectURL', {
  configurable: true,
  value: mockRevokeObjectURL,
});

import {
  postChat,
  fetchModels,
  discoverUpstreamModels,
  fetchUrlPreview,
  streamChat,
  uploadFile,
  fetchHealth,
  __clearApiCachesForTests,
  type UpstreamRequestConfig,
} from './api';

beforeEach(() => {
  mockFetch.mockReset();
  vi.mocked(wsStreamChat).mockReset();
  mockCreateObjectURL.mockClear();
  mockRevokeObjectURL.mockClear();
  vi.useRealTimers();
  vi.restoreAllMocks();
  __clearApiCachesForTests();
});

describe('ordinary SDK API redirects', () => {
  const base = '/configured-api';
  const payload = { action: 'chat' as const, text: 'synthetic message' };
  const file = new File(['synthetic file'], 'fixture.txt', { type: 'text/plain' });
  const provider: UpstreamRequestConfig = {
    protocol: 'openai',
    baseUrl: 'https://provider.invalid/v1',
    apiKey: '  fixture-upstream-key  ',
  };
  const target = 'https://preview.invalid/item';
  const credentialedCalls = [
    ['/chat', () => postChat(base, payload, '  fixture-token  ')],
    ['/health', () => fetchHealth(base, '  fixture-token  ')],
    ['/models', () => fetchModels(base, '  fixture-token  ')],
    [
      `/url-preview?url=${encodeURIComponent(target)}`,
      () => fetchUrlPreview(base, target, '  fixture-token  '),
    ],
    ['/file/summarize', () => uploadFile(base, file, 'summarize', 'zh', '  fixture-token  ')],
    [
      '/file/translate',
      () =>
        uploadFile(
          base,
          file,
          'translate',
          'en',
          undefined,
          undefined,
          undefined,
          undefined,
          provider,
        ),
    ],
    ['/models/discover', () => discoverUpstreamModels(base, provider)],
    [
      '/stream',
      () => streamChat(base, payload, undefined, undefined, undefined, undefined, provider).next(),
    ],
  ] as const;

  it.each(credentialedCalls)(
    'does not follow redirects for credentials on %s',
    async (path, send) => {
      mockFetch.mockResolvedValueOnce(
        path === '/stream'
          ? new Response('data: success\n\n', { headers: { 'Content-Type': 'text/event-stream' } })
          : Response.json({ success: true }),
      );
      await send();
      expect(mockFetch).toHaveBeenCalledExactlyOnceWith(
        `${base}${path}`,
        expect.objectContaining({ redirect: 'manual' }),
      );
    },
  );

  it('maintains the native behavior for blank credentials and tenant-only requests', async () => {
    mockFetch.mockResolvedValueOnce(Response.json({ success: true }));
    await postChat(base, payload, '  ', 'tenant-a');
    mockFetch.mockResolvedValueOnce(
      new Response('data: success\n\n', { headers: { 'Content-Type': 'text/event-stream' } }),
    );
    await streamChat(base, payload, undefined, undefined, undefined, 'tenant-a', {
      ...provider,
      apiKey: ' ',
    }).next();
    for (const [, options] of mockFetch.mock.calls) {
      expect(options.redirect).toBeUndefined();
      expect(options.headers).toMatchObject({ 'X-Tenant-Id': 'tenant-a' });
      expect(options.headers['X-AI-Token']).toBeUndefined();
      expect(options.headers['X-AI-Upstream-Key']).toBeUndefined();
    }
  });

  it('returns a configuration error without reading an opaque redirect response', async () => {
    const readBody = vi.fn();
    const opaqueRedirect = { type: 'opaqueredirect', status: 0, ok: false, json: readBody };
    mockFetch.mockResolvedValue(opaqueRedirect);
    await expect(postChat(base, payload, 'fixture-token')).resolves.toMatchObject({
      success: false,
      errorCode: 'API_REDIRECT_BLOCKED',
      error: expect.stringContaining('final API base URL'),
    });
    await expect(discoverUpstreamModels(base, provider)).resolves.toMatchObject({
      success: false,
      models: [],
      errorCode: 'API_REDIRECT_BLOCKED',
    });
    await expect(uploadFile(base, file, 'summarize', 'zh', 'fixture-token')).resolves.toMatchObject(
      {
        success: false,
        errorCode: 'API_REDIRECT_BLOCKED',
      },
    );
    await expect(fetchModels(base, 'fixture-token')).resolves.toMatchObject({
      success: false,
      error: expect.stringContaining('final API base URL'),
    });
    await expect(fetchUrlPreview(base, target, 'fixture-token')).resolves.toMatchObject({
      success: false,
      error: expect.stringContaining('final API base URL'),
    });
    await expect(fetchHealth(base, 'fixture-token')).resolves.toEqual({ success: false });
    expect(readBody).not.toHaveBeenCalled();
  });

  it('does not use WebSocket fallback for an opaque redirect received by the real SSE wrapper', async () => {
    mockFetch.mockResolvedValueOnce({ type: 'opaqueredirect', status: 0, ok: false });
    const { streamWithFallback, preferredProtocol } = useStreamWithFallback({
      wsUrl: 'ws://fixture.invalid/ws',
    });
    await expect(streamWithFallback(base, payload, 'fixture-token').next()).rejects.toMatchObject({
      name: 'AiAssistantApiError',
      errorCode: 'API_REDIRECT_BLOCKED',
      message: expect.stringContaining('final API base URL'),
    });
    expect(preferredProtocol.value).toBe('sse');
    expect(mockFetch).toHaveBeenCalledOnce();
    expect(wsStreamChat).not.toHaveBeenCalled();
  });

  it('preserves WebSocket fallback for a genuine SSE network failure with an access token', async () => {
    mockFetch.mockRejectedValueOnce(new TypeError('failed to fetch'));
    vi.mocked(wsStreamChat).mockReturnValueOnce(
      (async function* () {
        yield 'fallback';
      })(),
    );
    const { streamWithFallback } = useStreamWithFallback({ wsUrl: 'ws://fixture.invalid/ws' });
    await expect(streamWithFallback(base, payload, 'fixture-token').next()).resolves.toMatchObject({
      value: 'fallback',
    });
    expect(wsStreamChat).toHaveBeenCalledOnce();
  });

  it.each([301, 302, 303, 307, 308])(
    'returns a configuration error for a visible HTTP %d',
    async (status) => {
      mockFetch.mockResolvedValueOnce(new Response(null, { status }));
      await expect(postChat(base, payload, 'fixture-token')).resolves.toMatchObject({
        success: false,
        errorCode: 'API_REDIRECT_BLOCKED',
      });
    },
  );

  it('does not mistake an ordinary non-redirect HTTP error for a blocked redirect', async () => {
    mockFetch.mockResolvedValueOnce(
      new Response(null, { status: 304, statusText: 'Not Modified' }),
    );
    await expect(postChat(base, payload, 'fixture-token')).resolves.toMatchObject({
      success: false,
      error: 'HTTP 304: Not Modified',
    });
  });
});

describe('host account scope', () => {
  it('partitions model discovery and bypasses cache for a changed login', async () => {
    for (const name of ['north', 'south', 'other', 'refreshed']) {
      mockFetch.mockResolvedValueOnce(Response.json({ success: true, models: [name] }));
    }
    expect((await fetchModels('/host', 'same', { tenantId: 'north' })).models).toEqual(['north']);
    expect((await fetchModels('/host', 'same', { tenantId: 'south' })).models).toEqual(['south']);
    expect(
      (await fetchModels('/host', 'same', { tenantId: 'north', cache: false })).models,
    ).toEqual(['other']);
    expect(
      (await fetchModels('/host', 'same', { tenantId: 'north', cache: false })).models,
    ).toEqual(['refreshed']);
    expect((await fetchModels('/host', 'same', { tenantId: 'north' })).models).toEqual(['north']);
    expect(mockFetch.mock.calls.map(([, init]) => init.headers['X-Tenant-Id'])).toEqual([
      'north',
      'south',
      'north',
      'north',
    ]);
  });
  it('preserves the validated tenant on URL previews', async () => {
    mockFetch.mockResolvedValueOnce(Response.json({ success: true }));
    await fetchUrlPreview('/host', 'https://example.invalid', 'key', ' east ');
    expect(mockFetch.mock.calls[0][1].headers['X-Tenant-Id']).toBe('east');
    await expect(
      fetchUrlPreview('/host', 'https://example.invalid', 'key', 'bad id'),
    ).rejects.toThrow('tenantId');
    await expect(fetchModels('/host', 'key', { tenantId: 'bad id' })).rejects.toThrow('tenantId');
    expect(mockFetch).toHaveBeenCalledTimes(1);
  });
  it.each(['already', 'cancel', 'deadline'] as const)(
    'keeps abort and timeout semantics without AbortSignal.any (%s)',
    async (kind) => {
      const user = new AbortController();
      const timeout = new AbortController();
      const any = Object.getOwnPropertyDescriptor(AbortSignal, 'any');
      Object.defineProperty(AbortSignal, 'any', { configurable: true, value: undefined });
      vi.spyOn(AbortSignal, 'timeout').mockReturnValue(timeout.signal);
      try {
        if (kind === 'already') user.abort('already');
        mockFetch.mockResolvedValueOnce(Response.json({ success: true }));
        await postChat('/host', { text: 'probe' }, undefined, undefined, user.signal);
        const signal = mockFetch.mock.calls[0][1].signal;
        if (kind === 'cancel') user.abort('cancel');
        if (kind === 'deadline') timeout.abort('deadline');
        expect(signal.aborted).toBe(true);
        expect(signal.reason).toBe(kind);
      } finally {
        if (any) Object.defineProperty(AbortSignal, 'any', any);
        else Reflect.deleteProperty(AbortSignal, 'any');
        vi.restoreAllMocks();
      }
    },
  );
});

describe('postChat', () => {
  it('returns success on 200', async () => {
    mockFetch.mockResolvedValueOnce({
      ok: true,
      json: () => Promise.resolve({ success: true, result: 'hello' }),
    });
    const res = await postChat('/ai', { action: 'chat', text: 'hi' });
    expect(res.success).toBe(true);
    expect(res.result).toBe('hello');
    expect(mockFetch).toHaveBeenCalledOnce();
  });

  it('normalizes trailing slash in baseUrl', async () => {
    mockFetch.mockResolvedValueOnce({
      ok: true,
      json: () => Promise.resolve({ success: true, result: 'hello' }),
    });

    await postChat('/ai/', { action: 'chat', text: 'hi' });

    expect(mockFetch.mock.calls[0][0]).toBe('/ai/chat');
  });

  it('returns error on non-200', async () => {
    mockFetch.mockResolvedValueOnce({ ok: false, status: 500, statusText: 'Server Error' });
    const res = await postChat('/ai', { action: 'chat', text: 'hi' });
    expect(res.success).toBe(false);
    expect(res.error).toContain('500');
  });

  it('preserves structured backend errors and request ids', async () => {
    mockFetch.mockResolvedValueOnce({
      ok: false,
      status: 422,
      statusText: 'Unprocessable Entity',
      headers: { get: (name: string) => (name === 'X-Request-Id' ? 'req-chat-error' : null) },
      json: () => Promise.resolve({ error: 'targetLang is invalid', errorCode: 'INVALID_REQUEST' }),
    });

    const result = await postChat('/ai', { action: 'translate', text: 'hi' });

    expect(result).toMatchObject({
      success: false,
      error: 'targetLang is invalid',
      errorCode: 'INVALID_REQUEST',
      requestId: 'req-chat-error',
    });
  });

  it('falls back to HTTP details when an error body is not usable JSON', async () => {
    mockFetch
      .mockResolvedValueOnce({
        ok: false,
        status: 502,
        statusText: 'Bad Gateway',
        json: () => Promise.resolve('not-an-object'),
      })
      .mockResolvedValueOnce({
        ok: false,
        status: 503,
        statusText: 'Unavailable',
        json: () => Promise.reject(new SyntaxError('invalid JSON')),
      });

    const nonObject = await postChat('/ai', { action: 'chat', text: 'hi' });
    const unreadable = await postChat('/ai', { action: 'chat', text: 'hi' });

    expect(nonObject.error).toBe('HTTP 502: Bad Gateway');
    expect(unreadable.error).toBe('HTTP 503: Unavailable');
  });

  it('sends trimmed X-AI-Token header when provided', async () => {
    mockFetch.mockResolvedValueOnce({
      ok: true,
      json: () => Promise.resolve({ success: true, result: 'ok' }),
    });
    await postChat('/ai', { action: 'chat', text: 'hi' }, '  my-token  ');
    const headers = mockFetch.mock.calls[0][1].headers;
    expect(headers['X-AI-Token']).toBe('my-token');
  });

  it('does not send X-AI-Token header for blank token', async () => {
    mockFetch.mockResolvedValueOnce({
      ok: true,
      json: () => Promise.resolve({ success: true, result: 'ok' }),
    });
    await postChat('/ai', { action: 'chat', text: 'hi' }, '   ');
    const headers = mockFetch.mock.calls[0][1].headers;
    expect(headers['X-AI-Token']).toBeUndefined();
  });

  it('sends a validated tenant header and keeps request id from the response', async () => {
    mockFetch.mockResolvedValueOnce({
      ok: true,
      headers: { get: (name: string) => (name === 'X-Request-Id' ? 'req-chat-1' : null) },
      json: () => Promise.resolve({ success: true, result: 'ok' }),
    });

    const result = await postChat('/ai', { action: 'chat', text: 'hi' }, undefined, ' tenant-a ');

    expect(mockFetch.mock.calls[0][1].headers['X-Tenant-Id']).toBe('tenant-a');
    expect(result.requestId).toBe('req-chat-1');
  });

  it('rejects unsafe tenant ids before sending a request', async () => {
    await expect(
      postChat('/ai', { action: 'chat', text: 'hi' }, undefined, 'tenant/escape'),
    ).rejects.toThrow('tenantId');
    expect(mockFetch).not.toHaveBeenCalled();
  });
});

describe('fetchModels', () => {
  it('returns models list', async () => {
    mockFetch.mockResolvedValueOnce({
      ok: true,
      json: () =>
        Promise.resolve({
          success: true,
          models: ['gpt-4o', 'gpt-4o-mini'],
          defaultModel: 'gpt-4o-mini',
        }),
    });
    const res = await fetchModels('/ai');
    expect(res.success).toBe(true);
    expect(res.models).toHaveLength(2);
  });

  it('keeps model capability details from the models endpoint', async () => {
    mockFetch.mockResolvedValueOnce({
      ok: true,
      json: () =>
        Promise.resolve({
          success: true,
          models: ['company-router'],
          defaultModel: 'company-router',
          modelDetails: [
            {
              id: 'company-router',
              capabilities: ['text', 'vision', 'tools'],
              source: 'registry',
              updatedAt: '2026-05-18T00:00:00Z',
            },
          ],
        }),
    });

    const res = await fetchModels('/ai');

    expect(res.modelDetails?.[0].capabilities).toContain('vision');
  });

  it('can request server-side model capability probing', async () => {
    mockFetch.mockResolvedValueOnce({
      ok: true,
      json: () => Promise.resolve({ success: true, models: ['company-router'] }),
    });

    await fetchModels('/ai', undefined, { probe: true });

    expect(mockFetch.mock.calls[0][0]).toBe('/ai/models?probe=true');
  });

  it('returns error on failure', async () => {
    mockFetch.mockResolvedValueOnce({ ok: false, status: 401, statusText: 'Unauthorized' });
    const res = await fetchModels('/ai');
    expect(res.success).toBe(false);
  });

  it('does not send X-AI-Token header for blank token', async () => {
    mockFetch.mockResolvedValueOnce({
      ok: true,
      json: () => Promise.resolve({ success: true, models: ['gpt-5.4-mini'] }),
    });
    await fetchModels('/ai', '   ');
    const headers = mockFetch.mock.calls[0][1].headers;
    expect(headers['X-AI-Token']).toBeUndefined();
  });

  it('reuses successful model list responses within the short cache window', async () => {
    mockFetch.mockResolvedValueOnce({
      ok: true,
      json: () => Promise.resolve({ success: true, models: ['gpt-5.4-mini'] }),
    });

    const first = await fetchModels('/ai');
    const second = await fetchModels('/ai/');

    expect(first.models).toEqual(['gpt-5.4-mini']);
    expect(second).toBe(first);
    expect(mockFetch).toHaveBeenCalledOnce();
  });

  it('deduplicates concurrent model list requests for the same base URL and token', async () => {
    mockFetch.mockResolvedValueOnce({
      ok: true,
      json: () => Promise.resolve({ success: true, models: ['gpt-5.4'] }),
    });

    const [first, second] = await Promise.all([
      fetchModels('/ai', ' t '),
      fetchModels('/ai/', 't'),
    ]);

    expect(first.models).toEqual(['gpt-5.4']);
    expect(second).toBe(first);
    expect(mockFetch).toHaveBeenCalledOnce();
  });
});

describe('fetchHealth', () => {
  it('fetches deep health with a trimmed token header', async () => {
    mockFetch.mockResolvedValueOnce({
      ok: true,
      json: () => Promise.resolve({ success: true, status: 'UP' }),
    });

    const res = await fetchHealth('/ai/', '  health-token  ', true);

    expect(res.success).toBe(true);
    expect(mockFetch.mock.calls[0][0]).toBe('/ai/health?deep=true');
    expect(mockFetch.mock.calls[0][1].method).toBe('GET');
    expect(mockFetch.mock.calls[0][1].headers['X-AI-Token']).toBe('health-token');
  });

  it('returns success=false when health endpoint fails', async () => {
    mockFetch.mockResolvedValueOnce({ ok: false, status: 503, statusText: 'Unavailable' });

    const res = await fetchHealth('/ai');

    expect(res).toEqual({ success: false });
    expect(mockFetch.mock.calls[0][0]).toBe('/ai/health');
  });
});

describe('fetchUrlPreview', () => {
  it('returns preview data', async () => {
    mockFetch.mockResolvedValueOnce({
      ok: true,
      json: () => Promise.resolve({ success: true, title: 'Test', summary: 'A test page' }),
    });
    const res = await fetchUrlPreview('/ai', 'https://example.com');
    expect(res.success).toBe(true);
    expect(res.title).toBe('Test');
  });

  it('encodes URL query and sends trimmed token', async () => {
    mockFetch.mockResolvedValueOnce({
      ok: true,
      json: () => Promise.resolve({ success: true }),
    });

    await fetchUrlPreview('/ai/', 'https://example.com/a b?x=1&y=2', '  preview-token  ');

    expect(mockFetch.mock.calls[0][0]).toBe(
      '/ai/url-preview?url=https%3A%2F%2Fexample.com%2Fa%20b%3Fx%3D1%26y%3D2',
    );
    expect(mockFetch.mock.calls[0][1].headers['X-AI-Token']).toBe('preview-token');
  });

  it('returns error on failure', async () => {
    mockFetch.mockResolvedValueOnce({ ok: false, status: 502, statusText: 'Bad Gateway' });

    const res = await fetchUrlPreview('/ai', 'https://example.com');

    expect(res.success).toBe(false);
    expect(res.error).toContain('502');
  });
});

describe('uploadFile', () => {
  it('uploads file for summarization by default', async () => {
    mockFetch.mockResolvedValueOnce({
      ok: true,
      json: () => Promise.resolve({ success: true, result: 'summary' }),
    });

    const file = new File(['hello'], 'note.txt', { type: 'text/plain' });
    const res = await uploadFile(
      '/ai/',
      file,
      undefined,
      undefined,
      '  file-token  ',
      '  tenant-a  ',
    );
    const request = mockFetch.mock.calls[0][1];
    const body = request.body as FormData;

    expect(mockFetch.mock.calls[0][0]).toBe('/ai/file/summarize');
    expect(request.method).toBe('POST');
    expect(request.headers['X-AI-Token']).toBe('file-token');
    expect(request.headers['X-Tenant-Id']).toBe('tenant-a');
    expect(request.headers['Content-Type']).toBeUndefined();
    expect(body.get('file')).toBe(file);
    expect(body.get('targetLang')).toBeNull();
    expect(res.result).toBe('summary');
  });

  it('uploads file for translation with target language', async () => {
    mockFetch.mockResolvedValueOnce({
      ok: true,
      json: () => Promise.resolve({ success: true, result: 'translated' }),
    });

    const file = new File(['hello'], 'note.txt', { type: 'text/plain' });
    await uploadFile('/ai', file, 'translate', 'en');
    const body = mockFetch.mock.calls[0][1].body as FormData;

    expect(mockFetch.mock.calls[0][0]).toBe('/ai/file/translate');
    expect(body.get('targetLang')).toBe('en');
  });

  it('returns error when upload fails', async () => {
    mockFetch.mockResolvedValueOnce({ ok: false, status: 413, statusText: 'Payload Too Large' });

    const file = new File(['hello'], 'note.txt', { type: 'text/plain' });
    const res = await uploadFile('/ai', file);

    expect(res.success).toBe(false);
    expect(res.error).toContain('413');
  });

  it('rejects an invalid tenant before uploading', async () => {
    const file = new File(['hello'], 'note.txt', { type: 'text/plain' });

    await expect(
      uploadFile('/ai', file, 'summarize', 'zh', undefined, 'invalid tenant'),
    ).rejects.toThrow('tenantId');
    expect(mockFetch).not.toHaveBeenCalled();
  });
});

describe('upstream discovery responses', () => {
  const target = { protocol: 'openai' as const, baseUrl: 'https://example.org' };
  it.each([
    [{ error: 'denied', errorCode: 'DENIED' }, 'denied', 'DENIED'],
    [{}, 'HTTP 403: Forbidden', undefined],
  ] as const)('preserves provider failures', async (body, error, errorCode) => {
    mockFetch.mockResolvedValueOnce({
      ok: false,
      status: 403,
      statusText: 'Forbidden',
      json: async () => body,
    });
    expect(await discoverUpstreamModels('/ai', target)).toMatchObject({
      success: false,
      models: [],
      error,
      errorCode,
    });
  });
  it('preserves upstream application errors even on HTTP 200', async () => {
    mockFetch.mockResolvedValueOnce({
      ok: true,
      json: async () => ({ success: false, error: 'offline' }),
    });
    expect(await discoverUpstreamModels('/ai', target)).toMatchObject({
      success: false,
      models: [],
      protocol: 'openai',
      error: 'offline',
    });
  });
});

describe('streamChat', () => {
  it('parses standard SSE events across chunks', async () => {
    mockFetch.mockResolvedValueOnce(streamResponse(['data: hel', 'lo\n\n', 'data: [DONE]\n\n']));

    const chunks = [];
    for await (const chunk of streamChat('/ai', { action: 'chat', text: 'hi' })) {
      chunks.push(chunk);
    }

    expect(chunks).toEqual(['hello']);
  });

  it('parses multiline SSE data events', async () => {
    mockFetch.mockResolvedValueOnce(streamResponse(['data: hello\r\ndata: world\r\n\r\n']));

    const chunks = [];
    for await (const chunk of streamChat('/ai', { action: 'chat', text: 'hi' })) {
      chunks.push(chunk);
    }

    expect(chunks).toEqual(['hello\nworld']);
  });

  it('preserves token leading spaces (server emits spec data: <token> with one separator space)', async () => {
    /* 规范后端按 SSE 标准发 `data: <token>`，冒号后补**一个**分隔空格；token 自带的前导空格会再多
     * 一个分隔空格（如 ` world` → `data:  world`）。parseSseDataEvent 只剥掉这一个
     * 分隔空格，原样保留 token 自带空格，否则相邻 token 会粘连成 `Helloworld`，并破坏
     * `<artifact id=...>` 标签与英文/代码（中文无空格故此前未暴露）。本用例锁定该规范契约。 */
    mockFetch.mockResolvedValueOnce(
      streamResponse(['data: Hello\n\ndata:  world\n\ndata: [DONE]\n\n']),
    );

    const chunks = [];
    for await (const chunk of streamChat('/ai', { action: 'chat', text: 'hi' })) {
      chunks.push(chunk);
    }

    expect(chunks).toEqual(['Hello', ' world']);
    expect(chunks.join('')).toBe('Hello world');
  });

  it.each(['', 'data: 已收到\n\n'])(
    'rejects an incomplete tail after %j without replay',
    async (prefix) => {
      mockFetch.mockResolvedValueOnce(
        streamResponse([prefix, 'data: trailing'], { 'X-Request-Id': 'req-truncated' }),
      );
      const stream = useStreamWithFallback().streamWithFallback('/ai', { text: 'hi' });
      if (prefix) await expect(stream.next()).resolves.toEqual({ done: false, value: '已收到' });
      await expect(stream.next()).rejects.toMatchObject({
        name: 'AiAssistantApiError',
        status: 200,
        errorCode: 'STREAM_INCOMPLETE',
        requestId: 'req-truncated',
      });
      expect(mockFetch).toHaveBeenCalledOnce();
      expect(wsStreamChat).not.toHaveBeenCalled();
    },
  );

  it('prevents replay when a connection breaks midway through the first data event', async () => {
    const response = streamResponse([]);
    response.body
      .getReader()
      .read.mockResolvedValueOnce({
        done: false,
        value: new TextEncoder().encode('data: partial'),
      })
      .mockRejectedValueOnce(new TypeError('connection interrupted'));
    mockFetch.mockResolvedValueOnce(response);
    const stream = useStreamWithFallback().streamWithFallback('/ai', { text: 'hi' });
    await expect(stream.next()).rejects.toMatchObject({ errorCode: 'STREAM_INCOMPLETE' });
    expect(mockFetch).toHaveBeenCalledOnce();
    expect(wsStreamChat).not.toHaveBeenCalled();
  });

  it('holds back database rows until a clean end and preserves a split CRLF', async () => {
    mockFetch.mockResolvedValueOnce(
      streamResponse([
        'data: | 金额 |\r',
        '\ndata: | --- |\r',
        '\ndata: | 503.01 |\r',
        '\n\r',
        '\n',
        'data: [DONE]',
      ]),
    );
    const chunks = [];
    for await (const part of streamChat('/ai', { action: 'chat', text: '查库：金额' }))
      chunks.push(part);
    expect(chunks).toEqual(['| 金额 |\n| --- |\n| 503.01 |']);
  });

  it.each([
    ['data: [DATABASE_PERMISSION_ERROR] access changed', 'DATABASE_PERMISSION_ERROR'],
    ['data: [DATABASE_PERMISSION_ERROR] access changed\n\n', 'DATABASE_PERMISSION_ERROR'],
    ['data: more rows', 'DATABASE_INCOMPLETE'],
  ])('never yields the first record before a failed tail %s', async (tail, code) => {
    mockFetch.mockResolvedValueOnce(
      streamResponse(['data: | 429.00 |\n\n', tail], { 'X-Request-Id': 'unit-test' }),
    );
    const stream = streamChat('/ai', { action: 'chat', text: '/db total' });
    await expect(stream.next()).rejects.toMatchObject({ errorCode: code, requestId: 'unit-test' });
  });

  it('rejects an oversized unclosed query frame', async () => {
    mockFetch.mockResolvedValueOnce(streamResponse(['data: ' + 'x'.repeat(3000001)]));
    await expect(
      streamChat('/ai', { action: 'chat', text: '/db total' }).next(),
    ).rejects.toMatchObject({ errorCode: 'DATABASE_TOO_LARGE' });
  });

  it('drops an aborted query even if the transport returns a complete result', async () => {
    const ctrl = new AbortController();
    mockFetch.mockResolvedValueOnce(streamResponse(['data: result\n\n']));
    const stream = streamChat('/ai', { action: 'chat', text: '/db total' }, undefined, ctrl.signal);
    ctrl.abort();
    await expect(stream.next()).rejects.toMatchObject({ name: 'AbortError' });
  });

  it('sends trimmed token header for streaming requests', async () => {
    mockFetch.mockResolvedValueOnce(streamResponse(['data: ok\n\n']));

    for await (const _chunk of streamChat(
      '/ai',
      { action: 'chat', text: 'hi' },
      '  stream-token  ',
    )) {
      // consume stream
    }

    expect(mockFetch.mock.calls[0][1].headers['X-AI-Token']).toBe('stream-token');
  });

  it('sends tenant header and throws structured stream errors with request id', async () => {
    mockFetch.mockResolvedValueOnce(
      streamResponse(['data: [RATE_LIMITED] provider busy\n\n'], {
        'X-Request-Id': 'req-stream-1',
      }),
    );

    let caught: unknown;
    try {
      for await (const _chunk of streamChat(
        '/ai',
        { action: 'chat', text: 'hi' },
        undefined,
        undefined,
        undefined,
        'tenant-a',
      )) {
        // consume stream
      }
    } catch (error) {
      caught = error;
    }

    expect(mockFetch.mock.calls[0][1].headers['X-Tenant-Id']).toBe('tenant-a');
    expect(caught).toMatchObject({
      name: 'AiAssistantApiError',
      errorCode: 'RATE_LIMITED',
      requestId: 'req-stream-1',
      message: 'provider busy',
    });
  });

  it.each([
    ['[VALIDATION_ERROR] invalid input', 'VALIDATION_ERROR', 'invalid input'],
    ['[TIMEOUT]', 'TIMEOUT', 'TIMEOUT'],
    ['[QUOTA_EXCEEDED] quota exhausted', 'QUOTA_EXCEEDED', 'quota exhausted'],
    ['[DATABASE_PERMISSION_ERROR] 未获得查询权限', 'DATABASE_PERMISSION_ERROR', '未获得查询权限'],
  ])('throws for a trailing %s SSE error frame', async (frame, errorCode, message) => {
    mockFetch.mockResolvedValueOnce(streamResponse(['data: ' + frame]));

    let caught: unknown;
    try {
      for await (const _chunk of streamChat('/ai', { action: 'chat', text: 'hi' })) {
        // consume stream
      }
    } catch (error) {
      caught = error;
    }

    expect(caught).toMatchObject({
      name: 'AiAssistantApiError',
      errorCode,
      message,
    });
  });

  it('reports stream runtime metadata from response headers', async () => {
    const onMeta = vi.fn();
    mockFetch.mockResolvedValueOnce(
      streamResponse(['data: ok\n\n'], {
        'X-AI-Requested-Model': 'MiniMax-M2.7',
        'X-Request-Id': 'req-meta-1',
        'X-AI-Effective-Model': 'MiniMax-M2.7',
        'X-AI-Provider': 'minimax',
        'X-AI-Fallback': 'true',
        'X-AI-Vision-Input-Count': '1',
        'X-AI-Vision-Route': 'minimax-vlm',
        'X-AI-Web-Search': 'true',
        'X-AI-Web-Search-Provider': 'Tavily',
        'X-AI-Web-Search-Fallback': 'false',
        'X-AI-Web-Search-Result-Count': '2',
        'X-AI-Web-Search-Source-Urls':
          'https%3A%2F%2Fexample.com%2Fa,https%3A%2F%2Fexample.com%2Fb%3Fx%3D1%26y%3D2',
        'X-AI-Web-Search-Failure': 'no_results',
        'X-AI-Web-Search-Duration-Ms': '321',
        'X-AI-Web-Search-Stable-Duration-Ms': '120',
        'X-AI-Web-Search-Fallback-Duration-Ms': '201',
        'X-AI-Web-Search-Source-Previews': encodeURIComponent(
          JSON.stringify([
            {
              title: 'Official docs',
              url: 'https://example.com/a',
              snippet: 'Preview summary',
              qualityScore: 0.92,
              qualityLabel: 'docs',
            },
          ]),
        ),
      }),
    );

    const chunks = [];
    for await (const chunk of streamChat(
      '/ai',
      { action: 'chat', text: 'hi' },
      undefined,
      undefined,
      onMeta,
    )) {
      chunks.push(chunk);
    }

    expect(chunks).toEqual(['ok']);
    expect(onMeta).toHaveBeenCalledWith({
      requestId: 'req-meta-1',
      requestedModel: 'MiniMax-M2.7',
      effectiveModel: 'MiniMax-M2.7',
      provider: 'minimax',
      fallback: true,
      visionInputCount: 1,
      visionRoute: 'minimax-vlm',
      webSearchEnabled: true,
      webSearchProvider: 'Tavily',
      webSearchFallback: false,
      webSearchResultCount: 2,
      webSearchSourceUrls: ['https://example.com/a', 'https://example.com/b?x=1&y=2'],
      webSearchFailureReason: 'no_results',
      webSearchDurationMs: 321,
      webSearchStableDurationMs: 120,
      webSearchFallbackDurationMs: 201,
      webSearchSourcePreviews: [
        {
          title: 'Official docs',
          url: 'https://example.com/a',
          snippet: 'Preview summary',
          qualityScore: 0.92,
          qualityLabel: 'docs',
        },
      ],
    });
  });

  it('normalizes malformed runtime metadata headers without failing the stream', async () => {
    const onMeta = vi.fn();
    mockFetch.mockResolvedValueOnce(
      streamResponse(['data: ok\n\n'], {
        'X-AI-Web-Search-Fallback': 'true',
        'X-AI-Web-Search-Duration-Ms': 'not-a-number',
        'X-AI-Web-Search-Source-Urls': 'https%3A%2F%2Fexample.com%2Fok,bad%ZZ',
        'X-AI-Web-Search-Source-Previews': encodeURIComponent(JSON.stringify({ nope: true })),
      }),
    );

    const chunks = [];
    for await (const chunk of streamChat(
      '/ai',
      { action: 'chat', text: 'hi' },
      undefined,
      undefined,
      onMeta,
    )) {
      chunks.push(chunk);
    }

    expect(chunks).toEqual(['ok']);
    expect(onMeta).toHaveBeenCalledWith({
      webSearchFallback: true,
      webSearchSourceUrls: ['https://example.com/ok', 'bad%ZZ'],
    });
  });

  it('omits web search previews when the decoded preview list is empty', async () => {
    const onMeta = vi.fn();
    mockFetch.mockResolvedValueOnce(
      streamResponse(['data: ok\n\n'], {
        'X-AI-Web-Search-Fallback': 'true',
        'X-AI-Web-Search-Source-Previews': encodeURIComponent(JSON.stringify([])),
      }),
    );

    for await (const _chunk of streamChat(
      '/ai',
      { action: 'chat', text: 'hi' },
      undefined,
      undefined,
      onMeta,
    )) {
      // consume stream
    }

    expect(onMeta).toHaveBeenCalledWith({ webSearchFallback: true });
  });

  it.each([
    ['data: provider timeout', 'provider timeout'],
    ['data: ', 'HTTP 503'],
  ])('recognizes SSE bodies on unsuccessful HTTP responses', async (body, error) => {
    mockFetch.mockResolvedValueOnce(
      new Response(body, { status: 503, headers: { 'Content-Type': 'text/event-stream' } }),
    );
    await expect(streamChat('/ai', { action: 'chat', text: 'hi' }).next()).rejects.toThrow(error);
  });

  it.each(['%ZZ', encodeURIComponent(JSON.stringify([null, {}, { url: 'https://example.org' }]))])(
    'tolerates partial or invalid search source headers',
    async (raw) => {
      const onMeta = vi.fn();
      mockFetch.mockResolvedValueOnce(
        streamResponse(['data: ok\n\n'], {
          'X-AI-Web-Search-Fallback': 'true',
          'X-AI-Web-Search-Source-Previews': raw,
        }),
      );
      const stream = streamChat(
        '/ai',
        { action: 'chat', text: 'hi' },
        undefined,
        undefined,
        onMeta,
      );
      expect(await stream.next()).toMatchObject({ value: 'ok' });
      await stream.return(undefined);
      expect(onMeta.mock.calls[0][0].webSearchSourcePreviews).toEqual(
        raw === '%ZZ' ? undefined : [expect.objectContaining({ url: 'https://example.org' })],
      );
    },
  );

  it('preserves a received chunk when the transport already closed before reader cancellation', async () => {
    const res = streamResponse(['data: ok\n\n']);
    const reader = res.body.getReader();
    reader.cancel.mockRejectedValueOnce(new Error('already closed'));
    mockFetch.mockResolvedValueOnce(res);
    const stream = streamChat('/ai', { action: 'chat', text: 'hi' });
    expect((await stream.next()).value).toBe('ok');
    expect((await stream.return(undefined)).done).toBe(true);
    expect(reader.cancel).toHaveBeenCalledOnce();
  });

  it.each([403, 429, 503])(
    'keeps HTTP %d when the error stream breaks, without replay',
    async (status) => {
      const res = new Response(null, {
        status,
        headers: { 'Content-Type': 'text/event-stream', 'X-Request-Id': 'req-failed-body' },
      });
      vi.spyOn(res, 'text').mockRejectedValueOnce(new TypeError('network interrupted'));
      mockFetch.mockResolvedValueOnce(res);
      const { streamWithFallback } = useStreamWithFallback();
      await expect(streamWithFallback('/ai', { text: 'hi' }).next()).rejects.toMatchObject({
        name: 'AiAssistantApiError',
        status,
        requestId: 'req-failed-body',
        message: expect.stringContaining('HTTP ' + status),
      });
      expect(mockFetch).toHaveBeenCalledOnce();
      expect(wsStreamChat).not.toHaveBeenCalled();
    },
  );

  it.each([
    [429, 'RATE_LIMITED', '503.01 元'],
    [503, 'LLM_ERROR', '429 人'],
    [400, 'VALIDATION_ERROR', 'input too large'],
    [400, 'INVALID_UPSTREAM_CONFIG', 'Invalid upstream base URL'],
    [403, 'SSRF_BLOCKED', 'Upstream unavailable'],
  ] as const)(
    'preserves both HTTP %d and the SSE code %s separately from the message',
    async (status, errorCode, message) => {
      mockFetch.mockResolvedValueOnce(
        new Response('data: [' + errorCode + '] ' + message + '\r\n\r\n', {
          status,
          headers: {
            'Content-Type': 'text/event-stream;charset=UTF-8',
            'X-Request-Id': 'req-frame',
          },
        }),
      );
      await expect(streamChat('/ai', { text: 'hi' }).next()).rejects.toMatchObject({
        name: 'AiAssistantApiError',
        status,
        errorCode,
        message,
        requestId: 'req-frame',
      });
    },
  );

  it.each(['text/event-stream', 'application/json'])(
    'honours cancellation while reading a failed %s response',
    async (type) => {
      const controller = new AbortController();
      const reason = new DOMException('User stopped', 'AbortError');
      const res = new Response(null, { status: 503, headers: { 'Content-Type': type } });
      vi.spyOn(res, type === 'text/event-stream' ? 'text' : 'json').mockImplementationOnce(
        async () => {
          controller.abort(reason);
          throw new TypeError('network interrupted');
        },
      );
      mockFetch.mockResolvedValueOnce(res);
      const { streamWithFallback } = useStreamWithFallback();
      await expect(
        streamWithFallback('/ai', { text: 'hi' }, undefined, controller.signal).next(),
      ).rejects.toBe(reason);
      expect(mockFetch).toHaveBeenCalledOnce();
      expect(wsStreamChat).not.toHaveBeenCalled();
    },
  );

  it('throws on failed streaming response', async () => {
    mockFetch.mockResolvedValueOnce({ ok: false, status: 503, statusText: 'Unavailable' });

    await expect(async () => {
      for await (const _chunk of streamChat('/ai', { action: 'chat', text: 'hi' })) {
        // consume stream
      }
    }).rejects.toThrow('HTTP 503');
  });

  it('throws structured details from a failed streaming response', async () => {
    mockFetch.mockResolvedValueOnce({
      ok: false,
      status: 401,
      statusText: 'Unauthorized',
      headers: { get: (name: string) => (name === 'X-Request-Id' ? 'req-stream-error' : null) },
      json: () => Promise.resolve({ error: 'token missing', errorCode: 'UNAUTHORIZED' }),
    });

    let caught: unknown;
    try {
      for await (const _chunk of streamChat('/ai', { action: 'chat', text: 'hi' })) {
        // consume stream
      }
    } catch (error) {
      caught = error;
    }

    expect(caught).toMatchObject({
      name: 'AiAssistantApiError',
      status: 401,
      errorCode: 'UNAUTHORIZED',
      requestId: 'req-stream-error',
      message: 'token missing',
    });
  });

  it('throws when response body is missing', async () => {
    mockFetch.mockResolvedValueOnce({ ok: true });

    await expect(async () => {
      for await (const _chunk of streamChat('/ai', { action: 'chat', text: 'hi' })) {
        // consume stream
      }
    }).rejects.toThrow('Stream not available');
  });

  it('attaches X-AI-Upstream-* headers for streamChat, uploadFile, and discoverUpstreamModels when relaying', async () => {
    const upstream = {
      protocol: 'anthropic' as const,
      baseUrl: 'https://api.anthropic.com',
      apiKey: 'sk-ant-relay',
      model: 'claude-sonnet-4-20250514',
    };

    mockFetch.mockResolvedValueOnce(streamResponse(['data: ok\n\n']));
    const chunks: string[] = [];
    for await (const c of streamChat(
      '/ai-assistant',
      { action: 'chat', text: 'hi' },
      'app-token',
      undefined,
      undefined,
      undefined,
      upstream,
    )) {
      chunks.push(c);
    }
    expect(chunks.join('')).toBe('ok');
    expect(mockFetch.mock.calls[0][0]).toBe('/ai-assistant/stream');
    expect(mockFetch.mock.calls[0][1].headers).toMatchObject({
      'X-AI-Token': 'app-token',
      'X-AI-Upstream-Protocol': 'anthropic',
      'X-AI-Upstream-Base-Url': 'https://api.anthropic.com',
      'X-AI-Upstream-Key': 'sk-ant-relay',
      'X-AI-Upstream-Model': 'claude-sonnet-4-20250514',
    });

    mockFetch.mockResolvedValueOnce({
      ok: true,
      json: () => Promise.resolve({ success: true, result: 'pdf answer' }),
    });
    const pdf = new File(['%PDF-1.4'], 'contract.pdf', { type: 'application/pdf' });
    const uploadRes = await uploadFile(
      '/ai-assistant',
      pdf,
      'summarize',
      'zh',
      'app-token',
      undefined,
      'Summarize payment terms',
      undefined,
      upstream,
    );
    expect(uploadRes.success).toBe(true);
    expect(mockFetch.mock.calls[1][0]).toBe('/ai-assistant/file/summarize');
    expect(mockFetch.mock.calls[1][1].headers).toMatchObject({
      'X-AI-Token': 'app-token',
      'X-AI-Upstream-Protocol': 'anthropic',
      'X-AI-Upstream-Base-Url': 'https://api.anthropic.com',
      'X-AI-Upstream-Key': 'sk-ant-relay',
      'X-AI-Upstream-Model': 'claude-sonnet-4-20250514',
    });

    mockFetch.mockResolvedValueOnce({
      ok: true,
      json: () =>
        Promise.resolve({
          success: true,
          protocol: 'anthropic',
          models: ['claude-sonnet-4-20250514'],
        }),
    });
    const disc = await discoverUpstreamModels('/ai-assistant', upstream, 'app-token');
    expect(disc.success).toBe(true);
    expect(disc.models).toEqual(['claude-sonnet-4-20250514']);
    expect(mockFetch.mock.calls[2][0]).toBe('/ai-assistant/models/discover');
  });
});

function streamResponse(chunks: string[], headers: Record<string, string> = {}) {
  const encoder = new TextEncoder();
  let index = 0;
  const reader = {
    read: vi.fn(() => {
      if (index >= chunks.length) {
        return Promise.resolve({ done: true, value: undefined });
      }
      return Promise.resolve({ done: false, value: encoder.encode(chunks[index++]) });
    }),
    cancel: vi.fn(() => Promise.resolve()),
  };
  return {
    ok: true,
    headers: {
      get: (name: string) => headers[name] ?? headers[name.toLowerCase()] ?? null,
    },
    body: {
      getReader: () => reader,
    },
  };
}
