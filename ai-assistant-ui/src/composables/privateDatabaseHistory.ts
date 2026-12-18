interface ScopedChatHistoryEntry {
  role: 'user' | 'assistant';
  content: string;
  contentArchive?: string;
  meta?: { historyScope?: 'database' };
}

// Keep this in sync with DatabaseQuestions.COMMAND. This classifies the
// explicit UI command only; database access is still checked by the server.
export function isDatabaseQuestion(text: string): boolean {
  return /^\s*(?:\/db(?=\s|$)|查(?:测试库|数据库|库))/i.test(text);
}

export function withoutDatabaseTurns<T extends ScopedChatHistoryEntry>(
  messages: readonly T[],
): T[] {
  let privateTurn = false;
  return messages.filter((message) => {
    const marked = message.meta?.historyScope === 'database';
    if (message.role === 'user') {
      const text = (message.contentArchive ?? message.content).replace(/^🖼️\s*/, '');
      privateTurn = marked || isDatabaseQuestion(text);
    } else if (marked) {
      // The question might have already been evicted by the UI memory cap.
      privateTurn = true;
    }
    return !privateTurn;
  });
}
