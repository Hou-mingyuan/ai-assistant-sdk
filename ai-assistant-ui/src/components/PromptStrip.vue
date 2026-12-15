<template>
  <div v-if="t.promptStrip" class="ai-prompts">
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
import AssistantIcon from './AssistantIcon.vue';
import type { I18nMessages } from '../utils/i18n/types';

defineProps<{ t: I18nMessages; followUp: boolean }>();
const emit = defineEmits<{ apply: [text: string]; upload: [] }>();
const startIcons = ['file-text', 'pen-line', 'languages'];
const followIcons = ['list', 'columns-3', 'list-checks'];
</script>
