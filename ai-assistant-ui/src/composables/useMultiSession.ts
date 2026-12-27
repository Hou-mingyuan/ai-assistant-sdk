/** 多会话标签页管理：创建/切换/删除/分叉会话，localStorage 持久化。 */
import { ref, onUnmounted, getCurrentInstance } from 'vue';
import { persistableChatHistory, type PersistableChatMessage } from './useChatHistoryPersistence';
import { isDatabaseQuestion, isPageTurn } from './privateDatabaseHistory';

export interface SessionEntry {
  id: string;
  title: string;
  messages: SessionMessage[];
  createdAt: number;
  /** H5: 收藏标记 - 真值时在 SessionsDrawer 顶部"Pinned"分组显示 */
  pinned?: boolean;
  /** This local transcript diverged from any earlier server-side memory. */
  memoryDetached?: true;
}

type SessionMessage = PersistableChatMessage & {
  feedback?: 'up' | 'down';
};

// The marker exists only on disk. The selection and transcript are one atomic write.
type StoredSession = SessionEntry & { active?: true };

const STORAGE_KEY = 'ai-assistant-sessions';
const MAX_SESSIONS = 20;

function genId(): string {
  return Date.now().toString(36) + Math.random().toString(36).slice(2, 6);
}

// eslint-disable-next-line max-lines-per-function
export function useMultiSession(
  storageKey = STORAGE_KEY,
  canPersist = () => true,
  readLegacy?: () => SessionMessage[],
) {
  const sessions = ref<SessionEntry[]>([]);
  const activeSessionId = ref('');

  function isValidSession(o: unknown): o is StoredSession {
    return (
      typeof o === 'object' &&
      o !== null &&
      typeof (o as SessionEntry).id === 'string' &&
      Array.isArray((o as SessionEntry).messages)
    );
  }

  function isValidSessionMessage(o: unknown): o is SessionMessage {
    return (
      typeof o === 'object' &&
      o !== null &&
      ((o as SessionMessage).role === 'user' || (o as SessionMessage).role === 'assistant') &&
      typeof (o as SessionMessage).content === 'string'
    );
  }

  function cleanMessages(messages: unknown[]): SessionMessage[] {
    return persistableChatHistory(messages.filter(isValidSessionMessage));
  }

  function cleanSessions(input: StoredSession[]): SessionEntry[] {
    return input.slice(0, MAX_SESSIONS).map(({ active: _active, ...session }) => ({
      ...session,
      title:
        typeof session.title !== 'string' ||
        isDatabaseQuestion(session.title) ||
        session.messages.some(
          (m) =>
            isValidSessionMessage(m) &&
            isPageTurn(m) &&
            session.title.startsWith(m.content.slice(0, 20)),
        )
          ? ''
          : session.title,
      messages: cleanMessages(session.messages),
    }));
  }

  function restoreLegacy() {
    if (!readLegacy || !canPersist()) return;
    const messages = cleanMessages(readLegacy());
    if (!messages.length) return;
    // Older widgets saved the visible transcript without a tab ID. Never attach
    // it to a different conversation based on order, a shared title or length.
    const serialized = JSON.stringify(messages);
    const matches = sessions.value.filter((s) => JSON.stringify(s.messages) === serialized);
    if (matches.length === 1) return matches[0].id;
    // Leave the old key intact. Importing it must not evict another saved tab.
    if (sessions.value.length >= MAX_SESSIONS) return;
    const id = genId();
    sessions.value.unshift({
      id,
      title: '',
      messages,
      createdAt: Date.now(),
      memoryDetached: true,
    });
    return id;
  }

  function loadSessions() {
    if (typeof window === 'undefined') return;
    let selected: string | undefined;
    let scrub = false;
    try {
      const raw = canPersist() ? localStorage.getItem(storageKey) : null;
      if (raw) {
        const parsed = JSON.parse(raw);
        if (Array.isArray(parsed)) {
          const valid = parsed.filter(isValidSession);
          const active = valid.slice(0, MAX_SESSIONS).filter((s) => s.active === true);
          if (active.length === 1) selected = active[0].id;
          sessions.value = cleanSessions(valid);
          scrub =
            sessions.value.length !== parsed.length ||
            sessions.value.some(
              (session, i) =>
                session.title !== valid[i].title ||
                session.messages.length !== valid[i].messages.length,
            );
        }
      }
    } catch {
      /* ignore */
    }
    selected ??= restoreLegacy();
    if (sessions.value.length === 0) return createSession();
    activeSessionId.value = selected ?? sessions.value[0].id;
    if (scrub) saveSessionsImmediate();
  }

  let saveTimer: ReturnType<typeof setTimeout> | null = null;
  function saveSessions() {
    if (saveTimer || !canPersist()) return;
    saveTimer = setTimeout(saveSessionsImmediate, 300);
  }
  function saveSessionsImmediate() {
    if (saveTimer) {
      clearTimeout(saveTimer);
      saveTimer = null;
    }
    if (!canPersist()) return;
    try {
      const saved: StoredSession[] = cleanSessions(sessions.value);
      const active = saved.find((s) => s.id === activeSessionId.value);
      if (active) active.active = true;
      localStorage.setItem(storageKey, JSON.stringify(saved));
    } catch {
      /* ignore */
    }
  }

  function createSession(): SessionEntry {
    const entry: SessionEntry = {
      id: genId(),
      title: '',
      messages: [],
      createdAt: Date.now(),
    };
    sessions.value.unshift(entry);
    if (sessions.value.length > MAX_SESSIONS) {
      sessions.value = sessions.value.slice(0, MAX_SESSIONS);
    }
    activeSessionId.value = entry.id;
    saveSessionsImmediate();
    return entry;
  }

  function switchSession(id: string) {
    const found = sessions.value.find((s) => s.id === id);
    if (!found || activeSessionId.value === id) return;
    activeSessionId.value = id;
    saveSessionsImmediate();
  }

  function deleteSession(id: string) {
    sessions.value = sessions.value.filter((s) => s.id !== id);
    if (sessions.value.length === 0) {
      createSession();
    } else if (activeSessionId.value === id) {
      activeSessionId.value = sessions.value[0].id;
    }
    saveSessionsImmediate();
  }

  function getActiveSession(): SessionEntry | undefined {
    return sessions.value.find((s) => s.id === activeSessionId.value);
  }

  function detachMemory(id: string) {
    const session = sessions.value.find((s) => s.id === id);
    if (!session || session.memoryDetached) return;
    session.memoryDetached = true;
    saveSessionsImmediate();
  }

  function clearActiveSession() {
    const session = getActiveSession();
    if (!session) return;
    session.messages = [];
    session.title = '';
    session.memoryDetached = true;
    saveSessionsImmediate();
  }

  function updateActiveMessages(msgs: SessionEntry['messages']) {
    const s = getActiveSession();
    if (s) {
      s.messages = cleanMessages(msgs);
      saveSessions();
    }
  }

  function updateActiveTitle(title: string) {
    const s = getActiveSession();
    if (s && !s.title) {
      s.title = title;
      saveSessions();
    }
  }

  /** H5: 用户手动重命名某条会话。覆盖自动 title（区别于 updateActiveTitle 的 if-empty 语义）。 */
  function renameSession(id: string, title: string) {
    const s = sessions.value.find((x) => x.id === id);
    if (!s) return;
    const trimmed = title.trim().slice(0, 80);
    s.title = trimmed;
    saveSessionsImmediate();
  }

  /** H5: 收藏 / 取消收藏。pinned 会话在 SessionsDrawer 优先展示。 */
  function togglePinSession(id: string) {
    const s = sessions.value.find((x) => x.id === id);
    if (!s) return;
    s.pinned = !s.pinned;
    saveSessionsImmediate();
  }

  function forkFromMessage(sessionId: string, messageIndex: number): SessionEntry | null {
    const src = sessions.value.find((s) => s.id === sessionId);
    if (!src || messageIndex < 0 || messageIndex >= src.messages.length) return null;
    const forked = createSession();
    forked.messages = cleanMessages(
      JSON.parse(JSON.stringify(src.messages.slice(0, messageIndex + 1))),
    );
    forked.title = (src.title || src.id.slice(0, 6)) + ' (fork)';
    saveSessionsImmediate();
    return forked;
  }

  const cleanup = saveSessionsImmediate;
  if (getCurrentInstance()) {
    onUnmounted(cleanup);
  }

  loadSessions();

  return {
    sessions,
    activeSessionId,
    createSession,
    switchSession,
    deleteSession,
    getActiveSession,
    clearActiveSession,
    detachMemory,
    updateActiveMessages,
    updateActiveTitle,
    renameSession,
    togglePinSession,
    forkFromMessage,
    saveSessions,
    cleanup,
  };
}
