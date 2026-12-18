import { afterEach, describe, expect, it } from 'vitest';
import { ref } from 'vue';
import {
  loadPersistedMessages,
  pruneTransientAssistantMessages,
  useChatHistoryPersistence,
} from './useChatHistoryPersistence';
import { useMultiSession } from './useMultiSession';
import { usePromptHistory } from './usePromptHistory';
import { isDatabaseQuestion } from './privateDatabaseHistory';

const singleKey = 'private-db-history-test';
const multiKey = 'private-db-sessions-test';
const promptKey = 'private-db-prompts-test';
const ordinary = [
  { role: 'user' as const, content: '公开问题' },
  { role: 'assistant' as const, content: '公开回答' },
];
const mixed = [
  ...ordinary,
  { role: 'user' as const, content: '/DB SYNTHETIC_PRIVATE_QUERY' },
  { role: 'assistant' as const, content: 'SYNTHETIC_PRIVATE_RESULT' },
];

afterEach(() => {
  localStorage.removeItem(singleKey);
  localStorage.removeItem(multiKey);
  localStorage.removeItem(promptKey);
});

describe('database turns in browser history', () => {
  it('keeps the private in-flight slots in the active-view cancellation cleanup', () => {
    expect(pruneTransientAssistantMessages(mixed)).toEqual(mixed);
  });

  it('drops old paired database content on restore and does not write it back', () => {
    localStorage.setItem(singleKey, JSON.stringify(mixed));
    expect(loadPersistedMessages(true, singleKey)).toEqual(ordinary);
    expect(localStorage.getItem(singleKey)).not.toContain('SYNTHETIC_PRIVATE');
    useChatHistoryPersistence(ref(mixed), () => true, singleKey).saveHistoryImmediate();
    expect(JSON.parse(localStorage.getItem(singleKey)!)).toEqual(ordinary);
  });

  it('does not restore a database turn or its auto-title to a multi-session view', () => {
    localStorage.setItem(
      multiKey,
      JSON.stringify([
        {
          id: 'fixture',
          title: '/DB SYNTHETIC_PRIVATE_QUERY',
          messages: mixed,
          createdAt: 1,
        },
      ]),
    );
    const sessions = useMultiSession(multiKey);
    expect(sessions.getActiveSession()?.messages).toEqual(ordinary);
    expect(sessions.getActiveSession()?.title).toBe('');
    expect(localStorage.getItem(multiKey)).not.toContain('SYNTHETIC_PRIVATE');
    expect(sessions.forkFromMessage('fixture', 1)?.messages).toEqual(ordinary);
    sessions.updateActiveMessages(mixed);
    sessions.cleanup();
    expect(localStorage.getItem(multiKey)).not.toContain('SYNTHETIC_PRIVATE');
  });

  it('scrubs an obsolete private session past the retained session cap', () => {
    const sessions = Array.from({ length: 20 }, (_, i) => ({
      id: `ordinary-${i}`,
      title: '普通会话',
      createdAt: i,
      messages: ordinary,
    }));
    localStorage.setItem(
      multiKey,
      JSON.stringify([
        ...sessions,
        { id: 'oldest', title: '/db SYNTHETIC_PRIVATE_QUERY', createdAt: 0, messages: mixed },
      ]),
    );
    expect(useMultiSession(multiKey).sessions.value).toHaveLength(20);
    expect(localStorage.getItem(multiKey)).not.toContain('SYNTHETIC_PRIVATE');
  });

  it('scrubs legacy private prompt recall without losing normal prompt history', () => {
    localStorage.setItem(
      promptKey,
      JSON.stringify(['保留这条公开提示', '查库 SYNTHETIC_PRIVATE_QUERY']),
    );
    const history = usePromptHistory({
      storageKey: promptKey,
      shouldRemember: (prompt) => !isDatabaseQuestion(prompt),
    });
    expect(history.entries.value).toEqual(['保留这条公开提示']);
    expect(localStorage.getItem(promptKey)).not.toContain('SYNTHETIC_PRIVATE');
    history.record('/db SYNTHETIC_PRIVATE_QUERY_NEW');
    history.record('新公开提示');
    expect(history.recallOlder()).toBe('新公开提示');
    expect(history.recallOlder()).toBe('保留这条公开提示');
    expect(localStorage.getItem(promptKey)).not.toContain('SYNTHETIC_PRIVATE');
  });
});
