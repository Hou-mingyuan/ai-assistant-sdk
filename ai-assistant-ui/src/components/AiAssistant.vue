<template>
  <div
    ref="wrapperRef"
    class="ai-assistant-wrapper ai-fluid"
    :class="[
      effectivePositionClass,
      panelOpenFabAlignClass,
      themeClass,
      edgeDockClass,
      edgeDockStyleClass,
      {
        'dock-revealed': edgeDock !== 'none' && dockRevealed && !isOpen && !fabDragging,
        'panel-mounted': panelMountedForLayout,
        'panel-expanded': panelExpanded && isOpen,
        'ai-fit': !panelExpanded && !panelGeo.panelUserSize.value && !edgeDockSettingsOpen,
        'ai-fit-motion': isOpen && !showFabDuringPanelAnim && !panelDragging,
        'fab-session-hidden': fabHidden && !panelMountedForLayout,
      },
    ]"
    :style="wrapperStyle"
    @keydown="onEscKeydown"
    @click.self="onBackdropClick"
  >
    <FabButton
      ref="fabButtonRef"
      :fab-hidden="fabHidden"
      :is-open="isOpen"
      :show-fab-during-panel-anim="showFabDuringPanelAnim"
      :fab-dragging="fabDragging"
      :fab-drop-active="false"
      :fab-layout-style="fabLayoutStyle"
      :loading="loading"
      :edge-dock="edgeDock"
      :dock-revealed="dockRevealed"
      :edge-dock-style="edgeDockStyle"
      v-bind="{ ariaLabel: t.fabOpen }"
      drop-hint-text=""
      @pointerdown="onFabPointerDown"
      @click="onFabClick"
    />

    <Transition
      name="ai-panel"
      @before-enter="onPanelBeforeEnter"
      @after-enter="onPanelAfterEnter"
      @before-leave="onPanelBeforeLeave"
      @after-leave="finishClosing"
    >
      <div
        v-if="isOpen"
        :id="uid + '-panel'"
        ref="panelRef"
        class="ai-panel"
        :style="[panelStyle, { '--ai-fit-height': fitHeight + 'px' }]"
        role="dialog"
        aria-modal="true"
        :aria-labelledby="uid + '-title'"
        @keydown="trapFocus"
        @dragover.prevent="!knowledgeOpen && onBodyDragOver($event)"
        @dragenter.prevent="!knowledgeOpen && onBodyDragEnter($event)"
        @dragleave.prevent="!knowledgeOpen && onBodyDragLeave($event)"
        @drop.prevent="!knowledgeOpen && onBodyDrop($event)"
      >
        <div class="ai-panel-resize-overlay" aria-hidden="true">
          <div
            v-for="rz in resizeZoneDefs"
            :key="rz.edge"
            :class="['ai-panel-rz', rz.cls]"
            :title="t.resizePanel"
            :aria-hidden="true"
            @pointerdown.stop.prevent="(ev) => onPanelResizePointerDown(ev, rz.edge)"
          />
        </div>

        <AssistantHeader
          :uid="uid"
          :private-title="knowledgeOpen ? knowledgeCopy.title : undefined"
          :panel-dragging="panelDragging"
          :panel-expanded="panelExpanded"
          :has-messages="messages.length > 0"
          :loading="loading"
          :settings-open="edgeDockSettingsOpen"
          :t="t"
          @pointerdown-header="onPanelHeaderPointerDown"
          @open-sessions-drawer="
            edgeDockSettingsOpen = false;
            sessionsDrawerOpen = true;
          "
          @toggle-panel-expand="togglePanelExpand"
          @toggle-dock-settings="
            sessionsDrawerOpen = false;
            edgeDockSettingsOpen = !edgeDockSettingsOpen;
          "
          @start-new-session="startCurrentSession"
          @close-panel="isOpen = false"
        >
          <template v-if="options.knowledge" #mode>
            <button
              type="button"
              class="ai-knowledge-toggle"
              :class="{ active: knowledgeOpen }"
              :disabled="loading || dragActive || imagePreparing"
              :aria-disabled="knowledgeLoading || loading || dragActive || imagePreparing"
              :aria-busy="knowledgeLoading"
              :aria-pressed="knowledgeOpen"
              :aria-label="knowledgeOpen ? knowledgeCopy.back : knowledgeCopy.title"
              :title="knowledgeOpen ? knowledgeCopy.back : knowledgeCopy.title"
              @pointerdown.stop
              @click.stop="toggleKnowledge"
            >
              <AssistantIcon :name="knowledgeOpen ? 'message-circle' : 'book-open'" :size="15" />
              <span>{{ knowledgeOpen ? knowledgeCopy.back : knowledgeCopy.title }}</span>
            </button>
          </template>
        </AssistantHeader>

        <component
          :is="KnowledgeChat"
          v-if="knowledgeOpen && options.knowledge"
          ref="knowledgePane"
          :key="knowledgeEpoch"
          :initial-draft="initialKnowledge"
          :base-url="options.baseUrl || '/ai-assistant'"
          :token="options.accessToken"
          :collection="options.knowledge.collection"
          :label="options.knowledge.label"
          :copy="knowledgeCopy"
          :send-label="t.send"
          :stop-label="t.stopGenerate"
          @received="initialKnowledge = undefined"
        />

        <div class="ai-sr-only" aria-live="polite" aria-atomic="true">{{ a11yStatusText }}</div>
        <div class="ai-sr-only" aria-live="polite" aria-atomic="true">
          {{ a11yReplyAnnouncement }}
        </div>

        <SessionTabs
          v-if="!knowledgeOpen"
          :sessions="multiSessions.sessions.value"
          :active-id="multiSessions.activeSessionId.value"
          :new-label="t.newSession"
          :tab-list-label="t.chatSessions"
          :close-label="t.closeSession"
          @switch="switchToSession"
          @delete="deleteSessionTab"
        />

        <Transition name="ai-progress-fade">
          <div
            v-if="loading"
            class="ai-progress-bar"
            role="progressbar"
            aria-valuetext="AI generating"
          >
            <div class="ai-progress-bar-fill"></div>
          </div>
        </Transition>

        <div
          v-if="!knowledgeOpen"
          ref="bodyRef"
          class="ai-body"
          :inert="databaseEdit ? true : undefined"
          :class="{ 'ai-body-idle': !messages.length && !quickPrompts.length }"
          :aria-busy="loading"
          @click="handleBodyClick"
          @scroll.passive="onBodyScrollForVirtual"
        >
          <div class="ai-thread">
            <ChatEmptyState
              v-if="!messages.length"
              :greeting="emptyGreeting"
              :quick-prompts="quickPrompts"
              @apply-prompt="applyStarterPrompt"
            />

            <MessageList
              :messages="displayedMessages"
              :display-offset="displayOffset"
              :hidden-older-count="hiddenOlderCount"
              :render-all-messages="renderAllMessages"
              :loading="loading"
              :editing-idx="editingMsgIdx"
              :editing-text="editingText"
              :copied-index="copiedIndex"
              :show-earlier-label="showEarlierLabel"
              :t="t"
              :stream-started-at="streamStartedAt"
              :streaming-now-ms="streamingNowMs"
              :is-transient-abort="isTransientAbortAssistantMessage"
              :is-active-streaming="isActiveStreamingAssistant"
              :has-visible-content="hasVisibleAssistantContent"
              :format-relative-time="formatRelativeTime"
              :render-bubble="renderBubble"
              :is-error-message="isErrorMessage"
              :virtual-slice="virtualSliceForList"
              :on-measure-height="virtualScrollOption ? onVirtualMeasureHeight : undefined"
              :form-auto-fill-enabled="formAutoFillEnabled"
              :can-revise="canReviseDatabase"
              @revise-database="openDatabaseEdit"
              @show-all-older-messages="showAllOlderMessages"
              @confirm-edit="confirmEditAndResend"
              @cancel-edit="cancelEdit"
              @update:editing-text="editingText = $event"
              @stop-generate="stopGenerate"
              @start-edit="startEdit"
              @copy-message="copyMessage"
              @form-fill="fillFormFromMessage"
              @regenerate-at="regenerateAt"
              @retry-last-error="retryLastError"
            />
          </div>
        </div>

        <Transition name="ai-fade">
          <div
            v-if="!knowledgeOpen && statusToastText"
            class="ai-status-toast"
            role="status"
            aria-live="polite"
          >
            {{ statusToastText }}
          </div>
        </Transition>

        <Transition name="ai-fade">
          <ScrollToBottomButton
            v-if="!knowledgeOpen && showScrollToBottomBtn"
            :label="t.scrollToBottom"
            :streaming="loading"
            :streaming-label="t.scrollToBottomStreaming"
            @click="scrollToBottomClick"
          />
        </Transition>

        <DatabaseEditor
          v-if="databaseEdit && !knowledgeOpen"
          :key="databaseEdit.index"
          :original="databaseEdit.question"
          :limit="options.maxUserMessageChars"
          :t="t"
          @submit="submitDatabaseEdit"
          @cancel="closeDatabaseEdit"
        />
        <ChatInputArea
          v-if="!knowledgeOpen && !databaseEdit"
          :key="accountEpoch"
          ref="chatInputRef"
          v-model="input"
          :reviewing-page="pageReview.expanded"
          :loading="loading"
          :ctrl-enter-to-send="false"
          :color="color"
          :placeholder="t.placeholder.chat"
          :char-count-label="charCountLabel"
          :char-count-near-limit="charCountNearLimit"
          :char-limit-warning-text="charLimitWarningText"
          :over-limit="overLimit"
          :pending-file="pendingFile"
          :pending-image-thumbs="pendingImageThumbs"
          :image-preparing="imagePreparing"
          :accept-types="DOCUMENT_ACCEPT_TYPES"
          :uid="uid"
          :show-model-picker="showModelPickerResolved"
          :connection-mode-label="connectionModeLabel"
          :reasoning-effort="choiceForModel(selectedChatModel)"
          :selected-model="selectedChatModel"
          :model-choices="modelChoices"
          :form-auto-fill-enabled="formAutoFillEnabled"
          :t="t"
          :slash-visible="slashCmd.visible.value"
          :slash-commands="slashCmd.filteredCommands.value"
          :slash-selected-index="slashCmd.selectedIndex.value"
          @send="send"
          @stop-generate="stopGenerate"
          @clear-pending-file="pendingFile = null"
          @clear-pending-image="clearPendingImage"
          @remove-pending-image="removePendingImage"
          @file-select="attachPendingFile"
          @attachment-conflict="showAttachmentConflict"
          @paste-image="onPasteImage"
          @paste-text="onChatInputPasteText"
          @chat-image="readFileAsDataUrl"
          @trigger-form-fill="triggerClipboardFormFill"
          @slash-keydown="(e) => slashCmd.handleKeydown(e)"
          @slash-select="onSlashSelect"
          @slash-hover="(idx) => (slashCmd.selectedIndex.value = idx)"
          @history-older="onHistoryOlder"
          @history-newer="onHistoryNewer"
          @history-reset="onHistoryReset"
          @update:reasoning-effort="effortByModel[selectedChatModel] = $event"
          @update:selected-model="selectedChatModel = $event"
        >
          <PageContextReview
            v-if="pageReview.available"
            ref="pagePicker"
            :review="pageReview"
            :direct="isDirectMode && !isRelayViaBackend"
            :uid="uid"
            :locale="options.locale"
            @resume="chatInputRef?.focusInput()"
          />
          <div v-if="loading" class="ai-prompts ai-prompts-waiting" aria-hidden="true" />
          <ChatContextReview
            v-else-if="showChatContext && !pendingFile && !pageReview.expanded"
            ref="contextReview"
            :uid="uid"
            :locale="options.locale"
            :context="chatContext"
            :choice="historyChoice"
            @choose="historyChoice = $event"
          />
          <PromptStrip
            v-else-if="
              !pageReview.expanded &&
              !isDatabaseQuestion(input) &&
              ((!messages.length && !quickPrompts.length) || canFollowUp)
            "
            :t="t"
            :follow-up="canFollowUp"
            @apply="applyStarterPrompt"
            @upload="openFilePicker"
          />
        </ChatInputArea>

        <Transition name="ai-fade">
          <div v-if="dragActive" class="ai-drop-overlay">
            <div class="ai-drop-overlay-inner">
              <AssistantIcon name="upload" :size="36" />
              <span>{{ t.dropFileHere }}</span>
            </div>
          </div>
        </Transition>
        <Transition name="ai-fade">
          <AssistantSettings
            v-if="edgeDockSettingsOpen"
            :model-value="edgeDockStyle"
            :theme-palette="themePalette"
            :connection-config="connectionConfig"
            :host-base-url="options.baseUrl"
            :host-access-token="options.accessToken"
            :is-dark="isDark"
            :is-zh="(options.locale || 'en') === 'zh'"
            :has-messages="messages.length > 0"
            :loading="loading"
            :t="t"
            @update:model-value="setEdgeDockStyle"
            @update:theme-palette="themePalette = $event"
            @save-connection="handleSaveConnection"
            @reset-connection="handleResetConnection"
            @toggle-theme="toggleManualTheme"
            @clear-messages="
              edgeDockSettingsOpen = false;
              clearMessages();
            "
            @close="edgeDockSettingsOpen = false"
          />
        </Transition>
      </div>
    </Transition>

    <SessionsDrawer
      v-if="sessionsDrawerOpen"
      :panel-id="uid + '-panel'"
      :open="sessionsDrawerOpen"
      :is-dark="isDark"
      :t="t"
      :sessions="multiSessions.sessions.value"
      :active-id="multiSessions.activeSessionId.value"
      @panel-keydown="onEscKeydown"
      @close="sessionsDrawerOpen = false"
      @pick="switchToSession"
      @pick-message="onPickCrossSessionMessage"
      @delete="deleteSessionTab"
      @toggle-pin="multiSessions.togglePinSession"
      @rename="multiSessions.renameSession"
    />

    <FormAutoFillDialog
      v-if="formAutoFillEnabled"
      :panel-id="uid + '-panel'"
      :open="formAutoFill.dialogOpen.value"
      :is-dark="isDark"
      :t="t"
      :matches="formAutoFill.matches.value"
      :selected-indices="formAutoFill.selectedIndices.value"
      :option-aliases="formAutoFill.previewAliases.value"
      :available-fields="formAutoFill.availableFields.value"
      :llm-fallback-hinted="formAutoFill.llmFallbackHinted.value"
      :llm-loading="formAutoFill.llmLoading.value"
      :llm-error="formAutoFill.llmError.value"
      :table-info="formAutoFill.tableInfo.value"
      @panel-keydown="onEscKeydown"
      @llm-match="formAutoFill.matchWithLlm()"
      @close="formAutoFill.closeDialog()"
      @toggle="onFormAutoFillToggle"
      @toggle-all="onFormAutoFillToggleAll"
      @override="onFormAutoFillOverride"
      @edit-value="formAutoFill.editValue"
      @confirm="onFormAutoFillConfirm"
    />

    <FormFillToast
      v-if="formAutoFillEnabled"
      :visible="formAutoFill.toastVisible.value && !!formAutoFill.toastSummary.value"
      :is-dark="isDark"
      :text="formAutoFillToastText"
      :undo-available="formAutoFill.lastFillRecords.value.length > 0"
      :undo-label="
        formAutoFill.toastSummary.value?.filled === 0
          ? t.formFillReview?.undoPrevious || 'Undo previous fill'
          : t.formFillToastUndo || 'Undo'
      "
      :close-aria-label="t.closePanel"
      @undo="onFormAutoFillUndo"
      @dismiss="onFormAutoFillToastDismiss"
    />
  </div>
</template>

<script setup lang="ts">
import {
  ref,
  shallowRef,
  toRaw,
  computed,
  inject,
  reactive,
  nextTick,
  watch,
  onMounted,
  onBeforeUnmount,
  onUnmounted,
  defineAsyncComponent,
  type Ref,
} from 'vue';
import type { AiAssistantOptions } from '../index';
import type { Message } from '../types/message';
import type { ChatPayload } from '../utils/api';
import { loadKnowledgeChat } from './loadKnowledgeChat';
import { validDraft, validKnowledgeDraft } from '../utils/draftValidation';
import type { KnowledgeDraftDocument } from '../entries/launcher';
import { getMessages, type Locale, type I18nMessages } from '../utils/i18n';
import { fetchModels, fetchUrlPreview, uploadFile } from '../utils/api';
import {
  extractHttpUrls,
  firstNonImageHttpUrl,
  isProbablyDirectImageUrl,
  preferHttpsImageUrlWhenPageIsSecure,
} from '../utils/urlEmbed';
import { writeClipboardText } from '../composables/useMessageCopy';
import { useThemePalette } from '../composables/useThemePalette';
import { useThemePreference } from '../composables/useThemePreference';
import { useRelativeTime } from '../composables/useRelativeTime';
import { useDeferredChatRenderer } from '../composables/useDeferredChatRenderer';
import { useBubbleRenderer } from '../composables/useBubbleRenderer';
import { useCodeBlockActions } from '../composables/useCodeBlockActions';
import { useQuickPromptOptions } from '../composables/useQuickPromptOptions';
import { useInputConstraints } from '../composables/useInputConstraints';
import { useMultiSession } from '../composables/useMultiSession';
import { useSessionActions } from '../composables/useSessionActions';
import { useSessionSearch } from '../composables/useSessionSearch';
import {
  useScrollAndVirtual,
  resolveVirtualScrollOption,
} from '../composables/useScrollAndVirtual';
import {
  loadPersistedMessages,
  pruneTransientAssistantMessages,
} from '../composables/useChatHistoryPersistence';
import { useMessageMemoryCap } from '../composables/useMessageMemoryCap';
import { useMessageCopy } from '../composables/useMessageCopy';
import { useChatOrchestrator } from '../composables/useChatOrchestrator';
import { isDirectPageSnapshotRequest } from '../utils/pageSnapshotDom';
import { useStreamWithFallback } from '../composables/useStreamWithFallback';
import { useSendStream } from '../composables/useSendStream';
import { assistantFailureMessage } from '../composables/sendStreamHelpers';
import { createAnswerBuffer, replyWarning } from '../composables/replyText';
import { AiAssistantApiError } from '../utils/apiErrors';
import { useImagePasteAndDrop } from '../composables/useImagePasteAndDrop';
import { useImageLightbox } from '../composables/useImageLightbox';
import { usePromptHistory } from '../composables/usePromptHistory';
import {
  isDatabaseQuestion,
  isPageTurn,
  withoutPrivateTurns,
} from '../composables/privateDatabaseHistory';
import { usePageReview } from '../composables/usePageReview';
import PageContextReview from './PageContextReview.vue';
import { databaseQuestion } from '../utils/databaseResult';
import DatabaseEditor from './DatabaseEditor.vue';
import { useReplyAnnouncement } from '../composables/useReplyAnnouncement';
import { useSlashCommands } from '../composables/useSlashCommands';
import { useFormAutoFillUi } from '../composables/useFormAutoFillUi';
import { useFabDrag } from '../composables/useFabDrag';
import { useEdgeDockStyle } from '../composables/useEdgeDockStyle';
import { usePanelGeometry } from '../composables/usePanelGeometry';
import { usePanelFit } from '../composables/usePanelFit';
import { knowledgeLabels } from '../utils/knowledgeLabels';
import PromptStrip from './PromptStrip.vue';
import { usePanelMemory } from '../composables/usePanelMemory';
import { usePanelTransitions } from '../composables/usePanelTransitions';
import { useWrapperStyles } from '../composables/useWrapperStyles';
import { useAssistantKeyboard } from '../composables/useAssistantKeyboard';
import {
  isEventInsideAssistantUi,
  shouldClosePanelOnOutsideMousedown,
} from '../composables/usePanelOutsideClose';

import FabButton from './FabButton.vue';
import AssistantHeader from './AssistantHeader.vue';
import SessionTabs from './SessionTabs.vue';
import ChatEmptyState from './ChatEmptyState.vue';
import MessageList from './MessageList.vue';
import ScrollToBottomButton from './ScrollToBottomButton.vue';
import ChatInputArea from './ChatInputArea.vue';
import ChatContextReview from './ChatContextReview.vue';
import { canContinueLastPair } from '../composables/chatContext';
import AssistantIcon from './AssistantIcon.vue';
import FormFillToast from './FormFillToast.vue';
import AssistantSettings from './AssistantSettings.vue';
import {
  requestEffort,
  supportsReasoningEffort,
  type EffortChoice,
} from '../utils/reasoningEffort';
import { readTextFileForDirectQa, streamDirectProviderChat } from '../utils/directOpenAi';
import { DOCUMENT_ACCEPT_TYPES } from '../utils/fileTypes';
import { useConnectionConfig, type ConnectionConfig } from '../composables/useConnectionConfig';

const SessionsDrawer = defineAsyncComponent(() => import('./SessionsDrawer.vue'));
type KnowledgeComponent = Awaited<ReturnType<typeof loadKnowledgeChat>>;
const KnowledgeChat = shallowRef<KnowledgeComponent>();
const knowledgeLoading = ref(false);
const FormAutoFillDialog = defineAsyncComponent(() =>
  import('./FormAutoFillDialog.vue').then(({ default: component }) => component),
);

const MAX_RENDERED_MESSAGES = 60;

const uid = 'ai-' + Math.random().toString(36).slice(2, 8);
const options = reactive(
  inject<AiAssistantOptions>('ai-assistant-options', {
    baseUrl: '/ai-assistant',
    primaryColor: '#181818',
    position: 'bottom-right',
    theme: 'light',
    persistHistory: false,
    locale: 'en',
    showModelPicker: true,
    selectedModelStorageKey: 'ai-assistant-selected-model',
  }),
);

const emit = defineEmits<{
  (e: 'send', payload: { action: string; text: string }): void;
  (e: 'response', content: string): void;
  (e: 'error', message: string): void;
  (e: 'feedback', payload: { index: number; value: 'up' | 'down' | null }): void;
}>();

const t = computed(() => getMessages((options.locale || 'en') as Locale));
const { themePalette, themePaletteVars } = useThemePalette();
const color = computed(
  () => themePaletteVars.value['--ai-theme-via'] || options.primaryColor || '#111111',
);
const themePref = useThemePreference(computed(() => options.theme));
const isDark = themePref.isDark;
const toggleManualTheme = themePref.toggleManualTheme;
const { formatRelativeTime } = useRelativeTime(t, () => options.locale || 'en');
const {
  renderContent,
  clearRenderCache,
  prepare: prepareFormatting,
} = useDeferredChatRenderer(t, options);
const { quickPrompts } = useQuickPromptOptions(options);

const wrapperRef = ref<HTMLElement>();
const panelRef = ref<HTMLElement>();
const bodyRef = ref<HTMLElement>();
const fabButtonRef = ref<InstanceType<typeof FabButton> | null>(null);
const chatInputRef = ref<InstanceType<typeof ChatInputArea> | null>(null);
const contextReview = ref<InstanceType<typeof ChatContextReview>>();
const pagePicker = ref<InstanceType<typeof PageContextReview>>();

const isOpen = ref(false);
const knowledgeOpen = ref(false);
const knowledgeEpoch = ref(0);
const knowledgePane = ref<InstanceType<KnowledgeComponent>>();
const initialKnowledge = ref<{ text: string; source: KnowledgeDraftDocument }>();
const knowledgeCopy = computed(() => knowledgeLabels[options.locale || 'en']);
const fabHidden = ref(false);
const input = ref('');
watch(
  () => Boolean(input.value),
  (hasDraft) => {
    if (hasDraft) void prepareFormatting();
  },
);
const loading = ref(false);
const pendingFile = ref<File | null>(null);
const sessionsDrawerOpen = ref(false);
const edgeDockSettingsOpen = ref(false);
const sessionTitle = ref('');
const mode = ref<'translate' | 'summarize' | 'chat'>('chat');
const targetLang = ref('zh');
const chatSystemPrompt = ref('');
const pendingTimers: number[] = [];
let streamAbortController: AbortController | null = null;
let streamStoppedByUser = false;

const statusToastText = ref('');
let statusToastTimer: number | null = null;
function showStatusToast(msg: string, durationMs = 2600) {
  statusToastText.value = msg;
  if (statusToastTimer != null) clearTimeout(statusToastTimer);
  statusToastTimer = window.setTimeout(() => {
    statusToastText.value = '';
    statusToastTimer = null;
  }, durationMs);
}

function reportAssistantError(source: string, message: string) {
  options.onAssistantError?.({ source, message });
}

/* Connection & Models */
const hostBaseUrlRef = computed(() => options.baseUrl);
const hostAccessTokenRef = computed(() => options.accessToken);
// Browser-wide keys predate authenticated hosts. Never import those preferences,
// prompts or sessions into a login, or write back after a login/logout transition.
const accountEpoch = ref(0);
const canShareStorage = () =>
  accountEpoch.value === 0 &&
  options.scopeKey === undefined &&
  options.knowledge?.scopeKey === undefined &&
  options.accessToken === undefined &&
  options.tenantId === undefined;
watch(
  [
    hostBaseUrlRef,
    hostAccessTokenRef,
    () => options.tenantId,
    () => options.scopeKey,
    () => options.knowledge?.scopeKey,
  ],
  () => {
    accountEpoch.value++;
  },
  { flush: 'sync' },
);
const {
  connectionConfig,
  isDirectMode,
  activeProvider,
  activeProtocol,
  effectiveBackendUrl,
  effectiveBackendToken,
  isRelayViaBackend,
  missingRelay,
  upstreamRequestConfig,
  hasSavedConfig,
  effectiveBaseUrl,
  effectiveToken,
  saveConnectionConfig,
  resetConnectionConfig,
} = useConnectionConfig(hostBaseUrlRef, hostAccessTokenRef, undefined, canShareStorage);

const emptyGreeting = computed(
  () => t.value.greeting || (t.value.title?.includes('助手') ? '有什么可以帮你？' : t.value.title),
);

const connectionModeLabel = computed(() => {
  const loc = options.locale || 'en';
  const labels =
    loc === 'zh'
      ? { relay: '中继', direct: '直连', backend: '后端' }
      : loc === 'ja'
        ? { relay: '中継', direct: '直接', backend: 'バックエンド' }
        : loc === 'ko'
          ? { relay: '중계', direct: '직접', backend: '백엔드' }
          : { relay: 'Relay', direct: 'Direct', backend: 'Backend' };
  if (isDirectMode.value) {
    if (isRelayViaBackend.value) return labels.relay;
    if (effectiveBaseUrl.value) return labels.direct;
    return '';
  }
  return effectiveBackendUrl.value ? labels.backend : '';
});

const showModelPickerResolved = computed(() => options.showModelPicker !== false);
const selectedModelStorageKeyResolved = computed(
  () => options.selectedModelStorageKey?.trim() || 'ai-assistant-selected-model',
);
const modelChoices = ref<string[]>([]);
const modelCapabilities = ref<Record<string, string[]>>({});
const selectedChatModel = ref('');
const effortByModel = ref<Record<string, EffortChoice>>({});
function choiceForModel(model = '') {
  if (!isDirectMode.value || !supportsReasoningEffort(activeProtocol.value, model))
    return undefined;
  return effortByModel.value[model] ?? 'default';
}
function effortForModel(model = '') {
  return requestEffort(activeProtocol.value, model, choiceForModel(model));
}
let modelsFetched = false;
let modelRequest = 0;

function syncDirectModelState() {
  const prov = activeProvider.value;
  const activeM = prov.activeModel.trim() || prov.models[0]?.trim() || '';
  modelChoices.value = Array.from(new Set([activeM, ...prov.models].filter(Boolean)));
  modelCapabilities.value = {};
  selectedChatModel.value = activeM;
}

if (isDirectMode.value) {
  syncDirectModelState();
}

async function refreshChatModels(force = false) {
  if (isDirectMode.value) {
    syncDirectModelState();
    return;
  }
  const baseUrl = effectiveBaseUrl.value;
  if ((modelsFetched && !force) || !baseUrl) return;
  modelsFetched = true;
  const request = ++modelRequest;
  try {
    const res = await fetchModels(baseUrl, effectiveToken.value || undefined, {
      tenantId: options.tenantId,
      cache: canShareStorage(),
    });
    if (request !== modelRequest || isDirectMode.value) return;
    if (
      res.success &&
      Array.isArray(res.models) &&
      res.models.length === 0 &&
      canShareStorage() &&
      !hasSavedConfig()
    ) {
      connectionConfig.value = { ...connectionConfig.value, mode: 'direct' };
      syncDirectModelState();
      return;
    }
    if (!res.success || !Array.isArray(res.models)) {
      if (force) {
        if (!isDirectMode.value) modelChoices.value = [];
      }
      return;
    }
    modelChoices.value = res.models;
    const caps: Record<string, string[]> = {};
    for (const detail of res.modelDetails ?? []) {
      if (detail.id && Array.isArray(detail.capabilities)) caps[detail.id] = detail.capabilities;
    }
    modelCapabilities.value = caps;
    let saved = '';
    try {
      if (canShareStorage())
        saved = localStorage.getItem(selectedModelStorageKeyResolved.value) || '';
    } catch {
      /* ignore */
    }
    if (saved && res.models.includes(saved)) selectedChatModel.value = saved;
    else if (res.defaultModel && res.models.includes(res.defaultModel))
      selectedChatModel.value = res.defaultModel;
    else if (res.models.length > 0) selectedChatModel.value = res.models[0];
  } catch {
    /* ignore */
  }
}

watch(selectedChatModel, (v) => {
  if (!v || !canShareStorage()) return;
  try {
    localStorage.setItem(selectedModelStorageKeyResolved.value, v);
  } catch {
    /* ignore */
  }
});

/* Messages & Sessions */
const shouldPersistHistory = () => canShareStorage() && options.persistHistory === true;
const multiSessions = useMultiSession(undefined, shouldPersistHistory, () =>
  loadPersistedMessages(shouldPersistHistory()),
);
const restoredSession = multiSessions.getActiveSession();
const messages = ref<Message[]>(restoredSession?.messages.slice() ?? []);
sessionTitle.value = restoredSession?.title ?? '';
const renderAllMessages = ref(false);
const { trimMessagesForMemoryCap } = useMessageMemoryCap(messages, options, clearRenderCache, () =>
  multiSessions.detachMemory(multiSessions.activeSessionId.value),
);
trimMessagesForMemoryCap();

function saveHistory() {
  if (shouldPersistHistory()) multiSessions.updateActiveMessages(messages.value);
}

// Wait until a tab switch has replaced both the active ID and its messages.
// A completed stream may leave the number of rows unchanged.
watch([messages, () => messages.value.length, loading], saveHistory);
onBeforeUnmount(saveHistory);

const { displayOffset, displayedMessages, hiddenOlderCount, resetSearch } = useSessionSearch(
  messages,
  loading,
  renderAllMessages,
  MAX_RENDERED_MESSAGES,
  panelRef,
);
const showEarlierLabel = computed(() =>
  t.value.showEarlierTemplate.replace(/\{n\}/g, String(hiddenOlderCount.value)),
);

const virtualScrollOption = computed(() => resolveVirtualScrollOption(options.virtualScroll));
const {
  showScrollToBottomBtn,
  scrollToBottomClick,
  virtualScrollTop,
  virtualViewportHeight,
  virtualSliceForList,
  onVirtualMeasureHeight,
  onBodyScrollForVirtual,
  shouldFollowToBottom,
  scrollToBottomIfFollowing,
} = useScrollAndVirtual({
  bodyRef,
  displayedMessageCount: computed(() => displayedMessages.value.length),
  virtualScrollOption,
});

let scrollCoalesceRaf = 0;

function flushScrollToBottom() {
  scrollCoalesceRaf = 0;
  scrollToBottomIfFollowing();
}

function scrollToBottom(force: boolean) {
  if (force) shouldFollowToBottom(true);
  if (scrollCoalesceRaf) return;
  nextTick(() => {
    if (scrollCoalesceRaf) return;
    scrollCoalesceRaf = requestAnimationFrame(() => flushScrollToBottom());
  });
}

function removeTransientAssistantMessages() {
  const cleaned = pruneTransientAssistantMessages(messages.value);
  if (cleaned.length !== messages.value.length) {
    messages.value = cleaned;
    clearRenderCache();
  }
}

const replyAnnouncement = useReplyAnnouncement();
const databaseEdit = ref<{
  index: number;
  question: string;
  trigger: HTMLElement;
  reply: Message;
  scope: number;
}>();
const a11yReplyAnnouncement = replyAnnouncement.text;
const a11yStatusText = computed(() => (isOpen.value && loading.value ? t.value.replying : ''));
let replyScopeAtStart = replyAnnouncement.scope();

watch(
  [
    multiSessions.activeSessionId,
    accountEpoch,
    effectiveBackendUrl,
    effectiveBackendToken,
    effectiveBaseUrl,
    effectiveToken,
  ],
  clearPrivateResults,
  { flush: 'sync' },
);
function clearPrivateResults() {
  replyAnnouncement.reset();
  databaseEdit.value = undefined;
  const publicMessages = withoutPrivateTurns(messages.value);
  for (const session of multiSessions.sessions.value) {
    const clean = withoutPrivateTurns(session.messages);
    if (clean.length !== session.messages.length) session.messages = clean;
  }
  if (publicMessages.length !== messages.value.length) {
    messages.value = publicMessages;
    clearRenderCache();
  }
  if (isDatabaseQuestion(input.value)) input.value = '';
}

function onPageHide() {
  closePanelOverlays();
  leaveKnowledge();
  clearPrivateResults();
  saveHistory();
  multiSessions.cleanup();
}

watch(
  loading,
  (now, prev) => {
    if (now) {
      replyScopeAtStart = replyAnnouncement.scope();
    } else if (prev === true) {
      removeTransientAssistantMessages();
      const last = messages.value[messages.value.length - 1];
      if (last?.role === 'assistant' && last.content.trim()) {
        const warning = replyWarning(last, t.value);
        replyAnnouncement.queue(
          warning ? warning + ' ' + last.content : last.content,
          replyScopeAtStart,
          () => messages.value[messages.value.length - 1] === last,
        );
      }
    }
  },
  { flush: 'sync' },
);

watch([messages, () => messages.value.length], () => {
  removeTransientAssistantMessages();
  trimMessagesForMemoryCap();
  scrollToBottom(false);
});

const {
  startNewSession,
  switchToSession,
  onPickCrossSessionMessage,
  deleteSessionTab,
  clearMessages,
  showAllOlderMessages,
} = useSessionActions({
  multiSessions,
  messages,
  renderAllMessages,
  sessionTitle,
  isOpen,
  panelRef,
  maxRenderedMessages: MAX_RENDERED_MESSAGES,
  resetSearch,
  clearRenderCache,
  scrollToBottom,
  resetReplyAnnouncement: replyAnnouncement.reset,
});

/* Images, Lightbox & File Upload Q&A */
const { closeImageLightbox } = useImageLightbox({
  panelRef,
  closeAriaLabel: () => t.value.imageLightboxClose || 'Close',
});

function showAttachmentConflict() {
  showStatusToast(t.value.attachmentConflict ?? 'Choose one document or one or more images.');
}

function attachPendingFile(file: File) {
  pendingFile.value = file;
  showStatusToast(
    (t.value.fileAttached ?? 'Attached {name}').replace('{name}', () => file.name),
    2600,
  );
  void nextTick(() => chatInputRef.value?.focusInput());
}

const {
  dragActive,
  imagePreparing,
  pendingImageDataList,
  pendingImageThumbs,
  onBodyDragOver,
  onBodyDragEnter,
  onBodyDragLeave,
  onBodyDrop,
  onPasteImage,
  readFileAsDataUrl,
  clearPendingImage,
  removePendingImage,
} = useImagePasteAndDrop({
  loading,
  messages,
  errorPrefix: computed(() => t.value.errorPrefix),
  processFileUpload: (file) => attachPendingFile(file),
});

function handleSaveConnection(next: ConnectionConfig) {
  const prev = connectionConfig.value;
  const backendConnChanged =
    prev.backendBaseUrl !== next.backendBaseUrl || prev.backendToken !== next.backendToken;
  saveConnectionConfig(next);
  if (next.mode === 'direct') {
    syncDirectModelState();
    return;
  }
  if (backendConnChanged || !modelsFetched) {
    modelsFetched = false;
    void refreshChatModels(true);
  }
}

function handleResetConnection() {
  resetConnectionConfig();
  modelsFetched = false;
  modelChoices.value = [];
  selectedChatModel.value = '';
  void refreshChatModels(true);
}

watch(selectedChatModel, (v) => {
  if (isDirectMode.value) {
    const trimmed = v.trim();
    if (trimmed && trimmed !== activeProvider.value.activeModel.trim()) {
      const nextProviders = connectionConfig.value.providers.map((p) => {
        if (p.id !== activeProvider.value.id) return p;
        const models = p.models.includes(trimmed) ? p.models : [trimmed, ...p.models];
        return { ...p, activeModel: trimmed, models };
      });
      saveConnectionConfig({
        ...connectionConfig.value,
        providers: nextProviders,
        directModel: trimmed,
      });
    }
  }
});

function failFileReply(reply: Message, message: string, discard = false) {
  if (!discard && reply.content.trim()) {
    reply.meta = { replyStatus: 'interrupted' };
  } else {
    reply.content = `${t.value.errorPrefix}: ${message}`;
    reply.meta = { replyStatus: 'failed' };
  }
  reportAssistantError('file-upload', message);
  emit('error', message);
}

async function runDirectFileQuestion(
  file: File,
  trimmedQ: string,
  controller: AbortController,
  current: () => boolean,
  reply: Message,
) {
  const parsed = await readTextFileForDirectQa(file, trimmedQ || undefined);
  if (!current()) return;
  if (!parsed.ok) {
    failFileReply(reply, parsed.error);
    return;
  }

  const answer = createAnswerBuffer();
  for await (const chunk of streamDirectProviderChat(
    activeProtocol.value,
    effectiveBaseUrl.value,
    {
      action: 'chat',
      text: parsed.promptText,
      model: selectedChatModel.value.trim() || undefined,
    },
    effectiveToken.value || undefined,
    controller.signal,
    undefined,
    effortForModel(selectedChatModel.value),
  )) {
    if (!current()) return;
    reply.content = answer.push(chunk);
    scrollToBottom(false);
  }
  if (current()) {
    reply.content = answer.finish();
    reply.meta = { replyStatus: 'complete' };
    emit('response', reply.content);
  }
}

const originalFiles = new WeakMap<Message, File>();

async function submitPendingFileQuestion(file: File, questionText: string, replayIndex?: number) {
  if (loading.value || (!effectiveBaseUrl.value && !isRelayViaBackend.value)) return;
  const scope = replyAnnouncement.scope();
  const trimmedQ = questionText.trim();
  const sizeKb = (file.size / 1024).toFixed(1);
  const displayUserText = trimmedQ
    ? `📄 ${file.name} (${sizeKb}KB)\n${trimmedQ}`
    : `📄 ${file.name} (${sizeKb}KB)`;

  if (replayIndex === undefined) {
    pendingFile.value = null;
    input.value = '';
    const userEntry: Message = {
      role: 'user',
      content: displayUserText,
      timestamp: Date.now(),
      request: { kind: 'file', question: trimmedQ },
    };
    originalFiles.set(userEntry, file);
    messages.value.push(userEntry);
  } else {
    const original = messages.value[replayIndex];
    if (!original || original.role !== 'user') return;
    original.content = displayUserText;
    original.contentArchive = undefined;
    original.request = { kind: 'file', question: trimmedQ };
    multiSessions.detachMemory(multiSessions.activeSessionId.value);
    messages.value.splice(replayIndex + 1);
    clearRenderCache();
  }
  if (!sessionTitle.value) sessionTitle.value = file.name.slice(0, 20);
  multiSessions.updateActiveTitle(sessionTitle.value);
  loading.value = true;
  messages.value.push({
    role: 'assistant',
    content: '',
    timestamp: Date.now(),
    meta: { replyStatus: 'streaming' },
  });
  const reply = messages.value[messages.value.length - 1];
  scrollToBottom(true);
  const controller = new AbortController();
  streamAbortController = controller;
  const current = () =>
    !controller.signal.aborted &&
    scope === replyAnnouncement.scope() &&
    messages.value.includes(reply);
  const stopWatch = watch(replyAnnouncement.scope, () => controller.abort(), { flush: 'sync' });
  function releaseFileRequest() {
    if (streamAbortController !== controller) return;
    if (controller.signal.aborted && reply.meta?.replyStatus === 'streaming') {
      if (controller.signal.reason === 'user-stop' && reply.content.trim()) {
        reply.meta = { replyStatus: 'stopped' };
      } else {
        const index = messages.value.indexOf(reply);
        if (index >= 0) messages.value.splice(index, 1);
      }
    }
    if (messages.value.includes(reply)) trimMessagesForMemoryCap();
    streamAbortController = null;
    loading.value = false;
    scrollToBottom(false);
  }
  controller.signal.addEventListener('abort', releaseFileRequest, { once: true });

  try {
    emit('send', { action: 'summarize', text: displayUserText });
    if (!current()) return;
    if (isDirectMode.value && !isRelayViaBackend.value) {
      await runDirectFileQuestion(file, trimmedQ, controller, current, reply);
      return;
    }
    const targetUrl = isRelayViaBackend.value ? effectiveBackendUrl.value : effectiveBaseUrl.value;
    const targetToken = isRelayViaBackend.value
      ? effectiveBackendToken.value || undefined
      : effectiveToken.value || undefined;
    const relayModel = selectedChatModel.value.trim() || upstreamRequestConfig.value?.model;
    const relayUpstream =
      isRelayViaBackend.value && upstreamRequestConfig.value
        ? {
            ...upstreamRequestConfig.value,
            model: relayModel,
            reasoningEffort: effortForModel(relayModel),
          }
        : undefined;
    const res = await uploadFile(
      targetUrl,
      file,
      'summarize',
      targetLang.value,
      targetToken,
      options.tenantId,
      trimmedQ || undefined,
      relayModel || undefined,
      relayUpstream,
      controller.signal,
    );
    if (!current()) return;
    if (!res.success) throw new AiAssistantApiError('File processing failed.', 200, res.errorCode);
    const answer = createAnswerBuffer();
    answer.push(typeof res.result === 'string' ? res.result : '');
    reply.content = answer.finish();
    reply.meta = { replyStatus: 'complete' };
    emit('response', reply.content);
  } catch (e: unknown) {
    if (!current()) return;
    const denied = e instanceof AiAssistantApiError && (e.status === 401 || e.status === 403);
    failFileReply(reply, assistantFailureMessage(e, t.value), denied);
  } finally {
    stopWatch();
    controller.signal.removeEventListener('abort', releaseFileRequest);
    releaseFileRequest();
  }
}

/* Stream send & Message orchestration */
const { streamWithFallback } = useStreamWithFallback({ enableWsFallback: false });
const activeStreamWithFallback: typeof streamWithFallback = (
  baseUrl,
  payload,
  token,
  signal,
  onMeta,
  tenantId,
) => {
  if (isRelayViaBackend.value && effectiveBackendUrl.value && upstreamRequestConfig.value) {
    const relayModel = payload.model?.trim() || upstreamRequestConfig.value.model;
    return streamWithFallback(
      effectiveBackendUrl.value,
      payload,
      effectiveBackendToken.value || undefined,
      signal,
      onMeta,
      tenantId,
      {
        ...upstreamRequestConfig.value,
        model: relayModel,
        reasoningEffort: effortForModel(relayModel),
      },
    );
  }
  if (isDirectMode.value) {
    if ((!payload.action || payload.action === 'chat') && isDatabaseQuestion(payload.text || '')) {
      throw new Error('查库需要连接小助手后端，请在模型配置中开启后端转发。');
    }
    return streamDirectProviderChat(
      activeProtocol.value,
      baseUrl,
      payload,
      token,
      signal,
      onMeta,
      effortForModel(payload.model),
    );
  }
  return streamWithFallback(baseUrl, payload, token, signal, onMeta, tenantId);
};
const { charCountLabel, charCountNearLimit, charLimitWarningText, overLimit } = useInputConstraints(
  {
    input,
    options,
    t,
  },
);

const streamingNowMs = ref(Date.now());
const pageReview = reactive(
  usePageReview(
    options,
    input,
    () =>
      isOpen.value &&
      !knowledgeOpen.value &&
      !pendingFile.value &&
      !imagePreparing.value &&
      !pendingImageDataList.value.length &&
      mode.value === 'chat' &&
      !loading.value &&
      !databaseEdit.value,
  ),
);
watch(
  [
    accountEpoch,
    multiSessions.activeSessionId,
    effectiveBaseUrl,
    effectiveToken,
    selectedChatModel,
    activeProtocol,
    isRelayViaBackend,
    isDirectMode,
  ],
  () => pageReview.clear(),
  { flush: 'sync' },
);
let streamingTickHandle: number | null = null;
const {
  send: sendChatRaw,
  sendWithPage,
  chatContext,
  showChatContext,
  historyChoice,
  resend: resendChatRaw,
  reviseDatabase,
  streamStartedAt,
  sanitizeAssistantContent,
  hasVisibleAssistantContent,
} = useSendStream({
  messages,
  input,
  loading,
  sessionTitle,
  activeSessionId: multiSessions.activeSessionId,
  sessionMemory: multiSessions,
  getDatabaseScope: replyAnnouncement.scope,
  mode,
  targetLang,
  chatSystemPrompt,
  selectedChatModel,
  modelChoices,
  modelCapabilities,
  pendingImageDataList,
  pendingImageThumbs,
  options,
  getEffectiveBaseUrl: () => effectiveBaseUrl.value,
  getEffectiveToken: () => effectiveToken.value || undefined,
  allowCustomModel: isDirectMode,
  disableUrlPreview: isDirectMode,
  t,
  streamWithFallback: activeStreamWithFallback,
  fetchUrlPreview,
  extractHttpUrls,
  isProbablyDirectImageUrl,
  firstNonImageHttpUrl,
  preferHttpsImageUrlWhenPageIsSecure,
  clearPendingImage,
  notify: showStatusToast,
  scrollToBottom,
  trimMessagesForMemoryCap,
  clearRenderCache,
  reportAssistantError,
  updateActiveSessionTitle: (title) => multiSessions.updateActiveTitle(title),
  emitSend: (payload) => emit('send', payload),
  emitResponse: (content) => emit('response', content),
  emitError: (message) => emit('error', message),
  getStreamAbortController: () => streamAbortController,
  setStreamAbortController: (c) => {
    streamAbortController = c;
  },
  getStreamStoppedByUser: () => streamStoppedByUser,
  setStreamStoppedByUser: (v) => {
    streamStoppedByUser = v;
  },
});

watch(streamStartedAt, (v) => {
  if (v != null && streamingTickHandle == null) {
    streamingNowMs.value = Date.now();
    streamingTickHandle = window.setInterval(() => {
      streamingNowMs.value = Date.now();
    }, 1000);
  } else if (v == null && streamingTickHandle != null) {
    clearInterval(streamingTickHandle);
    streamingTickHandle = null;
  }
});

const promptHistory = usePromptHistory({
  max: 50,
  storageKey: 'ai-assistant.prompt-history.v1',
  canPersist: shouldPersistHistory,
  shouldRemember: (prompt) => !isDatabaseQuestion(prompt) && !isDirectPageSnapshotRequest(prompt),
});

function send() {
  if (overLimit.value) return;
  if (imagePreparing.value) {
    showStatusToast(
      options.locale === 'zh'
        ? '图片还在读取，请稍后再发送。'
        : 'Wait for the images to load before sending.',
    );
    return;
  }
  if (missingRelay.value && !isDirectPageSnapshotRequest(input.value)) {
    showStatusToast(
      options.locale === 'zh'
        ? '请先填写后端地址，草稿已保留。'
        : 'Set the backend address to continue. Your draft is safe.',
    );
    return;
  }
  const prompt = input.value;
  const trimmed = prompt.trim();
  if (pendingFile.value && pendingImageDataList.value.length) {
    showAttachmentConflict();
    return;
  }
  if (isDatabaseQuestion(trimmed) && (pendingFile.value || pendingImageDataList.value.length)) {
    showStatusToast(t.value.database?.removeAttachments ?? 'Remove attachments before querying.');
    return;
  }
  if (!pendingFile.value && formAutoFillEnabled.value && /^\/fill(?:\s|$)/i.test(trimmed)) {
    input.value = '';
    const inlinePayload = trimmed.replace(/^\/fill\b[\s:：]*/i, '').trim();
    void runFormFillText(inlinePayload);
    return;
  }
  const page = pageReview.take();
  if (page === false) {
    pagePicker.value?.focus();
    return;
  }
  if (trimmed && !page) promptHistory.record(prompt);
  else promptHistory.reset();

  if (pendingFile.value) {
    return submitPendingFileQuestion(pendingFile.value, prompt);
  }
  return page ? sendWithPage(page) : sendChatRaw();
}

function isActiveStreamingAssistant(globalIdx: number, msg: Message): boolean {
  return loading.value && msg.role === 'assistant' && globalIdx === messages.value.length - 1;
}

function canReviseDatabase(index: number) {
  return (
    !loading.value &&
    editingMsgIdx.value === null &&
    messages.value[index]?.role === 'assistant' &&
    messages.value[index]?.meta?.historyScope === 'database' &&
    !!databaseQuestion(messages.value[index - 1])
  );
}
function openDatabaseEdit(index: number, event: MouseEvent) {
  if (
    databaseEdit.value ||
    !canReviseDatabase(index) ||
    !(event.currentTarget instanceof HTMLElement)
  )
    return;
  databaseEdit.value = {
    index,
    question: databaseQuestion(messages.value[index - 1]),
    trigger: event.currentTarget,
    reply: messages.value[index],
    scope: replyAnnouncement.scope(),
  };
}
watch(
  [() => replyAnnouncement.scope(), () => messages.value[databaseEdit.value?.index ?? -1], loading],
  () => {
    const edit = databaseEdit.value;
    if (
      edit &&
      (edit.scope !== replyAnnouncement.scope() ||
        messages.value[edit.index] !== edit.reply ||
        loading.value)
    )
      databaseEdit.value = undefined;
  },
  { flush: 'sync' },
);
function closeDatabaseEdit() {
  const trigger = databaseEdit.value?.trigger;
  databaseEdit.value = undefined;
  void nextTick(() => {
    if (trigger?.isConnected) trigger.focus({ preventScroll: true });
    else chatInputRef.value?.focusInput();
  });
}
function submitDatabaseEdit(text: string) {
  const edit = databaseEdit.value;
  if (
    !edit ||
    loading.value ||
    !isDatabaseQuestion(text) ||
    edit.scope !== replyAnnouncement.scope() ||
    messages.value[edit.index] !== edit.reply ||
    databaseQuestion(messages.value[edit.index - 1]) !== edit.question
  )
    return;
  databaseEdit.value = undefined;
  void reviseDatabase(text);
  void nextTick(() => chatInputRef.value?.focusInput());
}

const { renderBubble, isTransientAbortAssistantMessage } = useBubbleRenderer({
  t,
  sanitizeAssistantContent,
  renderContent,
  streamPlainThreshold: Number.POSITIVE_INFINITY,
});
const { handleBodyClick } = useCodeBlockActions({
  messages,
  openCodeInIde: options.openCodeInIde,
  t,
  setToast: showStatusToast,
  pendingTimers,
});
const { copiedIndex, copyMessage } = useMessageCopy({
  writeText: writeClipboardText,
  reportError: reportAssistantError,
  pendingTimers,
});

const editingMsgIdx = ref<number | null>(null);
const editingText = ref('');

function reviewPageAgain(text: string) {
  if (
    (input.value.trim() && input.value.trim() !== text) ||
    imagePreparing.value ||
    pendingFile.value ||
    pendingImageDataList.value.length
  ) {
    showStatusToast(
      options.locale === 'zh'
        ? '已保留当前草稿。请先处理草稿或附件。'
        : 'Your draft and attachments are safe. Finish them first.',
    );
    return false;
  }
  if (isDatabaseQuestion(text) || /^\/fill(?:\s|$)/i.test(text)) return false;
  pageReview.clear();
  input.value = text;
  if (pageReview.available) pageReview.review();
  else void nextTick(() => chatInputRef.value?.focusInput());
  return true;
}

// Editing is a replay of the selected turn. Never borrow a new draft's file,
// image, or choice about sharing history.
function submitEditedQuestion(index: number, text: string) {
  const user = messages.value[index];
  if (!user || user.role !== 'user' || loading.value || user.meta?.historyScope === 'database')
    return false;
  if (isPageTurn(user)) return reviewPageAgain(text);
  const limit = options.maxUserMessageChars;
  if (limit && limit > 0 && text.length > limit) {
    showStatusToast(t.value.inputOverLimitWarning.replace('{max}', String(limit)));
    return false;
  }
  if (!effectiveBaseUrl.value && !isRelayViaBackend.value) {
    showStatusToast(t.value.sendUnavailableNoBackend);
    return false;
  }
  if (user.request?.kind === 'file' || user.content.startsWith('📄 ')) {
    const file = originalFiles.get(toRaw(user));
    if (!file) {
      showStatusToast(t.value.reselectFile ?? 'Please select the original file again.');
      return false;
    }
    void submitPendingFileQuestion(file, text, index);
    return true;
  }
  if (
    isDatabaseQuestion(text) ||
    isDirectPageSnapshotRequest(text) ||
    /^\/fill(?:\s|$)/i.test(text)
  ) {
    showStatusToast(t.value.editCommand ?? 'Start a new message to use this command.');
    return false;
  }
  const payload: ChatPayload =
    user.request?.kind === 'chat' ? { ...user.request.payload, text } : { action: 'chat', text };
  delete payload.pageContext;
  user.content = text;
  user.contentArchive = undefined;
  user.request = { kind: 'chat', payload };
  void resendChatRaw(index);
  return true;
}

const {
  stopGenerate,
  isErrorMessage,
  regenerateAt,
  retryLastError,
  startEdit,
  cancelEdit,
  confirmEditAndResend,
} = useChatOrchestrator({
  messages,
  loading,
  input,
  editingMsgIdx,
  editingText,
  clearRenderCache,
  send: () => send(),
  submitEdit: submitEditedQuestion,
  resend: async (userIndex) => {
    const user = messages.value[userIndex];
    if (user && isPageTurn(user)) {
      reviewPageAgain(
        user.request?.kind === 'chat'
          ? user.request.payload.text
          : (user.contentArchive ?? user.content),
      );
      return;
    }
    if (user?.request?.kind === 'file' || user?.content.startsWith('📄 ')) {
      const file = originalFiles.get(toRaw(user));
      if (!file) {
        showStatusToast(t.value.reselectFile ?? 'Please select the original file again.', 4000);
        return;
      }
      await submitPendingFileQuestion(
        file,
        user.request?.kind === 'file' ? user.request.question : '',
        userIndex,
      );
      return;
    }
    await resendChatRaw(userIndex);
  },
  getStreamAbortController: () => streamAbortController,
  setStreamAbortController: (c) => {
    streamAbortController = c;
  },
  setStreamStoppedByUser: (v) => {
    streamStoppedByUser = v;
  },
  emitFeedback: (payload) => emit('feedback', payload),
});

watch(multiSessions.activeSessionId, cancelEdit, { flush: 'sync' });

/* Form Auto-Fill */
const {
  formAutoFill,
  formAutoFillEnabled,
  onChatInputPasteText,
  onFormAutoFillToggle,
  onFormAutoFillToggleAll,
  onFormAutoFillOverride,
  onFormAutoFillConfirm,
  onFormAutoFillUndo,
  onFormAutoFillToastDismiss,
  formAutoFillToastText,
} = useFormAutoFillUi({
  options,
  t,
  scope: () => accountEpoch.value,
  requestLlm: async (prompt, signal) => {
    let result = '';
    for await (const chunk of activeStreamWithFallback(
      effectiveBaseUrl.value,
      { action: 'chat', text: prompt, model: selectedChatModel.value.trim() || undefined },
      effectiveToken.value || undefined,
      signal,
      undefined,
      options.tenantId,
    )) {
      result += chunk;
      if (result.length > 64_000) throw new Error('模型映射响应过长');
    }
    return result;
  },
});

function showFormFillFailureToast(reason: 'empty' | 'clipboard-denied' | 'no-pairs') {
  const isZh = (options.locale || 'en') === 'zh';
  if (reason === 'clipboard-denied') {
    showStatusToast(
      isZh
        ? '无法直接读取剪贴板，请在输入框 Ctrl+V 粘贴「键: 值」文本（如 姓名: 张三）'
        : 'Clipboard access blocked — paste Key: Value text into the input box',
      4200,
    );
    return;
  }
  if (reason === 'empty') {
    showStatusToast(
      isZh
        ? '请先复制或在输入框填写「键: 值」文本（如 姓名: 张三）后再点击填入表单'
        : 'Copy or type Key: Value text (e.g. name: Alice) before filling',
      4200,
    );
    return;
  }
  showStatusToast(
    t.value.formFillNoPairs ||
      (isZh
        ? '未识别到有效的「键：值」对（示例：姓名: 张三）。'
        : 'No valid Key: Value pairs detected.'),
    4200,
  );
}

async function runFormFillText(rawText: string) {
  if (!formAutoFillEnabled.value) return;
  const epoch = accountEpoch.value;
  const ok = await formAutoFill.triggerFromText(rawText);
  const failure = formAutoFill.lastTriggerFailure.value;
  if (!ok && failure && epoch === accountEpoch.value) {
    showFormFillFailureToast(failure);
  }
}

function triggerClipboardFormFill() {
  if (!formAutoFillEnabled.value) return;
  const trimmed = input.value.trim();
  const payload = /^\/fill(?:\s|$)/i.test(trimmed)
    ? trimmed.replace(/^\/fill\b[\s:：]*/i, '').trim()
    : input.value;
  void runFormFillText(payload);
}

function fillFormFromMessage(globalIdx: number) {
  if (!formAutoFillEnabled.value || loading.value) return;
  const msg = messages.value[globalIdx];
  if (
    msg?.role !== 'assistant' ||
    msg.meta?.historyScope === 'database' ||
    isErrorMessage(msg) ||
    (msg.meta?.replyStatus && msg.meta.replyStatus !== 'complete')
  )
    return;
  const text = msg?.contentArchive ?? msg?.content ?? '';
  if (!text.trim()) {
    showFormFillFailureToast('empty');
    return;
  }
  void runFormFillText(text);
}

/* Slash commands & Empty state helpers */
function openFilePicker() {
  chatInputRef.value?.openFilePicker();
}

const slashCmd = useSlashCommands({
  input,
  t: computed(() => t.value) as unknown as Ref<I18nMessages>,
  onClear: clearMessages,
  onNewSession: startNewSession,
  onUploadFile: openFilePicker,
  onFormFill: triggerClipboardFormFill,
  formAutoFillEnabled,
});
watch(input, () => slashCmd.onInputChange());

function onSlashSelect(idx: number) {
  slashCmd.selectedIndex.value = idx;
  slashCmd.executeSelected();
}

const canFollowUp = computed(() => {
  const last = messages.value[messages.value.length - 1];
  return (
    !!last &&
    last.role === 'assistant' &&
    canContinueLastPair(messages.value, options.maxHistoryChars) &&
    last.meta?.historyScope !== 'database' &&
    !!last.content?.trim() &&
    !isErrorMessage(last) &&
    !isTransientAbortAssistantMessage(last)
  );
});

let lastStarter = '';
watch(input, (draft) => {
  if (lastStarter && !draft.startsWith(lastStarter)) lastStarter = '';
});
function applyStarterPrompt(text: string) {
  const draft = input.value;
  if (isDatabaseQuestion(draft)) return;
  const rest =
    lastStarter && (draft === lastStarter || draft.startsWith(lastStarter + '\n'))
      ? draft.slice(lastStarter.length + 1)
      : draft;
  input.value = rest ? text + '\n' + rest : text;
  lastStarter = text;
  void nextTick(() => chatInputRef.value?.focusInput());
}

function onFabClick(event: MouseEvent) {
  // Pointer gestures are handled by useFabDrag. Native keyboard/AT clicks have no click count.
  if (!event.detail && !isOpen.value) isOpen.value = true;
}

// These drafts live only in their editors. An incidental host click must not unmount them.
function hasPrivateDraft() {
  return (
    !!databaseEdit.value ||
    (knowledgeOpen.value && !!(initialKnowledge.value || knowledgePane.value?.hasWork))
  );
}

function onBackdropClick() {
  if (hasPrivateDraft()) return;
  if (isMobileViewport.value && !sessionsDrawerOpen.value && !formAutoFill.dialogOpen.value) {
    isOpen.value = false;
  }
}

function finishClosing() {
  // A host button can reopen the panel on click after document mousedown closed it.
  // Only the last, still-closed panel may release the expanded layout.
  if (isOpen.value) return;
  onPanelAfterLeave();
  if (document.activeElement === document.body) {
    fabButtonRef.value?.fabRef?.focus({ preventScroll: true });
  }
}

function onHistoryOlder() {
  const v = promptHistory.recallOlder();
  if (v != null) input.value = v;
}
function onHistoryNewer() {
  const v = promptHistory.recallNewer();
  input.value = v ?? '';
}
function onHistoryReset() {
  promptHistory.reset();
  input.value = '';
}

/* FAB Drag / Edge Dock / Panel Geometry & Outside Close */
const persistFabRef = computed(() => options.persistFabPosition !== false);
const { edgeDockStyle, setEdgeDockStyle, edgeDockStyleClass } = useEdgeDockStyle(
  options.edgeDockStyle,
);
const fab = useFabDrag(isOpen, fabHidden, persistFabRef, options.position || 'bottom-right');
const {
  fabLeft,
  fabTop,
  edgeDock,
  dockRevealed,
  fabDragging,
  fabPositionCustomized,
  edgeDockClass,
  clampFabPos,
  defaultFabCoords,
  loadFabPos,
  saveFabPos,
  dockFab,
  syncDockedFabToViewport,
  onFabPointerDown,
  FAB_SIZE,
} = fab;

const persistPanelRef = computed(() => options.persistPanelState !== false);
const panelMemory = usePanelMemory(
  persistPanelRef,
  computed(() => options.panelStateStorageKey),
);
const fitHeight = usePanelFit(panelRef);
const panelGeo = usePanelGeometry({
  contentHeight: () => (edgeDockSettingsOpen.value ? undefined : fitHeight.value),
  reviewingResults: () =>
    !knowledgeOpen.value &&
    (pageReview.expanded ||
      contextReview.value?.expanded === true ||
      messages.value[messages.value.length - 1]?.meta?.historyScope === 'database'),
  fabLeft,
  fabTop,
  fabSize: FAB_SIZE,
  isOpen,
  saveFabPos,
  markFabPositionCustomized: fab.markFabPositionCustomized,
  defaultPosition: options.position || 'bottom-right',
  keepPanelStateOnClose: () => persistPanelRef.value,
});
const {
  panelExpanded,
  panelMountedForLayout,
  panelDragging,
  panelOpenFabAlignClass,
  panelTransformOrigin,
  wrapperOffsetFromFab,
  effectivePanelWidthPx,
  effectivePanelHeightPx,
  resizeZoneDefs,
  togglePanelExpand,
  restorePanelState,
  ensurePanelInViewport,
  onPanelResizePointerDown,
  onPanelHeaderPointerDown,
  onPanelOpen,
  onPanelClose,
  onWinResizePanel,
  cleanupGeometry,
  openPanelQuadrant,
} = panelGeo;
watch(effectivePanelHeightPx, () => {
  if (isOpen.value && !panelDragging.value && !panelGeo.panelUserSize.value)
    ensurePanelInViewport();
});

const {
  showFabDuringPanelAnim,
  onPanelBeforeEnter,
  onPanelAfterEnter,
  onPanelBeforeLeave,
  onPanelAfterLeave,
} = usePanelTransitions({ panelMountedForLayout });

const effectivePositionClass = computed(() =>
  fabLeft.value !== null ? '' : `pos-${options.position || 'bottom-right'}`,
);
const themeClass = computed(() => (isDark.value ? 'ai-dark' : ''));
const fabStyle = computed(() => ({ '--ai-fab-accent': color.value }));
const fabLayoutStyle = computed(() => {
  const base = fabStyle.value;
  if (fabLeft.value !== null) {
    if (panelMountedForLayout.value) {
      return { ...base, position: 'absolute' as const, zIndex: 2 };
    }
    if (!fabDragging.value && edgeDock.value === 'right') {
      return {
        ...base,
        position: 'absolute' as const,
        right: '0',
        left: 'auto',
        top: '0',
        zIndex: 2,
      };
    }
    return { ...base, position: 'absolute' as const, left: '0', top: '0', zIndex: 2 };
  }
  const p = options.position || 'bottom-right';
  const map: Record<string, Record<string, string>> = {
    'bottom-right': { position: 'absolute', right: '0', bottom: '0', zIndex: '2' },
    'bottom-left': { position: 'absolute', left: '0', bottom: '0', zIndex: '2' },
    'top-right': { position: 'absolute', right: '0', top: '0', zIndex: '2' },
    'top-left': { position: 'absolute', left: '0', top: '0', zIndex: '2' },
  };
  return { ...base, ...(map[p] || map['bottom-right']) };
});
const isMobileViewport = ref(
  typeof window !== 'undefined' &&
    typeof window.matchMedia === 'function' &&
    window.matchMedia('(max-width: 600px)').matches,
);
const { wrapperStyle, panelStyle } = useWrapperStyles({
  color,
  themePaletteVars,
  panelMountedForLayout,
  isMobileViewport,
  effectivePanelWidthPx,
  effectivePanelHeightPx,
  fabLeft,
  fabTop,
  wrapperOffsetFromFab,
  openPanelQuadrant,
  panelTransformOrigin,
});

const panelSnapshot = ref<{ edge: 'none' | 'left' | 'right' } | null>(null);
const fabFreePosBeforePanel = ref<{ left: number; top: number } | null>(null);

watch(
  [isOpen, panelExpanded, panelGeo.panelUserSize],
  () => {
    panelMemory.save({
      open: isOpen.value,
      expanded: panelExpanded.value,
      w: panelGeo.panelUserSize.value?.w,
      h: panelGeo.panelUserSize.value?.h,
    });
  },
  { deep: true },
);

function leaveKnowledge() {
  databaseEdit.value = undefined;
  initialKnowledge.value = undefined;
  knowledgeOpen.value = false;
  knowledgeLoading.value = false;
  knowledgeEpoch.value++;
}

async function toggleKnowledge() {
  if (knowledgeOpen.value) {
    leaveKnowledge();
    void nextTick(() => chatInputRef.value?.focusInput());
  } else if (
    options.knowledge &&
    !knowledgeLoading.value &&
    !loading.value &&
    !dragActive.value &&
    !imagePreparing.value
  ) {
    const epoch = knowledgeEpoch.value;
    const previous = input.value;
    const originalFile = pendingFile.value;
    const originalImages = pendingImageDataList.value;
    const originalEditor = databaseEdit.value;
    const originalEdit = editingMsgIdx.value;
    const source = document.activeElement;
    knowledgeLoading.value = true;
    try {
      KnowledgeChat.value ??= await loadKnowledgeChat();
    } catch {
      if (isOpen.value && epoch === knowledgeEpoch.value) {
        showStatusToast(knowledgeCopy.value.openFailed, 5000);
      }
      return;
    } finally {
      if (epoch === knowledgeEpoch.value) knowledgeLoading.value = false;
    }
    if (
      !isOpen.value ||
      epoch !== knowledgeEpoch.value ||
      loading.value ||
      dragActive.value ||
      imagePreparing.value ||
      previous !== input.value ||
      originalFile !== pendingFile.value ||
      originalImages !== pendingImageDataList.value ||
      originalEditor !== databaseEdit.value ||
      originalEdit !== editingMsgIdx.value ||
      sessionsDrawerOpen.value ||
      edgeDockSettingsOpen.value ||
      formAutoFill.dialogOpen.value ||
      (source !== document.activeElement && document.activeElement !== document.body)
    )
      return;
    databaseEdit.value = undefined;
    edgeDockSettingsOpen.value = false;
    sessionsDrawerOpen.value = false;
    knowledgeOpen.value = true;
  }
}

function startCurrentSession() {
  initialKnowledge.value = undefined;
  if (knowledgeOpen.value) knowledgeEpoch.value++;
  else startNewSession();
}

watch(
  accountEpoch,
  (epoch) => {
    // Reset in place so the window stays open. Never save the old conversation as a tab.
    modelRequest++;
    modelsFetched = false;
    resetConnectionConfig();
    modelChoices.value = [];
    modelCapabilities.value = {};
    selectedChatModel.value = '';
    effortByModel.value = {};
    edgeDockSettingsOpen.value = false;
    sessionsDrawerOpen.value = false;
    closeImageLightbox();
    cancelEdit();
    pendingFile.value = null;
    clearPendingImage();
    input.value = '';
    chatSystemPrompt.value = '';
    lastStarter = '';
    statusToastText.value = '';
    promptHistory.clear();
    messages.value = [];
    sessionTitle.value = '';
    resetSearch();
    renderAllMessages.value = false;
    clearRenderCache();
    multiSessions.sessions.value = [];
    multiSessions.createSession();
    // Hosts often rotate the token and tenant together. Discover only the final identity.
    void nextTick(() => {
      if (accountEpoch.value === epoch && isOpen.value && wrapperRef.value)
        void refreshChatModels();
    });
  },
  { flush: 'sync' },
);

watch(
  [
    accountEpoch,
    () => options.knowledge?.collection,
    () => !!options.knowledge,
    multiSessions.activeSessionId,
  ],
  leaveKnowledge,
  { flush: 'sync' },
);
function closePanelOverlays() {
  edgeDockSettingsOpen.value = false;
  sessionsDrawerOpen.value = false;
  closeImageLightbox();
  // Invalidate pending clipboard and matching requests even before a preview opens.
  formAutoFill.closeDialog();
}

watch(isOpen, (open) => {
  dockRevealed.value = false;
  if (open) {
    void refreshChatModels();
    fabFreePosBeforePanel.value =
      fabLeft.value !== null && fabTop.value !== null
        ? { left: fabLeft.value, top: fabTop.value }
        : null;
    panelSnapshot.value = { edge: edgeDock.value };
    onPanelOpen(wrapperRef.value, edgeDock);
    nextTick(() => {
      if (fabLeft.value === null || fabTop.value === null) {
        const rect = wrapperRef.value?.getBoundingClientRect();
        if (rect && rect.width > 0) {
          const c = clampFabPos(rect.left, rect.top);
          fabLeft.value = c.left;
          fabTop.value = c.top;
        }
      }
      ensurePanelInViewport();
      saveFabPos(panelSnapshot.value?.edge);
      chatInputRef.value?.focusInput();
    });
  } else {
    leaveKnowledge();
    closePanelOverlays();
    onPanelClose();
    if (panelSnapshot.value) {
      const s = panelSnapshot.value;
      panelSnapshot.value = null;
      if (s.edge === 'left' || s.edge === 'right') {
        fabFreePosBeforePanel.value = null;
        dockFab(s.edge);
      } else {
        edgeDock.value = 'none';
        if (fabFreePosBeforePanel.value && !panelGeo.panelHeaderDraggedWhileOpen) {
          const c = clampFabPos(fabFreePosBeforePanel.value.left, fabFreePosBeforePanel.value.top);
          fabLeft.value = c.left;
          fabTop.value = c.top;
        }
        fabFreePosBeforePanel.value = null;
        saveFabPos();
      }
    }
  }
});

function onDocPointerDown(e: MouseEvent) {
  if (
    dockRevealed.value &&
    !isOpen.value &&
    e.button === 0 &&
    !isEventInsideAssistantUi(e, panelRef.value, wrapperRef.value)
  ) {
    dockRevealed.value = false;
  }

  if (hasPrivateDraft()) return;
  if (
    shouldClosePanelOnOutsideMousedown(e, {
      isOpen: isOpen.value,
      panelEl: panelRef.value,
      wrapperEl: wrapperRef.value,
      hasOpenModal: sessionsDrawerOpen.value || formAutoFill.dialogOpen.value,
    })
  ) {
    isOpen.value = false;
  }
}

let winResizeRaf = 0;
function onWinResize() {
  isMobileViewport.value =
    typeof window !== 'undefined' &&
    typeof window.matchMedia === 'function' &&
    window.matchMedia('(max-width: 600px)').matches;
  if (winResizeRaf) cancelAnimationFrame(winResizeRaf);
  winResizeRaf = requestAnimationFrame(() => {
    winResizeRaf = 0;
    if (!fabPositionCustomized.value && edgeDock.value === 'none') {
      const nextDefault = defaultFabCoords();
      fabLeft.value = nextDefault.left;
      fabTop.value = nextDefault.top;
      if (fabFreePosBeforePanel.value) fabFreePosBeforePanel.value = nextDefault;
    }
    if (fabLeft.value === null || fabTop.value === null) return;
    syncDockedFabToViewport();
    saveFabPos();
    if (isOpen.value) onWinResizePanel();
  });
}

const { trapFocus, onEscKeydown, onGlobalShortcut } = useAssistantKeyboard({
  options,
  panelRef,
  wrapperRef,
  isOpen,
  panelExpanded,
  fabHidden,
  sessionsDrawerOpen,
  edgeDockSettingsOpen,
  formAutoFillDialogOpen: formAutoFill.dialogOpen,
  onCloseFormAutoFillDialog: () => formAutoFill.closeDialog(),
  closeContextPreview: () =>
    pagePicker.value?.closePreview() || contextReview.value?.closePreview() || false,
  clearMessages: () => (knowledgeOpen.value ? startCurrentSession() : clearMessages()),
  startNewSession: startCurrentSession,
});

onMounted(() => {
  loadFabPos();
  const panelMem = panelMemory.load();
  if (panelMem) {
    restorePanelState({ expanded: panelMem.expanded, w: panelMem.w, h: panelMem.h });
    if (panelMem.open) isOpen.value = true;
  }
  void nextTick(() => {
    const el = bodyRef.value;
    if (el) {
      virtualScrollTop.value = el.scrollTop;
      virtualViewportHeight.value = el.clientHeight;
    }
  });
  window.addEventListener('resize', onWinResize);
  window.addEventListener('pagehide', onPageHide);
  // A child editor or a host shortcut gets the first chance to consume a key.
  window.addEventListener('keydown', onGlobalShortcut);
  document.addEventListener('mousedown', onDocPointerDown, true);
});

onUnmounted(() => {
  knowledgeEpoch.value++;
  modelRequest++;
  if (statusToastTimer != null) clearTimeout(statusToastTimer);
  if (streamingTickHandle != null) clearInterval(streamingTickHandle);
  if (winResizeRaf) cancelAnimationFrame(winResizeRaf);
  if (scrollCoalesceRaf) cancelAnimationFrame(scrollCoalesceRaf);
  pendingTimers.forEach(clearTimeout);
  pendingTimers.length = 0;
  streamAbortController?.abort();
  streamAbortController = null;
  cleanupGeometry();
  window.removeEventListener('resize', onWinResize);
  window.removeEventListener('pagehide', onPageHide);
  window.removeEventListener('keydown', onGlobalShortcut);
  document.removeEventListener('mousedown', onDocPointerDown, true);
});

function canPrepareDraft(text: string, allowKnowledge = false): boolean {
  if (
    !validDraft(text, options.maxUserMessageChars) ||
    knowledgeLoading.value ||
    dragActive.value ||
    imagePreparing.value ||
    !isOpen.value ||
    input.value ||
    mode.value !== 'chat' ||
    loading.value ||
    pendingFile.value ||
    pendingImageDataList.value.length ||
    (!allowKnowledge && knowledgeOpen.value) ||
    databaseEdit.value ||
    editingMsgIdx.value !== null ||
    sessionsDrawerOpen.value ||
    edgeDockSettingsOpen.value ||
    formAutoFill.dialogOpen.value
  )
    return false;
  return true;
}

function prepareDraft(text: string): boolean {
  if (!canPrepareDraft(text)) return false;
  input.value = text;
  void nextTick(() => chatInputRef.value?.focusInput());
  return true;
}

async function prepareKnowledgeDraft(
  text: string,
  source: KnowledgeDraftDocument,
  active: () => boolean,
  component?: KnowledgeComponent,
) {
  const available = () =>
    active() && validKnowledgeDraft(text, source, options.knowledge) && canPrepareDraft(text, true);
  if (!available()) return false;
  if (knowledgeOpen.value) return knowledgePane.value?.offer(text, source) ?? false;
  const epoch = knowledgeEpoch.value;
  KnowledgeChat.value ??= component ?? (await loadKnowledgeChat());
  if (!available() || knowledgeOpen.value || epoch !== knowledgeEpoch.value) return false;
  initialKnowledge.value = { text, source };
  knowledgeOpen.value = true;
  return true;
}

defineExpose({
  isOpen,
  messages,
  clearMessages,
  prepareDraft,
  prepareKnowledgeDraft,
  accountEpoch,
});
</script>

<style src="./styles/00-enterprise-tokens.css"></style>
<style src="./styles/01-shell.css"></style>
<style src="./styles/02-header-messages.css"></style>
<style src="./styles/03-input-popups.css"></style>
<style src="./styles/04-features.css"></style>
<style src="./styles/05-overlays-resize.css"></style>
<style src="./styles/08-late-additions.css"></style>
<style src="./styles/09-modern-overhaul.css"></style>
<style src="./styles/11-refinement-and-performance.css"></style>
<style src="./styles/13-containment.css"></style>
<style src="./styles/99-enterprise-overhaul.css"></style>
<style src="./styles/100-fluid.css"></style>
<style src="./styles/101-knowledge.css"></style>
<style src="./styles/103-knowledge-picker.css"></style>
<style src="./styles/102-database.css"></style>
