import { nextTick, shallowRef, watch, type Ref } from 'vue';
import type { Message } from '../types/message';

/**
 * Per-message chat orchestration extracted from the main AiAssistant SFC.
 *
 * The hook owns the small "what happens when the user clicks a per-message
 * button" surface: stop the in-flight stream, retry / regenerate, edit-and-
 * resend, feedback. The hot path of building the request body and consuming
 * the streamed response is intentionally NOT inside the hook — that lives in
 * the parent component's {@link UseChatOrchestratorDeps.send} callback so the
 * hook stays mockable in tests and free of heavy dependencies.
 *
 * The {@code streamAbortController} is exposed via getter / setter so the
 * parent can keep it as a plain {@code let} variable (it gets reassigned on
 * every send) without forcing a full ref refactor.
 */
export interface UseChatOrchestratorDeps {
  messages: Ref<Message[]>;
  loading: Ref<boolean>;
  input: Ref<string>;
  editingMsgIdx: Ref<number | null>;
  editingText: Ref<string>;
  clearRenderCache: () => void;
  send: () => Promise<void> | void;
  /** An editor which can replay the original request without using the bottom composer. */
  submitEdit?: (index: number, text: string) => boolean;
  /** Replay an existing user turn without changing the current draft. */
  resend: (userIndex: number) => Promise<void> | void;
  getStreamAbortController: () => AbortController | null;
  setStreamAbortController: (controller: AbortController | null) => void;
  setStreamStoppedByUser: (stopped: boolean) => void;
  emitFeedback: (payload: { index: number; value: 'up' | 'down' | null }) => void;
  /** Optional override for assistant error-message prefixes; defaults cover en/zh/ja/ko. */
  errorPrefixes?: readonly string[];
}

const DEFAULT_ERROR_PREFIXES: readonly string[] = ['Error:', '错误:', 'エラー:', '오류:'];

export function useChatOrchestrator(deps: UseChatOrchestratorDeps) {
  function stopGenerate() {
    const controller = deps.getStreamAbortController();
    if (!controller) return;
    deps.setStreamStoppedByUser(true);
    controller.abort('user-stop');
    if (deps.getStreamAbortController() === controller) deps.setStreamAbortController(null);
  }

  function isErrorMessage(msg: Message): boolean {
    if (msg.role !== 'assistant') return false;
    if (msg.meta?.replyStatus) {
      return msg.meta.replyStatus === 'failed' || msg.meta.replyStatus === 'interrupted';
    }
    const prefixes = deps.errorPrefixes ?? DEFAULT_ERROR_PREFIXES;
    return prefixes.some((p) => msg.content.startsWith(p));
  }

  function regenerateAt(globalIdx: number) {
    if (deps.loading.value) return;
    const assistantMsg = deps.messages.value[globalIdx];
    if (!assistantMsg || assistantMsg.role !== 'assistant') return;

    let userIdx = globalIdx - 1;
    while (userIdx >= 0 && deps.messages.value[userIdx].role !== 'user') {
      userIdx--;
    }
    if (userIdx < 0) return;

    void deps.resend(userIdx);
  }

  function retryLastError(globalIdx: number) {
    if (deps.loading.value) return;
    const msg = deps.messages.value[globalIdx];
    if (!msg || !isErrorMessage(msg)) return;
    regenerateAt(globalIdx);
  }

  // A trimmed or regenerated conversation can reuse a row for an unrelated file.
  const editingMessage = shallowRef<Message>();
  watch(
    () => (editingMessage.value ? deps.messages.value.indexOf(editingMessage.value) : -1),
    (index) => {
      if (index < 0) cancelEdit();
      else deps.editingMsgIdx.value = index;
    },
    { flush: 'sync' },
  );

  function startEdit(globalIdx: number) {
    if (deps.loading.value) return;
    const msg = deps.messages.value[globalIdx];
    if (!msg || msg.role !== 'user') return;
    const raw =
      msg.request?.kind === 'file'
        ? msg.request.question
        : msg.request?.kind === 'chat'
          ? (msg.request.payload.text ?? msg.content)
          : (msg.contentArchive ?? msg.content).replace(/^🖼️\s*/, '');
    editingMessage.value = msg;
    deps.editingMsgIdx.value = globalIdx;
    deps.editingText.value = raw;
  }

  function cancelEdit() {
    editingMessage.value = undefined;
    deps.editingMsgIdx.value = null;
    deps.editingText.value = '';
  }

  function confirmEditAndResend(globalIdx: number) {
    const newText = deps.editingText.value.trim();
    if (!newText || deps.loading.value || deps.editingMsgIdx.value !== globalIdx) return;
    if (!editingMessage.value || deps.messages.value[globalIdx] !== editingMessage.value) {
      cancelEdit();
      return;
    }
    if (deps.submitEdit) {
      if (deps.submitEdit(globalIdx, newText)) cancelEdit();
      return;
    }
    cancelEdit();
    deps.messages.value.splice(globalIdx);
    deps.clearRenderCache();
    deps.input.value = newText;
    nextTick(() => {
      void deps.send();
    });
  }

  function setFeedback(globalIdx: number, value: 'up' | 'down') {
    const msg = deps.messages.value[globalIdx];
    if (!msg || msg.role !== 'assistant') return;
    msg.feedback = msg.feedback === value ? undefined : value;
    deps.emitFeedback({ index: globalIdx, value: msg.feedback ?? null });
  }

  return {
    stopGenerate,
    isErrorMessage,
    regenerateAt,
    retryLastError,
    startEdit,
    cancelEdit,
    confirmEditAndResend,
    setFeedback,
  };
}
