<template>
  <div
    ref="root"
    class="ai-effort"
    :class="{ scrubbing, 'max-selected': selectedCaption === 'Max' }"
    @pointerenter="enter"
    @pointerleave="leave"
    @focusout="onFocusOut"
    @keydown.esc="onEscape"
  >
    <button
      ref="trigger"
      class="ai-effort-trigger"
      type="button"
      :disabled="loading"
      :aria-label="label + ' · ' + selectedCaption"
      :aria-expanded="open"
      @click="activate"
    >
      <EffortCaption :stops="stops" :position="index" />
    </button>
    <div v-if="open" class="ai-effort-card" role="group" :aria-label="label">
      <div class="effort-heading">
        {{ label }} <EffortCaption :stops="stops" :position="visualPosition" />
      </div>
      <div class="effort-hints" aria-hidden="true">
        <span>{{ faster }}</span
        ><span>{{ stronger }}</span>
      </div>
      <div class="effort-rail" :class="{ peak: atPeak }" :style="{ '--progress': progress }">
        <EffortMatrix :active="atPeak" :accent="accent" />
        <div class="effort-path" aria-hidden="true">
          <i v-for="stop in stops" :key="stop" />
          <span class="effort-thumb" />
        </div>
        <input
          ref="slider"
          type="range"
          :disabled="loading"
          min="0"
          :max="stops.length - 1"
          step="0.01"
          :value="position"
          :aria-label="label"
          :aria-valuetext="caption"
          @input="preview"
          @change="commit"
          @pointerdown="startDrag"
          @pointermove="moveDrag"
          @pointerup="finishDrag"
          @pointercancel="cancelDrag"
          @keydown="onKey"
        />
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue';
import EffortCaption from './EffortCaption.vue';
import EffortMatrix from './EffortMatrix.vue';
import { effortStops, type EffortChoice } from '../utils/reasoningEffort';

const props = defineProps<{
  model: string;
  accent: string;
  value: EffortChoice;
  loading: boolean;
  label: string;
  faster: string;
  stronger: string;
}>();
const emit = defineEmits<{ change: [choice: EffortChoice] }>();
const stops = computed(() => effortStops(props.model));
const root = ref<HTMLElement>();
const trigger = ref<HTMLButtonElement>();
const slider = ref<HTMLInputElement>();
const open = ref(false);
const pinned = ref(false);
const dragging = ref(false);
const draft = ref<number>();
const scrubbing = ref(false);
let pointerOrigin = 0;
function startDrag(event: PointerEvent) {
  pointerOrigin = event.clientX;
  dragging.value = true;
  scrubbing.value = false;
}
function moveDrag(event: PointerEvent) {
  if (dragging.value && Math.abs(event.clientX - pointerOrigin) > 2) scrubbing.value = true;
}
function finishDrag() {
  dragging.value = scrubbing.value = false;
}
const index = computed(() => Math.max(0, stops.value.indexOf(props.value)));
const position = computed(() => draft.value ?? index.value);
// Ease near each detent without delaying the pointer while it is held.
const visualPosition = computed(() => {
  const value = position.value;
  return scrubbing.value ? value - 0.1 * Math.sin(2 * Math.PI * value) : value;
});
const progress = computed(() => (100 * visualPosition.value) / (stops.value.length - 1) + '%');
const atPeak = computed(() => Math.round(position.value) === stops.value.length - 1);
function title(value: EffortChoice) {
  return value[0].toUpperCase() + value.slice(1);
}
const selectedCaption = computed(() => title(props.value));
const caption = computed(() => title(stops.value[Math.round(position.value)] ?? props.value));
let leaveTimer: ReturnType<typeof setTimeout>;
function enter() {
  clearTimeout(leaveTimer);
  if (!props.loading) open.value = true;
}
function leave() {
  clearTimeout(leaveTimer);
  leaveTimer = setTimeout(() => {
    if (!pinned.value && !dragging.value) close();
  }, 180);
}
function close() {
  clearTimeout(leaveTimer);
  open.value = pinned.value = false;
  finishDrag();
  draft.value = undefined;
}
function onEscape(event: KeyboardEvent) {
  if (!open.value || event.isComposing || event.keyCode === 229) return;
  event.stopPropagation();
  event.preventDefault();
  dismiss();
}
function dismiss() {
  close();
  trigger.value?.focus();
}
async function activate() {
  if (pinned.value) return dismiss();
  enter();
  pinned.value = true;
  await nextTick();
  slider.value?.focus({ preventScroll: true });
}
function onFocusOut(event: FocusEvent) {
  if (!root.value?.contains(event.relatedTarget as Node | null)) close();
}
function outside(event: PointerEvent) {
  if (!root.value?.contains(event.target as Node)) close();
}
watch(open, (visible) => {
  if (visible) document.addEventListener('pointerdown', outside);
  else document.removeEventListener('pointerdown', outside);
});
watch(() => props.loading, close);
onBeforeUnmount(() => {
  clearTimeout(leaveTimer);
  document.removeEventListener('pointerdown', outside);
});
function preview(event: Event) {
  draft.value = (event.target as HTMLInputElement).valueAsNumber;
}
function choose(index: number) {
  const stop = stops.value[index];
  if (stop) emit('change', stop);
  draft.value = undefined;
}
function commit(event: Event) {
  const input = event.target as HTMLInputElement;
  const snapped = Math.round(input.valueAsNumber);
  input.value = String(snapped);
  choose(snapped);
}
function cancelDrag() {
  finishDrag();
  draft.value = undefined;
}
function onKey(event: KeyboardEvent) {
  const last = stops.value.length - 1;
  const next: Record<string, number> = {
    Home: 0,
    End: last,
    ArrowRight: index.value + 1,
    ArrowUp: index.value + 1,
    ArrowLeft: index.value - 1,
    ArrowDown: index.value - 1,
  };
  if (!(event.key in next)) return;
  event.preventDefault();
  choose(Math.max(0, Math.min(last, next[event.key])));
}
</script>

<style scoped>
.ai-effort {
  --effort-accent: color-mix(in srgb, var(--ai-theme-via, #d27757) 75%, #d27757);
  position: relative;
  display: inline-flex;
  flex: none;
  margin-right: 6px;
}
.ai-effort > .ai-effort-trigger {
  display: inline-flex;
  align-items: center;
  height: var(--ai-send-size, 34px);
  padding: 0 6px;
  background: transparent;
  border: 0;
  border-radius: 5px;
  color: var(--ai-color-text-secondary);
  font: inherit;
  font-size: 13px;
  line-height: 18px;
  cursor: pointer;
  transition:
    background-color 140ms ease-out,
    transform 120ms cubic-bezier(0.23, 1, 0.32, 1);
}
.ai-effort-trigger :deep(.effort-caption) {
  line-height: inherit;
}
.ai-effort-trigger:is(:hover, :focus-visible) {
  background: var(--ai-color-bg-hover);
}
.ai-effort > .ai-effort-trigger:active:not(:disabled) {
  transform: scale(0.96);
}
.ai-effort-card {
  position: absolute;
  z-index: 60;
  right: 0;
  bottom: calc(100% + 6px);
  box-sizing: border-box;
  width: min(242px, 60vw);
  padding: 9px 12px 10px;
  border: 1px solid var(--ai-color-border);
  border-radius: 10px;
  background: var(--ai-color-bg-elevated);
  box-shadow: 0 3px 15px rgb(0 0 0 / 12%);
  transform-origin: bottom right;
  animation: ai-effort-card-in 140ms cubic-bezier(0.23, 1, 0.32, 1) both;
}
@keyframes ai-effort-card-in {
  from {
    opacity: 0;
    transform: translateY(4px) scale(0.96);
  }
  to {
    opacity: 1;
    transform: translateY(0) scale(1);
  }
}
.effort-heading,
.effort-hints,
.effort-path {
  display: flex;
  align-items: center;
}
.effort-heading {
  line-height: 1.25;
  gap: 7px;
  color: var(--ai-color-text-secondary);
  font-size: 13px;
}
.effort-heading {
  font-weight: 500;
}
.effort-hints {
  justify-content: space-between;
  margin: 1px 0 4px;
  font-size: 11px;
  color: var(--ai-color-text-secondary);
}
.effort-rail {
  position: relative;
  height: 26px;
  border-radius: 8px;
  background: color-mix(in srgb, currentColor 9%, transparent);
}
.effort-path {
  position: absolute;
  inset: 0 9px;
  justify-content: space-between;
}
.effort-rail::before {
  content: '';
  position: absolute;
  inset: 0;
  border-radius: inherit;
  background: linear-gradient(
    to right,
    color-mix(in srgb, currentColor 22%, transparent) var(--progress),
    transparent var(--progress)
  );
}
.effort-path i {
  width: 4px;
  height: 4px;
  border-radius: 50%;
  background: color-mix(in srgb, currentColor 28%, transparent);
}
.effort-thumb {
  position: absolute;
  left: var(--progress);
  transition:
    left 240ms cubic-bezier(0.2, 0.84, 0.25, 1.08),
    box-shadow 200ms ease;
  top: -2px;
  bottom: -2px;
  width: 18px;
  box-sizing: border-box;
  transform: translateX(-50%);
  background: var(--ai-color-bg-elevated);
  border: 1px solid var(--ai-color-border);
  border-radius: 6px;
  box-shadow: 0 1px 4px rgb(0 0 0 / 20%);
}
.effort-rail input[type='range'] {
  appearance: none;
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  margin: 0;
  padding: 0;
  opacity: 0;
  cursor: pointer;
  touch-action: pan-y;
}
.effort-rail input::-webkit-slider-thumb {
  appearance: none;
  width: 18px;
  height: 26px;
}
.effort-rail input::-moz-range-thumb {
  width: 18px;
  height: 26px;
  border: none;
}
.effort-rail:has(input:focus-visible) {
  outline: 2px solid var(--effort-accent);
  outline-offset: 3px;
}
.effort-rail::before,
.effort-path i {
  transition: opacity 150ms ease-out;
}
.effort-rail.peak::before,
.peak .effort-path i {
  opacity: 0;
}
.max-selected > .ai-effort-trigger,
.ai-effort-card:has(.effort-rail.peak) .effort-heading,
.peak .effort-thumb {
  --effort-accent: var(--ai-theme-via, var(--primary));
}
.peak .effort-thumb {
  background: color-mix(in srgb, var(--effort-accent) 22%, var(--ai-color-bg-elevated));
  border-color: color-mix(in srgb, var(--effort-accent) 45%, transparent);
  box-shadow: 0 0 8px color-mix(in srgb, var(--effort-accent) 48%, transparent);
}
.scrubbing .effort-thumb {
  scale: 1.04;
  transition: none;
}
@media (prefers-reduced-motion: reduce) {
  .ai-effort-card {
    animation: none;
  }
  .ai-effort > .ai-effort-trigger,
  .effort-rail::before,
  .effort-path i,
  .effort-thumb {
    transition: none;
  }
  .ai-effort > .ai-effort-trigger:active {
    transform: none;
  }
}
</style>
