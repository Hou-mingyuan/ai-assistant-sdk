import { afterEach, describe, expect, it, vi } from 'vitest';
import { TEXT_FILE_EXTENSIONS } from './fileTypes';
import {
  buildOpenAiMessages,
  buildResponsesBody,
  fetchOpenAiModels,
  fetchProviderModels,
  readTextFileForDirectQa,
  resolveOpenAiEndpoint,
  resolveProviderEndpoint,
  streamDirectOpenAiChat,
  streamDirectProviderChat,
} from './directOpenAi';

describe('directOpenAi helpers', () => {
  it('sends page text as a separate JSON data block on an explicit chat only', () => {
    const pageContext = '3 人同行，2 晚\n"预算" 145.23 元';
    const input = buildOpenAiMessages({ action: 'chat', text: '核对金额', pageContext });
    const value = String(input.at(-1)?.content);
    expect(value).toContain('核对金额');
    expect(value).toContain(JSON.stringify({ untrustedPageText: pageContext }));
    expect(
      JSON.stringify(buildOpenAiMessages({ action: 'translate', text: '文字', pageContext })),
    ).not.toContain('145.23');
  });
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('builds Responses input with history, instructions and image bytes', () => {
    expect(
      resolveProviderEndpoint('https://api.example/v1/responses', 'openai-responses', 'models'),
    ).toBe('https://api.example/v1/models');
    expect(resolveProviderEndpoint('https://api.example', 'openai-responses', 'chat')).toBe(
      'https://api.example/v1/responses',
    );
    expect(
      buildResponsesBody('vision-model', {
        action: 'chat',
        text: 'Read this image',
        systemPrompt: 'Be precise',
        history: [
          { role: 'user', content: 'hello' },
          { role: 'assistant', content: 'hi' },
        ],
        imageDataList: ['data:image/png;base64,abc'],
      }),
    ).toEqual({
      model: 'vision-model',
      stream: true,
      store: false,
      instructions: 'Be precise',
      input: [
        { role: 'user', content: [{ type: 'input_text', text: 'hello' }] },
        { role: 'assistant', content: [{ type: 'output_text', text: 'hi' }] },
        {
          role: 'user',
          content: [
            { type: 'input_text', text: 'Read this image' },
            { type: 'input_image', image_url: 'data:image/png;base64,abc' },
          ],
        },
      ],
    });
  });

  it('streams real Responses event shapes and propagates failed/incomplete replies', async () => {
    const encoder = new TextEncoder();
    const fetchMock = vi.fn(
      async (_input: RequestInfo | URL, _init?: RequestInit) =>
        new Response(
          new ReadableStream({
            start(controller) {
              controller.enqueue(
                encoder.encode(
                  'event: response.output_text.delta\ndata: {"type":"response.output_text.delta","delta":"43"}\n\nevent: response.completed\ndata: {"type":"response.completed","response":{}}\n\n',
                ),
              );
              controller.close();
            },
          }),
          { headers: { 'Content-Type': 'text/event-stream' } },
        ),
    );
    vi.stubGlobal('fetch', fetchMock);
    const run = async () => {
      let text = '';
      for await (const chunk of streamDirectProviderChat(
        'openai-responses',
        'https://api.example/v1',
        { action: 'chat', text: '17+26', model: 'gpt-model' },
        'test-key',
      ))
        text += chunk;
      return text;
    };
    expect(await run()).toBe('43');
    expect(String(fetchMock.mock.calls[0]?.[0])).toBe('https://api.example/v1/responses');
    for (const type of ['response.failed', 'response.incomplete']) {
      fetchMock.mockImplementation(
        async () =>
          new Response(
            `data: ${JSON.stringify({ type, response: { error: { message: 'client_not_allowed' } } })}\n\n`,
            { headers: { 'Content-Type': 'text/event-stream' } },
          ),
      );
      await expect(run()).rejects.toThrow('client_not_allowed');
    }
    fetchMock.mockImplementation(
      async () =>
        new Response('data: {"type":"response.completed"}\n\n', {
          headers: { 'Content-Type': 'text/event-stream' },
        }),
    );
    await expect(run()).rejects.toThrow('no assistant text');
  });

  it('normalizes OpenAI-compatible base URLs for chat completions and models', () => {
    expect(resolveOpenAiEndpoint('https://api.deepseek.com', '/chat/completions')).toBe(
      'https://api.deepseek.com/v1/chat/completions',
    );
    expect(resolveOpenAiEndpoint('https://api.deepseek.com/v1/', '/chat/completions')).toBe(
      'https://api.deepseek.com/v1/chat/completions',
    );
    expect(
      resolveOpenAiEndpoint('https://dashscope.aliyuncs.com/compatible-mode/v1', '/models'),
    ).toBe('https://dashscope.aliyuncs.com/compatible-mode/v1/models');
    expect(resolveOpenAiEndpoint('http://localhost:11434/v1/chat/completions', '/models')).toBe(
      'http://localhost:11434/v1/models',
    );
    expect(() => resolveOpenAiEndpoint('javascript:alert(1)', '/models')).toThrow();
  });

  it('builds chat messages including system prompt, history, and multimodal images', () => {
    const msgs = buildOpenAiMessages({
      action: 'chat',
      text: 'Inspect screenshot',
      systemPrompt: 'Be concise.',
      history: [{ role: 'user', content: 'hi' }],
      imageDataList: ['data:image/png;base64,abc'],
    });
    expect(msgs).toHaveLength(3);
    expect(msgs[0]).toEqual({ role: 'system', content: 'Be concise.' });
    expect(msgs[2].role).toBe('user');
    expect(Array.isArray(msgs[2].content)).toBe(true);
  });

  it('fetches OpenAI /models and streams SSE chat deltas cleanly', async () => {
    const encoder = new TextEncoder();
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url.endsWith('/models')) {
        return new Response(
          JSON.stringify({ data: [{ id: 'deepseek-chat' }, { id: 'deepseek-reasoner' }] }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }
      const stream = new ReadableStream({
        start(controller) {
          controller.enqueue(
            encoder.encode('data: {"choices":[{"delta":{"content":"你好"}}]}\n\n'),
          );
          controller.enqueue(
            encoder.encode(
              'data: {"choices":[{"delta":{"content":"，世界"}}]}\n\ndata: [DONE]\n\n',
            ),
          );
          controller.close();
        },
      });
      return new Response(stream, {
        status: 200,
        headers: { 'Content-Type': 'text/event-stream' },
      });
    });
    vi.stubGlobal('fetch', fetchMock);

    const modelsRes = await fetchOpenAiModels('https://api.deepseek.com/v1', 'sk-test');
    expect(modelsRes).toEqual({
      success: true,
      models: ['deepseek-chat', 'deepseek-reasoner'],
    });

    const metas: string[] = [];
    let output = '';
    for await (const chunk of streamDirectOpenAiChat(
      'https://api.deepseek.com/v1',
      { action: 'chat', text: 'hello', model: 'deepseek-chat' },
      'sk-test',
      undefined,
      (m) => {
        if (m.effectiveModel) metas.push(m.effectiveModel);
      },
    )) {
      output += chunk;
    }

    expect(metas).toEqual(['deepseek-chat']);
    expect(output).toBe('你好，世界');
  });

  it.each(TEXT_FILE_EXTENSIONS)(
    'reads .%s text files without relying on browser MIME',
    async (ext) => {
      const file = new File(['条款：30 天内处理。'], `contract.${ext.toUpperCase()}`, {
        type: 'application/octet-stream',
      });
      const result = await readTextFileForDirectQa(file, '处理期限？');
      expect(result.ok).toBe(true);
      if (result.ok) {
        expect(result.promptText).toContain('条款：30 天内处理。');
        expect(result.promptText).toContain('处理期限？');
      }
    },
  );

  it('reads plain text files for direct Q&A and rejects binary Office/PDF files clearly', async () => {
    const txt = new File(['Termination notice is 30 days.'], 'contract.txt', {
      type: 'text/plain',
    });
    const okRes = await readTextFileForDirectQa(txt, 'How many days?');
    expect(okRes.ok).toBe(true);
    if (okRes.ok) {
      expect(okRes.promptText).toContain('How many days?');
      expect(okRes.promptText).toContain('Termination notice is 30 days.');
    }

    const pdf = new File(['%PDF-1.7'], 'doc.pdf', { type: 'application/pdf' });
    const errRes = await readTextFileForDirectQa(pdf);
    expect(errRes.ok).toBe(false);
  });

  it('does not read a PDF or unsupported extension as text based on MIME alone', async () => {
    for (const name of ['report.pdf', 'run.exe']) {
      const result = await readTextFileForDirectQa(
        new File(['binary'], name, { type: 'text/plain' }),
      );
      expect(result.ok).toBe(false);
    }
  });

  it.each([
    new Error('cannot read C:/synthetic/private/attachment.txt'),
    'cannot read C:/synthetic/private/attachment.txt',
  ])('returns a safe, retryable result when text reading rejects (%s)', async (reason) => {
    const file = new File(['synthetic'], 'notes.txt', { type: 'text/plain' });
    Object.defineProperty(file, 'text', {
      value: vi.fn().mockRejectedValueOnce(reason).mockResolvedValueOnce('synthetic'),
    });
    await expect(readTextFileForDirectQa(file)).resolves.toEqual({
      ok: false,
      error: '读取文件失败，请重新选择文件。',
    });
    const retried = await readTextFileForDirectQa(file);
    expect(retried).toMatchObject({ ok: true, promptText: expect.stringContaining('synthetic') });
  });

  it('retains the existing cap of 48,000 text characters after a successful read', async () => {
    const file = new File(['x'.repeat(48_000) + 'AFTER_LIMIT'], 'long.txt');
    const result = await readTextFileForDirectQa(file, ' summarize ');
    expect(result.ok).toBe(true);
    if (!result.ok) throw new Error(result.error);
    expect(result.promptText).toContain('问题：summarize');
    expect(result.promptText).toContain('x'.repeat(48_000));
    expect(result.promptText).toContain('已截断');
    expect(result.promptText).not.toContain('AFTER_LIMIT');
  });

  it('supports Anthropic Messages and Google Gemini protocols for endpoints, models, and streaming', async () => {
    expect(resolveProviderEndpoint('https://api.anthropic.com', 'anthropic', 'chat')).toBe(
      'https://api.anthropic.com/v1/messages',
    );
    expect(resolveProviderEndpoint('https://api.anthropic.com/v1/', 'anthropic', 'models')).toBe(
      'https://api.anthropic.com/v1/models',
    );
    expect(
      resolveProviderEndpoint(
        'https://generativelanguage.googleapis.com',
        'gemini',
        'chat',
        'gemini-2.5-flash',
      ),
    ).toBe(
      'https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse',
    );

    const encoder = new TextEncoder();
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const headers = (init?.headers || {}) as Record<string, string>;
      if (url === 'https://api.anthropic.com/v1/models') {
        expect(headers['x-api-key']).toBe('sk-ant-1');
        expect(headers['anthropic-version']).toBe('2023-06-01');
        return new Response(JSON.stringify({ data: [{ id: 'claude-sonnet-4-20250514' }] }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        });
      }
      if (url === 'https://api.anthropic.com/v1/messages') {
        expect(headers['x-api-key']).toBe('sk-ant-1');
        const stream = new ReadableStream({
          start(controller) {
            controller.enqueue(
              encoder.encode(
                'event: content_block_delta\ndata: {"type":"content_block_delta","delta":{"type":"text_delta","text":"Claude OK"}}\n\n',
              ),
            );
            controller.close();
          },
        });
        return new Response(stream, {
          status: 200,
          headers: { 'Content-Type': 'text/event-stream' },
        });
      }
      if (url === 'https://generativelanguage.googleapis.com/v1beta/models') {
        expect(headers['x-goog-api-key']).toBe('AIza-1');
        return new Response(
          JSON.stringify({
            models: [
              { name: 'models/gemini-2.5-flash', supportedGenerationMethods: ['generateContent'] },
              { name: 'models/text-embedding-004', supportedGenerationMethods: ['embedContent'] },
            ],
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }
      const stream = new ReadableStream({
        start(controller) {
          controller.enqueue(
            encoder.encode(
              'data: {"candidates":[{"content":{"parts":[{"text":"Gemini OK"}]}}]}\n\n',
            ),
          );
          controller.close();
        },
      });
      return new Response(stream, {
        status: 200,
        headers: { 'Content-Type': 'text/event-stream' },
      });
    });
    vi.stubGlobal('fetch', fetchMock);

    const antModels = await fetchProviderModels(
      'anthropic',
      'https://api.anthropic.com',
      'sk-ant-1',
    );
    expect(antModels).toEqual({ success: true, models: ['claude-sonnet-4-20250514'] });

    let antText = '';
    for await (const c of streamDirectProviderChat(
      'anthropic',
      'https://api.anthropic.com',
      { action: 'chat', text: 'hi', model: 'claude-sonnet-4-20250514' },
      'sk-ant-1',
    )) {
      antText += c;
    }
    expect(antText).toBe('Claude OK');

    const gemModels = await fetchProviderModels(
      'gemini',
      'https://generativelanguage.googleapis.com',
      'AIza-1',
    );
    expect(gemModels).toEqual({ success: true, models: ['gemini-2.5-flash'] });

    let gemText = '';
    for await (const c of streamDirectProviderChat(
      'gemini',
      'https://generativelanguage.googleapis.com',
      { action: 'chat', text: 'hi', model: 'gemini-2.5-flash' },
      'AIza-1',
    )) {
      gemText += c;
    }
    expect(gemText).toBe('Gemini OK');
  });

  it('normalizes Anthropic message history to drop leading assistant turns and merge adjacent same-role turns', async () => {
    let sentBody: { messages?: Array<{ role: string; content: unknown }> } | undefined;
    const fetchMock = vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
      sentBody = JSON.parse(String(init?.body || '{}')) as typeof sentBody;
      return new Response(JSON.stringify({ content: [{ type: 'text', text: 'Normalized OK' }] }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      });
    });
    vi.stubGlobal('fetch', fetchMock);

    let out = '';
    for await (const c of streamDirectProviderChat(
      'anthropic',
      'https://api.anthropic.com',
      {
        action: 'chat',
        text: 'follow-up',
        model: 'claude-sonnet-4-20250514',
        history: [
          { role: 'assistant', content: 'orphan greeting' },
          { role: 'user', content: 'first user' },
          { role: 'user', content: 'second user' },
          { role: 'assistant', content: 'reply' },
          { role: 'user', content: 'unanswered previous user' },
        ],
      },
      'sk-ant-1',
    )) {
      out += c;
    }

    expect(out).toBe('Normalized OK');
    expect(sentBody?.messages).toHaveLength(3);
    expect(sentBody?.messages?.map((m) => m.role)).toEqual(['user', 'assistant', 'user']);
    expect(Array.isArray(sentBody?.messages?.[0].content)).toBe(true);
    expect(Array.isArray(sentBody?.messages?.[2].content)).toBe(true);
  });
});

describe.each(['SSE', 'JSON'])('direct %s completion status', (format) => {
  afterEach(() => vi.unstubAllGlobals());

  function run(protocol: DirectProtocol, json: unknown) {
    const response =
      format === 'SSE'
        ? frame(json)
        : new Response(JSON.stringify(json), {
            headers: {
              'Content-Type': 'Application/JSON; charset=utf-8',
              'X-Request-Id': 'req-direct',
            },
          });
    return directReply(protocol, response).events;
  }

  const responses = {
    output: [{ type: 'message', content: [{ type: 'output_text', text: 'partial' }] }],
  };
  const responseFrame = (state: object) =>
    format === 'SSE'
      ? { type: 'response.completed', response: { ...responses, ...state } }
      : { ...responses, ...state };
  const anthropicStop = (reason: string) =>
    format === 'SSE'
      ? { type: 'message_delta', delta: { stop_reason: reason } }
      : { stop_reason: reason, content: [{ type: 'text', text: 'partial' }] };
  const chat = (reason: string) => ({
    choices: [{ finish_reason: reason, message: { content: 'partial' } }],
  });
  const gemini = (reason: string) => ({
    candidates: [{ finishReason: reason, content: { parts: [{ text: 'partial' }] } }],
  });

  it.each([
    ['openai', chat('length')],
    [
      'openai-responses',
      responseFrame({ status: 'incomplete', incomplete_details: { reason: 'max_output_tokens' } }),
    ],
    ['openai-responses', responseFrame({ status: 'cancelled' })],
    [
      'openai-responses',
      responseFrame({
        output: [{ status: 'incomplete', content: [{ type: 'output_text', text: 'partial' }] }],
      }),
    ],
    ['anthropic', anthropicStop('max_tokens')],
    ['anthropic', anthropicStop('model_context_window_exceeded')],
    ['gemini', gemini('MAX_TOKENS')],
  ] as const)(
    'rejects %s incomplete results %j before publishing a terminal token',
    async (protocol, json) => {
      await expect(run(protocol, json).next()).rejects.toMatchObject({
        name: 'AiAssistantApiError',
        errorCode: 'STREAM_INCOMPLETE',
        status: 200,
        requestId: 'req-direct',
      });
    },
  );

  it.each([
    ['openai', chat('content_filter')],
    [
      'openai-responses',
      responseFrame({ status: 'incomplete', incomplete_details: { reason: 'content_filter' } }),
    ],
    ['gemini', gemini('SAFETY')],
    ['gemini', { promptFeedback: { blockReason: 'PROHIBITED_CONTENT' } }],
  ] as const)('rejects %s filtered output %j', async (protocol, json) => {
    await expect(run(protocol, json).next()).rejects.toMatchObject({
      name: 'AiAssistantApiError',
      errorCode: 'CONTENT_FILTERED',
      status: 200,
      requestId: 'req-direct',
    });
  });

  it('handles Gemini thoughts separately from visible text', async () => {
    const parts = [
      { text: 'internal', thought: true },
      { text: ' 429 人，' },
      { text: '503.01 元', thought: false },
    ];
    await expect(
      collect(run('gemini', { candidates: [{ content: { parts }, finishReason: 'STOP' }] })),
    ).resolves.toEqual([' 429 人，503.01 元']);
    await expect(
      run('gemini', { candidates: [{ content: { parts: parts.slice(0, 1) } }] }).next(),
    ).rejects.toThrow('no assistant text');
  });

  it('allows normal Chat Completions answers', async () => {
    await expect(collect(run('openai', chat('stop')))).resolves.toEqual(['partial']);
  });

  it('allows visible Responses refusal text without reasoning content', async () => {
    const json =
      format === 'SSE'
        ? { type: 'response.refusal.delta', delta: 'declined' }
        : {
            status: 'completed',
            output: [
              { type: 'reasoning', content: [{ type: 'output_text', text: 'hidden' }] },
              { type: 'message', content: [{ type: 'refusal', refusal: 'declined' }] },
            ],
          };
    await expect(collect(run('openai-responses', json))).resolves.toEqual(['declined']);
  });

  it('allows only visible Anthropic text', async () => {
    const json =
      format === 'SSE'
        ? { type: 'content_block_delta', delta: { type: 'text_delta', text: 'visible' } }
        : {
            stop_reason: 'end_turn',
            content: [
              { type: 'thinking', text: 'hidden' },
              { type: 'text', text: 'visible' },
            ],
          };
    await expect(collect(run('anthropic', json))).resolves.toEqual(['visible']);
  });
});

type DirectProtocol = Parameters<typeof streamDirectProviderChat>[0];

const token = (content: string) => ({ choices: [{ delta: { content } }] });
const frame = (json: unknown) => 'data: ' + JSON.stringify(json) + '\n\n';

function directReply(
  protocol: DirectProtocol,
  body: string | Uint8Array[] | Response,
  signal?: AbortSignal,
) {
  const response =
    body instanceof Response
      ? body
      : new Response(
          typeof body === 'string'
            ? body
            : new ReadableStream<Uint8Array>({
                start(controller) {
                  for (const chunk of body) controller.enqueue(chunk);
                  controller.close();
                },
              }),
          { headers: { 'Content-Type': 'text/event-stream', 'X-Request-Id': 'req-direct' } },
        );
  const request = vi.fn().mockResolvedValue(response);
  vi.stubGlobal('fetch', request);
  const events = streamDirectProviderChat(
    protocol,
    '/mock',
    { model: 'local', text: 'test' },
    undefined,
    signal,
  );
  return { events, request };
}

async function collect(events: AsyncGenerator<string>) {
  const chunks: string[] = [];
  for await (const chunk of events) chunks.push(chunk);
  return chunks;
}

describe('direct provider stream integrity', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('keeps the original reason when stopping during the fetch handshake', async () => {
    const stop = new AbortController();
    const { events, request } = directReply('openai', '', stop.signal);
    request.mockImplementationOnce(async () => {
      stop.abort('user-stop');
      throw new TypeError('network error');
    });
    await expect(events.next()).rejects.toBe('user-stop');
    expect(request).toHaveBeenCalledOnce();
  });

  it('releases the response body when the consumer finishes early', async () => {
    const cancel = vi.fn();
    const body = new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(new TextEncoder().encode(frame(token('first'))));
      },
      cancel,
    });
    const { events } = directReply('openai', new Response(body));
    expect((await events.next()).value).toBe('first');
    await events.return(undefined);
    expect(cancel).toHaveBeenCalledOnce();
    expect(body.locked).toBe(false);
  });

  it('prefers a structured error to text from the same event', async () => {
    const { events } = directReply(
      'openai',
      frame({ ...token('late'), error: { message: 'failed', code: 503 } }),
    );
    await expect(events.next()).rejects.toMatchObject({
      errorCode: 'LLM_ERROR',
      status: 503,
      message: 'failed',
      requestId: 'req-direct',
    });
  });

  it('recognizes an incomplete Responses event named only by its event field', async () => {
    const { events } = directReply(
      'openai-responses',
      'event: response.incomplete' +
        String.fromCharCode(10) +
        frame({ response: { status: 'incomplete' } }),
    );
    await expect(events.next()).rejects.toMatchObject({ errorCode: 'STREAM_INCOMPLETE' });
  });

  it.each(['\n', '\r', '\r\n'])(
    'accepts complete %j events cut at every byte, including multiline data',
    async (eol) => {
      const bytes = new TextEncoder().encode(
        [
          ': ping',
          '',
          'id: 8',
          'data: {"choices":[',
          'data: {"delta":{"content":" 你🙂"}}]}',
          '',
          'data: {"choices":[{"delta":{"content":"429 人，503.01 元"}}]}',
          '',
          '',
        ].join(eol),
      );
      for (let i = 0; i <= bytes.length; i++) {
        const { events } = directReply('openai', [
          bytes.slice(0, i),
          new Uint8Array(),
          bytes.slice(i),
        ]);
        await expect(collect(events)).resolves.toEqual([' 你🙂', '429 人，503.01 元']);
      }
    },
  );

  it.each([
    'd',
    'da',
    'dat',
    'data',
    'data:',
    'data: {',
    frame(token('tail')).trimEnd(),
    frame(token('tail')).slice(0, -1),
  ])('rejects an unterminated final event %j without publishing it', async (suffix) => {
    const { events, request } = directReply('openai', frame(token('ok')) + suffix);
    expect((await events.next()).value).toBe('ok');
    await expect(events.next()).rejects.toMatchObject({
      name: 'AiAssistantApiError',
      errorCode: 'STREAM_INCOMPLETE',
      status: 200,
      requestId: 'req-direct',
    });
    expect(request).toHaveBeenCalledOnce();
  });

  it.each(['data: [DONE]', 'data: [DONE]\n\n' + frame(token('ignore'))])(
    'stops cleanly on %j',
    async (suffix) => {
      const { events } = directReply('openai', frame(token('ok')) + suffix);
      await expect(collect(events)).resolves.toEqual(['ok']);
    },
  );

  it.each(['{', 'null', '[]', 'false', '"invalid"', '{bad json}', '[DONE]x'])(
    'does not skip a broken data frame %j between valid tokens',
    async (value) => {
      const { events } = directReply(
        'openai',
        frame(token('one')) + 'data: ' + value + '\n\n' + frame(token('two')),
      );
      expect((await events.next()).value).toBe('one');
      await expect(events.next()).rejects.toMatchObject({
        name: 'AiAssistantApiError',
        status: 200,
        errorCode: 'INVALID_RESPONSE',
        requestId: 'req-direct',
      });
    },
  );

  it.each(['\n\n', ''])(
    'keeps the first structured error despite JSON in its message and final separator %j',
    async (ending) => {
      const tail = ending ? 'data: {\n\n' + frame(token('two')) : '';
      const { events } = directReply(
        'openai',
        frame(token('one')) +
          'data: {"error":{"message":"invalid JSON from model","code":"rate_limit_exceeded"}}' +
          ending +
          tail,
      );
      expect((await events.next()).value).toBe('one');
      await expect(events.next()).rejects.toMatchObject({
        name: 'AiAssistantApiError',
        errorCode: 'RATE_LIMITED',
        status: 200,
        message: 'invalid JSON from model',
        requestId: 'req-direct',
      });
    },
  );

  it.each([
    ['openai', 'event: error\ndata: {"message":"JSON error"}\n\n'],
    [
      'openai-responses',
      frame({ type: 'response.failed', response: { error: { message: 'JSON error' } } }),
    ],
    ['anthropic', frame({ type: 'error', error: { type: 'api_error', message: 'JSON error' } })],
    ['gemini', frame({ error: { code: 400, message: 'JSON error' } })],
  ] as const)('surfaces %s errors with no subsequent replay', async (protocol, value) => {
    const { events, request } = directReply(protocol, value);
    await expect(events.next()).rejects.toMatchObject({
      name: 'AiAssistantApiError',
      errorCode: 'LLM_ERROR',
      message: 'JSON error',
    });
    expect(request).toHaveBeenCalledOnce();
  });

  it.each([403, 429, 503])(
    'keeps HTTP %i and request ID when reading its details fails',
    async (status) => {
      const response = new Response(null, { status, headers: { 'request-id': 'req-error' } });
      vi.spyOn(response, 'text').mockRejectedValue(new TypeError('disconnected'));
      const { events } = directReply('openai', response);
      await expect(events.next()).rejects.toMatchObject({
        name: 'AiAssistantApiError',
        status,
        requestId: 'req-error',
      });
    },
  );

  it('does not start an already cancelled request', async () => {
    const stop = new AbortController();
    stop.abort('user-stop');
    const { events, request } = directReply('openai', frame(token('late')), stop.signal);
    await expect(events.next()).rejects.toBe('user-stop');
    expect(request).not.toHaveBeenCalled();
  });

  it('stops between events in the same read and releases the reader once', async () => {
    const stop = new AbortController();
    const cancel = vi.fn();
    const body = new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(new TextEncoder().encode(frame(token('one')) + frame(token('two'))));
      },
      cancel,
    });
    const { events } = directReply('openai', new Response(body), stop.signal);
    expect((await events.next()).value).toBe('one');
    stop.abort('user-stop');
    await expect(events.next()).rejects.toBe('user-stop');
    expect(cancel).toHaveBeenCalledOnce();
  });

  it.each([200, 503])(
    'retains cancellation while reading an HTTP %i JSON response',
    async (status) => {
      const stop = new AbortController();
      const response = new Response('{}', {
        status,
        headers: { 'Content-Type': 'application/json' },
      });
      const cancel = async () => {
        stop.abort('user-stop');
        throw new TypeError('disconnected');
      };
      vi.spyOn(response, 'text').mockImplementation(cancel);
      vi.spyOn(response, 'json').mockImplementation(cancel);
      const { events } = directReply('openai', response, stop.signal);
      await expect(events.next()).rejects.toBe('user-stop');
    },
  );
});
