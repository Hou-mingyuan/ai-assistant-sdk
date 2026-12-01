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
  let fail = false;
  const deps: UseSendStreamDeps = {
    messages,
    input,
    loading: ref(false),
    sessionTitle: ref(''),
    activeSessionId: ref('session'),
    mode: ref('chat'),
    targetLang: ref('zh'),
    chatSystemPrompt: ref(''),
    selectedChatModel: ref('vision-model'),
    modelChoices: ref(['vision-model']),
    pendingImageDataList: images,
    pendingImageThumbs: thumbs,
    options: { baseUrl: '/ai-assistant' },
    t: computed(() => getMessages('zh')),
    streamWithFallback: async function* (_url, payload) {
      requests.push(JSON.parse(JSON.stringify(payload)));
      if (fail) throw new Error('test network failure');
      yield '```js\n' + 'console.log("preserve code");\n'.repeat(30) + '```';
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
    images,
    requests,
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
