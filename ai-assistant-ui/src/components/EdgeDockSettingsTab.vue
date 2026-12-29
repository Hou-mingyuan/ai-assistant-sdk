<template>
  <div class="ai-dock-tab" :class="{ 'is-dark': isDark }">
    <div class="ai-dock-section-head">
      <span class="ai-dock-section-title">{{ dockHeadingText }}</span>
      <span class="ai-dock-section-count" aria-hidden="true">
        {{ activeIndex + 1 }} / {{ EDGE_DOCK_STYLES.length }}
      </span>
    </div>
    <p class="ai-dock-settings-hint">
      {{
        isZh
          ? '选择下方样式后立即生效；将悬浮球拖动至屏幕左/右边缘即可贴边隐藏，轻触探头后再点击即可展开。'
          : 'Select a style below, then drag the floating orb to the left or right screen edge to dock.'
      }}
    </p>

    <div class="ai-dock-style-grid" role="radiogroup" :aria-label="dockHeadingText">
      <button
        v-for="(item, index) in EDGE_DOCK_STYLES"
        :key="item.id"
        :ref="(el) => setCardRef(el, index)"
        type="button"
        role="radio"
        class="ai-dock-style-card"
        :class="[{ active: modelValue === item.id }, `preview-${item.id}`]"
        :aria-checked="modelValue === item.id ? 'true' : 'false'"
        :tabindex="isFocusable(item.id, index) ? 0 : -1"
        @click="emit('update:modelValue', item.id)"
        @keydown="onCardKeydown($event, index)"
      >
        <div class="ai-dock-style-preview" aria-hidden="true">
          <span class="ai-dock-pv-line" />
          <span class="ai-dock-pv-line short" />
          <span class="ai-dock-pv-shape">
            <span v-if="item.id === 'handle-bar'" class="ai-dock-pv-glow" />
            <span v-else-if="item.id === 'eye-strip'" class="ai-dock-pv-eyes">
              <i />
              <i />
            </span>
            <span v-else class="ai-dock-pv-visor">
              <i />
              <i />
            </span>
            <span v-if="item.id === 'nap-lean'" class="ai-dock-pv-dot" />
          </span>
        </div>

        <div class="ai-dock-style-meta">
          <div class="ai-dock-style-row">
            <span class="ai-dock-style-name">{{ isZh ? item.titleZh : item.titleEn }}</span>
            <span class="ai-dock-style-tag">{{ isZh ? item.tagZh : item.tagEn }}</span>
          </div>
          <span class="ai-dock-style-desc">{{ isZh ? item.descZh : item.descEn }}</span>
        </div>
        <span v-if="modelValue === item.id" class="ai-dock-style-check" aria-hidden="true">
          <AssistantIcon name="check" :size="12" :stroke-width="2.4" />
        </span>
      </button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { type ComponentPublicInstance, computed, ref } from 'vue';
import AssistantIcon from './AssistantIcon.vue';
import { EDGE_DOCK_STYLES, type EdgeDockStyle } from '../composables/useEdgeDockStyle';

const props = defineProps<{
  modelValue: EdgeDockStyle;
  dockHeadingText: string;
  isDark: boolean;
  isZh: boolean;
}>();

const emit = defineEmits<{
  'update:modelValue': [value: EdgeDockStyle];
}>();

const cardRefs = ref<Array<HTMLButtonElement | null>>([]);
const activeIndex = computed(() => {
  const idx = EDGE_DOCK_STYLES.findIndex((item) => item.id === props.modelValue);
  return idx >= 0 ? idx : 0;
});

function setCardRef(el: Element | ComponentPublicInstance | null, index: number) {
  cardRefs.value[index] = el instanceof HTMLButtonElement ? el : null;
}

function isFocusable(id: EdgeDockStyle, index: number): boolean {
  return EDGE_DOCK_STYLES[activeIndex.value]?.id === id || (activeIndex.value === 0 && index === 0);
}

function onCardKeydown(event: KeyboardEvent, index: number) {
  const total = EDGE_DOCK_STYLES.length;
  if (!total) return;
  let nextIndex: number | null = null;
  if (event.key === 'ArrowRight') nextIndex = (index + 1) % total;
  else if (event.key === 'ArrowLeft') nextIndex = (index - 1 + total) % total;
  else if (event.key === 'ArrowDown') nextIndex = (index + 2) % total;
  else if (event.key === 'ArrowUp') nextIndex = (index - 2 + total) % total;
  else if (event.key === 'Home') nextIndex = 0;
  else if (event.key === 'End') nextIndex = total - 1;
  if (nextIndex === null) return;
  event.preventDefault();
  const next = EDGE_DOCK_STYLES[nextIndex];
  if (!next) return;
  emit('update:modelValue', next.id);
  cardRefs.value[nextIndex]?.focus();
}
</script>

<style scoped>
.ai-dock-tab {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding-top: 10px;
  border-top: 1px solid rgba(15, 23, 42, 0.08);
}
.ai-dock-tab.is-dark {
  border-top-color: rgba(148, 163, 184, 0.16);
}
.ai-dock-section-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
}
.ai-dock-section-title {
  font-size: 12px;
  font-weight: 600;
  color: var(--ai-color-text-primary, #0f172a);
}
.ai-dock-tab.is-dark .ai-dock-section-title {
  color: #f8fafc;
}
.ai-dock-section-count {
  font-size: 11px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  color: #475569;
  padding: 1px 6px;
  border-radius: 999px;
  background: rgba(15, 23, 42, 0.06);
}
.ai-dock-tab.is-dark .ai-dock-section-count {
  color: #cbd5e1;
  background: rgba(148, 163, 184, 0.16);
}
.ai-dock-settings-hint {
  margin: 0;
  font-size: 11.5px;
  line-height: 1.48;
  color: #475569;
}
.ai-dock-tab.is-dark .ai-dock-settings-hint {
  color: #cbd5e1;
}
.ai-dock-style-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
}
.ai-dock-style-card {
  position: relative;
  text-align: left;
  padding: 6px;
  border-radius: 12px;
  border: 1px solid rgba(15, 23, 42, 0.12);
  background: rgba(248, 250, 252, 0.85);
  color: inherit;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 6px;
  transition:
    border-color 150ms ease-out,
    background-color 150ms ease-out,
    box-shadow 150ms ease-out,
    transform 130ms cubic-bezier(0.23, 1, 0.32, 1);
}
.ai-dock-tab.is-dark .ai-dock-style-card {
  background: rgba(30, 41, 59, 0.68);
  border-color: rgba(148, 163, 184, 0.22);
}
.ai-dock-style-card:hover {
  border-color: color-mix(in srgb, var(--ai-theme-via, #2457d6) 54%, rgba(15, 23, 42, 0.18));
  background: #ffffff;
}
.ai-dock-tab.is-dark .ai-dock-style-card:hover {
  border-color: color-mix(in srgb, var(--ai-theme-to, #5b8def) 56%, #cbd5e1);
  background: rgba(30, 41, 59, 0.92);
}
.ai-dock-style-card:active {
  transform: scale(0.97);
}
.ai-dock-style-card:focus-visible {
  outline: 2px solid var(--ai-theme-via, #2457d6);
  outline-offset: 2px;
}
.ai-dock-tab.is-dark .ai-dock-style-card:focus-visible {
  outline-color: var(--ai-theme-mark-dark, #8fb4ff);
}
.ai-dock-style-card.active {
  border-color: var(--ai-theme-via, #2457d6);
  background: color-mix(in srgb, var(--ai-theme-via, #2457d6) 7%, #ffffff);
  box-shadow: 0 0 0 1px color-mix(in srgb, var(--ai-theme-via, #2457d6) 24%, transparent);
}
.ai-dock-tab.is-dark .ai-dock-style-card.active {
  border-color: color-mix(in srgb, var(--ai-theme-to, #5b8def) 68%, #e2e8f0);
  background: color-mix(in srgb, var(--ai-theme-via, #2457d6) 16%, rgba(30, 41, 59, 0.92));
  box-shadow: 0 0 0 1px
    color-mix(in srgb, var(--ai-theme-to, #5b8def) 28%, rgba(226, 232, 240, 0.2));
}
.ai-dock-style-preview {
  position: relative;
  height: 34px;
  border-radius: 6px;
  overflow: hidden;
  background: #f1f5f9;
  border: 1px solid rgba(15, 23, 42, 0.08);
  padding: 6px 9px;
  display: flex;
  flex-direction: column;
  gap: 5px;
}
.ai-dock-tab.is-dark .ai-dock-style-preview {
  background: #0b1220;
  border-color: rgba(148, 163, 184, 0.18);
}
.ai-dock-pv-line {
  width: 62%;
  height: 4.5px;
  border-radius: 999px;
  background: rgba(15, 23, 42, 0.1);
}
.ai-dock-pv-line.short {
  width: 42%;
}
.ai-dock-tab.is-dark .ai-dock-pv-line {
  background: rgba(255, 255, 255, 0.12);
}
.ai-dock-pv-shape {
  position: absolute;
  right: 0;
  top: 50%;
  transform: translateY(-50%);
  width: 26px;
  height: 26px;
  border-radius: 999px;
  background: linear-gradient(
    145deg,
    var(--ai-theme-to, #5b8def),
    var(--ai-theme-via, #2457d6) 58%,
    var(--ai-theme-from, #163b8c)
  );
  border: 1px solid rgba(255, 255, 255, 0.4);
  display: flex;
  align-items: center;
  justify-content: center;
  transition:
    transform 0.24s cubic-bezier(0.22, 1, 0.36, 1),
    opacity 0.24s cubic-bezier(0.22, 1, 0.36, 1),
    width 0.24s cubic-bezier(0.22, 1, 0.36, 1),
    border-radius 0.24s cubic-bezier(0.22, 1, 0.36, 1),
    background-color 0.24s cubic-bezier(0.22, 1, 0.36, 1),
    border-color 0.24s cubic-bezier(0.22, 1, 0.36, 1);
}
.ai-dock-pv-visor {
  width: 13px;
  height: 9px;
  border-radius: 4.5px;
  border: 1.4px solid #fff;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 2px;
}
.ai-dock-pv-visor i,
.ai-dock-pv-eyes i {
  display: block;
  width: 2px;
  height: 3.5px;
  border-radius: 99px;
  background: #fff;
}
.ai-dock-pv-glow {
  width: 2.5px;
  height: 11px;
  border-radius: 999px;
  background: rgba(255, 255, 255, 0.92);
}
.ai-dock-pv-eyes {
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.ai-dock-pv-dot {
  position: absolute;
  top: 3px;
  left: 4px;
  width: 4.5px;
  height: 4.5px;
  border-radius: 99px;
  background: var(--ai-theme-mark-dark, #8fb4ff);
  box-shadow: 0 0 0 1px color-mix(in srgb, var(--ai-theme-from, #163b8c) 65%, transparent);
}
.preview-handle-bar .ai-dock-pv-shape {
  width: 7px;
  height: 26px;
  border-radius: 999px 0 0 999px;
  border-right: 0;
}
.preview-ear-clip .ai-dock-pv-shape {
  width: 15px;
  height: 26px;
  border-radius: 15px 0 0 15px;
  border-right: 0;
}
.preview-ghost-hotzone .ai-dock-pv-shape {
  opacity: 0.4;
  transform: translate(13px, -50%) scale(0.9) rotate(-18deg);
}
.preview-eye-strip .ai-dock-pv-shape {
  width: 10px;
  height: 26px;
  border-radius: 999px 0 0 999px;
  border-right: 0;
}
.preview-nap-lean .ai-dock-pv-shape {
  transform: translate(14px, -44%) rotate(-28deg);
}
.preview-halo-ring .ai-dock-pv-shape {
  background: color-mix(in srgb, var(--ai-theme-via, #2457d6) 14%, transparent);
  border: 2px solid var(--ai-theme-via, #2457d6);
  transform: translate(15px, -50%) rotate(-18deg);
}
.preview-halo-ring .ai-dock-pv-visor {
  border-color: var(--ai-theme-via, #2457d6);
}
.preview-halo-ring .ai-dock-pv-visor i {
  background: var(--ai-theme-via, #2457d6);
}
.ai-dock-style-card:hover .ai-dock-pv-shape {
  transform: translate(-4px, -50%) rotate(0deg) scale(1);
  opacity: 1;
}
.preview-halo-ring:hover .ai-dock-pv-shape {
  background: linear-gradient(
    145deg,
    var(--ai-theme-to, #5b8def),
    var(--ai-theme-via, #2457d6) 58%,
    var(--ai-theme-from, #163b8c)
  );
  border: 1px solid rgba(255, 255, 255, 0.4);
}
.preview-halo-ring:hover .ai-dock-pv-visor {
  border-color: #fff;
}
.preview-halo-ring:hover .ai-dock-pv-visor i {
  background: #fff;
}
.ai-dock-style-meta {
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.ai-dock-style-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 4px;
}
.ai-dock-style-name {
  font-size: 12px;
  font-weight: 600;
  line-height: 1.3;
}
.ai-dock-style-tag {
  font-size: 10px;
  padding: 1px 6px;
  border-radius: 999px;
  background: color-mix(in srgb, var(--ai-theme-via, #2457d6) 11%, transparent);
  color: var(--ai-theme-mark, #2457d6);
  white-space: nowrap;
}
.ai-dock-tab.is-dark .ai-dock-style-tag {
  background: color-mix(in srgb, var(--ai-theme-via, #2457d6) 22%, transparent);
  color: var(--ai-theme-mark-dark, #8fb4ff);
}
.ai-dock-style-desc {
  font-size: 11px;
  line-height: 1.35;
  color: #475569;
}
.ai-dock-tab.is-dark .ai-dock-style-desc {
  color: #cbd5e1;
}
.ai-dock-style-check {
  position: absolute;
  top: 5px;
  left: 5px;
  width: 17px;
  height: 17px;
  border-radius: 999px;
  background: var(--ai-theme-via, #2457d6);
  color: #ffffff;
  border: 1px solid rgba(255, 255, 255, 0.28);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  animation: ai-dock-check-in 140ms cubic-bezier(0.23, 1, 0.32, 1) both;
}
@keyframes ai-dock-check-in {
  from {
    opacity: 0;
    transform: scale(0.65);
  }
  to {
    opacity: 1;
    transform: scale(1);
  }
}
@media (prefers-reduced-motion: reduce) {
  .ai-dock-style-card,
  .ai-dock-pv-shape {
    transition: none;
  }
  .ai-dock-style-card:active {
    transform: none;
  }
  .ai-dock-style-check {
    animation: none;
  }
}
</style>
