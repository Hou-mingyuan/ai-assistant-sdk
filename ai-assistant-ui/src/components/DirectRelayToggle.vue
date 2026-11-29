<template>
  <div class="ai-prov-relay-box" :class="{ 'is-dark': isDark }">
    <label class="ai-prov-relay-toggle">
      <input
        type="checkbox"
        :checked="checked"
        @change="emit('toggle', ($event.target as HTMLInputElement).checked)"
      />
      <span class="ai-prov-relay-title">
        {{ isZh ? '通过 Spring Boot 后端安全转发' : 'Relay via backend server' }}
      </span>
    </label>
    <p class="ai-prov-relay-hint">
      <template v-if="checked && effectiveRelayUrl">
        {{
          isZh
            ? `经由 ${effectiveRelayUrl} 代理转发，支持 PDF/Word/Excel 且无 CORS 跨域；Key 仅按次透传，不落盘`
            : `Relaying through ${effectiveRelayUrl} for PDF/Word/Excel & CORS bypass; API key is never stored server-side`
        }}
      </template>
      <template v-else-if="checked">
        {{
          isZh
            ? '请在下方填写后端服务入口，以解锁 PDF/Word/Excel 解析及无跨域转发：'
            : 'Enter your backend endpoint below to unlock PDF/Word/Excel & CORS-free relay:'
        }}
      </template>
      <template v-else>
        {{
          isZh
            ? '当前为浏览器直连，仅支持纯文本/图片，且可能受厂商 CORS 跨域限制'
            : 'Browser-direct mode (text/images only; subject to provider CORS)'
        }}
      </template>
    </p>
    <details v-if="checked" class="ai-prov-relay-adv" :open="!effectiveRelayUrl">
      <summary class="ai-prov-relay-adv-summary">
        {{ isZh ? '高级：后端转发地址与令牌' : 'Advanced: Backend URL & Token' }}
      </summary>
      <div class="ai-prov-relay-adv-fields">
        <label class="ai-prov-relay-field">
          <span class="ai-prov-relay-field-label">
            {{ isZh ? '后端转发地址（留空沿用宿主）' : 'Backend URL (optional)' }}
          </span>
          <input
            :value="backendBaseUrl || ''"
            type="text"
            class="ai-relay-input"
            :placeholder="hostBaseUrl || '/ai-assistant'"
            @input="emit('update:backendBaseUrl', ($event.target as HTMLInputElement).value)"
          />
        </label>
        <label class="ai-prov-relay-field">
          <span class="ai-prov-relay-field-label">
            {{ isZh ? '访问令牌 Token（可选）' : 'Access Token (optional)' }}
          </span>
          <div class="ai-relay-secret-wrap">
            <input
              :value="backendToken || ''"
              :type="showBackendToken ? 'text' : 'password'"
              class="ai-relay-input"
              autocomplete="off"
              :placeholder="isZh ? 'X-AI-Token，留空则沿用宿主配置' : 'Optional X-AI-Token'"
              @input="emit('update:backendToken', ($event.target as HTMLInputElement).value)"
            />
            <button
              type="button"
              class="ai-relay-eye-btn"
              :aria-label="showBackendToken ? 'Hide token' : 'Show token'"
              @click="showBackendToken = !showBackendToken"
            >
              <AssistantIcon :name="showBackendToken ? 'eye-off' : 'eye'" :size="13" />
            </button>
          </div>
        </label>
      </div>
    </details>
  </div>
</template>

<script setup lang="ts">
import { ref } from 'vue';
import AssistantIcon from './AssistantIcon.vue';

defineProps<{
  checked: boolean;
  effectiveRelayUrl: string;
  hostBaseUrl?: string;
  backendBaseUrl?: string;
  backendToken?: string;
  isDark: boolean;
  isZh: boolean;
}>();

const emit = defineEmits<{
  toggle: [checked: boolean];
  'update:backendBaseUrl': [value: string];
  'update:backendToken': [value: string];
}>();

const showBackendToken = ref(false);
</script>

<style scoped>
.ai-prov-relay-box {
  display: flex;
  flex-direction: column;
  gap: 5px;
  padding: 7px 9px;
  border-radius: 8px;
  border: 1px solid color-mix(in srgb, var(--ai-theme-via, #2457d6) 24%, transparent);
  background: color-mix(in srgb, var(--ai-theme-via, #2457d6) 6%, transparent);
}
.ai-prov-relay-box.is-dark {
  border-color: color-mix(in srgb, var(--ai-theme-to, #5b8def) 28%, transparent);
  background: color-mix(in srgb, var(--ai-theme-via, #2457d6) 14%, transparent);
}
.ai-prov-relay-toggle {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 11.5px;
  font-weight: 600;
  cursor: pointer;
}
.ai-prov-relay-toggle input {
  accent-color: var(--ai-theme-via, #2457d6);
}
.ai-prov-relay-hint {
  margin: 0;
  font-size: 10.5px;
  line-height: 1.4;
  color: var(--ai-color-text-secondary, #475569);
}
.ai-prov-relay-box.is-dark .ai-prov-relay-hint {
  color: #cbd5e1;
}
.ai-prov-relay-adv {
  margin-top: 2px;
}
.ai-prov-relay-adv-summary {
  font-size: 10.5px;
  font-weight: 600;
  color: var(--ai-theme-mark, #2457d6);
  cursor: pointer;
  user-select: none;
}
.ai-prov-relay-box.is-dark .ai-prov-relay-adv-summary {
  color: var(--ai-theme-mark-dark, #8fb4ff);
}
.ai-prov-relay-adv-fields {
  margin-top: 6px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.ai-prov-relay-field {
  display: flex;
  flex-direction: column;
  gap: 3px;
}
.ai-prov-relay-field-label {
  font-size: 10.5px;
  font-weight: 600;
  opacity: 0.85;
}
.ai-relay-input {
  width: 100%;
  height: 28px;
  padding: 0 9px;
  box-sizing: border-box;
  border-radius: 7px;
  border: 1px solid rgba(148, 163, 184, 0.34);
  background: rgba(255, 255, 255, 0.85);
  color: inherit;
  font-size: 11.5px;
  outline: none;
}
.ai-prov-relay-box.is-dark .ai-relay-input {
  background: rgba(15, 23, 42, 0.72);
  border-color: rgba(148, 163, 184, 0.25);
}
.ai-relay-input:focus {
  border-color: var(--ai-theme-via, #2457d6);
}
.ai-relay-secret-wrap {
  position: relative;
  display: flex;
  align-items: center;
}
.ai-relay-secret-wrap .ai-relay-input {
  padding-right: 30px;
}
.ai-relay-eye-btn {
  position: absolute;
  right: 4px;
  width: 22px;
  height: 22px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: inherit;
  opacity: 0.65;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}
</style>
