<template>
  <div class="ai-footer">
    <!-- Pending document pill for File Upload Q&A -->
    <div v-if="pendingFile" class="ai-pending-file">
      <AssistantIcon name="file-text" :size="14" />
      <span class="ai-pending-file-name" :title="pendingFile.name">
        {{ pendingFile.name }} ({{ formatFileSize(pendingFile.size) }})
      </span>
      <button
        type="button"
        class="ai-pending-file-remove"
        :aria-label="t.removeFile || t.removeImage"
        @click="$emit('clearPendingFile')"
      >
        &times;
      </button>
    </div>

    <!-- Pending pasted / selected images -->
    <div v-if="pendingImageThumbs.length" class="ai-pending-image">
      <span class="ai-pending-image-list">
        <span
          v-for="(thumb, idx) in pendingImageThumbs"
          :key="`${idx}-${thumb.slice(0, 24)}`"
          class="ai-pending-image-item"
        >
          <button type="button" class="ai-pending-image-preview" aria-haspopup="dialog">
            <img :src="thumb" :alt="t.pendingImage" class="ai-pending-image-thumb" />
          </button>
          <button
            type="button"
            class="ai-pending-image-remove-one"
            :aria-label="t.removeImage"
            @click="$emit('removePendingImage', idx)"
          >
            &times;
          </button>
        </span>
      </span>
      <button
        type="button"
        class="ai-pending-image-remove"
        :aria-label="t.removeImage"
        @click="$emit('clearPendingImage')"
      >
        &times;
      </button>
    </div>

    <!-- Minimal slash command popup -->
    <Transition name="ai-slash-fade">
      <div
        v-if="slashVisible && (slashCommands?.length ?? 0) > 0"
        class="ai-slash-popup"
        role="listbox"
      >
        <button
          v-for="(cmd, ci) in slashCommands"
          :key="cmd.name"
          type="button"
          class="ai-slash-item"
          :class="{ 'ai-slash-item-active': ci === slashSelectedIndex }"
          role="option"
          :aria-selected="ci === slashSelectedIndex"
          @pointerenter="$emit('slashHover', ci)"
          @click="$emit('slashSelect', ci)"
        >
          <svg
            width="16"
            height="16"
            viewBox="0 0 24 24"
            fill="currentColor"
            aria-hidden="true"
            class="ai-slash-icon"
          >
            <path :d="cmd.icon" />
          </svg>
          <span class="ai-slash-name">{{ cmd.name }}</span>
          <span class="ai-slash-desc">{{ cmd.description }}</span>
        </button>
      </div>
    </Transition>

    <div class="ai-footer-input-row">
      <textarea
        ref="textareaRef"
        :value="modelValue"
        class="ai-footer-textarea"
        :placeholder="effectivePlaceholder"
        :aria-label="placeholder"
        :aria-description="ctrlEnterToSend ? 'Ctrl+Enter' : t.newline"
        rows="1"
        :data-recall-active="recallActive ? 'true' : null"
        @input="onTextareaInput"
        @keydown="onTextareaKeydown"
        @paste="onTextareaPaste"
      />
      <span
        v-if="charCountLabel"
        class="ai-char-counter"
        :class="{ 'ai-char-counter-warn': charCountNearLimit }"
      >
        {{ charCountLabel }}
      </span>
      <div v-if="charLimitWarningText" class="ai-input-risk" role="note">
        <AssistantIcon name="triangle-alert" :size="14" />
        <span>{{ charLimitWarningText }}</span>
      </div>

      <div class="ai-footer-send-group">
        <div
          ref="toolsRef"
          class="ai-composer-tools"
          @focusout="onToolsFocusOut"
          @keydown.esc="dismissTools"
        >
          <button
            ref="toolsTrigger"
            class="ai-tools-trigger"
            type="button"
            :disabled="loading"
            :title="t.composerTools"
            :aria-label="t.composerTools"
            :aria-expanded="toolsOpen"
            :aria-controls="uid + '-tools'"
            @click="toolsOpen = !toolsOpen"
          >
            <AssistantIcon name="plus" :size="19" />
          </button>
          <input
            ref="fileInputRef"
            type="file"
            multiple
            :accept="attachmentAcceptTypes"
            :disabled="loading"
            style="display: none"
            @change="onFileChange"
          />
          <div
            v-if="toolsOpen"
            :id="uid + '-tools'"
            class="ai-tools-popover"
            role="group"
            :aria-label="t.composerTools"
          >
            <button
              type="button"
              class="ai-attach-file"
              :disabled="loading"
              :title="composerLabels.attachmentHint"
              :aria-label="composerLabels.attachmentHint"
              @click="
                closeTools();
                openFilePicker();
              "
            >
              <AssistantIcon name="paperclip" :size="14" :stroke-width="1.9" />
              <span>{{ composerLabels.attachment }}</span>
            </button>
            <button
              v-if="formAutoFillEnabled"
              type="button"
              class="ai-form-fill-trigger"
              :disabled="loading"
              :title="t.formFillAction || 'Auto-fill form'"
              :aria-label="t.formFillAction || 'Auto-fill form'"
              @click="
                closeTools();
                emit('triggerFormFill');
              "
            >
              <AssistantIcon name="square-check-big" :size="14" :stroke-width="1.9" />
              <span>{{ composerLabels.fill }}</span>
            </button>
          </div>
        </div>
        <span v-if="connectionModeLabel" class="ai-composer-mode-pill" :title="connectionModeLabel">
          {{ connectionModeLabel }}
        </span>
        <span
          v-if="connectionModeLabel && selectedModel"
          class="ai-composer-divider"
          aria-hidden="true"
        />
        <ComposerModelPicker
          :uid="uid"
          :selected-model="selectedModel"
          :model-choices="modelChoices"
          :show-model-picker="showModelPicker"
          :loading="loading"
          :label="t.modelLabel"
          @update:selected-model="emit('update:selectedModel', $event)"
        />
        <ReasoningEffortSlider
          v-if="reasoningEffort"
          :key="selectedModel"
          :model="selectedModel"
          :value="reasoningEffort"
          :accent="color"
          :loading="loading"
          :label="t.reasoningLabel"
          :faster="t.effortFaster"
          :stronger="t.effortStronger"
          @change="emit('update:reasoningEffort', $event)"
        />
        <span class="ai-send-control">
          <button
            v-if="loading"
            class="ai-send"
            type="button"
            :style="{ backgroundColor: color }"
            :title="t.stopGenerate"
            :aria-label="t.stopGenerate"
            @click="$emit('stop-generate')"
          >
            <svg class="ai-send-icon" width="14" height="14" viewBox="0 0 14 14" aria-hidden="true">
              <rect x="2.5" y="2.5" width="9" height="9" rx="2" fill="currentColor" />
            </svg>
          </button>
          <button
            v-else
            class="ai-send"
            type="button"
            :style="{ backgroundColor: color }"
            :disabled="sendDisabled"
            :aria-label="t.send"
            @click="$emit('send')"
          >
            <svg class="ai-send-icon" width="19" height="19" viewBox="0 0 24 24" aria-hidden="true">
              <path
                d="M12 20V4m-7 7 7-7 7 7"
                fill="none"
                stroke="currentColor"
                stroke-width="2.2"
                stroke-linecap="round"
                stroke-linejoin="round"
              />
            </svg>
          </button>
        </span>
      </div>
    </div>
    <slot />
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import ComposerModelPicker from './ComposerModelPicker.vue';
import AssistantIcon from './AssistantIcon.vue';
import type { I18nMessages } from '../utils/i18n';
import ReasoningEffortSlider from './ReasoningEffortSlider.vue';
import type { EffortChoice } from '../utils/reasoningEffort';
import type { SlashCommand } from '../composables/useSlashCommands';

const props = withDefaults(
  defineProps<{
    modelValue: string;
    reviewingPage?: boolean;
    loading: boolean;
    ctrlEnterToSend: boolean;
    color: string;
    placeholder: string;
    charCountLabel: string;
    charCountNearLimit: boolean;
    charLimitWarningText: string;
    overLimit?: boolean;
    pendingFile?: File | null;
    pendingImageThumbs: string[];
    imagePreparing?: boolean;
    acceptTypes: string;
    uid: string;
    showModelPicker: boolean;
    connectionModeLabel?: string;
    reasoningEffort?: EffortChoice;
    selectedModel: string;
    modelChoices: string[];
    formAutoFillEnabled?: boolean;
    t: I18nMessages;
    slashVisible?: boolean;
    slashCommands?: SlashCommand[];
    slashSelectedIndex?: number;
    historyEnabled?: boolean;
  }>(),
  {
    connectionModeLabel: '',
    reasoningEffort: undefined,
    pendingFile: null,
    formAutoFillEnabled: false,
    slashVisible: false,
    slashCommands: () => [],
    slashSelectedIndex: 0,
    historyEnabled: true,
    charLimitWarningText: '',
  },
);

const emit = defineEmits<{
  'update:modelValue': [value: string];
  'update:reasoningEffort': [value: EffortChoice];
  'update:selectedModel': [value: string];
  send: [];
  'stop-generate': [];
  clearPendingFile: [];
  clearPendingImage: [];
  removePendingImage: [index: number];
  fileSelect: [file: File];
  attachmentConflict: [];
  pasteImage: [event: ClipboardEvent];
  pasteText: [payload: { text: string; event: ClipboardEvent }];
  chatImage: [file: File];
  triggerFormFill: [];
  slashKeydown: [event: KeyboardEvent];
  slashSelect: [index: number];
  slashHover: [index: number];
  historyOlder: [];
  historyNewer: [];
  historyReset: [];
}>();

const toolsOpen = ref(false);
const toolsRef = ref<HTMLElement>();
const toolsTrigger = ref<HTMLButtonElement>();
function dismissTools(event: KeyboardEvent) {
  if (!toolsOpen.value || event.isComposing || event.keyCode === 229) return;
  event.stopPropagation();
  event.preventDefault();
  closeTools();
}
function closeTools() {
  toolsOpen.value = false;
  toolsTrigger.value?.focus();
}
function onToolsFocusOut(event: FocusEvent) {
  if (!toolsRef.value?.contains(event.relatedTarget as Node | null)) toolsOpen.value = false;
}
function onOutsideTools(event: PointerEvent) {
  if (!toolsRef.value?.contains(event.target as Node)) toolsOpen.value = false;
}
watch(
  () => props.loading,
  () => {
    toolsOpen.value = false;
  },
);
const fileInputRef = ref<HTMLInputElement>();
const textareaRef = ref<HTMLTextAreaElement>();
const recallActive = ref(false);

const COMPOSER_MIN_HEIGHT = 34;
const COMPOSER_MAX_HEIGHT_COMPACT = 88;
const COMPOSER_MAX_HEIGHT_EXPANDED = 150;
let textareaResizeObserver: ResizeObserver | null = null;

const sendDisabled = computed(
  () =>
    props.reviewingPage ||
    props.imagePreparing ||
    props.overLimit ||
    props.loading ||
    (!props.modelValue.trim() && !props.pendingFile && props.pendingImageThumbs.length === 0),
);

const effectivePlaceholder = computed(() => {
  if (props.pendingFile) {
    return `${props.pendingFile.name} · ${props.t.fileQuestionHint || props.placeholder}`;
  }
  return props.placeholder;
});

const composerLabels = computed(() => {
  if (props.t.title?.includes('助手')) {
    return { attachment: '附件', attachmentHint: '添加图片或文档', fill: '填表' };
  }
  if (props.t.send === '送信') {
    return { attachment: '添付', attachmentHint: '画像や書類を追加', fill: '入力' };
  }
  if (props.t.send === '전송') {
    return { attachment: '첨부', attachmentHint: '이미지 또는 문서 추가', fill: '입력' };
  }
  return { attachment: 'Attach', attachmentHint: 'Add images or documents', fill: 'Fill' };
});

const attachmentAcceptTypes = computed(() =>
  Array.from(
    new Set([
      ...props.acceptTypes
        .split(',')
        .map((type) => type.trim())
        .filter(Boolean),
      'image/*',
    ]),
  ).join(','),
);

function formatFileSize(bytes: number) {
  if (bytes < 1024) return `${bytes}B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)}KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)}MB`;
}

function openFilePicker() {
  if (props.loading) return;
  fileInputRef.value?.click();
}

function focusInput() {
  textareaRef.value?.focus({ preventScroll: true });
}

function onFileChange(e: Event) {
  const target = e.target as HTMLInputElement;
  const files = Array.from(target.files ?? []);
  target.value = '';
  if (props.loading || !files?.length) return;
  const hasDocument = files.some((file) => !file.type.startsWith('image/'));
  if (
    hasDocument
      ? files.length > 1 || props.pendingImageThumbs.length > 0 || props.imagePreparing
      : props.pendingFile
  ) {
    emit('attachmentConflict');
    return;
  }
  if (hasDocument) {
    emit('fileSelect', files[0]!);
    return;
  }
  for (const file of files) emit('chatImage', file);
}

function onTextareaPaste(event: ClipboardEvent) {
  emit('pasteImage', event);
  const text = event.clipboardData?.getData('text/plain') ?? '';
  if (text) emit('pasteText', { text, event });
}

function onTextareaInput(event: Event) {
  const el = event.target as HTMLTextAreaElement;
  if (recallActive.value) recallActive.value = false;
  emit('update:modelValue', el.value);
  syncTextareaHeight(el);
}

function syncTextareaHeight(el = textareaRef.value) {
  if (!el) return;
  el.style.height = 'auto';
  const wrapper = el.closest('.ai-assistant-wrapper') as HTMLElement | null;
  const maxH = wrapper?.classList.contains('panel-expanded')
    ? COMPOSER_MAX_HEIGHT_EXPANDED
    : COMPOSER_MAX_HEIGHT_COMPACT;
  el.style.height =
    Math.min(Math.max(el.scrollHeight || COMPOSER_MIN_HEIGHT, COMPOSER_MIN_HEIGHT), maxH) + 'px';
}

function onTextareaKeydown(e: KeyboardEvent) {
  // Some IMEs clear isComposing before the keydown that commits a candidate.
  if (e.isComposing || e.keyCode === 229) return;
  if (props.slashVisible && props.slashCommands.length > 0) {
    if (
      ['ArrowUp', 'ArrowDown', 'Tab', 'Escape'].includes(e.key) ||
      (e.key === 'Enter' && !e.shiftKey && !e.ctrlKey)
    ) {
      e.preventDefault();
      emit('slashKeydown', e);
      return;
    }
  }
  if (props.historyEnabled && !e.ctrlKey && !e.metaKey && !e.altKey && !e.shiftKey) {
    if (e.key === 'ArrowUp' && (!props.modelValue.trim() || recallActive.value)) {
      e.preventDefault();
      recallActive.value = true;
      emit('historyOlder');
      return;
    }
    if (e.key === 'ArrowDown' && recallActive.value) {
      e.preventDefault();
      emit('historyNewer');
      return;
    }
    if (e.key === 'Escape' && recallActive.value) {
      e.preventDefault();
      recallActive.value = false;
      emit('historyReset');
      return;
    }
  }
  if (e.key !== 'Enter') return;
  if (props.overLimit && !e.shiftKey) {
    e.preventDefault();
    return;
  }
  if (props.ctrlEnterToSend) {
    if (e.ctrlKey || e.metaKey) {
      e.preventDefault();
      recallActive.value = false;
      emit('send');
    }
  } else if (!e.shiftKey && !e.ctrlKey && !e.metaKey) {
    e.preventDefault();
    recallActive.value = false;
    emit('send');
  }
}

onMounted(() => {
  document.addEventListener('pointerdown', onOutsideTools);
  void nextTick(() => {
    syncTextareaHeight();
    const wrapper = textareaRef.value?.closest('.ai-assistant-wrapper');
    if (!wrapper || typeof ResizeObserver === 'undefined') return;
    textareaResizeObserver = new ResizeObserver(() => syncTextareaHeight());
    textareaResizeObserver.observe(wrapper);
  });
});

onBeforeUnmount(() => {
  document.removeEventListener('pointerdown', onOutsideTools);
  textareaResizeObserver?.disconnect();
  textareaResizeObserver = null;
});

watch(
  () => props.modelValue,
  () => void nextTick(() => syncTextareaHeight()),
);

defineExpose({ openFilePicker, focusInput });
</script>
