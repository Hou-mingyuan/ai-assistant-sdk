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
