import { computed, ref } from 'vue';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AiAssistantApiError } from '../utils/apiErrors';
import { useSendStream, type UseSendStreamDeps } from './useSendStream';
import type { Message } from '../types/message';
import type { ChatPayload } from '../utils/api';
import { getMessages } from '../utils/i18n';
import { useMultiSession } from './useMultiSession';

function setup() {
  const messages = ref<Message[]>([]);
  const input = ref('分析这个内容');
  const images = ref<string[]>(['data:image/png;base64,original']);
  const thumbs = ref<string[]>(['data:image/png;base64,thumbnail']);
  const requests: ChatPayload[] = [];
  const signals: (AbortSignal | undefined)[] = [];
  let fail = false;
  let response: string | undefined;
  let failAfterResponse = false;
  let waitForResponse: Promise<void> | undefined;
  const databaseScope = ref(0);
  const sessions = useMultiSession('stream-replay-test', () => false);
  sessions.sessions.value[0].id = sessions.activeSessionId.value = 'session';
  let controller: AbortController | null = null;
  const deps: UseSendStreamDeps = {
    messages,
    input,
    loading: ref(false),
    sessionTitle: ref(''),
    activeSessionId: sessions.activeSessionId,
    sessionMemory: sessions,
    getDatabaseScope: () => databaseScope.value,
    mode: ref('chat'),
    targetLang: ref('zh'),
    chatSystemPrompt: ref(''),
    selectedChatModel: ref('vision-model'),
    modelChoices: ref(['vision-model']),
    pendingImageDataList: images,
    pendingImageThumbs: thumbs,
    options: { baseUrl: '/ai-assistant' },
    t: computed(() => getMessages('zh')),
    streamWithFallback: async function* (_url, payload, _token, signal) {
      signals.push(signal);
      requests.push(JSON.parse(JSON.stringify(payload)));
      if (fail) throw new Error('test network failure');
      if (waitForResponse) await waitForResponse;
      yield response ?? '```js\n' + 'console.log("preserve code");\n'.repeat(30) + '```';
      if (failAfterResponse) throw new Error('synthetic interruption after streaming');
    },
    clearPendingImage: () => {
      images.value = [];
      thumbs.value = [];
    },
    fetchUrlPreview: vi.fn(),
    extractHttpUrls: () => [],
    isProbablyDirectImageUrl: () => false,
    firstNonImageHttpUrl: () => undefined,
    preferHttpsImageUrlWhenPageIsSecure: (u) => u,
    scrollToBottom: vi.fn(),
    trimMessagesForMemoryCap: vi.fn(),
    clearRenderCache: vi.fn(),
    reportAssistantError: vi.fn(),
    updateActiveSessionTitle: vi.fn(),
    emitSend: vi.fn(),
    emitResponse: vi.fn(),
    emitError: vi.fn(),
    getStreamAbortController: () => controller,
    setStreamAbortController: (next) => {
      controller = next;
    },
    getStreamStoppedByUser: () => false,
    setStreamStoppedByUser: vi.fn(),
  };
  return {
    ...useSendStream(deps),
    deps,
    sessions,
    withoutImages: () => {
      images.value = [];
      thumbs.value = [];
    },
    messages,
    input,
    databaseScope,
    activeSessionId: deps.activeSessionId,
    waitForResponse: (gate: Promise<void>) => {
      waitForResponse = gate;
    },
    images,
    requests,
    signals,
    setPartialFailure: (value: boolean) => {
      failAfterResponse = value;
    },
    setResponse: (value: string) => {
      response = value;
    },
    setFail: (value: boolean) => {
      fail = value;
    },
  };
}

describe('streamed text and service failures', () => {
  afterEach(() => vi.restoreAllMocks());

  it.each([
    '共 429 人，合计 503.01 元。',
    'HTTP 429 too many requests',
    'WebSocket 的连接和 rate limit 分开设置。',
    'Connection failed means the attempt did not succeed.',
    'AbortError 是什么？这里是一个例子。',
    '> ✅ 已核对 429 人，合计 503.01 元。',
    '> ✓ Connection failed means the attempt did not succeed.',
  ])('preserves the reply in the bubble, response and next turn: %s', async (answer) => {
    const h = setup();
    h.withoutImages();
    h.input.value = '请核对数字和术语';
    h.setResponse(answer);
    await h.send();
    expect(h.messages.value[1]?.content).toBe(answer);
    expect(h.deps.emitResponse).toHaveBeenCalledExactlyOnceWith(answer);
    expect(h.deps.emitError).not.toHaveBeenCalled();
    h.input.value = '继续';
    await h.send();
    expect(h.requests[1]?.history).toEqual([
      { role: 'user', content: '请核对数字和术语' },
      { role: 'assistant', content: answer },
    ]);
  });

  it.each([
    [429, undefined, 'serviceBusyError'],
    [503, undefined, 'serviceUnavailableError'],
    [200, 'RATE_LIMITED', 'serviceBusyError'],
  ] as const)('uses status %i and code %s before the error body', async (status, code, key) => {
    const h = setup();
    h.deps.streamWithFallback = () => {
      throw new AiAssistantApiError('internal abort log: 429 and 503', status, code);
    };
    await h.send();
    expect(h.messages.value[1]?.content).toBe('错误: ' + getMessages('zh')[key]);
    expect(h.deps.emitError).toHaveBeenCalledExactlyOnceWith(getMessages('zh')[key]);
    expect(h.deps.emitResponse).not.toHaveBeenCalled();
  });

  it('keeps an interrupted answer separate from a later manual retry and ordinary history', async () => {
    const h = setup();
    h.withoutImages();
    h.setResponse('已核实 503.01 元');
    h.setPartialFailure(true);
    await h.send();
    expect(h.messages.value[1]).toMatchObject({
      content: '已核实 503.01 元',
      meta: { replyStatus: 'interrupted' },
    });
    expect(h.messages.value[1]?.meta?.answerChars).toBeUndefined();
    expect(h.deps.emitResponse).not.toHaveBeenCalled();
    expect(h.requests).toHaveLength(1);
    h.setPartialFailure(false);
    h.setResponse('完整答复');
    h.input.value = '独立的下一问';
    await h.send();
    expect(h.requests).toHaveLength(2);
    expect(h.requests[0].sessionId).toBe('session');
    expect(h.requests[1].text).toBe('独立的下一问');
    expect(h.requests[1]).not.toHaveProperty('history');
    expect(h.requests[1]).not.toHaveProperty('sessionId');
    h.input.value = '还有一份草稿';
    await h.resend(0);
    expect(h.requests).toHaveLength(3);
    expect(h.requests[2].history).toEqual([]);
    expect(h.requests[2]).not.toHaveProperty('sessionId');
    expect(h.input.value).toBe('还有一份草稿');
    expect(h.messages.value).toHaveLength(2);
    expect(h.messages.value[1]).toMatchObject({
      content: '完整答复',
      meta: { replyStatus: 'complete' },
    });
  });

  it('isolates a corrected conversation from the original server memory and keeps the new text', async () => {
    const h = setup();
    h.withoutImages();
    h.setResponse('旧答案');
    await h.send();
    h.setResponse('更正后 2 人');
    await h.resend(0);
    h.input.value = '那餐补呢';
    await h.send();
    expect(h.requests).toHaveLength(3);
    expect(h.requests[0].sessionId).toBe('session');
    expect(h.requests[1]).not.toHaveProperty('sessionId');
    expect(h.requests[2]).not.toHaveProperty('sessionId');
    expect(h.requests[2].history).toEqual([
      { role: 'user', content: '分析这个内容' },
      { role: 'assistant', content: '更正后 2 人' },
    ]);
    const fresh = h.sessions.createSession();
    h.messages.value = [];
    h.input.value = '全新对话';
    await h.send();
    expect(h.requests[3].sessionId).toBe(fresh.id);
  });

  it('keeps a stopped partial reply out of subsequent sends even if the old stream resumes', async () => {
    const h = setup();
    h.withoutImages();
    let resume!: () => void;
    const gate = new Promise<void>((resolve) => {
      resume = resolve;
    });
    const normal = h.deps.streamWithFallback;
    h.deps.streamWithFallback = async function* () {
      yield '初算 503.01 元';
      await gate;
      yield '不能追加';
    };
    const first = h.send();
    await vi.waitFor(() => expect(h.messages.value[1].content).toBe('初算 503.01 元'));
    h.deps.getStreamAbortController()!.abort('user-stop');
    expect(h.deps.loading.value).toBe(false);
    expect(h.messages.value[1].meta?.replyStatus).toBe('stopped');
    expect(h.messages.value[1].meta?.answerChars).toBeUndefined();
    h.deps.streamWithFallback = normal;
    h.setResponse('完整回答');
    h.input.value = '重新核对';
    await h.send();
    resume();
    await first;
    expect(h.requests).toHaveLength(1);
    expect(h.requests[0]).not.toHaveProperty('history');
    expect(h.requests[0]).not.toHaveProperty('sessionId');
    expect(h.messages.value.map((m) => m.content)).toEqual([
      '分析这个内容',
      '初算 503.01 元',
      '重新核对',
      '完整回答',
    ]);
    expect(h.deps.emitResponse).toHaveBeenCalledExactlyOnceWith('完整回答');
    expect(h.deps.emitError).not.toHaveBeenCalled();
  });
  it.each(['separate', 'no-history', 'translate'] as const)(
    'detaches the superseded server branch even if replay uses %s',
    async (choice) => {
      const h = setup();
      h.withoutImages();
      if (choice === 'separate') h.historyChoice.value = 'separate';
      if (choice === 'translate') h.deps.mode.value = 'translate';
      h.setResponse('原答复');
      await h.send();
      h.deps.mode.value = 'chat';
      h.input.value = '后来添加的问题';
      await h.send();
      if (choice === 'no-history') h.deps.options.maxHistoryChars = 0;
      await h.resend(0);
      expect(h.requests[2]).not.toHaveProperty('sessionId');
      expect(h.sessions.getActiveSession()?.memoryDetached).toBe(true);
    },
  );

  it.each([true, false])(
    'never treats URL preview images as answer text, early preview %j',
    async (early) => {
      const h = setup();
      h.withoutImages();
      h.deps.firstNonImageHttpUrl = () => 'https://example.invalid/report';
      let finish!: () => void;
      const pending = new Promise<void>((resolve) => {
        finish = resolve;
      });
      h.deps.fetchUrlPreview = async () => {
        if (!early) await pending;
        return { success: true, imageUrl: 'https://example.invalid/banner.png' };
      };
      h.setResponse('<think>hidden</think>');
      await h.send();
      finish();
      await pending;
      await Promise.resolve();
      expect(h.messages.value[1]?.content).toBe(getMessages('zh').noResponse);
      expect(h.messages.value[1]?.meta?.replyStatus).toBe('failed');
      expect(h.deps.emitResponse).not.toHaveBeenCalled();
      expect(h.deps.emitError).toHaveBeenCalledOnce();
      expect(h.chatContext.value.pairs).toEqual([]);
    },
  );

  it.each([
    new AiAssistantApiError('private-diagnostic', 400, 'VALIDATION_ERROR'),
    new AiAssistantApiError('private-diagnostic', 200, 'SERVICE_ERROR'),
    new AiAssistantApiError('private-diagnostic', 200, 'DATABASE_PERMISSION_ERROR'),
    new Error('private-diagnostic'),
  ])('does not show a raw diagnostic or retain it in the chat: %s', async (error) => {
    const h = setup();
    h.deps.streamWithFallback = () => {
      throw error;
    };
    await h.send();
    expect(h.messages.value[1].meta?.replyStatus).toBe('failed');
    expect(JSON.stringify(h.messages.value)).not.toContain('private-diagnostic');
    expect(h.deps.emitError).toHaveBeenCalledWith(
      expect.not.stringContaining('private-diagnostic'),
    );
    expect(h.deps.emitResponse).not.toHaveBeenCalled();
  });

  it('waits for visible text before measuring latency, including a final coalesced chunk', async () => {
    const h = setup();
    let now = 1000;
    vi.spyOn(Date, 'now').mockImplementation(() => now);
    h.deps.streamWithFallback = async function* () {
      now = 1001;
      yield '  \n';
      now = 1007;
      yield '<thi';
      now = 1010;
      yield 'nk>429 人</think>\n';
      now = 1020;
      yield '> 🔧 **cap_check** {}\n';
      now = 1120;
      yield '实际人数为 429 人';
    };
    await h.send();
    expect(h.messages.value[1]?.content).toBe('实际人数为 429 人');
    expect(h.deps.emitResponse).toHaveBeenCalledExactlyOnceWith('实际人数为 429 人');
    expect(h.messages.value[1]?.meta?.ttftMs).toBe(120);
  });

  it.each([
    '<think>分析 429 人</think>'.repeat(48),
    '<think>' + '长思考'.repeat(120) + '</think>',
    '<tool_call>{"name":"get"}</tool_call><tool_result name="get">内部字段 429</tool_result>',
    '<agent_step status="done">内部进度</agent_step>',
  ])(
    'keeps hidden markers split at every character out of the first text, callbacks and history %#',
    async (hidden) => {
      const h = setup();
      h.withoutImages();
      const body = '实际金额 503.01 元';
      let now = 1000;
      vi.spyOn(Date, 'now').mockImplementation(() => now);
      h.deps.streamWithFallback = async function* () {
        now = 1020;
        yield* hidden;
        now = 1280;
        yield body;
        now = 1580;
      };
      await h.send();
      expect(h.messages.value[1]).toMatchObject({
        content: body,
        meta: { ttftMs: 280, answerChars: body.length },
      });
      expect(h.deps.emitResponse).toHaveBeenCalledExactlyOnceWith(body);
      expect(h.chatContext.value.pairs).toEqual([{ question: '分析这个内容', answer: body }]);
    },
  );

  it.each([
    '<think>HTTP 503</think>',
    '<tool_result name="lookup">不可见',
    '<agent_step status="done">未闭合',
    '<tool_call>{"name":"lookup"}</tool_call>',
  ])(
    'does not report a first character for an empty or metadata-only stream %s',
    async (hidden) => {
      const h = setup();
      h.withoutImages();
      h.setResponse(hidden);
      await h.send();
      expect(h.messages.value[1]?.meta?.ttftMs).toBeUndefined();
      expect(h.messages.value[1]?.meta?.answerChars).toBeUndefined();
      expect(h.messages.value[1]?.content).toBe(getMessages('zh').noResponse);
      expect(h.messages.value[1]?.meta?.replyStatus).toBe('failed');
      expect(h.deps.emitResponse).not.toHaveBeenCalled();
      expect(h.deps.emitError).toHaveBeenCalledExactlyOnceWith(getMessages('zh').noResponse);
    },
  );
});

describe('conversation replay', () => {
  it('regenerates the earlier turn once with its original image, preserving the current draft', async () => {
    const h = setup();
    await h.send();
    h.messages.value.push(
      { role: 'user', content: 'later question' },
      { role: 'assistant', content: 'later answer' },
    );
    h.input.value = 'unsent draft';
    h.images.value = ['data:image/png;base64,draft'];
    await h.resend(0);
    expect(h.messages.value.map((m) => m.role)).toEqual(['user', 'assistant']);
    expect(h.input.value).toBe('unsent draft');
    expect(h.images.value).toEqual(['data:image/png;base64,draft']);
    expect(h.requests[1].text).toBe('分析这个内容');
    expect(h.requests[1].imageDataList).toEqual(['data:image/png;base64,original']);
    expect(h.requests[1].history).toEqual([]);
    expect(h.messages.value[1].content).toContain('console.log("preserve code");');
  });
  it('retries a failed request without inserting another user or error bubble', async () => {
    const h = setup();
    h.setFail(true);
    await h.send();
    expect(h.messages.value[1].content).toContain('错误:');
    h.setFail(false);
    await h.resend(0);
    expect(h.messages.value).toHaveLength(2);
    expect(h.requests).toHaveLength(2);
    expect(h.messages.value[1].content).not.toContain('错误:');
  });
});

describe('explicit database turns and ordinary SDK history', () => {
  const ordinary = [
    { role: 'user' as const, content: '公开内容' },
    { role: 'assistant' as const, content: '公开回答' },
  ];

  it('does not copy the private question or its result into a later send or retry', async () => {
    const h = setup();
    h.messages.value = [...ordinary];
    h.setResponse('SYNTHETIC_SCOPED_RESULT_120');
    h.input.value = '/db 查询我的合成订单';
    await h.send();
    expect(h.messages.value.at(-1)?.content).toBe('SYNTHETIC_SCOPED_RESULT_120');
    h.setResponse('普通回答');
    h.input.value = '请分析公开内容与下一步';
    await h.send();
    expect(h.requests[1].history).toEqual(ordinary);
    await h.resend(4);
    expect(h.requests[2].history).toEqual(ordinary);
  });

  it('does not attach normal history or the reusable session id to a database request or retry', async () => {
    const h = setup();
    h.messages.value = [...ordinary];
    h.input.value = '查数据库：为什么这些合成订单没有显示';
    await h.send();
    await h.resend(2);
    expect(h.requests).toHaveLength(2);
    for (const request of h.requests) {
      expect(request.history).toBeUndefined();
      expect(request.sessionId).toBeUndefined();
    }
  });

  it('does not reuse a partial database result when streaming stops on error', async () => {
    const h = setup();
    h.messages.value = [...ordinary];
    h.input.value = '/db 查合成数据';
    h.setResponse('SYNTHETIC_SCOPED_PARTIAL');
    h.setPartialFailure(true);
    await h.send();
    // A late denial can follow a valid-looking row. Neither the UI nor a
    // subsequent request may retain or present the partial response.
    expect(h.messages.value.at(-1)?.content).toBe('错误: ' + getMessages('zh').serviceGenericError);
    expect(h.messages.value.at(-1)?.meta?.historyScope).toBe('database');
    expect(JSON.stringify(h.messages.value)).not.toContain('SYNTHETIC_SCOPED_PARTIAL');
    h.setPartialFailure(false);
    h.setResponse('普通回答');
    h.input.value = '请分析另一份公开内容';
    await h.send();
    expect(h.requests.at(-1)?.history).toEqual(ordinary);
  });

  it.each(['switch', 'clear'])(
    'does not write an old private chunk after a %s',
    async (boundary) => {
      const h = setup();
      h.input.value = '/db 查合成订单';
      h.setResponse('SYNTHETIC_LATE_PRIVATE_CHUNK');
      let release!: () => void;
      h.waitForResponse(
        new Promise<void>((resolve) => {
          release = resolve;
        }),
      );
      const previous = h.send();
      expect(h.requests).toHaveLength(1);
      if (boundary === 'switch') {
        h.activeSessionId.value = 'another-session';
        h.messages.value = [...ordinary];
      } else {
        h.databaseScope.value++;
        h.messages.value = [];
      }
      expect(h.signals[0]?.aborted).toBe(true);
      release();
      await previous;
      expect(h.messages.value).toEqual(boundary === 'switch' ? ordinary : []);
      h.setResponse('正常新回答');
      h.input.value = '请分析另一份公开内容';
      await h.send();
      expect(JSON.stringify(h.requests.at(-1)?.history ?? [])).not.toContain('SYNTHETIC_LATE');
    },
  );

  it('does not reuse a new scoped result after the preceding user row is trimmed', async () => {
    const h = setup();
    h.messages.value = [...ordinary];
    h.input.value = '查测试库 合成订单';
    h.setResponse('SYNTHETIC_MARKED_ORPHAN');
    await h.send();
    h.messages.value.splice(2, 1);
    h.input.value = '请分析另一份公开内容';
    await h.send();
    expect(h.requests.at(-1)?.history).toEqual(ordinary);
  });
});
