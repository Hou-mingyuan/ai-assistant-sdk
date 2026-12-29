<template>
  <div
    ref="dialog"
    class="ai-settings-backdrop ai-dock-settings-backdrop"
    :class="{ 'ai-dark': isDark }"
    role="dialog"
    aria-modal="true"
    tabindex="-1"
    :aria-label="headingText"
    @keydown.tab="trapTab"
    @keydown.esc="onSettingsEsc"
    @click.self="emit('close')"
  >
    <div class="ai-settings-sheet ai-dock-settings-sheet" @click.stop>
      <div class="ai-settings-head">
        <div class="ai-settings-title-wrap">
          <AssistantIcon name="sliders-horizontal" :size="15" />
          <span class="ai-settings-title">{{ headingText }}</span>
        </div>
        <div class="ai-settings-tabs">
          <button
            type="button"
            class="ai-settings-tab"
            :class="{ active: activeTab === 'dock' }"
            :aria-pressed="activeTab === 'dock' ? 'true' : 'false'"
            @click="activeTab = 'dock'"
          >
            {{ appearanceTabLabel }}
          </button>
          <button
            type="button"
            class="ai-settings-tab"
            :class="{ active: activeTab === 'connection' }"
            :aria-pressed="activeTab === 'connection' ? 'true' : 'false'"
            @click="activeTab = 'connection'"
          >
            {{ modelTabLabel }}
          </button>
        </div>
        <div ref="moreMenuRef" class="ai-settings-more-wrap" @keydown.esc="dismissMoreMenu">
          <button
            ref="moreButtonRef"
            type="button"
            class="ai-settings-more"
            :class="{ 'is-active': moreOpen }"
            :title="moreActionsLabel"
            :aria-label="moreActionsLabel"
            :aria-expanded="moreOpen ? 'true' : 'false'"
            aria-haspopup="menu"
            @click="moreOpen = !moreOpen"
          >
            <AssistantIcon name="ellipsis-vertical" :size="16" />
          </button>
          <div
            v-if="moreOpen"
            class="ai-settings-more-menu"
            role="menu"
            :aria-label="moreActionsLabel"
          >
            <button
              type="button"
              role="menuitem"
              class="ai-settings-model-config"
              @click="onMoreAction('open-model-config')"
            >
              <AssistantIcon name="sliders-horizontal" :size="14" />
              <span>{{ isZh ? '模型配置' : 'Model configuration' }}</span>
            </button>
            <button type="button" role="menuitem" @click="onMoreAction('toggle-theme')">
              <AssistantIcon :name="isDark ? 'sun' : 'moon'" :size="14" />
              <span>{{ isDark ? t.themeToggleToLight : t.themeToggleToDark }}</span>
            </button>
            <button
              v-if="hasMessages && !loading"
              type="button"
              role="menuitem"
              class="ai-settings-clear"
              @click="onMoreAction('clear-messages')"
            >
              <AssistantIcon name="trash-2" :size="14" />
              <span>{{ t.clear }}</span>
            </button>
          </div>
        </div>
        <button
          type="button"
          class="ai-settings-close"
          :aria-label="t.closePanel"
          @click="emit('close')"
        >
          <AssistantIcon name="x" :size="15" />
        </button>
      </div>

      <!-- Model configuration is opened from More actions. -->
      <div v-if="activeTab === 'connection'" class="ai-conn-section">
        <DirectProviderPanel
          v-model:providers="draft.providers"
          v-model:active-provider-id="draft.activeProviderId"
          v-model:proxy-via-backend="draft.directProxyViaBackend"
          v-model:backend-base-url="draft.backendBaseUrl"
          v-model:backend-token="draft.backendToken"
          :host-base-url="hostBaseUrl"
          :host-access-token="hostAccessToken"
          :is-dark="isDark"
          :is-zh="isZh"
          @status="onProviderStatus"
        />

        <div
          v-if="statusNotice"
          class="ai-conn-status"
          :class="statusOk ? 'is-ok' : 'is-err'"
          role="status"
          aria-live="polite"
        >
          <AssistantIcon
            :name="statusOk ? 'check' : 'triangle-alert'"
            :size="14"
            class="ai-conn-status-icon"
          />
          <span class="ai-conn-status-text">{{ statusNotice }}</span>
        </div>

        <div class="ai-conn-actions">
          <button type="button" class="ai-conn-btn-secondary" @click="onResetConnection">
            <AssistantIcon name="rotate-ccw" :size="13" />
            <span>{{ isZh ? '恢复默认' : 'Reset' }}</span>
          </button>
          <button type="button" class="ai-conn-btn-primary" @click="onSaveConnection">
            <AssistantIcon name="check" :size="13" />
            <span>{{ isZh ? '保存并应用' : 'Save & Apply' }}</span>
          </button>
        </div>
      </div>

      <!-- Default settings view: theme and edge-dock appearance. -->
      <div v-else class="ai-appearance-section">
        <div class="ai-theme-card" :class="{ 'is-dark': isDark }">
          <div class="ai-theme-card-head">
            <span class="ai-theme-card-title">{{ isZh ? '主题配色' : 'Theme Color' }}</span>
            <span class="ai-theme-card-hint">{{
              isZh ? '实时生效 · 同步工具栏/发送按钮/气泡' : 'Live across buttons, orbs & bubbles'
            }}</span>
          </div>
          <ColorThemeSwitcher
            :model-value="themePalette ?? 'sky'"
            @update:model-value="emit('update:themePalette', $event as ThemePresetId)"
          />
        </div>

        <EdgeDockSettingsTab
          :model-value="modelValue"
          :dock-heading-text="dockHeadingText"
          :is-dark="isDark"
          :is-zh="isZh"
          @update:model-value="emit('update:modelValue', $event)"
        />
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue';
import AssistantIcon from './AssistantIcon.vue';
import ColorThemeSwitcher from './ColorThemeSwitcher.vue';
import DirectProviderPanel from './DirectProviderPanel.vue';
import EdgeDockSettingsTab from './EdgeDockSettingsTab.vue';
import { useDialogFocus } from '../composables/useDialogFocus';
import type { EdgeDockStyle } from '../composables/useEdgeDockStyle';
import type { ConnectionConfig } from '../composables/useConnectionConfig';
import type { ThemePresetId } from '../composables/useThemePalette';
import type { I18nMessages } from '../utils/i18n/types';

function cloneConfig(src: ConnectionConfig): ConnectionConfig {
  return {
    ...src,
    providers: src.providers.map((p) => ({ ...p, models: [...p.models] })),
  };
}

const props = defineProps<{
  modelValue: EdgeDockStyle;
  themePalette?: ThemePresetId;
  connectionConfig: ConnectionConfig;
  hostBaseUrl?: string;
  hostAccessToken?: string;
  isDark: boolean;
  isZh: boolean;
  hasMessages?: boolean;
  loading?: boolean;
  t: I18nMessages;
}>();

const emit = defineEmits<{
  'update:modelValue': [value: EdgeDockStyle];
  'update:themePalette': [value: ThemePresetId];
  'save-connection': [config: ConnectionConfig];
  'reset-connection': [];
  'toggle-theme': [];
  'clear-messages': [];
  close: [];
}>();

const activeTab = ref<'connection' | 'dock'>('dock');
const moreOpen = ref(false);
const moreMenuRef = ref<HTMLElement | null>(null);
const moreButtonRef = ref<HTMLButtonElement | null>(null);
const { dialog, trapTab } = useDialogFocus();
const appearanceTabLabel = computed(
  () => props.t.appearanceSettingsTab || (props.isZh ? '外观与隐藏' : 'Appearance'),
);
const modelTabLabel = computed(
  () => props.t.modelSettingsTab || (props.isZh ? '模型配置' : 'Models'),
);
const moreActionsLabel = computed(() => (props.isZh ? '更多操作' : 'More actions'));
const draft = reactive<ConnectionConfig>(cloneConfig(props.connectionConfig));
const statusNotice = ref('');
const statusOk = ref(true);

watch(
  () => props.connectionConfig,
  (next) => {
    const cloned = cloneConfig(next);
    draft.mode = cloned.mode;
    draft.backendBaseUrl = cloned.backendBaseUrl;
    draft.backendToken = cloned.backendToken;
    draft.directProxyViaBackend = cloned.directProxyViaBackend;
    draft.activeProviderId = cloned.activeProviderId;
    draft.providers = cloned.providers;
    draft.directBaseUrl = cloned.directBaseUrl;
    draft.directApiKey = cloned.directApiKey;
    draft.directModel = cloned.directModel;
  },
  { deep: true },
);

const headingText = computed(() =>
  activeTab.value === 'connection'
    ? props.isZh
      ? '模型配置'
      : 'Model configuration'
    : props.t.assistantSettingsTitle || (props.isZh ? '小助手设置' : 'Settings'),
);
const dockHeadingText = computed(
  () =>
    props.t.edgeDockSettingsTitle || (props.isZh ? '悬浮球侧边隐藏样式' : 'Edge-Dock Orb Style'),
);

function dismissMoreMenu(event: KeyboardEvent) {
  if (!moreOpen.value || event.isComposing || event.keyCode === 229) return;
  event.stopPropagation();
  event.preventDefault();
  closeMoreMenu();
}

function onSettingsEsc(event: KeyboardEvent) {
  if (event.defaultPrevented || event.isComposing || event.keyCode === 229) return;
  event.preventDefault();
  event.stopPropagation();
  emit('close');
}

function closeMoreMenu() {
  moreOpen.value = false;
  moreButtonRef.value?.focus();
}

function onMoreAction(action: 'open-model-config' | 'toggle-theme' | 'clear-messages') {
  closeMoreMenu();
  if (action === 'open-model-config') activeTab.value = 'connection';
  else if (action === 'toggle-theme') emit('toggle-theme');
  else emit('clear-messages');
}

function onOutsidePointerDown(event: PointerEvent) {
  if (
    moreOpen.value &&
    event.target instanceof Node &&
    !moreMenuRef.value?.contains(event.target)
  ) {
    moreOpen.value = false;
  }
}

onMounted(() => document.addEventListener('pointerdown', onOutsidePointerDown));
onBeforeUnmount(() => document.removeEventListener('pointerdown', onOutsidePointerDown));

function onProviderStatus(payload: { ok: boolean; text: string }) {
  statusOk.value = payload.ok;
  statusNotice.value = payload.text;
}

function onSaveConnection() {
  const active = draft.providers.find((p) => p.id === draft.activeProviderId) ?? draft.providers[0];
  if (!active || !active.baseUrl.trim()) {
    statusOk.value = false;
    statusNotice.value = props.isZh ? '请填写当前供应商的 Base URL' : 'Base URL is required';
    return;
  }
  const chosenModel = active.activeModel.trim() || active.models[0]?.trim() || '';
  if (!chosenModel) {
    statusOk.value = false;
    statusNotice.value = props.isZh ? '请获取或手动添加至少一个模型' : 'Add at least one model';
    return;
  }
  active.activeModel = chosenModel;
  if (!active.models.includes(chosenModel)) {
    active.models.unshift(chosenModel);
  }
  draft.mode = 'direct';
  draft.activeProviderId = active.id;
  draft.directBaseUrl = active.baseUrl;
  draft.directApiKey = active.apiKey;
  draft.directModel = chosenModel;
  emit('save-connection', cloneConfig(draft));
  statusOk.value = true;
  statusNotice.value = props.isZh ? '已保存并应用模型配置' : 'Settings saved';
}

function onResetConnection() {
  emit('reset-connection');
  statusOk.value = true;
  statusNotice.value = props.isZh ? '已恢复默认配置' : 'Reset to default';
}
</script>

<style scoped>
.ai-panel > .ai-settings-backdrop,
.ai-settings-backdrop {
  position: absolute;
  inset: 0;
  z-index: 55;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  border-radius: inherit;
  background: rgba(15, 23, 42, 0.22);
  backdrop-filter: blur(4px);
}
.ai-settings-sheet {
  flex: 1 1 auto;
  min-height: 0;
  height: 100%;
  max-height: 100%;
  overflow-y: auto;
  padding: 10px 12px 12px;
  background: var(--ai-color-bg-elevated, #ffffff);
  color: var(--ai-color-text-primary, #171717);
  display: flex;
  flex-direction: column;
  gap: 9px;
  box-sizing: border-box;
  transform-origin: top right;
  animation: ai-settings-sheet-pop 150ms cubic-bezier(0.23, 1, 0.32, 1) both;
}
@keyframes ai-settings-sheet-pop {
  from {
    opacity: 0;
    transform: translateY(-4px) scale(0.97);
  }
  to {
    opacity: 1;
    transform: translateY(0) scale(1);
  }
}
.ai-settings-backdrop.ai-dark .ai-settings-sheet {
  background: #141923;
  color: #f1f5f9;
}
.ai-settings-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  flex-shrink: 0;
  padding-bottom: 8px;
  border-bottom: 1px solid rgba(15, 23, 42, 0.08);
}
.ai-settings-backdrop.ai-dark .ai-settings-head {
  border-bottom-color: rgba(148, 163, 184, 0.16);
}
.ai-settings-title-wrap {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  font-weight: 600;
  white-space: nowrap;
}
.ai-settings-tabs {
  display: inline-flex;
  padding: 2px;
  border-radius: 8px;
  background: rgba(15, 23, 42, 0.06);
  gap: 2px;
  margin-left: auto;
  white-space: nowrap;
}
.ai-settings-backdrop.ai-dark .ai-settings-tabs {
  background: rgba(148, 163, 184, 0.14);
}
.ai-settings-tab {
  border: 0;
  background: transparent;
  color: #475569;
  font-size: 11.5px;
  font-weight: 600;
  padding: 4px 10px;
  border-radius: 6px;
  cursor: pointer;
  transition:
    background-color 140ms ease-out,
    color 140ms ease-out,
    box-shadow 140ms ease-out,
    transform 120ms cubic-bezier(0.23, 1, 0.32, 1);
}
.ai-settings-backdrop.ai-dark .ai-settings-tab {
  color: #cbd5e1;
}
.ai-settings-tab:hover:not(.active) {
  color: #0f172a;
}
.ai-settings-backdrop.ai-dark .ai-settings-tab:hover:not(.active) {
  color: #f8fafc;
}
.ai-settings-tab:active {
  transform: scale(0.97);
}
.ai-settings-tab:focus-visible {
  outline: 2px solid var(--ai-theme-via, #2457d6);
  outline-offset: 2px;
}
.ai-settings-backdrop.ai-dark .ai-settings-tab:focus-visible {
  outline-color: var(--ai-theme-mark-dark, #8fb4ff);
}
.ai-settings-tab.active {
  background: #ffffff;
  color: var(--ai-theme-mark, #0f172a);
  box-shadow: 0 1px 3px rgba(15, 23, 42, 0.1);
}
.ai-settings-backdrop.ai-dark .ai-settings-tab.active {
  background: #1e293b;
  color: var(--ai-theme-mark-dark, #f8fafc);
}
.ai-settings-more-wrap {
  position: relative;
  display: inline-flex;
  flex: 0 0 auto;
}
.ai-settings-close,
.ai-settings-more {
  width: 26px;
  height: 26px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: #475569;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: 0 0 auto;
  transition:
    color 140ms ease-out,
    background-color 140ms ease-out,
    transform 120ms cubic-bezier(0.23, 1, 0.32, 1);
}
.ai-settings-backdrop.ai-dark .ai-settings-close,
.ai-settings-backdrop.ai-dark .ai-settings-more {
  color: #cbd5e1;
}
.ai-settings-close:hover,
.ai-settings-more:hover,
.ai-settings-more.is-active {
  color: #0f172a;
  background: rgba(15, 23, 42, 0.08);
}
.ai-settings-backdrop.ai-dark .ai-settings-close:hover,
.ai-settings-backdrop.ai-dark .ai-settings-more:hover,
.ai-settings-backdrop.ai-dark .ai-settings-more.is-active {
  color: #f8fafc;
  background: rgba(148, 163, 184, 0.18);
}
.ai-settings-close:active,
.ai-settings-more:active {
  transform: scale(0.97);
}
.ai-settings-close:focus-visible,
.ai-settings-more:focus-visible,
.ai-settings-more-menu button:focus-visible {
  outline: 2px solid var(--ai-theme-via, #2457d6);
  outline-offset: 2px;
}
.ai-settings-backdrop.ai-dark .ai-settings-close:focus-visible,
.ai-settings-backdrop.ai-dark .ai-settings-more:focus-visible,
.ai-settings-backdrop.ai-dark .ai-settings-more-menu button:focus-visible {
  outline-color: var(--ai-theme-mark-dark, #8fb4ff);
}
.ai-settings-more-menu {
  position: absolute;
  top: calc(100% + 6px);
  right: 0;
  z-index: 1;
  min-width: 152px;
  padding: 4px;
  border: 1px solid var(--ai-color-border-strong, rgba(15, 23, 42, 0.14));
  border-radius: 10px;
  background: var(--ai-color-bg-elevated, #ffffff);
  box-shadow: var(--ai-shadow-md, 0 8px 24px rgba(15, 23, 42, 0.16));
  display: flex;
  flex-direction: column;
  gap: 2px;
  transform-origin: top right;
  animation: ai-settings-menu-pop 140ms cubic-bezier(0.23, 1, 0.32, 1) both;
}
@keyframes ai-settings-menu-pop {
  from {
    opacity: 0;
    transform: translateY(-4px) scale(0.96);
  }
  to {
    opacity: 1;
    transform: translateY(0) scale(1);
  }
}
.ai-settings-more-menu button {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  min-height: 32px;
  padding: 6px 9px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: inherit;
  font-size: 12px;
  font-weight: 500;
  text-align: left;
  white-space: nowrap;
  cursor: pointer;
  transition:
    background-color 130ms ease-out,
    transform 120ms cubic-bezier(0.23, 1, 0.32, 1);
}
.ai-settings-more-menu button:hover {
  background: rgba(15, 23, 42, 0.06);
}
.ai-settings-backdrop.ai-dark .ai-settings-more-menu button:hover {
  background: rgba(148, 163, 184, 0.16);
}
.ai-settings-more-menu button:active {
  transform: scale(0.98);
}
.ai-settings-more-menu .ai-settings-clear {
  margin-top: 2px;
  padding-top: 7px;
  border-top: 1px solid rgba(15, 23, 42, 0.08);
  border-radius: 0 0 6px 6px;
  color: #b91c1c;
}
.ai-settings-backdrop.ai-dark .ai-settings-more-menu {
  background: #141923;
  border-color: rgba(148, 163, 184, 0.24);
}
.ai-settings-backdrop.ai-dark .ai-settings-clear {
  border-top-color: rgba(148, 163, 184, 0.16);
  color: #fca5a5;
}
.ai-appearance-section {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.ai-theme-card {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 10px 12px;
  border-radius: 12px;
  border: 1px solid rgba(15, 23, 42, 0.1);
  background: rgba(248, 250, 252, 0.85);
}
.ai-theme-card.is-dark {
  border-color: rgba(148, 163, 184, 0.2);
  background: rgba(30, 41, 59, 0.52);
}
.ai-theme-card-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}
.ai-theme-card-title {
  font-size: 12px;
  font-weight: 600;
}
.ai-theme-card-hint {
  font-size: 11px;
  color: #475569;
}
.ai-theme-card.is-dark .ai-theme-card-hint {
  color: #cbd5e1;
}
.ai-theme-card :deep(.ai-theme-switcher) {
  display: grid;
  grid-template-columns: repeat(5, minmax(0, 1fr));
  width: 100%;
}
.ai-theme-card :deep(.ai-theme-swatch) {
  min-width: 0;
  width: 100%;
}
.ai-conn-section {
  display: flex;
  flex-direction: column;
  gap: 10px;
  flex: 1 1 auto;
}
.ai-conn-status {
  display: flex;
  align-items: flex-start;
  gap: 7px;
  font-size: 11.5px;
  line-height: 1.45;
  padding: 8px 10px;
  border-radius: 8px;
  border: 1px solid transparent;
  font-variant-numeric: tabular-nums;
}
.ai-conn-status-icon {
  flex-shrink: 0;
  margin-top: 1px;
}
.ai-conn-status-text {
  min-width: 0;
}
.ai-conn-status.is-ok {
  background: #ecfdf5;
  border-color: #a7f3d0;
  color: #065f46;
}
.ai-settings-backdrop.ai-dark .ai-conn-status.is-ok {
  background: rgba(16, 185, 129, 0.14);
  border-color: rgba(52, 211, 153, 0.32);
  color: #6ee7b7;
}
.ai-conn-status.is-err {
  background: #fef2f2;
  border-color: #fecaca;
  color: #b91c1c;
}
.ai-settings-backdrop.ai-dark .ai-conn-status.is-err {
  background: rgba(239, 68, 68, 0.15);
  border-color: rgba(248, 113, 113, 0.34);
  color: #fca5a5;
}
.ai-conn-actions {
  margin-top: auto;
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
  padding-top: 10px;
  border-top: 1px solid rgba(15, 23, 42, 0.08);
}
.ai-settings-backdrop.ai-dark .ai-conn-actions {
  border-top-color: rgba(148, 163, 184, 0.16);
}
.ai-conn-btn-secondary,
.ai-conn-btn-primary {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 5px;
  height: 32px;
  padding: 0 12px;
  border-radius: 8px;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
  transition:
    transform 120ms cubic-bezier(0.23, 1, 0.32, 1),
    background-color 140ms ease-out,
    border-color 140ms ease-out,
    filter 140ms ease-out;
}
.ai-conn-btn-secondary:active,
.ai-conn-btn-primary:active {
  transform: scale(0.97);
}
.ai-conn-btn-secondary:focus-visible,
.ai-conn-btn-primary:focus-visible {
  outline: 2px solid var(--ai-theme-via, #2457d6);
  outline-offset: 2px;
}
.ai-settings-backdrop.ai-dark .ai-conn-btn-secondary:focus-visible,
.ai-settings-backdrop.ai-dark .ai-conn-btn-primary:focus-visible {
  outline-color: var(--ai-theme-mark-dark, #8fb4ff);
}
.ai-conn-btn-secondary {
  border: 1px solid rgba(15, 23, 42, 0.18);
  background: transparent;
  color: #334155;
}
.ai-conn-btn-secondary:hover {
  background: rgba(15, 23, 42, 0.05);
  color: #0f172a;
}
.ai-settings-backdrop.ai-dark .ai-conn-btn-secondary {
  border-color: rgba(148, 163, 184, 0.28);
  color: #e2e8f0;
}
.ai-settings-backdrop.ai-dark .ai-conn-btn-secondary:hover {
  background: rgba(148, 163, 184, 0.14);
  color: #f8fafc;
}
.ai-conn-btn-primary {
  border: 0;
  background: linear-gradient(135deg, var(--ai-theme-via, #2457d6), var(--ai-theme-from, #163b8c));
  color: #ffffff;
  box-shadow: inset 0 0 0 1px rgba(255, 255, 255, 0.16);
}
.ai-conn-btn-primary:hover {
  filter: brightness(1.06);
}
@media (prefers-reduced-motion: reduce) {
  .ai-settings-sheet,
  .ai-settings-more-menu {
    animation: none;
  }
  .ai-settings-tab,
  .ai-settings-close,
  .ai-settings-more,
  .ai-settings-more-menu button,
  .ai-conn-btn-secondary,
  .ai-conn-btn-primary {
    transition: none;
  }
  .ai-settings-tab:active,
  .ai-settings-close:active,
  .ai-settings-more:active,
  .ai-settings-more-menu button:active,
  .ai-conn-btn-secondary:active,
  .ai-conn-btn-primary:active {
    transform: none;
  }
}
</style>
