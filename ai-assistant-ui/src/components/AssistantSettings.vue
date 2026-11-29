<template>
  <div
    class="ai-settings-backdrop ai-dock-settings-backdrop"
    :class="{ 'ai-dark': isDark }"
    role="dialog"
    aria-modal="false"
    :aria-label="headingText"
    @click.self="emit('close')"
  >
    <div class="ai-settings-sheet ai-dock-settings-sheet" @click.stop>
      <div class="ai-settings-head">
        <div class="ai-settings-title-wrap">
          <AssistantIcon name="sliders-horizontal" :size="15" />
          <span class="ai-settings-title">{{ headingText }}</span>
        </div>
        <div class="ai-settings-tabs" role="tablist">
          <button
            type="button"
            role="tab"
            class="ai-settings-tab"
            :class="{ active: activeTab === 'connection' }"
            :aria-selected="activeTab === 'connection' ? 'true' : 'false'"
            @click="activeTab = 'connection'"
          >
            {{ isZh ? '模型配置' : 'Model' }}
          </button>
          <button
            type="button"
            role="tab"
            class="ai-settings-tab"
            :class="{ active: activeTab === 'dock' }"
            :aria-selected="activeTab === 'dock' ? 'true' : 'false'"
            @click="activeTab = 'dock'"
          >
            {{ isZh ? '外观与贴边' : 'Appearance' }}
          </button>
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

      <!-- Tab 1: Unified Multi-Provider Model & Optional Relay Settings -->
      <div v-if="activeTab === 'connection'" class="ai-conn-section">
        <DirectProviderPanel
          v-model:providers="draft.providers"
          v-model:active-provider-id="draft.activeProviderId"
          v-model:proxy-via-backend="draft.directProxyViaBackend"
          v-model:backend-base-url="draft.backendBaseUrl"
          v-model:backend-token="draft.backendToken"
          :backend-supports-client-upstream="backendSupportsClientUpstream"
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
          {{ statusNotice }}
        </div>

        <div class="ai-conn-actions">
          <button type="button" class="ai-conn-btn-secondary" @click="onResetConnection">
            {{ isZh ? '恢复默认' : 'Reset' }}
          </button>
          <button type="button" class="ai-conn-btn-primary" @click="onSaveConnection">
            {{ isZh ? '保存并应用' : 'Save & Apply' }}
          </button>
        </div>
      </div>

      <!-- Tab 2: Theme Color & 6 Edge-Dock Orb Styles -->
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
import { computed, reactive, ref, watch } from 'vue';
import AssistantIcon from './AssistantIcon.vue';
import ColorThemeSwitcher from './ColorThemeSwitcher.vue';
import DirectProviderPanel from './DirectProviderPanel.vue';
import EdgeDockSettingsTab from './EdgeDockSettingsTab.vue';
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
  backendSupportsClientUpstream?: boolean;
  isDark: boolean;
  isZh: boolean;
  t: I18nMessages;
}>();

const emit = defineEmits<{
  'update:modelValue': [value: EdgeDockStyle];
  'update:themePalette': [value: ThemePresetId];
  'save-connection': [config: ConnectionConfig];
  'reset-connection': [];
  close: [];
}>();

const activeTab = ref<'connection' | 'dock'>('connection');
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

const headingText = computed(
  () => props.t.assistantSettingsTitle || (props.isZh ? '小助手设置' : 'Settings'),
);
const dockHeadingText = computed(
  () =>
    props.t.edgeDockSettingsTitle || (props.isZh ? '悬浮球侧边隐藏样式' : 'Edge-Dock Orb Style'),
);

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
  background: rgba(148, 163, 184, 0.14);
  gap: 2px;
}
.ai-settings-tab {
  border: 0;
  background: transparent;
  color: inherit;
  opacity: 0.72;
  font-size: 11.5px;
  font-weight: 600;
  padding: 4px 10px;
  border-radius: 6px;
  cursor: pointer;
  transition: all 0.15s ease;
}
.ai-settings-tab.active {
  opacity: 1;
  background: #ffffff;
  color: var(--ai-theme-mark, #2457d6);
  box-shadow: 0 1px 3px rgba(15, 23, 42, 0.1);
}
.ai-settings-backdrop.ai-dark .ai-settings-tab.active {
  background: #1e293b;
  color: var(--ai-theme-mark-dark, #8fb4ff);
}
.ai-settings-close {
  width: 26px;
  height: 26px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: inherit;
  opacity: 0.7;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}
.ai-settings-close:hover {
  opacity: 1;
  background: rgba(148, 163, 184, 0.16);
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
  padding: 9px 10px 24px;
  border-radius: 10px;
  border: 1px solid rgba(148, 163, 184, 0.22);
  background: rgba(148, 163, 184, 0.05);
}
.ai-theme-card.is-dark {
  border-color: rgba(148, 163, 184, 0.2);
  background: rgba(30, 41, 59, 0.55);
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
  font-size: 10.5px;
  color: var(--ai-color-text-tertiary, #64748b);
}
.ai-theme-card.is-dark .ai-theme-card-hint {
  color: #94a3b8;
}
.ai-theme-card :deep(.ai-theme-switcher) {
  gap: 12px;
}
.ai-theme-card.is-dark :deep(.ai-theme-swatch-label) {
  color: #cbd5e1;
}
.ai-conn-section {
  display: flex;
  flex-direction: column;
  gap: 9px;
  flex: 1 1 auto;
}
.ai-conn-status {
  font-size: 11.5px;
  padding: 6px 9px;
  border-radius: 8px;
}
.ai-conn-status.is-ok {
  background: rgba(16, 185, 129, 0.12);
  color: #059669;
}
.ai-settings-backdrop.ai-dark .ai-conn-status.is-ok {
  color: #34d399;
}
.ai-conn-status.is-err {
  background: rgba(239, 68, 68, 0.12);
  color: #dc2626;
}
.ai-settings-backdrop.ai-dark .ai-conn-status.is-err {
  color: #f87171;
}
.ai-conn-actions {
  margin-top: auto;
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
  padding-top: 4px;
}
.ai-conn-btn-secondary,
.ai-conn-btn-primary {
  height: 31px;
  padding: 0 12px;
  border-radius: 8px;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}
.ai-conn-btn-secondary {
  border: 1px solid rgba(148, 163, 184, 0.34);
  background: transparent;
  color: inherit;
}
.ai-conn-btn-primary {
  border: 0;
  background: linear-gradient(135deg, var(--ai-theme-via, #2457d6), var(--ai-theme-from, #163b8c));
  color: #ffffff;
}
</style>
