<template>
  <div
    v-if="t.promptStrip"
    ref="stripRef"
    class="ai-prompts"
    :class="{ 'is-fade-left': fadeLeft, 'is-fade-right': fadeRight }"
    @scroll.passive="syncFade"
  >
    <button v-if="!followUp" type="button" class="ai-suggestion" @click="emit('upload')">
      <AssistantIcon name="paperclip" :size="15" />{{ t.uploadFile }}
    </button>
    <button
      v-for="([label, draft], index) in followUp ? t.promptStrip.follow : t.promptStrip.start"
      :key="draft"
      type="button"
      class="ai-suggestion"
      :title="draft"
      @click="emit('apply', draft)"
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

watch(() => props.followUp, syncFade, { flush: 'post' });
onMounted(() => {
  syncFade();
  if (stripRef.value && typeof ResizeObserver !== 'undefined') {
    observer = new ResizeObserver(syncFade);
    observer.observe(stripRef.value);
  }
});
onBeforeUnmount(() => observer?.disconnect());
</script>
