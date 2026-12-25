/** Host-managed chat, file and translation actions with one in-flight request per instance. */
import { ref, inject, onMounted, onScopeDispose, watch } from 'vue';
import type { AiAssistantOptions } from '../types/options';
import type { ChatPayload, ChatResult, FileUploadResponse } from '../utils/api';
import { postChat, streamChat, uploadFile as uploadFileApi } from '../utils/api';

export interface StreamOptions {
  action?: 'translate' | 'summarize' | 'chat';
  targetLang?: string;
}

export function useAiAssistant() {
  const options = inject<AiAssistantOptions>('ai-assistant-options', {});
  const loading = ref(false);
  const result = ref('');
  const error = ref('');
  let active: AbortController | undefined;
  let disposed = false;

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

  // Invalidate synchronously, including a switch away and back in the same tick.
  watch(
    [
      () => options.baseUrl,
      () => options.accessToken,
      () => options.tenantId,
      () => options.scopeKey,
      () => options.knowledge?.scopeKey,
    ],
    reset,
    { flush: 'sync' },
  );
  onMounted(() => {
    if (typeof window !== 'undefined') window.addEventListener('pagehide', reset);
  });
  onScopeDispose(() => {
    disposed = true;
    if (typeof window !== 'undefined') window.removeEventListener('pagehide', reset);
    reset();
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
      if (active === controller) error.value = e instanceof Error ? e.message : String(e);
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

  function callAction(payload: ChatPayload, fallback: string) {
    return run(async (signal) => {
      const res = await postChat(
        options.baseUrl ?? '/ai-assistant',
        payload,
        options.accessToken,
        options.tenantId,
        signal,
      );
      publish(signal, res, fallback);
    });
  }

  const translate = (text: string, targetLang = 'zh') =>
    callAction({ action: 'translate', text, targetLang }, 'Translation failed');
  const summarize = (text: string) =>
    callAction({ action: 'summarize', text }, 'Summarization failed');
  const chat = (text: string) => callAction({ action: 'chat', text }, 'Chat failed');

  function stream(text: string, opts: StreamOptions = {}) {
    const { action = 'chat', targetLang = 'zh' } = opts;
    return run(async (signal) => {
      for await (const chunk of streamChat(
        options.baseUrl ?? '/ai-assistant',
        { action, text, targetLang },
        options.accessToken,
        signal,
        undefined,
        options.tenantId,
      )) {
        if (active?.signal !== signal) break;
        result.value += chunk;
      }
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

  return { loading, result, error, translate, summarize, chat, stream, upload, cancel };
}
