<template>
  <details ref="details" class="ai-choice-options" @toggle="onToggle" @keydown.esc="collapse">
    <summary :aria-label="(labels?.choose || 'Choose options') + ' · ' + title">
      {{ labels?.choose || 'Choose options' }}
    </summary>
    <template v-if="expanded">
      <input
        v-if="field.options.length > 8"
        v-model="filter"
        type="search"
        data-ai-fill-ignore
        class="ai-choice-search"
        autocomplete="off"
        :disabled="disabled"
        :aria-label="(labels?.search || 'Find an option') + ' · ' + title"
        :placeholder="labels?.search || 'Find an option'"
        @input.stop
        @change.stop
        @paste.stop
      />
      <div class="ai-choice-results">
        <button
          v-for="(option, i) in filtered.slice(0, limit)"
          :key="i + ':' + option.value"
          type="button"
          :disabled="disabled || !tokens.get(option.value)"
          :aria-pressed="selected.has(option.value)"
          @click="pick(option.value)"
        >
          {{ describeChoice(option) || '—' }}
        </button>
        <button v-if="filtered.length > limit" type="button" @click="limit += pageSize">
          {{ labels?.more || 'Show more' }}
        </button>
        <span v-if="!filtered.length" role="status">{{
          labels?.empty || 'No matching options'
        }}</span>
      </div>
    </template>
  </details>
</template>

<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue';
import type { I18nMessages } from '../utils/i18n';
import type { FormField } from '../utils/formAutoFill/scanner';
import {
  choiceTokens,
  describeChoice,
  prepareChoices,
  type ChoicePlan,
} from '../utils/formAutoFill/choiceValue';

const props = defineProps<{
  field: FormField;
  title: string;
  labels?: I18nMessages['formFillReview'];
  aliases?: Record<string, string[]>;
  choices: ChoicePlan['choices'];
  disabled?: boolean;
}>();
const emit = defineEmits<{ (e: 'edit', raw: string): void }>();
const details = ref<HTMLDetailsElement>();
const expanded = ref(false);
const filter = ref('');
const pageSize = 36;
const limit = ref(pageSize);
const selected = computed(() => new Set(props.choices.map((o) => o.value)));
const tokens = computed(() => choiceTokens(props.field));
const filtered = computed(() => {
  const query = filter.value.trim().toLowerCase();
  return query
    ? props.field.options.filter((o) => describeChoice(o).toLowerCase().includes(query))
    : props.field.options;
});
watch(filter, () => {
  limit.value = pageSize;
});
function onToggle() {
  expanded.value = !!details.value?.open;
  if (!expanded.value) {
    filter.value = '';
    limit.value = pageSize;
  }
}
function collapse(event: KeyboardEvent) {
  if (!details.value?.open || event.isComposing) return;
  event.stopPropagation();
  event.preventDefault();
  if (filter.value && event.target instanceof HTMLInputElement) {
    filter.value = '';
    return;
  }
  details.value.open = false;
  details.value.querySelector('summary')?.focus();
}
async function review() {
  if (!details.value) return;
  details.value.open = true;
  onToggle();
  await nextTick();
  const first = details.value?.querySelector<HTMLElement>('input:enabled,button:enabled');
  (first ?? details.value?.querySelector('summary'))?.focus();
}
defineExpose({ review });

function pick(value: string) {
  const field = props.field;
  const multi =
    field.type === 'checkbox' || (field.el instanceof HTMLSelectElement && field.el.multiple);
  const next = new Set(multi ? selected.value : []);
  if (next.has(value)) next.delete(value);
  else next.add(value);
  const parts = Array.from(next, (v) => tokens.value.get(v));
  if (parts.some((token) => !token)) return;
  // Avoid spellings which collide with composite aliases, e.g. the option "a;b".
  const joined = ['; ', '、', ', ', ' | '].map((sep) => parts.join(sep));
  const raw = joined.find((candidate) => {
    const plan = prepareChoices(field, candidate, props.aliases);
    return (
      !plan.issue &&
      plan.choices.length === next.size &&
      plan.choices.every((o) => next.has(o.value))
    );
  });
  emit('edit', raw ?? joined[0]);
}
</script>
