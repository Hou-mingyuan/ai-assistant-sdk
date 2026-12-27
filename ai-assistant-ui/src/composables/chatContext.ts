import type { Message } from '../types/message';
import { isDatabaseQuestion, isPageTurn } from './privateDatabaseHistory';

export type HistoryChoice = 'include' | 'separate';
export type HistoryPair = { question: string; answer: string };
export type ContextWindow = { pairs: HistoryPair[]; limited: boolean };

const MAX_PAIRS = 6;
const DEFAULT_HISTORY_CHARS = 48_000;

// Hosts can seed a transcript with plain {role, content} records. Rich SDK
// entries must provide a completion length and never use this compatibility path.
function plainText(message: Message) {
  return (
    Object.keys(message).every((k) => k === 'role' || k === 'content') &&
    typeof message.content === 'string' &&
    !!message.content.trim()
  );
}

function readPair(user: Message, reply: Message): HistoryPair | undefined {
  if (user.role !== 'user' || reply.role !== 'assistant') return;
  if (reply.meta?.replyStatus && reply.meta.replyStatus !== 'complete') return;
  if (isPageTurn(user) || isPageTurn(reply)) return;
  if (plainText(user) && plainText(reply)) {
    if (
      isDatabaseQuestion(user.content) ||
      /^\s*(?:📄|🖼|\/page\b)/i.test(user.content) ||
      /^\s*(?:Error|错误|エラー|오류)\s*[:：]/i.test(reply.content)
    )
      return;
    return { question: user.content, answer: reply.content };
  }
  if (
    user.meta?.historyScope === 'database' ||
    reply.meta?.historyScope === 'database' ||
    user.meta?.historyChoice === 'separate' ||
    user.request?.kind !== 'chat'
  )
    return;
  const req = user.request.payload;
  const question = req?.text;
  const chars = reply.meta?.answerChars;
  if (
    typeof question !== 'string' ||
    !question.trim() ||
    isDatabaseQuestion(question) ||
    req.action !== 'chat' ||
    req.imageData ||
    req.imageDataList?.length ||
    user.imageThumb ||
    user.imageThumbs?.length ||
    !chars ||
    !Number.isSafeInteger(chars) ||
    chars < 1
  )
    return;
  // Link previews are appended asynchronously and are not part of the model's answer.
  const original = reply.contentArchive ?? reply.content;
  if (typeof original !== 'string') return;
  const answer = original.slice(0, chars);
  if (answer.length !== chars || !answer.trim()) return;
  return { question, answer };
}

function* exchanges(messages: readonly Message[], end: number) {
  for (let i = Math.min(end, messages.length) - 1; i > 0; i--) {
    const pair = readPair(messages[i - 1], messages[i]);
    if (pair) {
      yield pair;
      i--;
    }
  }
}

/** Newest first as input. Keep whole exchanges only, in send order. */
export function selectHistory(
  recent: Iterable<HistoryPair>,
  limit = DEFAULT_HISTORY_CHARS,
): ContextWindow {
  const pairs: HistoryPair[] = [];
  let remaining = Number.isFinite(limit)
    ? Math.min(DEFAULT_HISTORY_CHARS, Math.floor(limit))
    : DEFAULT_HISTORY_CHARS;
  if (remaining <= 0) return { pairs, limited: false };
  for (const pair of recent) {
    const length = pair.question.length + pair.answer.length;
    // Never splice a number or skip a newer, oversized answer to attach older conditions.
    if (length > remaining || pairs.length === MAX_PAIRS) return { pairs, limited: true };
    pairs.unshift(pair);
    remaining -= length;
  }
  return { pairs, limited: false };
}

export function recentChatContext(
  messages: readonly Message[],
  limit?: number,
  end = messages.length,
): ContextWindow {
  return selectHistory(exchanges(messages, end), limit);
}

export function canContinueLastPair(messages: readonly Message[], limit?: number) {
  const i = messages.length - 1;
  if (i < 1) return false;
  const latest = readPair(messages[i - 1], messages[i]);
  return !!latest && selectHistory([latest], limit).pairs.length === 1;
}

export function historyPayload(context: Pick<ContextWindow, 'pairs'>) {
  return context.pairs.flatMap(({ question, answer }) => [
    { role: 'user' as const, content: question },
    { role: 'assistant' as const, content: answer },
  ]);
}
