<template>
  <div class="ai-prov-panel" :class="{ 'is-dark': isDark }">
    <!-- Provider list + Add provider button -->
    <div class="ai-prov-bar-head">
      <span class="ai-prov-section-label">
        <span>{{ isZh ? '供应商列表' : 'Providers' }}</span>
        <span class="ai-prov-count-badge" aria-hidden="true">{{ providers.length }}</span>
      </span>
      <button
        type="button"
        class="ai-prov-add-btn"
        :class="{ active: showAddPicker }"
        :aria-expanded="showAddPicker ? 'true' : 'false'"
        @click="showAddPicker = !showAddPicker"
      >
        <AssistantIcon name="plus" :size="12" />
        <span>{{ isZh ? '添加供应商' : 'Add Provider' }}</span>
      </button>
    </div>

    <div
      class="ai-prov-list"
      role="radiogroup"
      :aria-label="isZh ? '已添加供应商' : 'Saved providers'"
    >
      <button
        v-for="(item, index) in providers"
        :key="item.id"
        :ref="(el) => setProviderRef(el, index)"
        type="button"
        role="radio"
        class="ai-prov-item"
        :class="{ active: item.id === activeProviderId }"
        :aria-checked="item.id === activeProviderId ? 'true' : 'false'"
        :tabindex="isProviderFocusable(item.id, index) ? 0 : -1"
        @click="selectProvider(item.id)"
        @keydown="onProviderKeydown($event, index)"
      >
        <span class="ai-prov-item-dot" aria-hidden="true" />
        <span class="ai-prov-item-name">{{ item.name }}</span>
        <span class="ai-prov-item-proto">{{ protocolShortLabel(item.protocol) }}</span>
      </button>
    </div>

    <!-- Preset / Custom provider picker -->
    <div v-if="showAddPicker" class="ai-prov-picker">
      <div class="ai-prov-picker-hint">
        {{
          isZh ? '选择预设供应商一键添加，或创建自定义供应商：' : 'Add a preset or custom provider:'
        }}
      </div>
      <div class="ai-prov-picker-grid">
        <button
          v-for="preset in DIRECT_MODEL_PRESETS"
          :key="preset.id"
          type="button"
          class="ai-conn-preset-pill"
          @click="addFromPreset(preset)"
        >
          {{ preset.label }}
        </button>
        <button type="button" class="ai-conn-preset-pill is-custom" @click="addCustom">
          {{ isZh ? '+ 自定义供应商' : '+ Custom' }}
        </button>
      </div>
    </div>

    <!-- Selected Provider Editor -->
    <div v-if="current" class="ai-prov-editor">
      <!-- Structured connection readiness / diagnostic strip -->
      <div class="ai-prov-diag" :class="`is-${diagTone}`" role="status" aria-live="polite">
        <AssistantIcon :name="diagIcon" :size="13" class="ai-prov-diag-icon" />
        <div class="ai-prov-diag-body">
          <span class="ai-prov-diag-badge">{{ routeModeLabel }}</span>
          <span class="ai-prov-diag-text">{{ diagSummary }}</span>
        </div>
        <button
          v-if="discoveryState === 'error' && !fetchingModels && current.baseUrl.trim()"
          type="button"
          class="ai-prov-retry-btn"
          @click="fetchModelsForCurrent"
        >
          <AssistantIcon name="rotate-ccw" :size="11" />
          <span>{{ isZh ? '重试' : 'Retry' }}</span>
        </button>
      </div>

      <!-- Group 1: Identity & Protocol -->
      <div class="ai-prov-group">
        <div class="ai-prov-name-row">
          <label class="ai-prov-name-field">
            <span class="ai-prov-field-label">{{ isZh ? '供应商名称' : 'Name' }}</span>
            <input
              :value="current.name"
              type="text"
              class="ai-conn-input"
              :placeholder="isZh ? '例如 deepseek / my-relay' : 'Provider name'"
              @input="patchCurrent({ name: ($event.target as HTMLInputElement).value })"
            />
          </label>
          <button
            v-if="providers.length > 1"
            type="button"
            class="ai-prov-delete-btn"
            :title="isZh ? '删除该供应商' : 'Delete provider'"
            :aria-label="isZh ? '删除该供应商' : 'Delete provider'"
            @click="removeCurrent"
          >
            <AssistantIcon name="trash-2" :size="13" />
          </button>
        </div>

        <div class="ai-prov-field">
          <span class="ai-prov-field-label">{{ isZh ? '接口协议（Protocol）' : 'Protocol' }}</span>
          <div
            class="ai-prov-proto-switch"
            role="radiogroup"
            :aria-label="isZh ? '接口协议' : 'Protocol'"
          >
            <button
              v-for="(proto, index) in PROTOCOL_OPTIONS"
              :key="proto.id"
              :ref="(el) => setProtoRef(el, index)"
              type="button"
              role="radio"
              class="ai-prov-proto-btn"
              :class="{ active: current.protocol === proto.id }"
              :aria-checked="current.protocol === proto.id ? 'true' : 'false'"
              :tabindex="current.protocol === proto.id ? 0 : -1"
              @click="switchProtocol(proto.id)"
              @keydown="onProtoKeydown($event, index)"
            >
              {{ isZh ? proto.labelZh : proto.labelEn }}
            </button>
          </div>
        </div>
      </div>

      <!-- Group 2: Endpoint & Credentials -->
      <div class="ai-prov-group ai-prov-group-divided">
        <label class="ai-prov-field">
          <span class="ai-prov-field-label">
            <span>Base URL</span>
            <em class="ai-prov-field-note">{{ baseUrlHint }}</em>
          </span>
          <input
            :value="current.baseUrl"
            type="text"
            class="ai-conn-input ai-conn-input-mono"
            :placeholder="baseUrlPlaceholder"
            @input="patchCurrent({ baseUrl: ($event.target as HTMLInputElement).value })"
          />
        </label>

        <label class="ai-prov-field">
          <span class="ai-prov-field-label">
            <span class="ai-prov-label-with-pill">
              <span>API Key</span>
              <span class="ai-prov-key-pill" :class="hasApiKey ? 'is-set' : 'is-empty'">
                <AssistantIcon :name="hasApiKey ? 'check' : 'circle'" :size="10" />
                <span>{{
                  hasApiKey ? (isZh ? '已填写' : 'Entered') : isZh ? '未填写' : 'Not set'
                }}</span>
              </span>
            </span>
            <em class="ai-prov-field-note">
              {{ isZh ? '仅存当前浏览器 localStorage' : 'Stored locally in browser' }}
            </em>
          </span>
          <div class="ai-conn-secret-wrap">
            <input
              :value="current.apiKey"
              :type="showKey ? 'text' : 'password'"
              class="ai-conn-input ai-conn-input-mono"
              autocomplete="off"
              :placeholder="
                isZh ? '输入供应商 API Key（如 sk-...）' : 'Enter API Key (e.g. sk-...)'
              "
              @input="patchCurrent({ apiKey: ($event.target as HTMLInputElement).value })"
            />
            <button
              type="button"
              class="ai-conn-eye-btn"
              :aria-pressed="showKey ? 'true' : 'false'"
              :aria-label="showKey ? 'Hide API key' : 'Show API key'"
              :title="
                showKey ? (isZh ? '隐藏密钥' : 'Hide API key') : isZh ? '显示密钥' : 'Show API key'
              "
              @click="showKey = !showKey"
            >
              <AssistantIcon :name="showKey ? 'eye-off' : 'eye'" :size="14" />
            </button>
          </div>
        </label>
      </div>

      <!-- Group 3: Relay -->
      <div class="ai-prov-group ai-prov-group-divided">
        <DirectRelayToggle
          :checked="isProxyChecked"
          :effective-relay-url="effectiveRelayUrl"
          :host-base-url="hostBaseUrl"
          :backend-base-url="backendBaseUrl"
          :backend-token="backendToken"
          :is-dark="isDark"
          :is-zh="isZh"
          @toggle="onToggleProxy"
          @update:backend-base-url="emit('update:backendBaseUrl', $event)"
          @update:backend-token="emit('update:backendToken', $event)"
        />
      </div>

      <!-- Group 4: Models -->
      <div class="ai-prov-models-box ai-prov-group-divided">
        <div class="ai-prov-models-head">
          <div class="ai-prov-selection">
            <strong>{{ isZh ? '模型列表' : 'Models' }}</strong>
            <span
              v-for="(model, index) in current.models"
              :key="model"
              class="ai-prov-selection-item"
            >
              <span class="ai-prov-selection-chip">
                <span class="ai-prov-selection-name" :title="model">{{ model }}</span>
                <button
                  type="button"
                  class="ai-prov-selection-remove"
                  :aria-label="isZh ? `移除 ${model}` : `Remove ${model}`"
                  @click="toggleModel(model)"
                >
                  ×
                </button>
              </span>
              <span v-if="index < current.models.length - 1" aria-hidden="true">,</span>
            </span>
            <em class="ai-prov-active-tag"
              >{{ isZh ? '已选' : 'Selected' }} {{ current.models.length }}</em
            >
          </div>
          <button
            type="button"
            class="ai-conn-mini-btn"
            :disabled="fetchingModels || !current.baseUrl.trim()"
            @click="fetchModelsForCurrent"
          >
            <AssistantIcon name="zap" :size="12" />
            <span>
              {{
                fetchingModels
                  ? isZh
                    ? '获取中...'
                    : 'Fetching...'
                  : isZh
                    ? '获取模型'
                    : 'Fetch Models'
              }}
            </span>
          </button>
        </div>

        <div class="ai-prov-manual-add">
          <input
            v-model="manualModelInput"
            type="text"
            class="ai-conn-input ai-conn-input-mono ai-prov-model-input"
            :placeholder="modelPlaceholder"
            @keydown.enter.prevent="addManualModel"
          />
          <button
            type="button"
            class="ai-prov-add-model-btn"
            :disabled="!manualModelInput.trim()"
            @click="addManualModel"
          >
            {{ isZh ? '添加' : 'Add' }}
          </button>
        </div>

        <div
          v-if="modelCatalog.length"
          class="ai-conn-chips"
          role="group"
          :aria-label="isZh ? '可选模型' : 'Available models'"
        >
          <label
            v-for="m in modelCatalog"
            :key="m"
            class="ai-conn-chip-wrap ai-conn-chip"
            :class="{ active: current.models.includes(m) }"
          >
            <input type="checkbox" :checked="current.models.includes(m)" @change="toggleModel(m)" />
            {{ m }}
          </label>
        </div>
        <p v-else class="ai-prov-empty-hint">
          {{
            isZh
              ? '点击「获取模型」自动拉取，或在上方手动输入 Model ID 添加。'
              : 'Click "Fetch Models" or enter a Model ID manually above.'
          }}
        </p>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { type ComponentPublicInstance, computed, ref, watch } from 'vue';
import AssistantIcon from './AssistantIcon.vue';
import {
  createCustomProvider,
  createProviderFromPreset,
  DIRECT_MODEL_PRESETS,
  type DirectModelPreset,
  type DirectProviderConfig,
  type ProviderProtocol,
} from '../composables/useConnectionConfig';
import {
  PROTOCOL_OPTIONS,
  protocolBaseUrlHint,
  protocolBaseUrlPlaceholder,
  protocolModelPlaceholder,
  protocolShortLabel,
} from '../composables/directProviderUi';
import DirectRelayToggle from './DirectRelayToggle.vue';
import { useProviderDiscovery } from '../composables/useProviderDiscovery';

const props = defineProps<{
  providers: DirectProviderConfig[];
  activeProviderId: string;
  proxyViaBackend?: boolean;
  backendBaseUrl?: string;
  hostBaseUrl?: string;
  backendToken?: string;
  hostAccessToken?: string;
  isDark: boolean;
  isZh: boolean;
}>();

const emit = defineEmits<{
  'update:providers': [value: DirectProviderConfig[]];
  'update:activeProviderId': [value: string];
  'update:proxyViaBackend': [value: boolean];
  'update:backendBaseUrl': [value: string];
  'update:backendToken': [value: string];
  status: [value: { ok: boolean; text: string }];
}>();

const effectiveRelayUrl = computed(
  () => (props.backendBaseUrl || '').trim() || (props.hostBaseUrl || '').trim(),
);
const effectiveRelayToken = computed(
  () => (props.backendToken || '').trim() || (props.hostAccessToken || '').trim(),
);

const isProxyChecked = computed(() => {
  if (typeof props.proxyViaBackend === 'boolean') return props.proxyViaBackend;
  return !!effectiveRelayUrl.value;
});

function onToggleProxy(checked: boolean) {
  emit('update:proxyViaBackend', checked);
}

const showAddPicker = ref(false);
const showKey = ref(false);
const manualModelInput = ref('');
const discoveryState = ref<'idle' | 'ok' | 'error'>('idle');
const discoveryText = ref('');
const providerRefs = ref<Array<HTMLButtonElement | null>>([]);
const protoRefs = ref<Array<HTMLButtonElement | null>>([]);

const current = computed(
  () => props.providers.find((p) => p.id === props.activeProviderId) ?? props.providers[0],
);
const hasApiKey = computed(() => Boolean(current.value?.apiKey?.trim()));
const modelCatalog = computed(() =>
  Array.from(
    new Set([...(current.value?.availableModels ?? []), ...(current.value?.models ?? [])]),
  ),
);

const baseUrlPlaceholder = computed(() =>
  protocolBaseUrlPlaceholder(current.value?.protocol ?? 'openai'),
);
const modelPlaceholder = computed(() =>
  protocolModelPlaceholder(current.value?.protocol ?? 'openai'),
);
const baseUrlHint = computed(() =>
  protocolBaseUrlHint(current.value?.protocol ?? 'openai', props.isZh),
);

const routeModeLabel = computed(() =>
  isProxyChecked.value ? (props.isZh ? '后端转发' : 'Relay') : props.isZh ? '浏览器直连' : 'Direct',
);

const diagTone = computed<'ok' | 'warn' | 'err' | 'busy'>(() => {
  if (fetchingModels.value) return 'busy';
  if (discoveryState.value === 'error') return 'err';
  if (discoveryState.value === 'ok' && discoveryText.value) return 'ok';
  if (!current.value) return 'warn';
  if (isProxyChecked.value && !effectiveRelayUrl.value) return 'warn';
  if (!current.value.baseUrl.trim() || !current.value.models.length) return 'warn';
  return 'ok';
});

const diagIcon = computed(() => {
  if (diagTone.value === 'busy') return 'zap';
  if (diagTone.value === 'ok') return 'check';
  return 'triangle-alert';
});

const diagSummary = computed(() => {
  if (fetchingModels.value) {
    return props.isZh ? '正在检测连接并拉取模型…' : 'Testing connection & fetching models…';
  }
  if (discoveryState.value !== 'idle' && discoveryText.value) {
    return discoveryText.value;
  }
  if (!current.value) return '';
  if (isProxyChecked.value && !effectiveRelayUrl.value) {
    return props.isZh ? '缺少后端转发地址' : 'Backend relay URL missing';
  }
  if (!current.value.baseUrl.trim()) {
    return props.isZh ? '请先填写 Base URL' : 'Enter Base URL to continue';
  }
  if (!current.value.models.length) {
    return props.isZh ? '请拉取或添加至少 1 个模型' : 'Fetch or add at least 1 model';
  }
  const count = current.value.models.length;
  return props.isZh
    ? `配置就绪 · 已选 ${count} 个模型`
    : `Ready · ${count} ${count === 1 ? 'model' : 'models'} selected`;
});

function setProviderRef(el: Element | ComponentPublicInstance | null, index: number) {
  providerRefs.value[index] = el instanceof HTMLButtonElement ? el : null;
}

function setProtoRef(el: Element | ComponentPublicInstance | null, index: number) {
  protoRefs.value[index] = el instanceof HTMLButtonElement ? el : null;
}

function isProviderFocusable(id: string, index: number): boolean {
  const activeIdx = props.providers.findIndex((p) => p.id === props.activeProviderId);
  return activeIdx >= 0 ? id === props.activeProviderId : index === 0;
}

function onProviderKeydown(event: KeyboardEvent, index: number) {
  const total = props.providers.length;
  if (total <= 1) return;
  let nextIdx: number | null = null;
  if (event.key === 'ArrowRight' || event.key === 'ArrowDown') nextIdx = (index + 1) % total;
  else if (event.key === 'ArrowLeft' || event.key === 'ArrowUp')
    nextIdx = (index - 1 + total) % total;
  else if (event.key === 'Home') nextIdx = 0;
  else if (event.key === 'End') nextIdx = total - 1;
  if (nextIdx === null) return;
  event.preventDefault();
  const next = props.providers[nextIdx];
  if (!next) return;
  selectProvider(next.id);
  providerRefs.value[nextIdx]?.focus();
}

function onProtoKeydown(event: KeyboardEvent, index: number) {
  const total = PROTOCOL_OPTIONS.length;
  let nextIdx: number | null = null;
  if (event.key === 'ArrowRight') nextIdx = (index + 1) % total;
  else if (event.key === 'ArrowLeft') nextIdx = (index - 1 + total) % total;
  else if (event.key === 'ArrowDown') nextIdx = (index + 2) % total;
  else if (event.key === 'ArrowUp') nextIdx = (index - 2 + total) % total;
  else if (event.key === 'Home') nextIdx = 0;
  else if (event.key === 'End') nextIdx = total - 1;
  if (nextIdx === null) return;
  event.preventDefault();
  const next = PROTOCOL_OPTIONS[nextIdx];
  if (!next) return;
  switchProtocol(next.id);
  protoRefs.value[nextIdx]?.focus();
}

function selectProvider(id: string) {
  emit('update:activeProviderId', id);
  showAddPicker.value = false;
  discoveryState.value = 'idle';
  discoveryText.value = '';
  emit('status', { ok: true, text: '' });
}

function patchCurrent(patch: Partial<DirectProviderConfig>) {
  if (!current.value) return;
  const nextList = props.providers.map((p) =>
    p.id === current.value!.id ? { ...p, ...patch } : p,
  );
  emit('update:providers', nextList);
}

function switchProtocol(protocol: ProviderProtocol) {
  patchCurrent({ protocol });
}

function addFromPreset(preset: DirectModelPreset) {
  const nextItem = createProviderFromPreset(preset, props.providers);
  emit('update:providers', [...props.providers, nextItem]);
  emit('update:activeProviderId', nextItem.id);
  showAddPicker.value = false;
  emit('status', {
    ok: true,
    text: props.isZh
      ? `已添加「${nextItem.name}」，请确认密钥或模型后点击「保存并应用」`
      : `Added ${nextItem.name}. Click Save & Apply to activate.`,
  });
}

function addCustom() {
  const nextItem = createCustomProvider(
    props.providers,
    props.isZh ? '自定义供应商' : 'Custom Provider',
  );
  emit('update:providers', [...props.providers, nextItem]);
  emit('update:activeProviderId', nextItem.id);
  showAddPicker.value = false;
  emit('status', {
    ok: true,
    text: props.isZh ? '已新建自定义供应商' : 'Created custom provider',
  });
}

function removeCurrent() {
  if (!current.value || props.providers.length <= 1) return;
  const remaining = props.providers.filter((p) => p.id !== current.value!.id);
  emit('update:providers', remaining);
  emit('update:activeProviderId', remaining[0].id);
  discoveryState.value = 'idle';
  discoveryText.value = '';
  emit('status', { ok: true, text: '' });
}

function addManualModel() {
  if (!current.value) return;
  const name = manualModelInput.value.trim();
  if (!name) return;
  const models = Array.from(new Set([name, ...current.value.models]));
  patchCurrent({
    models,
    availableModels: [...new Set([...modelCatalog.value, name])],
    activeModel: current.value.activeModel || name,
  });
  manualModelInput.value = '';
}

function toggleModel(modelId: string) {
  if (!current.value) return;
  const { models, activeModel } = current.value;
  const selected = models.includes(modelId)
    ? models.filter((m) => m !== modelId)
    : [...models, modelId];
  patchCurrent({
    models: selected,
    availableModels: modelCatalog.value,
    activeModel: selected.includes(activeModel) ? activeModel : selected[0] || '',
  });
}

function onDiscoveryStatus(ok: boolean, text: string) {
  discoveryText.value = text;
  discoveryState.value = !text ? 'idle' : ok ? 'ok' : 'error';
  emit('status', { ok, text });
}

const { fetchingModels, fetchModelsForCurrent } = useProviderDiscovery(
  current,
  isProxyChecked,
  effectiveRelayUrl,
  effectiveRelayToken,
  () => props.isZh,
  patchCurrent,
  onDiscoveryStatus,
);

watch(
  [
    () => current.value?.id,
    () => current.value?.baseUrl,
    () => current.value?.protocol,
    () => current.value?.apiKey,
    isProxyChecked,
    effectiveRelayUrl,
  ],
  ([nextId], [prevId]) => {
    if (nextId !== prevId) {
      showKey.value = false;
      manualModelInput.value = '';
    }
    discoveryState.value = 'idle';
    discoveryText.value = '';
  },
);
</script>
