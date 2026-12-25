/**
 * Streaming send pipeline extracted from the main AiAssistant SFC.
 *
 * The hot path that builds the chat payload, kicks off the SSE/WS stream,
 * applies streamed chunks to the assistant bubble (with rAF coalescing),
 * normalises service errors, and ties the URL-preview side-channel back to
 * the same assistant bubble used to live inline in `AiAssistant.vue`. Pull
 * it out here so:
 *
 * 1. The SFC's `<script setup>` shrinks (87 KB ➜ smaller, easier to read).
 * 2. The branch heavy error-normalisation / tool-trace stripping helpers
 *    become independently unit-testable without mounting a Vue component.
 * 3. The send-orchestration dependency surface (`UseSendStreamDeps`) is
 *    explicit, so future regressions are caught by TypeScript.
 *
 * The hook only owns the *send* path itself. Per-message buttons
 * (stop / retry / edit / feedback) stay in {@link useChatOrchestrator}, and
 * the assistant bubble rendering helpers (`hasVisibleAssistantContent` &
 * `sanitizeAssistantContent`) are re-exported from the hook so the SFC
 * template can keep its existing prop bindings unchanged.
 */
import { computed, type ComputedRef, type Ref, ref, watch } from 'vue';

import type { AiAssistantOptions } from '../index';
import type { ChatPayload, ChatRuntimeMeta, UrlPreviewResult } from '../utils/api';
import type { I18nMessages } from '../utils/i18n';
import { type Message, extractThinking } from '../types/message';
import { isDatabaseQuestion } from './privateDatabaseHistory';
import { historyPayload, recentChatContext, type HistoryChoice } from './chatContext';
import { parseDatabaseTable } from '../utils/databaseResult';
import { AiAssistantApiError } from '../utils/apiErrors';
import { MAX_QUERY_FRAME } from '../utils/chatStreamReader';
import {
  hasVisibleAssistantContent,
  isAssistantAbortError,
  isScreenshotAnalysisRequest,
  normalizeAssistantServiceError,
  sanitizeAssistantContent,
  shouldWarnForVisionModel,
} from './sendStreamHelpers';
import { collectPageContextText, collectSmartPageContext } from '../utils/pageContextDom';
import {
  collectPageSnapshotMarkdown,
  isDirectPageSnapshotRequest,
  isPageSnapshotContextRequest,
} from '../utils/pageSnapshotDom';
// R3 (2026-06): the pure model-capability + content-sanitisation helpers moved
// to ./sendStreamHelpers. Re-export them here so './useSendStream' (and the
// existing spec) keep their public surface unchanged.
export {
  countBraceBalance,
  hasVisibleAssistantContent,
  isAssistantAbortError,
  isScreenshotAnalysisRequest,
  isVisionCapableModel,
  normalizeAssistantServiceError,
  sanitizeAssistantContent,
  shouldWarnForVisionModel,
  stripInternalToolTrace,
} from './sendStreamHelpers';

const STREAM_FLUSH_MIN_INTERVAL_MS = 48;

export interface UseSendStreamDeps {
  /** Mutable conversation buffer (push user then assistant entries). */
  messages: Ref<Message[]>;
  /** Two-way input box ref; cleared on send. */
  input: Ref<string>;
  /** Spinner / disable-button gate; set true on entry, false on finally. */
  loading: Ref<boolean>;
  /** Session header label (auto-set from first user prompt). */
  sessionTitle: Ref<string>;
  /** Active multi-session id, sent as `sessionId` for server-side memory. */
  activeSessionId: Ref<string>;
  /** Identity and clear/reset generation shared by all replies in this view. */
  getDatabaseScope?: () => number;
  /** Current request action: translate / summarize / chat. */
  mode: Ref<'translate' | 'summarize' | 'chat'>;
  /** Translation target locale (used only when `mode === 'translate'`). */
  targetLang: Ref<string>;
  /** Optional chat-mode system prompt override (subject to server whitelist). */
  chatSystemPrompt: Ref<string>;
  /** Optional chat-mode model id; only attached if in `modelChoices`. */
  selectedChatModel: Ref<string>;
  /** Allowed-model whitelist; used to validate `selectedChatModel`. */
  modelChoices: Ref<string[]>;
  /** Server-side web search mode. */
  webSearchEnabled?: Ref<boolean>;
  /** Optional server-provided model capability map keyed by model id. */
  modelCapabilities?: Ref<Record<string, string[]>>;
  /** Pending base64 images (data URI); attached to payload then cleared. */
  pendingImageDataList: Ref<string[]>;
  /** Pending image thumbnail previews for message history rendering. */
  pendingImageThumbs: Ref<string[]>;
  /** Host-merged user options (baseUrl / accessToken / maxUserMessageChars). */
  options: AiAssistantOptions;
  /** Optional dynamic base URL resolver (falls back to `options.baseUrl`). */
  getEffectiveBaseUrl?: () => string;
  /** Optional dynamic access token / API key resolver (falls back to `options.accessToken`). */
  getEffectiveToken?: () => string | undefined;
  /** Allow sending manually entered model names not listed in `/models`. */
  allowCustomModel?: Ref<boolean>;
  /** Skip `/url-preview` side-channel (e.g. direct OpenAI-compatible mode). */
  disableUrlPreview?: Ref<boolean>;
  /** Computed locale messages bundle, re-evaluated on locale change. */
  t: ComputedRef<I18nMessages>;
  /** SSE-with-WS-fallback async generator factory. */
  streamWithFallback: (
    baseUrl: string,
    payload: ChatPayload,
    token?: string,
    signal?: AbortSignal,
    onMeta?: (meta: ChatRuntimeMeta) => void,
    tenantId?: string,
  ) => AsyncIterable<string>;
  /** Optional page-link preview fetcher (used to side-attach images). */
  fetchUrlPreview: (
    baseUrl: string,
    pageUrl: string,
    token?: string,
    tenantId?: string,
  ) => Promise<UrlPreviewResult>;
  /** Extract HTTP(S) URLs out of user text. */
  extractHttpUrls: (text: string) => string[];
  /** Heuristic: URL points at an image asset (jpg/png/svg/...). */
  isProbablyDirectImageUrl: (url: string) => boolean;
  /** Pick the first non-image URL (used as the preview target). */
  firstNonImageHttpUrl: (urls: string[]) => string | undefined;
  /** Upgrade http://img to https://img when the host page is on HTTPS. */
  preferHttpsImageUrlWhenPageIsSecure: (url: string) => string;
  /** Drop the pending image (called once the payload captures it). */
  clearPendingImage: () => void;
  /** Lightweight UI notification channel (toast). */
  notify?: (message: string, durationMs?: number) => void;
  /** Coalesced scroll-to-bottom; pass force=true to bypass the sticky check. */
  scrollToBottom: (force: boolean) => void;
  /** Drop oldest messages once the memory cap is reached. */
  trimMessagesForMemoryCap: () => void;
  /** Invalidate the rendered-markdown cache when content mutates. */
  clearRenderCache: () => void;
  /** Bubble errors out to host telemetry (`options.onAssistantError`). */
  reportAssistantError: (source: string, message: string) => void;
  /** Sync the multi-session tab title with `sessionTitle`. */
  updateActiveSessionTitle: (title: string) => void;
  /** Emit Vue `@send`. */
  emitSend: (payload: { action: string; text: string }) => void;
  /** Emit Vue `@response`. */
  emitResponse: (content: string) => void;
  /** Emit Vue `@error`. */
  emitError: (message: string) => void;
  /** Lazy getter so the parent can keep `let` semantics for the controller. */
  getStreamAbortController: () => AbortController | null;
  /** Setter for the abort controller (null after the request settles). */
  setStreamAbortController: (controller: AbortController | null) => void;
  /** Whether the user pressed Stop (mirrors abort intent for finally). */
  getStreamStoppedByUser: () => boolean;
  /** Set the stop flag (true on user-stop, false on each new send). */
  setStreamStoppedByUser: (stopped: boolean) => void;
  /**
   * User-toggled override for page-context attachment. When `false`, the
   * automatic `pageContextBlocks` collection is skipped for this send even if
   * `options.pageContextBlocks` is configured. Defaults to enabled when this
   * ref is omitted.
   */
  pageContextEnabled?: Ref<boolean>;
}

// eslint-disable-next-line max-lines-per-function
export function useSendStream(deps: UseSendStreamDeps) {
  /**
   * D5: 流式生成的起始时间戳（ms epoch）。
   * - send() 入口设为 Date.now()
   * - finally 块（包括 success / abort / error）设为 null
   * 模板侧 (`MessageList`) 用 (nowTick - streamStartedAt) 算 elapsed 秒数，
   * 配合 `msg.content.length` 给出"已生成 X 字 · Y.Ys"工具感反馈。
   */
  const streamStartedAt = ref<number | null>(null);

  /**
   * E2: TTFT (Time To First Token) ms 时间戳。
   * - 在 applyStreamToAssistantMessage 内首次收到非空 chunk 时 set
   * - finally 块重置为 null
   * 模板侧用 (firstTokenAt - streamStartedAt) / 1000 显示"首字 1.2s"，
   * 帮助用户感知模型延迟（特别是模型 cold start 或 RAG 重排序时）。
   */
  const firstTokenAt = ref<number | null>(null);

  function tNow(): I18nMessages {
    return deps.t.value;
  }

  /**
   * Coalesce streamed chunks to at most one DOM update per animation frame so
   * marked / DOMPurify only run once per frame. Returns the fully accumulated,
   * sanitised content for downstream emit('response').
   */
  async function applyStreamToAssistantMessage(
    slot: Message,
    stream: AsyncIterable<string>,
    canApply: () => boolean,
  ): Promise<string> {
    let pending = '';
    let raf = 0;
    let flushTimer: ReturnType<typeof setTimeout> | null = null;
    let lastFlushAt = 0;
    function flush() {
      raf = 0;
      if (!canApply()) return;
      lastFlushAt = performance.now();
      const sanitized = sanitizeAssistantContent(pending, tNow());
      const { thinking, content } = extractThinking(sanitized);
      slot.content = content;
      if (thinking) slot.thinking = thinking;
      deps.scrollToBottom(false);
    }
    function scheduleFlush() {
      const now = performance.now();
      const waitMs = Math.max(0, STREAM_FLUSH_MIN_INTERVAL_MS - (now - lastFlushAt));
      if (waitMs <= 0) {
        if (!raf) raf = requestAnimationFrame(flush);
        return;
      }
      if (!flushTimer) {
        flushTimer = setTimeout(() => {
          flushTimer = null;
          if (!raf) raf = requestAnimationFrame(flush);
        }, waitMs);
      }
    }
    try {
      for await (const chunk of stream) {
        if (!canApply()) break;
        pending += chunk;
        /* E2: 记录首字时间 - 在 chunk 到来时取，比 RAF flush 后取更准
         * （避免 flush 调度本身被计入延迟）。仅记录第一次。 */
        if (firstTokenAt.value == null && pending.length > 0) {
          firstTokenAt.value = Date.now();
        }
        scheduleFlush();
      }
    } finally {
      if (flushTimer) clearTimeout(flushTimer);
      if (raf) cancelAnimationFrame(raf);
      if (canApply()) {
        pending = sanitizeAssistantContent(pending, tNow());
        const { thinking, content } = extractThinking(pending);
        slot.content = content;
        if (thinking) slot.thinking = thinking;
        deps.scrollToBottom(false);
        deps.trimMessagesForMemoryCap();
      }
    }
    return pending;
  }

  /**
   * Append url-preview images to the assistant bubble. Skipped if every image
   * is already present (defends against the url-preview promise and the
   * stream-done branch racing each other and appending twice).
   */
  function appendUrlPreviewImagesToAssistant(aiIdx: number, imgs: string[]) {
    if (!imgs.length) return;
    const m = deps.messages.value[aiIdx];
    if (m?.role !== 'assistant') return;
    const lines = imgs
      .filter(Boolean)
      .map((u) => `![](${deps.preferHttpsImageUrlWhenPageIsSecure(u)})`);
    if (lines.length && lines.every((line) => m.content.includes(line))) return;
    const note = tNow().urlPreviewImagesNote;
    const md = [`> ${note}`, '', ...lines].join('\n\n');
    const base = (m.contentArchive ?? m.content).trim();
    deps.messages.value[aiIdx] = {
      role: 'assistant',
      content: `${base}\n\n${md}`,
      timestamp: m.timestamp,
      contentArchive: m.contentArchive,
      feedback: m.feedback,
      meta: m.meta,
    };
    deps.clearRenderCache();
    deps.trimMessagesForMemoryCap();
  }

  function resolveBaseUrl(): string {
    return deps.getEffectiveBaseUrl ? deps.getEffectiveBaseUrl() : deps.options.baseUrl || '';
  }

  function resolveAccessToken(): string | undefined {
    return deps.getEffectiveToken ? deps.getEffectiveToken() : deps.options.accessToken;
  }

  function normalizeUserTextForSend(): string {
    const text = deps.input.value.trim();
    if (!text || deps.loading.value || !resolveBaseUrl()) return '';
    return text;
  }

  function attachDirectImageUrlsToUserEntry(userEntry: Message, text: string) {
    let content = text;
    for (const u of deps.extractHttpUrls(text)) {
      if (deps.isProbablyDirectImageUrl(u) && !content.includes(`![](${u})`)) {
        const disp = deps.preferHttpsImageUrlWhenPageIsSecure(u);
        content += `\n\n![](${disp})`;
      }
    }
    userEntry.content = content;
  }

  function applySelectedModel(payload: ChatPayload, hasImageAttachment: boolean) {
    const mid = deps.selectedChatModel.value.trim();
    if (mid && (deps.allowCustomModel?.value || deps.modelChoices.value.includes(mid))) {
      payload.model = mid;
      const hasServerVisionCapability = modelHasCapability(mid, 'vision');
      if (
        !hasServerVisionCapability &&
        shouldWarnForVisionModel(mid, hasImageAttachment, deps.options.visionCapableModels)
      ) {
        deps.notify?.(tNow().visionModelWarning.replace('{model}', mid), 4200);
      }
    }
  }

  // A short follow-up can need the conversation without needing a new DOM snapshot.
  function skipPageCapture(text: string) {
    const normalized = text.trim().replace(/\s+/g, '');
    if (!normalized || normalized.length > 32) return false;
    return !/(分析|总结|翻译|页面|截图|文件|代码|为什么|如何|怎么|列出|报告|搜索|联网|http|https)/i.test(
      normalized,
    );
  }

  const historyChoice = ref<HistoryChoice>('include');
  const chatContext = computed(() =>
    recentChatContext(deps.messages.value, deps.options.maxHistoryChars),
  );
  const showChatContext = computed(() => {
    const text = deps.input.value.trim();
    return (
      !!text &&
      !deps.loading.value &&
      deps.mode.value === 'chat' &&
      !isDatabaseQuestion(text) &&
      !isDirectPageSnapshotRequest(text) &&
      !/^\/fill(?:\s|$)/i.test(text) &&
      (chatContext.value.pairs.length > 0 || chatContext.value.limited)
    );
  });
  watch(
    [
      () => deps.activeSessionId.value,
      () => deps.getDatabaseScope?.(),
      () => !deps.input.value.trim(),
    ],
    () => {
      historyChoice.value = 'include';
    },
    { flush: 'sync' },
  );

  function applyChatModePayloadOptions(
    payload: ChatPayload,
    hasImageAttachment: boolean,
    choice: HistoryChoice,
    before: number,
    replay: boolean,
  ) {
    applySelectedModel(payload, hasImageAttachment);
    delete payload.history;
    delete payload.sessionId;
    if (payload.action !== 'chat') return;
    const sp = deps.chatSystemPrompt.value.trim();
    if (sp) payload.systemPrompt = sp;
    if (choice === 'separate' || (deps.options.maxHistoryChars ?? 1) <= 0) return;
    const context = recentChatContext(deps.messages.value, deps.options.maxHistoryChars, before);
    if (context.pairs.length || replay) payload.history = historyPayload(context);
    if (deps.activeSessionId.value && !context.limited)
      payload.sessionId = deps.activeSessionId.value;
  }

  function modelHasCapability(model: string, capability: string) {
    const caps =
      deps.modelCapabilities?.value[model] ?? deps.modelCapabilities?.value[model.trim()] ?? [];
    return caps.some((cap) => cap.toLowerCase() === capability.toLowerCase());
  }

  function applyPageContextPayloadOptions(
    payload: ChatPayload,
    text: string,
    hasImageInput = false,
  ) {
    const pageContextEnabled = deps.pageContextEnabled?.value ?? true;
    if (!pageContextEnabled) return;
    if (!hasImageInput && skipPageCapture(text)) return;
    const minChars = deps.options.pageContextMinUserChars ?? 0;
    if (text.length < minChars) return;
    let ctx = '';
    if (deps.options.pageContextBlocks?.length) {
      const ctxOpts = {
        blocks: deps.options.pageContextBlocks,
        maxCharsPerBlock: deps.options.pageContextMaxCharsPerBlock,
        maxTotalChars: deps.options.pageContextMaxTotalChars,
      };
      ctx = deps.options.smartPageContext
        ? collectSmartPageContext(ctxOpts)
        : collectPageContextText(ctxOpts);
    }
    if (
      !ctx &&
      (isPageSnapshotContextRequest(text) || (hasImageInput && isScreenshotAnalysisRequest(text)))
    ) {
      ctx = collectPageSnapshotMarkdown({
        maxChars: deps.options.pageContextMaxTotalChars ?? 12000,
      });
    }
    if (ctx) payload.pageContext = ctx;
  }

  function completeLocalPageSnapshot(text: string): boolean {
    if (!isDirectPageSnapshotRequest(text)) return false;
    const requestStartedAt = Date.now();
    const snapshot = collectPageSnapshotMarkdown({
      maxChars: deps.options.pageContextMaxTotalChars ?? 12000,
    });
    if (!snapshot) return false;

    const requestModel =
      deps.selectedChatModel.value.trim() &&
      deps.modelChoices.value.includes(deps.selectedChatModel.value.trim())
        ? deps.selectedChatModel.value.trim()
        : undefined;
    const completedAt = Date.now();
    deps.messages.value.push({ role: 'user', content: text, timestamp: requestStartedAt });
    deps.messages.value.push({
      role: 'assistant',
      content: snapshot,
      timestamp: completedAt,
      meta: {
        model: requestModel,
        requestedModel: requestModel,
        elapsedMs: completedAt - requestStartedAt,
        ttftMs: completedAt - requestStartedAt,
      },
    });
    deps.input.value = '';
    deps.emitSend({ action: 'chat', text });
    deps.emitResponse(snapshot);
    deps.clearRenderCache();
    deps.trimMessagesForMemoryCap();
    deps.scrollToBottom(true);
    if (!deps.sessionTitle.value && text.trim()) {
      const raw = text.replace(/\n+/g, ' ').trim();
      deps.sessionTitle.value = raw.length > 20 ? raw.slice(0, 20) + '…' : raw;
      deps.updateActiveSessionTitle(deps.sessionTitle.value);
    }
    return true;
  }

  function prepareSendRequest(text: string, replayIndex?: number, correction = false) {
    const replay = replayIndex === undefined ? undefined : deps.messages.value[replayIndex];
    const userEntry: Message = { role: 'user', content: text, timestamp: Date.now() };
    const action =
      replay?.request?.kind === 'chat'
        ? (replay.request.payload.action ?? 'chat')
        : deps.mode.value;
    const databaseTurn = action === 'chat' && isDatabaseQuestion(text);
    const choice = replay ? (replay.meta?.historyChoice ?? 'include') : historyChoice.value;
    const before = replayIndex ?? deps.messages.value.length;
    if (databaseTurn) userEntry.meta = { historyScope: 'database' };
    else if (choice === 'separate') userEntry.meta = { historyChoice: choice };
    if (!replay) deps.messages.value.push(userEntry);

    if (!replay && !databaseTurn) attachDirectImageUrlsToUserEntry(userEntry, text);
    if (!replay && !correction) deps.input.value = '';
    deps.loading.value = true;
    deps.scrollToBottom(true);

    const imageDataListForPayload = correction
      ? []
      : replay
        ? replay.request?.kind === 'chat'
          ? (replay.request.payload.imageDataList ??
            (replay.request.payload.imageData ? [replay.request.payload.imageData] : []))
          : (replay.imageThumbs ?? (replay.imageThumb ? [replay.imageThumb] : []))
        : deps.pendingImageDataList.value.filter(Boolean);
    const imageThumbsForMessage = deps.pendingImageThumbs.value.slice(
      0,
      imageDataListForPayload.length,
    );
    if (imageThumbsForMessage.length > 0) {
      userEntry.imageThumb = imageThumbsForMessage[0];
      userEntry.imageThumbs = imageThumbsForMessage;
    }
    if (!replay && !correction) deps.clearPendingImage();

    const payload: ChatPayload =
      replay?.request?.kind === 'chat'
        ? { ...replay.request.payload }
        : {
            action: deps.mode.value,
            text,
            targetLang: deps.targetLang.value,
          };
    if (imageDataListForPayload.length > 0) {
      payload.imageData = imageDataListForPayload[0];
      payload.imageDataList = imageDataListForPayload;
    }
    if (databaseTurn) {
      const scopedUser = replay ?? userEntry;
      scopedUser.meta = { ...scopedUser.meta, historyScope: 'database' };
      applySelectedModel(payload, imageDataListForPayload.length > 0);
      // Regenerated legacy requests can still carry optional context from storage.
      delete payload.history;
      delete payload.sessionId;
      delete payload.webSearch;
      delete payload.pageContext;
    } else {
      applyChatModePayloadOptions(
        payload,
        imageDataListForPayload.length > 0,
        choice,
        before,
        !!replay,
      );
      if (deps.mode.value === 'chat' && deps.webSearchEnabled?.value) {
        payload.webSearch = true;
      }
      applyPageContextPayloadOptions(payload, text, imageDataListForPayload.length > 0);
    }

    if (!replay) {
      const { history: _history, sessionId: _sessionId, ...original } = payload;
      userEntry.request = { kind: 'chat', payload: original };
    }

    const requestStartedAt = Date.now();
    const requestModel =
      typeof payload.model === 'string' && payload.model.trim() ? payload.model.trim() : undefined;
    const assistantMsg: Message = {
      role: 'assistant',
      content: '',
      timestamp: requestStartedAt,
      meta: {
        ...(databaseTurn && { historyScope: 'database' as const }),
        model: requestModel,
        requestedModel: requestModel,
        webSearchEnabled: payload.webSearch === true ? true : undefined,
      },
    };
    deps.messages.value.push(assistantMsg);
    const msgIndex = deps.messages.value.length - 1;
    deps.scrollToBottom(true);
    return { payload, requestStartedAt, msgIndex, databaseTurn };
  }

  function startUrlPreviewSideChannel(
    text: string,
    getReplyIndex: () => number,
    getStreamDone: () => boolean,
    setPreviewImages: (imgs: string[]) => void,
  ) {
    if (deps.disableUrlPreview?.value) return;
    const pageUrl = deps.firstNonImageHttpUrl(deps.extractHttpUrls(text));
    const baseUrl = resolveBaseUrl();
    if (!pageUrl || !baseUrl) return;
    deps
      .fetchUrlPreview(baseUrl, pageUrl, resolveAccessToken(), deps.options.tenantId)
      .then((r) => {
        const msgIndex = getReplyIndex();
        if (msgIndex < 0) return;
        if (r.success === false) return;
        const imgs =
          r.imageUrls && r.imageUrls.length > 0 ? r.imageUrls : r.imageUrl ? [r.imageUrl] : [];
        if (!imgs.length) return;
        setPreviewImages(imgs);
        /* 用户气泡保持用户原文（仅链接等）；预览图只挂助手回复，避免标题/摘要把用户消息撑成整页 */
        if (getStreamDone()) {
          appendUrlPreviewImagesToAssistant(msgIndex, imgs);
          deps.scrollToBottom(false);
        }
      })
      .catch(() => {
        /* URL preview is optional; ignore preview failures. */
      });
  }

  function handleStreamSuccess(
    fullContent: string,
    text: string,
    msgIndex: number,
    requestStartedAt: number,
    urlPreviewImgs: string[],
  ) {
    /* 流式正文为空时若先插图再被「无响应」覆盖，会丢掉预览图 */
    const visibleContent = deps.messages.value[msgIndex]?.content ?? fullContent;
    const hasContent =
      deps.messages.value[msgIndex]?.meta?.historyScope === 'database'
        ? !!visibleContent.trim()
        : hasVisibleAssistantContent(visibleContent, tNow());
    if (!hasContent && !urlPreviewImgs.length) {
      const prevSlot = deps.messages.value[msgIndex];
      const emptyResponse =
        prevSlot?.meta?.visionInputCount && prevSlot.meta.visionInputCount > 0
          ? tNow().visionEmptyResponse || 'The model returned an empty vision result'
          : tNow().noResponse;
      deps.messages.value[msgIndex] = {
        role: 'assistant',
        content: emptyResponse,
        thinking: prevSlot?.thinking,
        toolCalls: prevSlot?.toolCalls,
        agentSteps: prevSlot?.agentSteps,
        timestamp: prevSlot?.timestamp,
        contentArchive: prevSlot?.contentArchive,
        feedback: prevSlot?.feedback,
        meta: withResponseTiming(prevSlot?.meta, requestStartedAt),
      };
    } else {
      stampAssistantMeta(msgIndex, requestStartedAt);
      const reply = deps.messages.value[msgIndex];
      if (
        hasContent &&
        reply?.meta &&
        reply.meta.historyScope !== 'database' &&
        (deps.options.maxHistoryChars ?? 1) > 0
      ) {
        reply.meta.answerChars = visibleContent.length;
      }
      appendUrlPreviewImagesToAssistant(msgIndex, urlPreviewImgs);
    }
    if (urlPreviewImgs.length) deps.scrollToBottom(false);
    if (
      deps.messages.value[msgIndex]?.meta?.historyScope !== 'database' &&
      !deps.sessionTitle.value &&
      text.trim()
    ) {
      const raw = text.replace(/\n+/g, ' ').trim();
      deps.sessionTitle.value = raw.length > 20 ? raw.slice(0, 20) + '…' : raw;
      deps.updateActiveSessionTitle(deps.sessionTitle.value);
    }
    deps.emitResponse(fullContent);
  }

  function applyRuntimeMeta(msgIndex: number, meta: ChatRuntimeMeta) {
    const current = deps.messages.value[msgIndex];
    if (!current || current.role !== 'assistant') return;
    current.meta = { ...current.meta, ...meta, historyScope: current.meta?.historyScope };
  }

  function handleStreamError(e: unknown, msgIndex: number, requestStartedAt: number): boolean {
    if (isAssistantAbortError(e, deps.getStreamStoppedByUser())) {
      const target = deps.messages.value[msgIndex];
      if (target?.meta?.historyScope === 'database') {
        target.content = tNow().database?.stopped ?? 'Query stopped.';
        stampAssistantMeta(msgIndex, requestStartedAt);
        deps.scrollToBottom(false);
        return true;
      }
      const currentContent = sanitizeAssistantContent(
        deps.messages.value[msgIndex]?.content || '',
        tNow(),
      );
      if (currentContent) {
        const prevSlot = deps.messages.value[msgIndex];
        deps.messages.value[msgIndex] = {
          role: 'assistant',
          content: currentContent,
          timestamp: prevSlot?.timestamp,
          contentArchive: prevSlot?.contentArchive,
          feedback: prevSlot?.feedback,
          meta: withResponseTiming(prevSlot?.meta, requestStartedAt),
        };
      } else {
        deps.messages.value.splice(msgIndex, 1);
      }
      deps.scrollToBottom(false);
      return true;
    }
    const message =
      e instanceof AiAssistantApiError && e.errorCode === 'DATABASE_INCOMPLETE'
        ? (tNow().database?.incomplete ?? e.message)
        : e instanceof AiAssistantApiError && e.errorCode === 'DATABASE_TOO_LARGE'
          ? (tNow().database?.oversized ?? e.message)
          : normalizeAssistantServiceError(e instanceof Error ? e.message : String(e), tNow());
    const currentContent = deps.messages.value[msgIndex]?.content || '';
    if (!currentContent) {
      const prevSlot = deps.messages.value[msgIndex];
      deps.messages.value[msgIndex] = {
        role: 'assistant',
        content: `${tNow().errorPrefix}: ${message}`,
        timestamp: prevSlot?.timestamp,
        contentArchive: prevSlot?.contentArchive,
        feedback: prevSlot?.feedback,
        meta: withResponseTiming(prevSlot?.meta, requestStartedAt),
      };
    }
    deps.reportAssistantError('send', message);
    deps.emitError(message || 'Unknown error');
    deps.scrollToBottom(false);
    return false;
  }

  function startStream() {
    deps.setStreamStoppedByUser(false);
    streamStartedAt.value = Date.now();
    firstTokenAt.value = null;
    const controller = new AbortController();
    deps.setStreamAbortController(controller);
    let released = false;
    function release() {
      if (released) return;
      released = true;
      const current = deps.getStreamAbortController();
      if (current && current !== controller) return;
      deps.setStreamAbortController(null);
      deps.setStreamStoppedByUser(false);
      streamStartedAt.value = null;
      firstTokenAt.value = null;
      deps.loading.value = false;
      deps.scrollToBottom(false);
    }
    return { controller, release };
  }

  async function send(replayIndex?: number, correction?: string) {
    if (
      correction !== undefined &&
      (deps.mode.value !== 'chat' ||
        !isDatabaseQuestion(correction) ||
        deps.loading.value ||
        !resolveBaseUrl() ||
        replayIndex !== undefined)
    )
      return;
    const replay = replayIndex === undefined ? undefined : deps.messages.value[replayIndex];
    if (
      replayIndex !== undefined &&
      (!replay || replay.role !== 'user' || deps.loading.value || !resolveBaseUrl())
    )
      return;
    const localText = correction ?? deps.input.value.trim();
    if (
      !replay &&
      localText &&
      !isDatabaseQuestion(localText) &&
      !deps.loading.value &&
      completeLocalPageSnapshot(localText)
    )
      return;

    const text = replay
      ? replay.request?.kind === 'chat'
        ? (replay.request.payload.text ?? '')
        : (replay.contentArchive ?? replay.content).replace(/^🖼️\s*/, '')
      : (correction ?? normalizeUserTextForSend());
    if (!text) return;
    if (replay && (replay.meta?.historyScope === 'database' || isDatabaseQuestion(text))) {
      if (isDatabaseQuestion(text)) await send(undefined, text);
      return;
    }
    const limit = deps.options.maxUserMessageChars;
    if (limit && limit > 0 && text.length > limit) {
      deps.notify?.(
        isDatabaseQuestion(text) && tNow().database
          ? tNow().database!.tooLong.replace('{n}', String(limit))
          : tNow().inputOverLimitWarning.replace('{max}', String(limit)),
      );
      return;
    }
    const activeSessionAtStart = deps.activeSessionId.value;
    const scopeAtStart = deps.getDatabaseScope?.();
    if (replayIndex !== undefined) {
      deps.messages.value.splice(replayIndex + 1);
      deps.clearRenderCache();
    }
    const {
      payload,
      requestStartedAt,
      msgIndex: initialIndex,
      databaseTurn,
    } = prepareSendRequest(text, replayIndex, correction !== undefined);
    let msgIndex = initialIndex;
    const slot = deps.messages.value[msgIndex];
    let urlPreviewImgs: string[] = [];
    let streamDone = false;

    const { controller, release } = startStream();
    let cancelled = false;
    const inScope = () =>
      activeSessionAtStart === deps.activeSessionId.value &&
      scopeAtStart === deps.getDatabaseScope?.();
    const canApply = () => {
      if (
        cancelled ||
        !inScope() ||
        !slot ||
        (databaseTurn && slot.meta?.historyScope !== 'database')
      )
        return false;
      if (deps.messages.value[msgIndex] !== slot) msgIndex = deps.messages.value.indexOf(slot);
      return msgIndex >= 0;
    };
    // Fetch can remain pending after abort in a custom transport. Free the UI now.
    const onAbort = () => {
      if (controller.signal.reason === 'user-stop' && canApply()) {
        handleStreamError(new DOMException('Aborted', 'AbortError'), msgIndex, requestStartedAt);
      }
      cancelled = true;
      release();
    };
    controller.signal.addEventListener('abort', onAbort, { once: true });
    const stopScopeWatch = watch(
      inScope,
      (valid) => {
        if (valid) return;
        const stale = deps.messages.value.indexOf(slot);
        if (stale >= 0) deps.messages.value.splice(stale, 1);
        controller.abort();
      },
      { flush: 'sync' },
    );
    try {
      deps.emitSend({ action: deps.mode.value, text });
      if (!canApply()) return;
      if (!databaseTurn) {
        startUrlPreviewSideChannel(
          text,
          () => (canApply() && !controller.signal.aborted ? msgIndex : -1),
          () => streamDone,
          (images) => {
            urlPreviewImgs = images;
          },
        );
      }
      const onMeta = (meta: ChatRuntimeMeta) => {
        if (canApply()) applyRuntimeMeta(msgIndex, meta);
      };
      const baseUrl = resolveBaseUrl();
      const accessToken = resolveAccessToken();
      const stream = deps.options.tenantId
        ? deps.streamWithFallback(
            baseUrl,
            payload,
            accessToken,
            controller.signal,
            onMeta,
            deps.options.tenantId,
          )
        : deps.streamWithFallback(baseUrl, payload, accessToken, controller.signal, onMeta);
      const fullContent = databaseTurn
        ? await receiveDatabaseReply(stream, canApply, controller.signal)
        : await applyStreamToAssistantMessage(slot, stream, canApply);
      streamDone = true;
      if (canApply()) {
        if (databaseTurn) deps.messages.value[msgIndex]!.content = fullContent;
        handleStreamSuccess(fullContent, text, msgIndex, requestStartedAt, urlPreviewImgs);
        if (databaseTurn) deps.trimMessagesForMemoryCap();
      }
    } catch (e: unknown) {
      if (canApply() && handleStreamError(e, msgIndex, requestStartedAt)) return;
    } finally {
      stopScopeWatch?.();
      controller.signal.removeEventListener('abort', onAbort);
      release();
    }
  }

  // The server emits a single read-only result. A late permission/error frame
  // invalidates every row. Never expose partial data or interpret amounts as HTTP errors.
  async function receiveDatabaseReply(
    stream: AsyncIterable<string>,
    canApply: () => boolean,
    signal: AbortSignal,
  ) {
    let result = '';
    for await (const chunk of stream) {
      if (!canApply() || signal.aborted) break;
      if (firstTokenAt.value == null && chunk.length) firstTokenAt.value = Date.now();
      result += chunk;
      const cap = deps.options.maxTotalCharsInMemory;
      if (result.length > MAX_QUERY_FRAME || (cap && cap > 0 && result.length > cap))
        throw new Error(tNow().database?.oversized ?? 'Query result too large.');
    }
    if (signal.aborted || !canApply()) throw new DOMException('Aborted', 'AbortError');
    if (result.trimStart().startsWith('| ') && !parseDatabaseTable(result))
      throw new Error(tNow().database?.incomplete ?? 'Incomplete query result.');
    return result;
  }

  function withResponseTiming(meta: Message['meta'], requestStartedAt: number): Message['meta'] {
    return {
      ...meta,
      elapsedMs: Date.now() - requestStartedAt,
      ttftMs:
        firstTokenAt.value != null && firstTokenAt.value >= requestStartedAt
          ? firstTokenAt.value - requestStartedAt
          : meta?.ttftMs,
    };
  }

  function stampAssistantMeta(msgIndex: number, requestStartedAt: number) {
    const current = deps.messages.value[msgIndex];
    if (!current || current.role !== 'assistant') return;
    current.meta = withResponseTiming(current.meta, requestStartedAt);
  }

  function sanitizeForTemplate(message: string): string {
    return sanitizeAssistantContent(message, tNow());
  }
  function hasVisibleForTemplate(message: string): boolean {
    return hasVisibleAssistantContent(message, tNow());
  }

  return {
    chatContext,
    showChatContext,
    historyChoice,
    send: (replayIndex?: number) => send(replayIndex),
    reviseDatabase: (question: string) => send(undefined, question),
    resend: (userIndex: number) => send(userIndex),
    streamStartedAt,
    firstTokenAt,
    sanitizeAssistantContent: sanitizeForTemplate,
    hasVisibleAssistantContent: hasVisibleForTemplate,
  };
}
