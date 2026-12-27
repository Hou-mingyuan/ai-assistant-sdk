import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest';
import { createApp, defineComponent } from 'vue';
import { useMultiSession } from './useMultiSession';

const STORAGE_KEY = 'ai-test-sessions';

describe('useMultiSession', () => {
  beforeEach(() => {
    vi.useFakeTimers();
    localStorage.removeItem(STORAGE_KEY);
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it('creates initial session on first load', () => {
    const ms = useMultiSession(STORAGE_KEY);
    expect(ms.sessions.value).toHaveLength(1);
    expect(ms.activeSessionId.value).toBe(ms.sessions.value[0].id);
  });

  it('creates new session', () => {
    const ms = useMultiSession(STORAGE_KEY);
    const s = ms.createSession();
    expect(ms.sessions.value).toHaveLength(2);
    expect(ms.activeSessionId.value).toBe(s.id);
  });

  it('keeps server memory detached after a reload and when switching back from another conversation', () => {
    const tabs = useMultiSession(STORAGE_KEY);
    const first = tabs.activeSessionId.value;
    tabs.detachMemory(first);
    const restored = useMultiSession(STORAGE_KEY);
    expect(restored.getActiveSession()?.memoryDetached).toBe(true);
    const second = restored.createSession();
    expect(second.memoryDetached).toBeUndefined();
    restored.switchSession(first);
    expect(restored.getActiveSession()?.memoryDetached).toBe(true);
  });

  it('keeps the active session selected when removing a background session', () => {
    const ms = useMultiSession(STORAGE_KEY);
    const original = ms.sessions.value[0];
    const active = ms.createSession();
    ms.deleteSession(original.id);
    expect(ms.activeSessionId.value).toBe(active.id);
  });

  it('switches session', () => {
    const ms = useMultiSession(STORAGE_KEY);
    const s1 = ms.sessions.value[0];
    ms.createSession();
    ms.switchSession(s1.id);
    expect(ms.activeSessionId.value).toBe(s1.id);
  });

  it('recognizes a unique legacy match but always trusts an explicit selection on reload', () => {
    const messages = [{ role: 'user' as const, content: '旧消息' }];
    const existing = [
      { id: 'other', title: '同名', messages: [], createdAt: 2 },
      { id: 'match', title: '同名', messages, createdAt: 1 },
    ];
    const legacy = vi.fn(() => messages);
    localStorage.setItem(STORAGE_KEY, JSON.stringify(existing));
    const tabs = useMultiSession(STORAGE_KEY, () => true, legacy);
    expect(tabs.activeSessionId.value).toBe('match');
    expect(tabs.sessions.value).toEqual(existing);
    expect(localStorage.getItem(STORAGE_KEY)).toBe(JSON.stringify(existing));
    tabs.switchSession('other');
    const restored = useMultiSession(STORAGE_KEY, () => true, legacy);
    expect(legacy).toHaveBeenCalledOnce();
    expect(restored.activeSessionId.value).toBe('other');
    expect(restored.sessions.value).toEqual(existing);
  });

  it('never evicts an existing tab while reading legacy history at capacity', () => {
    const existing = Array.from({ length: 20 }, (_, i) => ({
      id: String(i),
      title: '标签 ' + i,
      createdAt: i,
      messages: [],
    }));
    localStorage.setItem(STORAGE_KEY, JSON.stringify(existing));
    const tabs = useMultiSession(
      STORAGE_KEY,
      () => true,
      () => [{ role: 'user', content: '旧问题' }],
    );
    expect(tabs.sessions.value).toEqual(existing);
    expect(localStorage.getItem(STORAGE_KEY)).toBe(JSON.stringify(existing));
  });

  it('never imports old transcripts for an account-bound component', () => {
    const read = vi.fn(() => [{ role: 'user' as const, content: '先前的问题' }]);
    const tabs = useMultiSession(STORAGE_KEY, () => false, read);
    expect(tabs.getActiveSession()?.messages).toEqual([]);
    expect(read).not.toHaveBeenCalled();
  });

  it('deletes session and switches to first', () => {
    const ms = useMultiSession(STORAGE_KEY);
    const s1 = ms.sessions.value[0];
    const s2 = ms.createSession();
    ms.deleteSession(s2.id);
    expect(ms.sessions.value).toHaveLength(1);
    expect(ms.activeSessionId.value).toBe(s1.id);
  });

  it('creates new session if last deleted', () => {
    const ms = useMultiSession(STORAGE_KEY);
    const id = ms.sessions.value[0].id;
    ms.deleteSession(id);
    expect(ms.sessions.value).toHaveLength(1);
    expect(ms.activeSessionId.value).not.toBe(id);
  });

  it('forkFromMessage creates a copy', () => {
    const ms = useMultiSession(STORAGE_KEY);
    const s = ms.getActiveSession()!;
    s.messages = [
      { role: 'user', content: 'hello' },
      { role: 'assistant', content: 'hi' },
      { role: 'user', content: 'bye' },
    ];
    const forked = ms.forkFromMessage(s.id, 1);
    expect(forked).not.toBeNull();
    expect(forked!.messages).toHaveLength(2);
    expect(forked!.title).toContain('fork');
  });

  it('updateActiveTitle sets title only once', () => {
    const ms = useMultiSession(STORAGE_KEY);
    ms.updateActiveTitle('First');
    expect(ms.getActiveSession()!.title).toBe('First');
    ms.updateActiveTitle('Second');
    expect(ms.getActiveSession()!.title).toBe('First');
  });

  it('renames a session with trimmed and capped title', () => {
    const ms = useMultiSession(STORAGE_KEY);
    const active = ms.getActiveSession()!;
    const cappedTitle = 'A'.repeat(80);

    ms.renameSession(active.id, `  ${'A'.repeat(90)}  `);

    expect(active.title).toBe(cappedTitle);
    expect(JSON.parse(localStorage.getItem(STORAGE_KEY) ?? '[]')[0].title).toBe(cappedTitle);
  });

  it('ignores rename requests for unknown sessions', () => {
    const ms = useMultiSession(STORAGE_KEY);
    const before = JSON.stringify(ms.sessions.value);

    ms.renameSession('missing-session', 'Ignored');

    expect(JSON.stringify(ms.sessions.value)).toBe(before);
  });

  it('toggles session pin state and ignores unknown sessions', () => {
    const ms = useMultiSession(STORAGE_KEY);
    const active = ms.getActiveSession()!;

    ms.togglePinSession(active.id);
    expect(active.pinned).toBe(true);

    ms.togglePinSession(active.id);
    expect(active.pinned).toBe(false);

    const before = JSON.stringify(ms.sessions.value);
    ms.togglePinSession('missing-session');
    expect(JSON.stringify(ms.sessions.value)).toBe(before);
  });

  it('persists sessions to localStorage', () => {
    const ms = useMultiSession(STORAGE_KEY);
    ms.updateActiveTitle('Persisted');
    ms.saveSessions();
    vi.advanceTimersByTime(500);
    const raw = localStorage.getItem(STORAGE_KEY);
    expect(raw).toContain('Persisted');
  });

  it('loads valid persisted sessions and ignores invalid entries', () => {
    localStorage.setItem(
      STORAGE_KEY,
      JSON.stringify([
        { id: 'persisted-1', title: 'One', messages: [], createdAt: 1 },
        { id: 123, title: 'Broken', messages: [], createdAt: 2 },
        {
          id: 'persisted-2',
          title: 'Two',
          messages: [{ role: 'user', content: 'hi' }],
          createdAt: 3,
        },
      ]),
    );

    const ms = useMultiSession(STORAGE_KEY);

    expect(ms.sessions.value.map((session) => session.id)).toEqual(['persisted-1', 'persisted-2']);
    expect(ms.activeSessionId.value).toBe('persisted-1');
  });

  it('creates a fresh session when persisted JSON is malformed', () => {
    localStorage.setItem(STORAGE_KEY, '{not valid json');

    const ms = useMultiSession(STORAGE_KEY);

    expect(ms.sessions.value).toHaveLength(1);
    expect(ms.activeSessionId.value).toBe(ms.sessions.value[0].id);
  });

  it('caps sessions at the maximum allowed count', () => {
    const ms = useMultiSession(STORAGE_KEY);

    for (let i = 0; i < 25; i += 1) {
      ms.createSession();
    }

    expect(ms.sessions.value).toHaveLength(20);
  });

  it('ignores switch requests for unknown sessions', () => {
    const ms = useMultiSession(STORAGE_KEY);
    const activeId = ms.activeSessionId.value;

    ms.switchSession('missing-session');

    expect(ms.activeSessionId.value).toBe(activeId);
  });

  it('updates active messages and flushes them during cleanup', () => {
    const ms = useMultiSession(STORAGE_KEY);

    ms.updateActiveMessages([{ role: 'assistant', content: 'saved by cleanup' }]);
    ms.cleanup();

    expect(localStorage.getItem(STORAGE_KEY)).toContain('saved by cleanup');
  });

  it('clears a pending debounced save before immediate saves', () => {
    const setItemSpy = vi.spyOn(Storage.prototype, 'setItem');
    const ms = useMultiSession(STORAGE_KEY);

    ms.updateActiveMessages([{ role: 'assistant', content: 'pending save' }]);
    ms.createSession();
    vi.advanceTimersByTime(500);

    expect(setItemSpy).toHaveBeenCalledTimes(2);
    expect(localStorage.getItem(STORAGE_KEY)).toContain('pending save');
  });

  it('ignores localStorage write failures during debounced saves', () => {
    const ms = useMultiSession(STORAGE_KEY);
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new Error('quota exceeded');
    });

    ms.updateActiveMessages([{ role: 'assistant', content: 'delayed failure' }]);

    expect(() => vi.advanceTimersByTime(500)).not.toThrow();
  });

  it('flushes pending saves when used inside a Vue component that unmounts', () => {
    const Component = defineComponent({
      setup() {
        const ms = useMultiSession(STORAGE_KEY);
        ms.updateActiveMessages([{ role: 'assistant', content: 'saved on unmount' }]);
        return () => null;
      },
    });
    const container = document.createElement('div');
    const app = createApp(Component);

    app.mount(container);
    app.unmount();

    expect(localStorage.getItem(STORAGE_KEY)).toContain('saved on unmount');
  });

  it('does nothing when updating without an active session', () => {
    const ms = useMultiSession(STORAGE_KEY);
    ms.activeSessionId.value = 'missing-session';

    expect(() => ms.updateActiveMessages([{ role: 'user', content: 'ignored' }])).not.toThrow();
    expect(() => ms.updateActiveTitle('ignored')).not.toThrow();
    expect(() => ms.clearActiveSession()).not.toThrow();
  });

  it('returns null when forking from an invalid message reference', () => {
    const ms = useMultiSession(STORAGE_KEY);
    const active = ms.getActiveSession()!;
    active.messages = [{ role: 'user', content: 'hello' }];

    expect(ms.forkFromMessage('missing-session', 0)).toBeNull();
    expect(ms.forkFromMessage(active.id, -1)).toBeNull();
    expect(ms.forkFromMessage(active.id, 1)).toBeNull();
  });

  it('ignores localStorage write failures', () => {
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new Error('quota exceeded');
    });

    expect(() => useMultiSession(STORAGE_KEY)).not.toThrow();
  });
});
