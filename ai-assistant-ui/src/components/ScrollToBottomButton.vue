<template>
  <div class="ai-scroll-bottom-anchor">
    <button type="button" class="ai-scroll-bottom-btn" :aria-label="label" @click="$emit('click')">
      <AssistantIcon name="chevron-down" :size="16" aria-hidden="true" />
    </button>
  </div>
</template>

<script setup lang="ts">
import AssistantIcon from './AssistantIcon.vue';

defineProps<{ label?: string }>();
defineEmits<{ (e: 'click'): void }>();
</script>
