<template>
  <div v-if="hiddenOlderCount > 0 && !renderAllMessages" class="ai-older-msgs-banner">
    <button type="button" class="ai-older-msgs-btn" @click="emit('show-all-older-messages')">
      {{ showEarlierLabel }}
    </button>
  </div>
  <div
    v-if="virtualSlice && virtualSlice.enabled && virtualSlice.topSpacer > 0"
    class="ai-msg-virtual-spacer ai-msg-virtual-spacer-top"
    :style="{ minHeight: virtualSlice.topSpacer + 'px' }"
    aria-hidden="true"
  ></div>
  <div
    v-for="(msg, idx) in renderedMessages"
    v-show="!isTransientAbort(msg)"
    :key="`${displayOffset + renderedStart + idx}-${msg.role}`"
    :ref="(el) => attachMeasureRef(el, renderedStart + idx)"
    :class="[
      'ai-msg',
      msg.role,
      {
        'ai-msg-streaming': isActiveStreaming(displayOffset + renderedStart + idx, msg),
        'ai-msg-error': msg.role === 'assistant' && !loading && isErrorMessage(msg),
      },
    ]"
    :data-ai-msg-global-idx="displayOffset + renderedStart + idx"
  >
    <template v-if="msg.role === 'user'">
      <template v-if="editingIdx === displayOffset + renderedStart + idx">
        <div class="ai-bubble ai-bubble-editing" @keydown.esc="cancelMessageEdit">
          <textarea
            ref="editTextareaRef"
            :value="editingText"
            class="ai-edit-textarea"
            rows="3"
            @input="onEditInput($event)"
            @keydown.enter.exact="onEditEnter($event, displayOffset + renderedStart + idx)"
          ></textarea>
          <div class="ai-edit-actions">
            <button type="button" class="ai-edit-cancel" @click="emit('cancel-edit')">
              {{ t.cancel || t.closePanel }}
            </button>
            <button
              type="button"
              class="ai-edit-confirm"
              @click="emit('confirm-edit', displayOffset + renderedStart + idx)"
            >
              {{ t.send }}
            </button>
          </div>
        </div>
        <span v-if="msg.timestamp" class="ai-msg-time">{{
          formatRelativeTime(msg.timestamp)
        }}</span>
      </template>
      <template v-else>
        <div v-if="messageImageThumbs(msg).length > 0" class="ai-user-images">
          <img
            v-for="(thumb, imageIdx) in messageImageThumbs(msg)"
            :key="`${displayOffset + renderedStart + idx}-${imageIdx}`"
            :src="thumb"
            :alt="t.pendingImage"
            class="ai-user-image-thumb"
          />
        </div>
        <div v-if="msg.meta?.historyScope === 'database'" class="ai-bubble ai-db-text">
          {{ msg.content }}
        </div>
        <!-- eslint-disable vue/no-v-html -- 渲染内容已由 useAiMarkdownRenderer 统一清洗 -->
        <div
          v-else
          class="ai-bubble"
          v-html="renderBubble(msg.content, displayOffset + renderedStart + idx, false, 'user')"
        ></div>
        <!-- eslint-enable vue/no-v-html -->
        <div v-if="msg.timestamp || !loading" class="ai-user-meta">
          <span v-if="msg.timestamp" class="ai-msg-time">{{
            formatRelativeTime(msg.timestamp)
          }}</span>
          <button
            v-if="!loading && msg.meta?.historyScope !== 'database'"
            type="button"
            class="ai-msg-edit"
            :title="t.msgCtxEdit"
            :aria-label="t.msgCtxEdit"
            @click="emit('start-edit', displayOffset + renderedStart + idx)"
          >
            <AssistantIcon name="pencil" :size="12" />
            <span>{{ t.msgCtxEdit || '编辑' }}</span>
          </button>
        </div>
      </template>
    </template>

    <div
      v-else
      class="ai-assistant-card"
      :class="{
        'is-error': !loading && isErrorMessage(msg),
        'is-streaming': isActiveStreaming(displayOffset + renderedStart + idx, msg),
        'is-waiting':
          isActiveStreaming(displayOffset + renderedStart + idx, msg) &&
          !hasVisibleContent(msg.content),
      }"
    >
      <div class="ai-assistant-card-body">
        <span v-if="!loading && isErrorMessage(msg)" class="ai-error-badge" aria-hidden="true">
          <AssistantIcon name="triangle-alert" :size="15" />
        </span>

        <div class="ai-assistant-card-main">
          <DatabaseReply
            v-if="msg.meta?.historyScope === 'database' && msg.content"
            :content="msg.content"
            :t="t"
          />
          <!-- eslint-disable vue/no-v-html -- 渲染内容已由 useAiMarkdownRenderer 统一清洗 -->
          <div
            v-else-if="
              !(
                isActiveStreaming(displayOffset + renderedStart + idx, msg) &&
                !hasVisibleContent(msg.content)
              )
            "
            class="ai-bubble"
            v-html="
              renderBubble(
                msg.content,
                displayOffset + renderedStart + idx,
                loading && renderedStart + idx === messages.length - 1,
              )
            "
          ></div>
          <!-- eslint-enable vue/no-v-html -->
          <div v-if="replyWarning(msg, t)" class="ai-answer-interrupted" role="status">
            {{ replyWarning(msg, t) }}
          </div>
          <div
            v-if="isActiveStreaming(displayOffset + renderedStart + idx, msg)"
            class="ai-stream-row"
          >
            <span v-if="!hasVisibleContent(msg.content)" class="ai-wait-label" role="status">
              {{ t.replying }}
            </span>
            <span
              v-else-if="streamStartedAt != null && streamingNowMs > 0"
              class="ai-stream-progress"
              role="status"
              aria-live="off"
            >
              <span class="ai-stream-progress-dot" aria-hidden="true"></span>
              {{ msg.content.length }} {{ t.streamProgressChars || 'chars' }} ·
              {{ ((streamingNowMs - streamStartedAt) / 1000).toFixed(1) }}s
            </span>
            <button
              type="button"
              class="ai-stop-generate ai-msg-stop"
              :title="t.stopGenerate"
              :aria-label="t.stopGenerate"
              @click="emit('stop-generate')"
            >
              {{ t.stopGenerate }}
            </button>
          </div>
        </div>
      </div>

      <div v-if="!loading && (msg.content || msg.timestamp || msg.meta)" class="ai-msg-footer">
        <button
          v-if="
            msg.meta?.historyScope === 'database' &&
            canRevise?.(displayOffset + renderedStart + idx)
          "
          type="button"
          class="ai-db-revise"
          @click="emit('revise-database', displayOffset + renderedStart + idx, $event)"
        >
          <AssistantIcon name="sliders-horizontal" :size="14" />{{ t.database?.revise }}
        </button>
        <template v-if="isErrorMessage(msg)">
          <div class="ai-msg-footer-meta">
            <button
              v-if="msg.content"
              type="button"
              class="ai-msg-copy"
              :class="{ copied: copiedIndex === displayOffset + renderedStart + idx }"
              :title="t.copyCode"
              :aria-label="t.copyCode"
              @click="
                emit(
                  'copy-message',
                  msg.contentArchive ?? msg.content,
                  displayOffset + renderedStart + idx,
                )
              "
            >
              <AssistantIcon
                :name="copiedIndex === displayOffset + renderedStart + idx ? 'check' : 'copy'"
                :size="12"
                :class="{
                  'ai-copy-check-icon': copiedIndex === displayOffset + renderedStart + idx,
                }"
              />
              <span>{{
                copiedIndex === displayOffset + renderedStart + idx ? t.codeCopied : t.copyCode
              }}</span>
            </button>
            <span v-if="msg.meta?.elapsedMs != null" class="ai-msg-meta">
              <span class="ai-msg-meta-pill">{{ (msg.meta.elapsedMs / 1000).toFixed(1) }}s</span>
            </span>
            <span v-if="msg.timestamp" class="ai-msg-time">{{
              formatRelativeTime(msg.timestamp)
            }}</span>
          </div>
          <button
            type="button"
            class="ai-retry-btn"
            @click="emit('retry-last-error', displayOffset + renderedStart + idx)"
          >
            <AssistantIcon name="rotate-ccw" :size="13" />
            <span>{{ t.retryError }}</span>
          </button>
        </template>
        <template v-else>
          <div v-if="msg.content" class="ai-msg-actions">
            <button
              type="button"
              class="ai-msg-copy"
              :class="{ copied: copiedIndex === displayOffset + renderedStart + idx }"
              :title="t.copyCode"
              :aria-label="t.copyCode"
              @click="
                emit(
                  'copy-message',
                  msg.contentArchive ?? msg.content,
                  displayOffset + renderedStart + idx,
                )
              "
            >
              <AssistantIcon
                :name="copiedIndex === displayOffset + renderedStart + idx ? 'check' : 'copy'"
                :size="12"
                :class="{
                  'ai-copy-check-icon': copiedIndex === displayOffset + renderedStart + idx,
                }"
              />
              <span
                :class="{
                  'ai-msg-action-text': copiedIndex === displayOffset + renderedStart + idx,
                }"
              >
                {{
                  copiedIndex === displayOffset + renderedStart + idx ? t.codeCopied : t.copyCode
                }}
              </span>
            </button>
            <button
              v-if="
                formAutoFillEnabled &&
                msg.meta?.historyScope !== 'database' &&
                (!msg.meta?.replyStatus || msg.meta.replyStatus === 'complete')
              "
              type="button"
              class="ai-msg-form-fill"
              :title="t.formFillAction || 'Fill form'"
              :aria-label="t.formFillAction || 'Fill form'"
              @click="emit('form-fill', displayOffset + renderedStart + idx)"
            >
              <AssistantIcon name="square-check-big" :size="12" />
              <span>{{ t.formFillAction || 'Fill form' }}</span>
            </button>
            <button
              v-if="msg.meta?.historyScope !== 'database' && msg.meta?.replyStatus !== 'truncated'"
              type="button"
              class="ai-msg-regenerate"
              :title="t.regenerate"
              :aria-label="t.regenerate"
              @click="emit('regenerate-at', displayOffset + renderedStart + idx)"
            >
              <AssistantIcon name="rotate-ccw" :size="12" />
              <span>{{ t.regenerate }}</span>
            </button>
          </div>
          <div class="ai-msg-footer-meta">
            <span v-if="msg.meta?.elapsedMs != null" class="ai-msg-meta">
              <span class="ai-msg-meta-pill">{{ (msg.meta.elapsedMs / 1000).toFixed(1) }}s</span>
            </span>
            <span v-if="msg.timestamp" class="ai-msg-time">{{
              formatRelativeTime(msg.timestamp)
            }}</span>
          </div>
        </template>
      </div>
    </div>
  </div>
  <div
    v-if="virtualSlice && virtualSlice.enabled && virtualSlice.bottomSpacer > 0"
    class="ai-msg-virtual-spacer ai-msg-virtual-spacer-bottom"
    :style="{ minHeight: virtualSlice.bottomSpacer + 'px' }"
    aria-hidden="true"
  ></div>
</template>

<script setup lang="ts">
import type { PropType } from 'vue';
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue';
import type { Message } from '../types/message';
import type { I18nMessages } from '../utils/i18n/types';
import type { VirtualWindow } from '../composables/useMessageVirtualScroll';
import { replyWarning } from '../composables/replyText';
import AssistantIcon from './AssistantIcon.vue';
import DatabaseReply from './DatabaseReply.vue';

const props = defineProps({
  canRevise: { type: Function as PropType<(index: number) => boolean>, default: undefined },
  messages: {
    type: Array as PropType<Message[]>,
    required: true,
  },
  displayOffset: {
    type: Number,
    required: true,
  },
  hiddenOlderCount: {
    type: Number,
    required: true,
  },
  renderAllMessages: {
    type: Boolean,
    required: true,
  },
  loading: {
    type: Boolean,
    required: true,
  },
  editingIdx: {
    type: Number as PropType<number | null>,
    default: null,
  },
  editingText: {
    type: String,
    required: true,
  },
  copiedIndex: {
    type: Number as PropType<number | null>,
    default: null,
  },
  showEarlierLabel: {
    type: String,
    required: true,
  },
  t: {
    type: Object as PropType<I18nMessages>,
    required: true,
  },
  isTransientAbort: {
    type: Function as PropType<(msg: Message) => boolean>,
    required: true,
  },
  isActiveStreaming: {
    type: Function as PropType<(globalIdx: number, msg: Message) => boolean>,
    required: true,
  },
  hasVisibleContent: {
    type: Function as PropType<(content: string) => boolean>,
    required: true,
  },
  formatRelativeTime: {
    type: Function as PropType<(timestamp: number) => string>,
    required: true,
  },
  renderBubble: {
    type: Function as PropType<
      (content: string, globalIdx: number, isLast: boolean, role?: Message['role']) => string
    >,
    required: true,
  },
  isErrorMessage: {
    type: Function as PropType<(msg: Message) => boolean>,
    required: true,
  },
  virtualSlice: {
    type: Object as PropType<VirtualWindow | null>,
    default: null,
  },
  streamStartedAt: {
    type: Number as PropType<number | null>,
    default: null,
  },
  streamingNowMs: {
    type: Number,
    default: 0,
  },
  onMeasureHeight: {
    type: Function as PropType<(globalIdx: number, height: number) => void>,
    default: undefined,
  },
  formAutoFillEnabled: {
    type: Boolean,
    default: false,
  },
});

const renderedStart = computed(() =>
  props.virtualSlice && props.virtualSlice.enabled ? props.virtualSlice.startIndex : 0,
);
const renderedMessages = computed(() => {
  if (!props.virtualSlice || !props.virtualSlice.enabled) return props.messages;
  return props.messages.slice(props.virtualSlice.startIndex, props.virtualSlice.endIndex);
});

const emit = defineEmits<{
  (e: 'revise-database', globalIdx: number, event: MouseEvent): void;
  (e: 'show-all-older-messages'): void;
  (e: 'confirm-edit', globalIdx: number): void;
  (e: 'cancel-edit'): void;
  (e: 'update:editing-text', text: string): void;
  (e: 'stop-generate'): void;
  (e: 'start-edit', globalIdx: number): void;
  (e: 'copy-message', text: string, globalIdx: number): void;
  (e: 'form-fill', globalIdx: number): void;
  (e: 'regenerate-at', globalIdx: number): void;
  (e: 'retry-last-error', globalIdx: number): void;
}>();

function onEditEnter(event: KeyboardEvent, index: number) {
  if (event.isComposing || event.keyCode === 229) return;
  event.preventDefault();
  emit('confirm-edit', index);
}

function cancelMessageEdit(event: KeyboardEvent) {
  if (event.isComposing || event.keyCode === 229) return;
  event.preventDefault();
  event.stopPropagation();
  const message = (event.target as HTMLElement).closest('.ai-msg');
  emit('cancel-edit');
  void nextTick(() =>
    message?.querySelector<HTMLElement>('.ai-msg-edit')?.focus({ preventScroll: true }),
  );
}

function onEditInput(event: Event) {
  const target = event.target as HTMLTextAreaElement | null;
  if (!target) return;
  emit('update:editing-text', target.value);
}

// Vue collects template refs inside v-for in an array, even with a single editor.
const editTextareaRef = ref<HTMLTextAreaElement[]>([]);

watch(
  () => props.editingIdx,
  (idx) => {
    if (idx == null) return;
    nextTick(() => {
      if (idx !== props.editingIdx) return;
      const el = editTextareaRef.value[0];
      if (el) {
        el.focus();
        try {
          el.setSelectionRange(el.value.length, el.value.length);
        } catch {
          // ignore
        }
      }
    });
  },
);

const measuredElements = new Map<number, Element>();
const measuredElementIndexes = new WeakMap<Element, number>();
let measureObserver: ResizeObserver | null = null;

function getMeasureObserver(): ResizeObserver | null {
  if (typeof props.onMeasureHeight !== 'function' || typeof ResizeObserver === 'undefined') {
    return null;
  }
  if (!measureObserver) {
    measureObserver = new ResizeObserver((entries) => {
      for (const entry of entries) {
        const globalIdx = measuredElementIndexes.get(entry.target);
        if (globalIdx == null) continue;
        const h = entry.contentRect.height || (entry.target as HTMLElement).offsetHeight;
        if (h > 0) props.onMeasureHeight!(globalIdx, h);
      }
    });
  }
  return measureObserver;
}

function attachMeasureRef(el: unknown, globalIdx: number) {
  const observer = getMeasureObserver();
  if (!observer) return;
  const existing = measuredElements.get(globalIdx);
  if (existing) {
    observer.unobserve(existing);
    measuredElements.delete(globalIdx);
  }
  if (el && el instanceof Element) {
    measuredElements.set(globalIdx, el);
    measuredElementIndexes.set(el, globalIdx);
    observer.observe(el);
  }
}

onBeforeUnmount(() => {
  measureObserver?.disconnect();
  measureObserver = null;
  measuredElements.clear();
});

function messageImageThumbs(msg: Message): string[] {
  if (msg.imageThumbs?.length) return msg.imageThumbs;
  return msg.imageThumb ? [msg.imageThumb] : [];
}
</script>
