import { computed, ref } from 'vue';
import { describe, expect, it, vi } from 'vitest';
import { useSendStream, type UseSendStreamDeps } from './useSendStream';
import type { Message } from '../types/message';
import type { ChatPayload } from '../utils/api';
import { getMessages } from '../utils/i18n';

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
  const deps: UseSendStreamDeps = {
    messages,
    input,
    loading: ref(false),
    sessionTitle: ref(''),
    activeSessionId: ref('session'),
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
    getStreamAbortController: () => null,
    setStreamAbortController: vi.fn(),
    getStreamStoppedByUser: () => false,
    setStreamStoppedByUser: vi.fn(),
  };
  return {
    ...useSendStream(deps),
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
    expect(h.messages.value.at(-1)?.content).toBe('错误: synthetic interruption after streaming');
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
