import { isDirectPageSnapshotRequest } from '../utils/pageSnapshotDom';

interface ScopedChatHistoryEntry {
  role: 'user' | 'assistant';
  content: string;
  contentArchive?: string;
  request?: unknown;
  meta?: { historyScope?: 'database' | 'page' };
}

// Keep this in sync with DatabaseQuestions.COMMAND. This classifies the
// explicit UI command only; database access is still checked by the server.
export function isDatabaseQuestion(text: string): boolean {
  return /^\s*(?:\/db(?=\s|$)|查(?:测试库|数据库|库))/i.test(text);
}

/** Recognize both new local-only records and legacy requests carrying the page itself. */
export function isPageTurn(message: ScopedChatHistoryEntry): boolean {
  if (message.meta?.historyScope === 'page') return true;
  const old = message.request as { kind?: string; payload?: { pageContext?: unknown } } | undefined;
  if (old?.kind === 'chat' && old.payload?.pageContext != null) return true;
  const text =
    typeof message.contentArchive === 'string' ? message.contentArchive : message.content;
  if (typeof text !== 'string') return false;
  return message.role === 'user'
    ? isDirectPageSnapshotRequest(text)
    : /^# 当前页面内容(?:\s|$)/.test(text);
}

export function withoutPrivateTurns<T extends ScopedChatHistoryEntry>(messages: readonly T[]): T[] {
  let privateTurn = false;
  return messages.filter((message) => {
    const marked = message.meta?.historyScope === 'database' || isPageTurn(message);
    if (message.role === 'user') {
      const text = (
        typeof message.contentArchive === 'string' ? message.contentArchive : message.content
      ).replace(/^🖼️\s*/, '');
      privateTurn = marked || isDatabaseQuestion(text);
    } else if (marked) {
      // The question might have already been evicted by the UI memory cap.
      privateTurn = true;
    }
    return !privateTurn;
  });
}
