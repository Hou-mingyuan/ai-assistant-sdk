<template>
  <div
    v-if="t.promptStrip"
    ref="stripRef"
    class="ai-prompts"
    :class="{ 'is-fade-left': fadeLeft, 'is-fade-right': fadeRight }"
    @scroll.passive="syncFade"
    @keydown="onStripKeydown"
  >
    <button
      v-if="!followUp"
      type="button"
      class="ai-suggestion"
      @click="emit('upload')"
      @focus="onChipFocus"
    >
      <AssistantIcon name="paperclip" :size="15" />{{ t.uploadFile }}
    </button>
    <button
      v-for="([label, draft], index) in followUp ? t.promptStrip.follow : t.promptStrip.start"
      :key="draft"
      type="button"
      class="ai-suggestion"
      :title="draft"
      @click="emit('apply', draft)"
      @focus="onChipFocus"
    >
      <AssistantIcon :name="(followUp ? followIcons : startIcons)[index]!" :size="15" />{{ label }}
    </button>
  </div>
</template>

<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue';
import AssistantIcon from './AssistantIcon.vue';
import type { I18nMessages } from '../utils/i18n/types';

const props = defineProps<{ t: I18nMessages; followUp: boolean }>();
const emit = defineEmits<{ apply: [text: string]; upload: [] }>();
const startIcons = ['file-text', 'pen-line', 'languages'];
const followIcons = ['list', 'columns-3', 'list-checks'];
const stripRef = ref<HTMLElement>();
const fadeLeft = ref(false);
const fadeRight = ref(false);
let observer: ResizeObserver | undefined;

function syncFade() {
  const el = stripRef.value;
  if (!el) {
    fadeLeft.value = false;
    fadeRight.value = false;
    return;
  }
  fadeLeft.value = el.scrollLeft > 2;
  fadeRight.value = el.scrollWidth - el.clientWidth - el.scrollLeft > 2;
}

function onChipFocus(event: FocusEvent) {
  const target = event.currentTarget;
  if (target instanceof HTMLElement && typeof target.scrollIntoView === 'function') {
    target.scrollIntoView({ block: 'nearest', inline: 'nearest' });
  }
  syncFade();
}

function onStripKeydown(event: KeyboardEvent) {
  const el = stripRef.value;
  if (!el) return;
  const chips = Array.from(el.querySelectorAll<HTMLButtonElement>('.ai-suggestion'));
  const current =
    document.activeElement instanceof HTMLButtonElement ? document.activeElement : null;
  const idx = current ? chips.indexOf(current) : -1;
  if (idx < 0 || chips.length <= 1) return;
  let nextIdx: number | null = null;
  if (event.key === 'ArrowRight') nextIdx = (idx + 1) % chips.length;
  else if (event.key === 'ArrowLeft') nextIdx = (idx - 1 + chips.length) % chips.length;
  else if (event.key === 'Home') nextIdx = 0;
  else if (event.key === 'End') nextIdx = chips.length - 1;
  if (nextIdx === null) return;
  event.preventDefault();
  chips[nextIdx]?.focus();
}

watch([() => props.followUp, () => props.t.promptStrip], syncFade, { flush: 'post' });
onMounted(() => {
  syncFade();
  if (stripRef.value && typeof ResizeObserver !== 'undefined') {
    observer = new ResizeObserver(syncFade);
    observer.observe(stripRef.value);
  }
});
onBeforeUnmount(() => observer?.disconnect());
</script>

<style scoped>
.ai-prompts {
  display: flex;
  align-items: center;
  gap: 7px;
  overflow-x: auto;
  max-width: 100%;
  padding: 10px 3px 3px;
  scrollbar-width: none;
  overscroll-behavior-x: contain;
  scroll-snap-type: x proximity;
  scroll-padding-inline: 16px;
}
.ai-prompts::-webkit-scrollbar {
  display: none;
}
.ai-prompts.is-fade-right {
  mask-image: linear-gradient(to right, #000 calc(100% - 24px), transparent);
}
.ai-prompts.is-fade-left {
  mask-image: linear-gradient(to right, transparent, #000 24px);
}
.ai-prompts.is-fade-left.is-fade-right {
  mask-image: linear-gradient(
    to right,
    transparent,
    #000 24px,
    #000 calc(100% - 24px),
    transparent
  );
}
.ai-prompts .ai-suggestion,
:global(.ai-fluid) .ai-prompts .ai-suggestion {
  display: inline-flex;
  align-items: center;
  flex: none;
  gap: 6px;
  scroll-snap-align: start;
  line-height: 1.3;
  font-size: 13px;
  font-weight: 500;
  color: var(--dock-ink, #1b2030);
  border: 1px solid var(--dock-line, rgba(15, 23, 42, 0.14));
  background: var(--dock-paper, #ffffff);
  border-radius: 999px;
  padding: 7px 11px;
  cursor: pointer;
  transition:
    transform 130ms cubic-bezier(0.23, 1, 0.32, 1),
    background-color 140ms ease-out,
    border-color 140ms ease-out,
    box-shadow 140ms ease-out;
}
.ai-prompts .ai-suggestion:hover,
:global(.ai-fluid) .ai-prompts .ai-suggestion:hover {
  transform: translateY(-1px);
  border-color: var(--dock-accent, var(--ai-theme-via, #2457d6));
  box-shadow: 0 2px 6px rgba(15, 23, 42, 0.08);
}
.ai-prompts .ai-suggestion:active,
:global(.ai-fluid) .ai-prompts .ai-suggestion:active {
  transform: scale(0.97);
  box-shadow: none;
}
.ai-prompts .ai-suggestion:focus-visible,
:global(.ai-fluid) .ai-prompts .ai-suggestion:focus-visible {
  outline: 2px solid var(--dock-accent, var(--ai-theme-via, #2457d6));
  outline-offset: 2px;
}
:global(.ai-dark) .ai-prompts .ai-suggestion,
:global(.ai-fluid.ai-dark) .ai-prompts .ai-suggestion {
  color: var(--dock-ink, #f1f3fa);
  border-color: var(--dock-line, rgba(148, 163, 184, 0.26));
  background: var(--dock-paper, #252a37);
}
:global(.ai-dark) .ai-prompts .ai-suggestion:hover,
:global(.ai-fluid.ai-dark) .ai-prompts .ai-suggestion:hover {
  border-color: var(--ai-theme-mark-dark, #8fb4ff);
  box-shadow: 0 2px 8px rgba(0, 0, 0, 0.3);
}
:global(.ai-dark) .ai-prompts .ai-suggestion:focus-visible,
:global(.ai-fluid.ai-dark) .ai-prompts .ai-suggestion:focus-visible {
  outline-color: var(--ai-theme-mark-dark, #8fb4ff);
}
@media (prefers-reduced-motion: reduce) {
  .ai-prompts .ai-suggestion,
  :global(.ai-fluid) .ai-prompts .ai-suggestion {
    transition: none;
  }
  .ai-prompts .ai-suggestion:hover,
  .ai-prompts .ai-suggestion:active,
  :global(.ai-fluid) .ai-prompts .ai-suggestion:hover,
  :global(.ai-fluid) .ai-prompts .ai-suggestion:active {
    transform: none;
  }
}
</style>
