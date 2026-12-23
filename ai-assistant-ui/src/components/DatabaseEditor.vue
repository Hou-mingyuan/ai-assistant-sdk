<template>
  <div class="ai-db-editor">
    <div class="ai-db-edit" role="group" :aria-label="labels.question" @keydown="onKey">
      <div class="ai-db-edit-title">
        <AssistantIcon name="sliders-horizontal" :size="15" />
        <span>{{ labels.question }}</span>
        <button type="button" class="ai-db-cancel" @click="emit('cancel')">
          {{ labels.cancel }}
        </button>
      </div>
      <div class="ai-db-entry">
        <textarea
          ref="area"
          v-model="draft"
          :aria-label="labels.question"
          :aria-invalid="tooLong || undefined"
          autocomplete="off"
          spellcheck="false"
          rows="2"
        />
        <button type="button" class="ai-db-submit" :disabled="!request || tooLong" @click="submit">
          <AssistantIcon name="arrow-up" :size="16" />{{ labels.submit }}
        </button>
      </div>
      <p v-if="tooLong" role="status">{{ labels.tooLong.replace('{n}', String(limit)) }}</p>
    </div>
  </div>
</template>
<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import { en, type I18nMessages } from '../utils/i18n';
import { questionBody, revisedQuestion } from '../utils/databaseResult';
import AssistantIcon from './AssistantIcon.vue';
const props = defineProps<{ original: string; t: I18nMessages; limit?: number }>();
const emit = defineEmits<{ cancel: []; submit: [value: string] }>();
const labels = computed(() => props.t.database ?? en.database!);
const draft = ref(questionBody(props.original));
const request = computed(() => revisedQuestion(props.original, draft.value));
const tooLong = computed(
  () => !!props.limit && props.limit > 0 && request.value.length > props.limit,
);
const area = ref<HTMLTextAreaElement>();
onMounted(() => {
  area.value?.focus({ preventScroll: true });
  area.value?.setSelectionRange(draft.value.length, draft.value.length);
});
function submit() {
  if (request.value && !tooLong.value) emit('submit', request.value);
}
function onKey(event: KeyboardEvent) {
  if (event.isComposing || event.keyCode === 229) return;
  if (event.key === 'Escape') {
    event.preventDefault();
    event.stopPropagation();
    emit('cancel');
  } else if (
    event.target === area.value &&
    event.key === 'Enter' &&
    !event.shiftKey &&
    !event.ctrlKey &&
    !event.metaKey &&
    !event.altKey
  ) {
    event.preventDefault();
    submit();
  }
}
</script>
