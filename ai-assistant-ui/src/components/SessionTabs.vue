<template>
  <div
    v-if="sessions.length > 1"
    ref="listRef"
    class="ai-session-tabs"
    :class="{ 'is-fade-left': fadeLeft, 'is-fade-right': fadeRight }"
    role="tablist"
    :aria-label="tabListLabel"
    @scroll.passive="syncFade"
  >
    <div
      v-for="(s, index) in sessions"
      :key="s.id"
      :ref="(el) => setTabRef(el, index)"
      class="ai-session-tab"
      role="tab"
      :class="{ active: s.id === activeId }"
      :aria-selected="s.id === activeId ? 'true' : 'false'"
      :tabindex="isFocusable(s.id, index) ? 0 : -1"
      :title="s.title || newLabel"
      @click="emit('switch', s.id)"
      @keydown="onTabKeydown($event, s.id, index)"
    >
      <span class="ai-session-tab-dot" aria-hidden="true" />
      <span class="ai-session-tab-label">{{ s.title || newLabel }}</span>
      <button
        v-if="sessions.length > 1"
        type="button"
        class="ai-session-tab-close"
        :aria-label="closeLabel + ' ' + (s.title || newLabel)"
        tabindex="0"
        @click.stop="emit('delete', s.id)"
        @keydown.enter.stop="emit('delete', s.id)"
        @keydown.space.prevent.stop="emit('delete', s.id)"
      >
        &times;
      </button>
    </div>
  </div>
</template>

<script setup lang="ts">
import {
  type ComponentPublicInstance,
  nextTick,
  onBeforeUnmount,
  onMounted,
  ref,
  watch,
} from 'vue';
import type { SessionEntry } from '../composables/useMultiSession';

const props = withDefaults(
  defineProps<{
    sessions: SessionEntry[];
    activeId: string;
    newLabel: string;
    tabListLabel?: string;
    closeLabel?: string;
  }>(),
  {
    tabListLabel: 'Chat sessions',
    closeLabel: 'Close',
  },
);

const emit = defineEmits<{
  (e: 'switch', id: string): void;
  (e: 'delete', id: string): void;
}>();

const listRef = ref<HTMLElement | null>(null);
const tabRefs = ref<Array<HTMLElement | null>>([]);
const fadeLeft = ref(false);
const fadeRight = ref(false);
let observer: ResizeObserver | undefined;

function setTabRef(el: Element | ComponentPublicInstance | null, index: number) {
  tabRefs.value[index] = el instanceof HTMLElement ? el : null;
}

function isFocusable(id: string, index: number): boolean {
  const activeIdx = props.sessions.findIndex((item) => item.id === props.activeId);
  return activeIdx >= 0 ? id === props.activeId : index === 0;
}

function syncFade() {
  const el = listRef.value;
  if (!el) {
    fadeLeft.value = false;
    fadeRight.value = false;
    return;
  }
  fadeLeft.value = el.scrollLeft > 2;
  fadeRight.value = el.scrollWidth - el.clientWidth - el.scrollLeft > 2;
}

function scrollActiveIntoView() {
  const idx = props.sessions.findIndex((item) => item.id === props.activeId);
  const target = idx >= 0 ? tabRefs.value[idx] : null;
  if (target && typeof target.scrollIntoView === 'function') {
    target.scrollIntoView({ block: 'nearest', inline: 'nearest' });
  }
  syncFade();
}

function onTabKeydown(event: KeyboardEvent, id: string, index: number) {
  if (event.key === 'Enter') {
    emit('switch', id);
    return;
  }
  if (event.key === ' ') {
    event.preventDefault();
    emit('switch', id);
    return;
  }
  const total = props.sessions.length;
  if (total <= 1) return;
  let nextIdx: number | null = null;
  if (event.key === 'ArrowRight') nextIdx = (index + 1) % total;
  else if (event.key === 'ArrowLeft') nextIdx = (index - 1 + total) % total;
  else if (event.key === 'Home') nextIdx = 0;
  else if (event.key === 'End') nextIdx = total - 1;
  if (nextIdx === null) return;
  event.preventDefault();
  const next = props.sessions[nextIdx];
  if (!next) return;
  emit('switch', next.id);
  const el = tabRefs.value[nextIdx];
  el?.focus();
  if (el && typeof el.scrollIntoView === 'function') {
    el.scrollIntoView({ block: 'nearest', inline: 'nearest' });
  }
  syncFade();
}

function observeList() {
  observer?.disconnect();
  if (listRef.value && typeof ResizeObserver !== 'undefined') {
    observer = new ResizeObserver(syncFade);
    observer.observe(listRef.value);
  }
}

watch(
  [() => props.activeId, () => props.sessions.length],
  async () => {
    await nextTick();
    observeList();
    scrollActiveIntoView();
  },
  { flush: 'post' },
);

onMounted(() => {
  observeList();
  scrollActiveIntoView();
});
onBeforeUnmount(() => observer?.disconnect());
</script>

<style scoped>
.ai-session-tabs {
  display: flex;
  align-items: center;
  gap: 5px;
  padding: 5px 10px 6px;
  overflow-x: auto;
  scrollbar-width: none;
  overscroll-behavior-x: contain;
  scroll-snap-type: x proximity;
  scroll-padding-inline: 14px;
  flex-shrink: 0;
  border-top: 1px solid var(--ai-color-divider, rgba(15, 23, 42, 0.08));
  border-bottom: 1px solid var(--ai-color-divider, rgba(15, 23, 42, 0.08));
  background: var(--ai-color-surface, rgba(15, 23, 42, 0.04));
}
.ai-session-tabs::-webkit-scrollbar {
  display: none;
}
.ai-session-tabs.is-fade-right {
  mask-image: linear-gradient(to right, #000 calc(100% - 22px), transparent);
}
.ai-session-tabs.is-fade-left {
  mask-image: linear-gradient(to right, transparent, #000 22px);
}
.ai-session-tabs.is-fade-left.is-fade-right {
  mask-image: linear-gradient(
    to right,
    transparent,
    #000 22px,
    #000 calc(100% - 22px),
    transparent
  );
}
.ai-session-tab {
  position: relative;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  max-width: 144px;
  height: 27px;
  padding: 0 7px 0 9px;
  border-radius: 999px;
  border: 1px solid transparent;
  background: transparent;
  color: #475569;
  font-size: 11.5px;
  line-height: 1;
  cursor: pointer;
  flex-shrink: 0;
  scroll-snap-align: start;
  transition:
    transform 120ms cubic-bezier(0.23, 1, 0.32, 1),
    background-color 140ms ease-out,
    border-color 140ms ease-out,
    color 140ms ease-out,
    box-shadow 140ms ease-out;
}
:global(.ai-dark) .ai-session-tab {
  color: #cbd5e1;
}
.ai-session-tab:hover {
  background: rgba(15, 23, 42, 0.07);
  color: #0f172a;
}
:global(.ai-dark) .ai-session-tab:hover {
  background: rgba(148, 163, 184, 0.14);
  color: #f8fafc;
}
.ai-session-tab:active {
  transform: scale(0.97);
}
.ai-session-tab:focus-visible {
  outline: 2px solid var(--ai-theme-via, #2457d6);
  outline-offset: 1px;
}
:global(.ai-dark) .ai-session-tab:focus-visible {
  outline-color: var(--ai-theme-mark-dark, #8fb4ff);
}
.ai-session-tab.active {
  background: var(--ai-color-bg-elevated, #ffffff);
  border-color: color-mix(in srgb, var(--ai-theme-via, #2457d6) 44%, rgba(15, 23, 42, 0.14));
  color: #0f172a;
  font-weight: 600;
  box-shadow:
    inset 0 -1.5px 0 0 var(--ai-theme-via, #2457d6),
    0 1px 3px rgba(15, 23, 42, 0.08);
}
:global(.ai-dark) .ai-session-tab.active {
  background: rgba(30, 41, 59, 0.96);
  border-color: color-mix(
    in srgb,
    var(--ai-theme-mark-dark, #8fb4ff) 48%,
    rgba(226, 232, 240, 0.2)
  );
  color: #f8fafc;
  box-shadow:
    inset 0 -1.5px 0 0 var(--ai-theme-mark-dark, #8fb4ff),
    0 1px 4px rgba(0, 0, 0, 0.34);
}
.ai-session-tab-dot {
  width: 6px;
  height: 6px;
  border-radius: 999px;
  background: currentColor;
  opacity: 0.38;
  flex-shrink: 0;
  transition:
    opacity 140ms ease-out,
    background-color 140ms ease-out,
    transform 140ms cubic-bezier(0.23, 1, 0.32, 1);
}
.ai-session-tab.active .ai-session-tab-dot {
  background: var(--ai-theme-mark, #171717);
  opacity: 1;
}
:global(.ai-dark) .ai-session-tab.active .ai-session-tab-dot {
  background: var(--ai-theme-mark-dark, #8fb4ff);
}
.ai-session-tab-label {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  min-width: 0;
}
.ai-session-tab-close {
  width: 17px;
  height: 17px;
  padding: 0;
  border: 0;
  border-radius: 999px;
  background: transparent;
  color: inherit;
  font-size: 13px;
  line-height: 1;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  cursor: pointer;
  appearance: none;
  opacity: 0;
  transition:
    opacity 130ms ease-out,
    background-color 130ms ease-out,
    color 130ms ease-out,
    transform 120ms cubic-bezier(0.23, 1, 0.32, 1);
}
.ai-session-tab:hover .ai-session-tab-close,
.ai-session-tab.active .ai-session-tab-close,
.ai-session-tab-close:focus-visible {
  opacity: 0.72;
}
.ai-session-tab-close:hover {
  opacity: 1;
  background: rgba(239, 68, 68, 0.14);
  color: #b91c1c;
}
:global(.ai-dark) .ai-session-tab-close:hover {
  background: rgba(239, 68, 68, 0.22);
  color: #fca5a5;
}
.ai-session-tab-close:active {
  transform: scale(0.92);
}
.ai-session-tab-close:focus-visible {
  outline: 2px solid var(--ai-theme-via, #2457d6);
  outline-offset: 1px;
}
:global(.ai-dark) .ai-session-tab-close:focus-visible {
  outline-color: var(--ai-theme-mark-dark, #8fb4ff);
}
@media (hover: none) {
  .ai-session-tab-close {
    opacity: 0.72;
  }
}
@media (prefers-reduced-motion: reduce) {
  .ai-session-tab,
  .ai-session-tab-dot,
  .ai-session-tab-close {
    transition: none;
  }
  .ai-session-tab:active,
  .ai-session-tab-close:active {
    transform: none;
  }
}
</style>
