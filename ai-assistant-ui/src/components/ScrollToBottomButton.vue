<template>
  <div class="ai-scroll-bottom-anchor">
    <button
      type="button"
      class="ai-scroll-bottom-btn"
      :class="{ 'is-streaming': streaming }"
      :aria-label="label"
      @click="$emit('click')"
    >
      <span v-if="streaming" class="ai-scroll-bottom-dot" aria-hidden="true" />
      <span v-if="streaming && streamingLabel" class="ai-scroll-bottom-text">{{
        streamingLabel
      }}</span>
      <AssistantIcon name="chevron-down" :size="streaming ? 14 : 16" aria-hidden="true" />
    </button>
  </div>
</template>

<script setup lang="ts">
import AssistantIcon from './AssistantIcon.vue';

defineProps<{
  label?: string;
  streaming?: boolean;
  streamingLabel?: string;
}>();
defineEmits<{ (e: 'click'): void }>();
</script>
