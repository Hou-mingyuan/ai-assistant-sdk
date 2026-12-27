import { AiAssistantApiError } from '../utils/apiErrors';
import type { Message } from '../types/message';
import type { I18nMessages } from '../utils/i18n/types';
import { stripInternalToolTrace } from './sendStreamHelpers';

export function replyWarning(message: Message, t: I18nMessages) {
  const meta = message.meta;
  if (meta?.replyStatus === 'truncated') return t.answerTruncated;
  if (meta?.replyStatus === 'interrupted') return t.answerInterrupted;
  if (meta?.replyStatus === 'stopped' && meta.historyScope !== 'database') return t.answerStopped;
}

// Protocol metadata is not answer text. Keep only a possible split delimiter
// between reads. In particular, never re-scan a growing reasoning trace.
const markers = ['<think>', '<tool_call>', '<tool_result>', '<agent_step>'];
const opening = /<(think|tool_call|tool_result|agent_step)(?:\s|>)/i;
const longestDelimiter = '</tool_result>'.length;

export function createReplyText() {
  let tail = '';
  let closing = '';
  let end: RegExp | undefined;

  function push(chunk: string) {
    let rest = tail + chunk;
    tail = '';
    let text = '';
    while (rest) {
      const match = (end ?? opening).exec(rest);
      if (!match) {
        const i = rest.lastIndexOf('<');
        if (i >= 0 && rest.length - i < longestDelimiter) {
          const suffix = rest.slice(i).toLowerCase();
          if (end ? closing.startsWith(suffix) : markers.some((tag) => tag.startsWith(suffix))) {
            tail = rest.slice(i);
            rest = rest.slice(0, i);
          }
        }
        if (!end) text += rest;
        break;
      }
      if (end) {
        end = undefined;
      } else {
        text += rest.slice(0, match.index);
        const tag = match[1].toLowerCase();
        closing = '</' + tag + '>';
        end = new RegExp(closing, 'i');
      }
      rest = rest.slice(match.index + match[0].length);
    }
    return text;
  }

  // An ambiguous final '<' in a comparison is still ordinary text. Once a
  // control block has actually begun, its unfinished content stays private.
  return { push, finish: () => (end ? '' : tail), incomplete: () => !!end };
}

/** Collect an ordinary answer for host-managed chat and file Q&A. */
export function createAnswerBuffer() {
  const reply = createReplyText();
  let body = '';
  let mayContainCalls = false;
  function append(delta: string) {
    // A cap_* marker can straddle two chunks. Ordinary text keeps its original
    // spacing and does not need a full scan for each incoming token.
    if (!mayContainCalls) mayContainCalls = /cap_/i.test(body.slice(-3) + delta);
    body += delta;
    return mayContainCalls ? stripInternalToolTrace(body) : body;
  }
  function finish() {
    if (reply.incomplete())
      throw new AiAssistantApiError('Incomplete response.', 200, 'STREAM_INCOMPLETE');
    const answer = append(reply.finish());
    if (!answer.trim()) throw new AiAssistantApiError('Empty response.', 200, 'EMPTY_RESPONSE');
    return answer;
  }
  return { push: (chunk: string) => append(reply.push(chunk)), finish };
}
