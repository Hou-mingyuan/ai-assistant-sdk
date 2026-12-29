<template>
  <div class="ai-theme-switcher" role="radiogroup" aria-label="界面色调 / Interface tone">
    <button
      v-for="(t, index) in themes"
      :key="t.id"
      :ref="(el) => setSwatchRef(el, index)"
      type="button"
      role="radio"
      :aria-checked="modelValue === t.id"
      :tabindex="isFocusable(t.id, index) ? 0 : -1"
      :title="t.label"
      :class="['ai-theme-swatch', { active: modelValue === t.id }]"
      :style="{
        '--theme-from': t.from,
        '--theme-via': t.via,
        '--theme-to': t.to,
      }"
      @click="emit('update:modelValue', t.id)"
      @keydown="onSwatchKeydown($event, index)"
    >
      <span class="ai-theme-swatch-fill" aria-hidden="true">
        <svg
          v-if="modelValue === t.id"
          class="ai-theme-swatch-check"
          viewBox="0 0 16 16"
          width="11"
          height="11"
          aria-hidden="true"
          focusable="false"
        >
          <path
            d="M3.5 8.5 6.5 11.5 12.5 5"
            fill="none"
            stroke="currentColor"
            stroke-width="2.2"
            stroke-linecap="round"
            stroke-linejoin="round"
          />
        </svg>
      </span>
      <span class="ai-theme-swatch-label">{{ t.label }}</span>
    </button>
  </div>
</template>

<script setup lang="ts">
import { type ComponentPublicInstance, ref } from 'vue';

interface ThemePreset {
  id: string;
  label: string;
  from: string;
  via: string;
  to: string;
}

interface Props {
  modelValue: string;
  presets?: ThemePreset[];
}

const props = withDefaults(defineProps<Props>(), {
  presets: () => [
    { id: 'graphite', label: 'Obsidian', from: '#050505', via: '#171717', to: '#2b2b2b' },
    { id: 'sky', label: 'Cobalt', from: '#163b8c', via: '#2457d6', to: '#5b8def' },
    { id: 'plum', label: 'Pulse', from: '#075985', via: '#0891b2', to: '#22d3ee' },
    { id: 'forest', label: 'Circuit', from: '#065f46', via: '#0f766e', to: '#2dd4bf' },
    { id: 'sunset', label: 'Ember', from: '#9a3412', via: '#c2410c', to: '#f97316' },
  ],
});

const emit = defineEmits<{
  (e: 'update:modelValue', value: string): void;
}>();

const themes = props.presets;
const swatchRefs = ref<Array<HTMLButtonElement | null>>([]);

function setSwatchRef(el: Element | ComponentPublicInstance | null, index: number) {
  swatchRefs.value[index] = el instanceof HTMLButtonElement ? el : null;
}

function isFocusable(id: string, index: number): boolean {
  const activeIndex = themes.findIndex((item) => item.id === props.modelValue);
  return activeIndex >= 0 ? id === props.modelValue : index === 0;
}

function selectByIndex(nextIndex: number) {
  const next = themes[nextIndex];
  if (!next) return;
  emit('update:modelValue', next.id);
  swatchRefs.value[nextIndex]?.focus();
}

function onSwatchKeydown(event: KeyboardEvent, index: number) {
  if (!themes.length) return;
  let nextIndex: number | null = null;
  if (event.key === 'ArrowRight' || event.key === 'ArrowDown') {
    nextIndex = (index + 1) % themes.length;
  } else if (event.key === 'ArrowLeft' || event.key === 'ArrowUp') {
    nextIndex = (index - 1 + themes.length) % themes.length;
  } else if (event.key === 'Home') {
    nextIndex = 0;
  } else if (event.key === 'End') {
    nextIndex = themes.length - 1;
  }
  if (nextIndex === null) return;
  event.preventDefault();
  selectByIndex(nextIndex);
}

defineExpose({ themes });
</script>

<style scoped>
.ai-theme-switcher {
  display: inline-flex;
  align-items: stretch;
  gap: 4px;
  padding: 4px;
  border: 1px solid rgba(15, 23, 42, 0.1);
  background: rgba(248, 250, 252, 0.92);
  border-radius: 12px;
  box-sizing: border-box;
}

:global(.ai-dark .ai-theme-switcher) {
  border-color: rgba(148, 163, 184, 0.22);
  background: rgba(15, 23, 42, 0.78);
}

.ai-theme-swatch {
  --theme-from: #050505;
  --theme-via: #171717;
  --theme-to: #2b2b2b;
  position: relative;
  display: inline-flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 3px;
  min-width: 48px;
  min-height: 44px;
  padding: 4px 5px;
  box-sizing: border-box;
  border: 1px solid transparent;
  background: transparent;
  color: #3f3f46;
  border-radius: 8px;
  cursor: pointer;
  transition:
    transform 130ms cubic-bezier(0.23, 1, 0.32, 1),
    background-color 140ms ease-out,
    border-color 140ms ease-out,
    box-shadow 140ms ease-out,
    color 140ms ease-out;
}

.ai-theme-swatch:hover {
  background: rgba(15, 23, 42, 0.05);
  border-color: rgba(15, 23, 42, 0.1);
  color: #0f172a;
}

.ai-theme-swatch:active {
  transform: scale(0.97);
}

.ai-theme-swatch:focus-visible {
  outline: 2px solid var(--theme-via, #2457d6);
  outline-offset: 2px;
}

.ai-theme-swatch-fill {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 20px;
  height: 20px;
  flex-shrink: 0;
  border-radius: 999px;
  color: #ffffff;
  background: linear-gradient(135deg, var(--theme-from), var(--theme-via), var(--theme-to));
  box-shadow:
    inset 0 0 0 1px rgba(0, 0, 0, 0.16),
    0 1px 2px rgba(15, 23, 42, 0.18);
  transition:
    box-shadow 160ms ease-out,
    transform 140ms cubic-bezier(0.23, 1, 0.32, 1);
}

.ai-theme-swatch-check {
  display: block;
  filter: drop-shadow(0 1px 1px rgba(0, 0, 0, 0.35));
  animation: ai-swatch-check-in 140ms cubic-bezier(0.23, 1, 0.32, 1) both;
}

@keyframes ai-swatch-check-in {
  from {
    opacity: 0;
    transform: scale(0.65);
  }
  to {
    opacity: 1;
    transform: scale(1);
  }
}

.ai-theme-swatch.active {
  background: #ffffff;
  color: #0f172a;
  border-color: color-mix(in srgb, var(--theme-via) 56%, rgba(15, 23, 42, 0.16));
  box-shadow:
    0 0 0 1px color-mix(in srgb, var(--theme-via) 20%, transparent),
    0 1px 3px rgba(15, 23, 42, 0.08);
}

.ai-theme-swatch.active .ai-theme-swatch-fill {
  box-shadow:
    0 0 0 2px #ffffff,
    0 0 0 3.5px var(--theme-via),
    0 2px 5px rgba(15, 23, 42, 0.22);
}

.ai-theme-swatch-label {
  font-size: 10.5px;
  line-height: 1.2;
  font-weight: 500;
  letter-spacing: -0.01em;
  white-space: nowrap;
  color: inherit;
}

.ai-theme-swatch.active .ai-theme-swatch-label {
  font-weight: 600;
}

:global(.ai-dark .ai-theme-swatch) {
  color: #cbd5e1;
}

:global(.ai-dark .ai-theme-swatch:hover) {
  background: rgba(255, 255, 255, 0.07);
  border-color: rgba(148, 163, 184, 0.26);
  color: #f8fafc;
}

:global(.ai-dark .ai-theme-swatch:focus-visible) {
  outline-color: color-mix(in srgb, var(--theme-to) 68%, #f8fafc);
}

:global(.ai-dark .ai-theme-swatch.active) {
  background: rgba(30, 41, 59, 0.94);
  color: #f8fafc;
  border-color: color-mix(in srgb, var(--theme-to) 58%, #e2e8f0);
  box-shadow:
    0 0 0 1px color-mix(in srgb, var(--theme-to) 24%, rgba(248, 250, 252, 0.14)),
    0 1px 4px rgba(0, 0, 0, 0.34);
}

:global(.ai-dark .ai-theme-swatch.active .ai-theme-swatch-fill) {
  box-shadow:
    0 0 0 2px #1e293b,
    0 0 0 3.5px color-mix(in srgb, var(--theme-to) 68%, #f8fafc),
    0 2px 5px rgba(0, 0, 0, 0.35);
}

@media (prefers-reduced-motion: reduce) {
  .ai-theme-swatch,
  .ai-theme-swatch-fill {
    transition: none;
  }

  .ai-theme-swatch:active {
    transform: none;
  }

  .ai-theme-swatch-check {
    animation: none;
  }
}
</style>
