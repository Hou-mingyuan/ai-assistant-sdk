import { afterEach, expect, it, vi } from 'vitest';
import { ref } from 'vue';
import { loadPersistedMessages, useChatHistoryPersistence } from './useChatHistoryPersistence';
import { recentChatContext } from './chatContext';
import type { Message } from '../types/message';

const storageKey = 'test-assistant-reply-status';
afterEach(() => {
  vi.useRealTimers();
  localStorage.removeItem(storageKey);
});

it.each(['complete', 'interrupted', 'stopped', 'failed'] as const)(
  'restores %s with status and keeps the history boundary',
  (replyStatus) => {
    vi.useFakeTimers();
    const question = '什么是取消？';
    const answer = 'AbortError 是一个例子';
    const messages = ref<Message[]>([
      {
        role: 'user',
        content: question,
        request: { kind: 'chat', payload: { action: 'chat', text: question } },
      },
      { role: 'assistant', content: answer, meta: { replyStatus: 'streaming' } },
    ]);
    const { saveHistory } = useChatHistoryPersistence(messages, () => true, storageKey);
    saveHistory();
    vi.advanceTimersByTime(301);
    expect(loadPersistedMessages(true, storageKey)).toEqual([messages.value[0]]);
    messages.value[1].meta = { replyStatus, answerChars: answer.length };
    saveHistory();
    vi.advanceTimersByTime(301);
    const restored = loadPersistedMessages(true, storageKey);
    expect(restored).toEqual(messages.value);
    expect(recentChatContext(restored).pairs).toEqual(
      replyStatus === 'complete' ? [{ question, answer }] : [],
    );
  },
);

it('discards old cancellation bubbles without dropping user text or a confirmed technical answer', () => {
  const rows = [
    { role: 'user', content: 'AbortError 有什么含义？' },
    { role: 'assistant', content: 'AbortError: aborted' },
    { role: 'assistant', content: 'AbortError 是取消异常', meta: { replyStatus: 'complete' } },
  ];
  localStorage.setItem(storageKey, JSON.stringify(rows));
  expect(loadPersistedMessages(true, storageKey)).toEqual([rows[0], rows[2]]);
});
