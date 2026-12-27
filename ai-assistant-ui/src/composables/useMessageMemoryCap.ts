import type { Ref } from 'vue';
import type { Message } from '../types/message';

export interface MessageMemoryCapOptions {
  maxMessagesInMemory?: number;
  maxTotalCharsInMemory?: number;
}

/** 与 AiAssistant Message 兼容的最小形状 */
export interface MemoryCapMessage {
  role?: Message['role'];
  meta?: Message['meta'];
  content?: string;
  contentArchive?: string;
}

/**
 * 限制内存中消息条数与总字符，避免长会话撑爆单页。
 */
export function useMessageMemoryCap(
  messages: Ref<MemoryCapMessage[]>,
  options: MessageMemoryCapOptions,
  clearRenderCache: () => void,
  onTrim?: () => void,
) {
  function messageCharFootprint(m: MemoryCapMessage): number {
    const c = m.content?.length ?? 0;
    const a = m.contentArchive?.length ?? 0;
    return c + a;
  }

  function countMessagesChars(arr: MemoryCapMessage[]): number {
    let n = 0;
    for (const m of arr) {
      n += messageCharFootprint(m);
    }
    return n;
  }

  function trimMessagesForMemoryCap() {
    let changed = false;
    const msgCap = options.maxMessagesInMemory ?? 200;
    if (msgCap > 0 && messages.value.length > msgCap) {
      messages.value = messages.value.slice(-msgCap);
      changed = true;
    }
    const charCap = options.maxTotalCharsInMemory ?? 4_000_000;
    if (charCap > 0 && messages.value.length > 0) {
      let acc = countMessagesChars(messages.value);
      if (acc > charCap) {
        let drop = 0;
        while (drop < messages.value.length - 1 && acc > charCap) {
          acc -= messageCharFootprint(messages.value[drop]);
          drop++;
        }
        if (drop > 0) {
          messages.value = messages.value.slice(drop);
          changed = true;
        }
      }
      if (messages.value.length === 1 && countMessagesChars(messages.value) > charCap) {
        const only = messages.value[0]!;
        // Keep the stream slot intact until its outcome is known. The final
        // trim runs on success, failure and user cancellation, including files.
        if (only.meta?.replyStatus !== 'streaming') {
          const full =
            typeof only.contentArchive === 'string' ? only.contentArchive : (only.content ?? '');
          only.contentArchive = undefined;
          only.content = full;
          if (full.length > charCap) {
            const end = Math.max(0, Math.floor(charCap) - 1);
            const last = full.charCodeAt(end - 1);
            only.content = full.slice(0, last >= 0xd800 && last <= 0xdbff ? end - 1 : end) + '…';
            if (only.role === 'assistant') {
              only.meta = { ...only.meta, replyStatus: 'truncated' };
              delete only.meta.answerChars;
            }
          }
          changed = true;
        }
      }
    }
    if (changed) {
      clearRenderCache();
      onTrim?.();
    }
  }

  return { trimMessagesForMemoryCap };
}
