/** Host-managed chat, file and translation actions with one in-flight request per instance. */
import { ref, inject, onMounted, onScopeDispose, watch, shallowRef, readonly } from 'vue';
import type { AiAssistantOptions } from '../types/options';
import type { ChatPayload, ChatResult, FileUploadResponse } from '../utils/api';
import { postChat, streamChat, uploadFile as uploadFileApi } from '../utils/api';
import { historyPayload, selectHistory, type HistoryPair } from './chatContext';
import { isDatabaseQuestion } from './privateDatabaseHistory';
import { createAnswerBuffer } from './replyText';

export interface ConversationOptions {
  /** Remember up to six successful ordinary text exchanges in this instance only. */
  rememberChat?: boolean;
}

export interface ChatTurnOptions {
  /** Omit prior messages and exclude this exchange from future history. */
  separate?: boolean;
}

export interface StreamOptions extends ChatTurnOptions {
  action?: 'translate' | 'summarize' | 'chat';
  targetLang?: string;
}

function chatAnswer(payload: ChatPayload) {
  if (payload.action === 'chat' && !isDatabaseQuestion(payload.text)) return createAnswerBuffer();
}

function useLocalHistory(
  rememberChat: boolean,
  options: AiAssistantOptions,
  current: (signal: AbortSignal) => boolean,
) {
  const history = shallowRef<HistoryPair[]>([]);
  function prepare(payload: ChatPayload, separate?: boolean) {
    const question = payload.text;
    if (
      !rememberChat ||
      separate ||
      payload.action !== 'chat' ||
      !question?.trim() ||
      isDatabaseQuestion(question)
    )
      return;
    if (history.value.length) payload.history = historyPayload({ pairs: history.value });
    return (signal: AbortSignal, answer: string) => {
      if (!current(signal) || !answer.trim()) return;
      history.value = selectHistory(
        [{ question, answer }, ...history.value.slice().reverse()],
        options.maxHistoryChars,
      ).pairs;
    };
  }

  watch(
    () => options.maxHistoryChars,
    (limit) => {
      history.value = selectHistory(history.value.slice().reverse(), limit).pairs;
    },
    { flush: 'sync' },
  );

  return { history, prepare };
}

export function useAiAssistant({ rememberChat = false }: ConversationOptions = {}) {
  const options = inject<AiAssistantOptions>('ai-assistant-options', {});
  const loading = ref(false);
  const result = ref('');
  const error = ref('');
  let active: AbortController | undefined;
  let disposed = false;

  const { history, prepare } = useLocalHistory(
    rememberChat,
    options,
    (signal) => active?.signal === signal,
  );

  function reset() {
    const previous = active;
    active = undefined;
    result.value = '';
    error.value = '';
    loading.value = false;
    previous?.abort();
  }

  /** Stop an active request and discard its partial output. Completed results are unchanged. */
  function cancel() {
    if (active) reset();
  }

  /** Start over without retaining any answer or in-flight result from this conversation. */
  function clearConversation() {
    history.value = [];
    reset();
  }

  // Invalidate synchronously, including a switch away and back in the same tick.
  watch(
    [
      () => options.baseUrl,
      () => options.accessToken,
      () => options.tenantId,
      () => options.scopeKey,
      () => options.knowledge?.scopeKey,
    ],
    clearConversation,
    { flush: 'sync' },
  );
  onMounted(() => {
    if (typeof window !== 'undefined') window.addEventListener('pagehide', clearConversation);
  });
  onScopeDispose(() => {
    disposed = true;
    if (typeof window !== 'undefined') window.removeEventListener('pagehide', clearConversation);
    clearConversation();
  });

  async function run(task: (signal: AbortSignal) => Promise<void>) {
    if (disposed || active) return;
    const controller = new AbortController();
    active = controller;
    loading.value = true;
    error.value = '';
    result.value = '';
    try {
      if (active === controller) await task(controller.signal);
    } catch (e: unknown) {
      if (active === controller) {
        result.value = '';
        error.value = e instanceof Error ? e.message : String(e);
      }
    } finally {
      // An adapter can settle after abort, even after a replacement request starts.
      if (active === controller) {
        active = undefined;
        loading.value = false;
      }
    }
  }

  function publish(signal: AbortSignal, res: ChatResult | FileUploadResponse, fallback: string) {
    if (active?.signal !== signal) return;
    if (res.success) result.value = res.result ?? '';
    else error.value = res.error || fallback;
  }

  function callAction(payload: ChatPayload, fallback: string, opts?: ChatTurnOptions) {
    return run(async (signal) => {
      const remember = prepare(payload, opts?.separate);
      const res = await postChat(
        options.baseUrl ?? '/ai-assistant',
        payload,
        options.accessToken,
        options.tenantId,
        signal,
      );
      if (active?.signal !== signal) return;
      const reply = res.success && chatAnswer(payload);
      if (!reply) return publish(signal, res, fallback);
      reply.push(typeof res.result === 'string' ? res.result : '');
      result.value = reply.finish();
      remember?.(signal, result.value);
    });
  }

  const translate = (text: string, targetLang = 'zh') =>
    callAction({ action: 'translate', text, targetLang }, 'Translation failed');
  const summarize = (text: string) =>
    callAction({ action: 'summarize', text }, 'Summarization failed');
  const chat = (text: string, opts?: ChatTurnOptions) =>
    callAction({ action: 'chat', text }, 'Chat failed', opts);

  function stream(text: string, opts: StreamOptions = {}) {
    const { action = 'chat', targetLang = 'zh' } = opts;
    return run(async (signal) => {
      const payload = { action, text, targetLang };
      const remember = prepare(payload, opts.separate);
      const reply = chatAnswer(payload);
      for await (const chunk of streamChat(
        options.baseUrl ?? '/ai-assistant',
        payload,
        options.accessToken,
        signal,
        undefined,
        options.tenantId,
      )) {
        if (active?.signal !== signal) break;
        result.value = reply ? reply.push(chunk) : result.value + chunk;
      }
      if (active?.signal !== signal) return;
      if (reply) result.value = reply.finish();
      remember?.(signal, result.value);
    });
  }

  function upload(file: File, action: 'summarize' | 'translate' = 'summarize', targetLang = 'zh') {
    return run(async (signal) => {
      const res = await uploadFileApi(
        options.baseUrl ?? '/ai-assistant',
        file,
        action,
        targetLang,
        options.accessToken,
        options.tenantId,
        undefined,
        undefined,
        undefined,
        signal,
      );
      publish(signal, res, 'File processing failed');
    });
  }

  return {
    loading,
    result,
    error,
    history: readonly(history),
    translate,
    summarize,
    chat,
    stream,
    upload,
    cancel,
    clearConversation,
  };
}
