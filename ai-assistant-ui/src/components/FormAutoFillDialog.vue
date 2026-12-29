<template>
  <Teleport to="body">
    <Transition name="ai-modal">
      <div
        v-if="open"
        class="ai-personalize-overlay ai-form-fill-overlay"
        :data-ai-panel="panelId"
        :class="{ 'ai-dark': isDark }"
        role="presentation"
        @keydown="$emit('panel-keydown', $event)"
        @click.self="$emit('close')"
      >
        <div
          ref="dialog"
          class="ai-personalize-dialog ai-form-fill-dialog"
          tabindex="-1"
          role="dialog"
          aria-modal="true"
          :aria-labelledby="titleId"
          @keydown.tab="trapTab"
          @keydown="onDialogKeydown"
          @click.stop
        >
          <div class="ai-personalize-head">
            <h2 :id="titleId" class="ai-personalize-title">
              <svg
                aria-hidden="true"
                viewBox="0 0 24 24"
                width="20"
                height="20"
                fill="none"
                stroke="currentColor"
                stroke-width="1.8"
                stroke-linecap="round"
                stroke-linejoin="round"
              >
                <rect x="4" y="3" width="16" height="18" rx="3" />
                <path d="M8 8h8M8 12h4m-4 4h2m3 0 1.5 1.5L18 14" />
              </svg>
              {{ t.formFillDialogTitle || 'Auto-fill form fields' }}
            </h2>
            <button
              type="button"
              class="ai-personalize-close"
              :aria-label="t.closePanel"
              @click="$emit('close')"
            >
              <AssistantIcon name="x" :size="16" />
            </button>
          </div>

          <p class="ai-form-fill-summary">
            <span>{{ summaryText }}</span>
            <span v-if="tableInfo" class="ai-form-fill-table-badge">
              {{ tableSummaryText }}
            </span>
            <span v-if="tableInfo && tableInfo.truncatedRows > 0" class="ai-form-fill-table-warn">
              {{ tableTruncatedText }}
            </span>
            <span v-if="llmFallbackHinted" class="ai-form-fill-llm-hint">{{
              t.formFillLlmHint
            }}</span>
          </p>

          <div v-if="llmFallbackHinted || llmLoading" class="ai-form-fill-ai-actions">
            <button
              type="button"
              class="ai-form-fill-btn-secondary"
              :disabled="llmLoading"
              @click="$emit('llm-match')"
            >
              {{ llmLoading ? t.formFillAiMatching : t.formFillAiMatch }}
            </button>
            <span>{{ t.formFillAiDisclosure }}</span>
          </div>
          <p v-if="llmError" class="ai-form-fill-ai-error" role="alert">{{ llmError }}</p>

          <div class="ai-form-fill-toolbar">
            <label class="ai-form-fill-check">
              <input
                type="checkbox"
                :disabled="bulkRows.length === 0 || llmLoading"
                :checked="allChecked"
                :indeterminate.prop="someChecked && !allChecked"
                @change="onToggleAll"
              />
              <span>{{ t.formFillSelectAll || 'Select all matched' }}</span>
            </label>
            <button
              v-if="invalidCount"
              class="ai-form-fill-problems"
              type="button"
              :disabled="llmLoading"
              @click="reviewProblem"
            >
              <AssistantIcon name="triangle-alert" :size="13" />
              <span
                >{{ t.formFillReview?.invalid || 'Needs correction' }} · {{ invalidCount }}</span
              >
              <span aria-hidden="true">↓</span>
            </button>
            <span class="ai-form-fill-counter" :class="{ 'has-selection': selectedCount > 0 }">
              {{ selectedCounterText }}
            </span>
          </div>

          <div
            class="ai-form-fill-table-wrapper"
            role="region"
            :aria-label="t.formFillDialogTitle || 'Form field preview'"
            tabindex="0"
          >
            <table class="ai-form-fill-table">
              <thead>
                <tr>
                  <th scope="col" class="ai-form-fill-col-check"></th>
                  <th scope="col">{{ t.formFillColField || 'Field' }}</th>
                  <th scope="col">{{ t.formFillColCurrent || 'Current' }}</th>
                  <th scope="col">{{ t.formFillColNew || 'New value' }}</th>
                  <th scope="col" class="ai-form-fill-col-conf">
                    {{ t.formFillColConfidence || 'Confidence' }}
                  </th>
                </tr>
              </thead>
              <tbody>
                <tr
                  v-for="(m, idx) in matches"
                  :key="m.pair.raw + '-' + idx"
                  :class="{
                    'ai-form-fill-row-selected': canSelect(idx) && selectedIndices.has(idx),
                    'ai-form-fill-row-unmatched': !m.field,
                    'ai-form-fill-row-invalid': values[idx]?.issue || (!m.field && m.manualOnly),
                  }"
                >
                  <td>
                    <input
                      type="checkbox"
                      :checked="canSelect(idx) && selectedIndices.has(idx)"
                      :disabled="!canSelect(idx) || llmLoading"
                      :aria-label="rowCheckboxLabel(idx)"
                      @change="$emit('toggle', idx)"
                    />
                  </td>
                  <td class="ai-form-fill-cell-field">
                    <div
                      v-if="!m.field || destinations.get(m.field.id) !== m.pair.key"
                      class="ai-form-fill-pair-key"
                    >
                      <span>{{ m.pair.key }}</span>
                      <span
                        v-if="m.matchedLabel && m.matchedLabel !== m.pair.key"
                        class="ai-form-fill-matched-label"
                        :title="m.matchedLabel"
                      >
                        → {{ m.matchedLabel }}
                      </span>
                    </div>
                    <select
                      class="ai-form-fill-field-picker"
                      data-ai-fill-ignore
                      :aria-label="(t.formFillColField || 'Field') + ' · ' + m.pair.key"
                      :value="m.field?.id ?? ''"
                      :disabled="llmLoading"
                      :aria-describedby="
                        !m.field && m.manualOnly ? titleId + '-pick-' + idx : undefined
                      "
                      @change="onPickField(idx, ($event.target as HTMLSelectElement).value)"
                    >
                      <option value="">{{ t.formFillFieldNone || '(no field)' }}</option>
                      <option
                        v-for="f in availableFields"
                        :key="f.id"
                        :value="f.id"
                        :disabled="
                          isFieldUsedElsewhere(f.id, idx) ||
                          (!!m.candidateFieldIds && !m.candidateFieldIds.includes(f.id))
                        "
                      >
                        {{ destinations.get(f.id) }}
                      </option>
                    </select>
                    <div
                      v-if="!m.field && m.manualOnly"
                      :id="titleId + '-pick-' + idx"
                      class="ai-form-fill-issue-callout ai-choice-destination"
                    >
                      <AssistantIcon name="triangle-alert" :size="12" />
                      <span class="ai-form-fill-issue">
                        {{
                          t.formFillReview?.chooseTarget ||
                          'Several fields match. Choose a destination first.'
                        }}
                      </span>
                    </div>
                  </td>
                  <td
                    class="ai-form-fill-cell-current"
                    :data-label="t.formFillColCurrent || 'Current'"
                  >
                    <div v-if="m.field?.currentValue" class="ai-form-fill-current-wrap">
                      <span
                        class="ai-form-fill-value-text ai-form-fill-current-value"
                        :class="{ 'is-overwriting': isOverwritingRow(idx) }"
                      >
                        {{ currentLabel(m.field) }}
                      </span>
                      <span v-if="isOverwritingRow(idx)" class="ai-form-fill-overwrite-tag">
                        {{ reviewCopy.overwriteTag }}
                      </span>
                    </div>
                    <span v-else class="ai-form-fill-empty">
                      {{ t.formFillEmpty || '(empty)' }}
                    </span>
                  </td>
                  <td class="ai-form-fill-cell-new" :data-label="t.formFillColNew || 'New value'">
                    <template v-if="values[idx]">
                      <input
                        type="text"
                        data-ai-fill-ignore
                        class="ai-form-fill-editor"
                        :aria-label="(t.formFillColNew || 'New value') + ' · ' + m.pair.key"
                        :aria-invalid="!!values[idx]?.issue"
                        :aria-describedby="titleId + '-note-' + idx"
                        :value="m.pair.value"
                        :disabled="llmLoading"
                        autocomplete="off"
                        @input.stop="editDraft(idx, ($event.target as HTMLInputElement).value)"
                        @change.stop
                        @paste.stop
                      />
                      <span
                        :id="titleId + '-note-' + idx"
                        class="ai-form-fill-note"
                        aria-live="polite"
                      >
                        <span v-if="values[idx]?.issue" class="ai-form-fill-issue-callout">
                          <AssistantIcon name="triangle-alert" :size="12" />
                          <span class="ai-form-fill-issue">{{ issueText(idx) }}</span>
                        </span>
                        <span
                          v-else-if="values[idx]?.value !== m.pair.value"
                          class="ai-form-fill-preview-pill"
                        >
                          {{ t.formFillReview?.preview || 'Will fill' }} ·
                          <strong>{{ values[idx]?.value }}</strong>
                        </span>
                        <span
                          v-if="!values[idx]?.issue && !selectedIndices.has(idx) && edited.has(idx)"
                          class="ai-form-fill-reselect-hint"
                          >{{ t.formFillReview?.reselect || 'Select again after editing' }}</span
                        >
                      </span>
                      <FormChoicePicker
                        v-if="isChoice(m.field)"
                        :key="m.field.id"
                        :ref="(picker: unknown) => bindPicker(idx, picker)"
                        :field="m.field"
                        :title="m.pair.key"
                        :labels="t.formFillReview"
                        :aliases="optionAliases"
                        :choices="choicesFor(idx)"
                        :disabled="llmLoading"
                        @edit="(value: string) => editDraft(idx, value)"
                      />
                    </template>
                    <span v-else-if="m.field?.type === 'password'" class="ai-form-fill-value-text"
                      >••••••</span
                    >
                    <span v-else class="ai-form-fill-value-text">{{ truncate(m.pair.value) }}</span>
                  </td>
                  <td class="ai-form-fill-cell-conf">
                    <span v-if="!m.field" class="ai-form-fill-status-pill is-issue">
                      <AssistantIcon name="triangle-alert" :size="12" />
                      <span class="ai-form-fill-issue">{{
                        t.formFillReview?.targetRequired || 'Choose field'
                      }}</span>
                    </span>
                    <span v-else-if="values[idx]?.issue" class="ai-form-fill-status-pill is-issue">
                      <AssistantIcon name="triangle-alert" :size="12" />
                      <span class="ai-form-fill-issue">{{
                        t.formFillReview?.invalid || 'Needs correction'
                      }}</span>
                    </span>
                    <span
                      v-else-if="isChoice(m.field)"
                      class="ai-choice-status"
                      :class="{ 'is-selected': selectedIndices.has(idx) }"
                    >
                      {{
                        selectedIndices.has(idx)
                          ? t.formFillReview?.selected || 'Selected'
                          : t.formFillReview?.ready || 'Ready'
                      }}
                    </span>
                    <span
                      v-else
                      class="ai-form-fill-conf-badge"
                      :data-level="confidenceLevel(m.confidence)"
                    >
                      <span class="ai-form-fill-conf-dots" aria-hidden="true">
                        <span
                          v-for="n in 3"
                          :key="n"
                          :class="{ on: confidenceDots(m.confidence) >= n }"
                        />
                      </span>
                      <span class="ai-form-fill-conf-num">{{ Math.round(m.confidence) }}%</span>
                      <span class="ai-form-fill-conf-label">{{
                        confidenceLabel(m.confidence)
                      }}</span>
                    </span>
                  </td>
                </tr>
                <tr v-if="matches.length === 0">
                  <td colspan="5" class="ai-form-fill-empty-row">
                    {{ t.formFillNoPairs || 'No key:value pairs detected.' }}
                  </td>
                </tr>
              </tbody>
            </table>
          </div>

          <div class="ai-form-fill-footer">
            <div class="ai-form-fill-footer-meta">
              <span
                class="ai-form-fill-footer-count"
                :class="{ 'has-selection': selectedCount > 0 }"
              >
                {{ selectedCounterText }}
              </span>
              <span class="ai-form-fill-kbd-hints" aria-hidden="true">
                <span class="ai-form-fill-kbd-hint">
                  <kbd>Ctrl+Enter</kbd> {{ reviewCopy.applyHint }}
                </span>
                <span class="ai-form-fill-kbd-hint">
                  <kbd>Esc</kbd> {{ reviewCopy.closeHint }}
                </span>
              </span>
            </div>
            <div class="ai-form-fill-footer-actions">
              <button type="button" class="ai-form-fill-btn-secondary" @click="$emit('close')">
                {{ t.formFillCancel || 'Cancel' }}
              </button>
              <button
                type="button"
                class="ai-form-fill-btn-primary"
                :disabled="selectedCount === 0 || llmLoading"
                @click="$emit('confirm')"
              >
                {{ confirmLabel }}
              </button>
            </div>
          </div>
        </div>
      </div>
    </Transition>
  </Teleport>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import AssistantIcon from './AssistantIcon.vue';
import { useDialogFocus } from '../composables/useDialogFocus';
import { prepareTypedValue } from '../utils/formAutoFill/typedValue';
import FormChoicePicker from './FormChoicePicker.vue';
import { isChoice, describeChoice } from '../utils/formAutoFill/choiceValue';
import type { I18nMessages, Locale } from '../utils/i18n';
import type { FormField } from '../utils/formAutoFill/scanner';
import type { MatchResult } from '../utils/formAutoFill/matcher';

const props = defineProps<{
  open: boolean;
  panelId?: string;
  isDark: boolean;
  t: I18nMessages;
  matches: MatchResult[];
  selectedIndices: Set<number>;
  optionAliases?: Record<string, string[]>;
  availableFields: FormField[];
  llmFallbackHinted: boolean;
  llmLoading?: boolean;
  llmError?: string;
  tableInfo: {
    headers: string[];
    dataRowCount: number;
    formRowCount: number;
    truncatedRows: number;
  } | null;
}>();

const emit = defineEmits<{
  (e: 'panel-keydown', event: KeyboardEvent): void;
  (e: 'close'): void;
  (e: 'toggle', idx: number): void;
  (e: 'toggle-all', checked: boolean): void;
  (e: 'override', payload: { pairIdx: number; fieldId: string | null }): void;
  (e: 'edit-value', idx: number, value: string): void;
  (e: 'confirm'): void;
  (e: 'llm-match'): void;
}>();

const titleId = `ai-form-fill-title-${Math.random().toString(36).slice(2, 8)}`;

const REVIEW_COPY: Record<
  Locale,
  {
    selectedCount: (selected: number, matched: number) => string;
    confHigh: string;
    confMedium: string;
    confLow: string;
    overwriteTag: string;
    applyHint: string;
    closeHint: string;
  }
> = {
  zh: {
    selectedCount: (selected, matched) => `已选 ${selected} / ${matched} 项`,
    confHigh: '高',
    confMedium: '中',
    confLow: '低',
    overwriteTag: '将覆盖',
    applyHint: '应用',
    closeHint: '关闭',
  },
  en: {
    selectedCount: (selected, matched) => `${selected} / ${matched} selected`,
    confHigh: 'High',
    confMedium: 'Med',
    confLow: 'Low',
    overwriteTag: 'Overwrites',
    applyHint: 'Apply',
    closeHint: 'Close',
  },
  ja: {
    selectedCount: (selected, matched) => `${selected} / ${matched} 件選択`,
    confHigh: '高',
    confMedium: '中',
    confLow: '低',
    overwriteTag: '上書き',
    applyHint: '適用',
    closeHint: '閉じる',
  },
  ko: {
    selectedCount: (selected, matched) => `${selected} / ${matched}개 선택`,
    confHigh: '높음',
    confMedium: '보통',
    confLow: '낮음',
    overwriteTag: '덮어쓰기',
    applyHint: '적용',
    closeHint: '닫기',
  },
};

const effectiveLocale = computed<Locale>(() => {
  const sample = `${props.t.formFillDialogTitle ?? ''} ${props.t.formFillCancel ?? ''} ${props.t.formFillSelectRowTemplate ?? ''}`;
  if (/[\u3040-\u30ff]/.test(sample)) return 'ja';
  if (/[\uac00-\ud7af]/.test(sample)) return 'ko';
  if (/[\u4e00-\u9fff]/.test(sample)) return 'zh';
  return 'en';
});

const reviewCopy = computed(() => REVIEW_COPY[effectiveLocale.value]);

const matchedCount = computed(() => props.matches.filter((m) => m.field).length);
const values = computed(() =>
  props.matches.map((m) => prepareTypedValue(m.field, m.pair.value, props.optionAliases)),
);
function currentLabel(field: FormField) {
  if (field.type === 'password') return '••••••';
  if (isChoice(field) && field.selectedIndices) {
    return field.selectedIndices
      .map((idx) => field.options[idx])
      .filter(Boolean)
      .map(describeChoice)
      .join(' · ');
  }
  return truncate(field.currentValue);
}
function choicesFor(index: number) {
  const plan = values.value[index];
  return plan && 'choices' in plan ? plan.choices : [];
}
const pickers = new Map<number, InstanceType<typeof FormChoicePicker>>();
function bindPicker(idx: number, picker: unknown) {
  if (picker) pickers.set(idx, picker as InstanceType<typeof FormChoicePicker>);
  else pickers.delete(idx);
}
function reviewProblem() {
  const index = props.matches.findIndex(
    (m, i) => (!m.field && m.manualOnly) || values.value[i]?.issue,
  );
  const row = dialog.value?.querySelectorAll<HTMLElement>('tbody tr')[index];
  if (!row) return;
  const picker = pickers.get(index);
  if (picker) void picker.review();
  else
    (
      row.querySelector<HTMLElement>('.ai-form-fill-editor') ?? row.querySelector('select')
    )?.focus();
  row.scrollIntoView?.({ block: 'center', behavior: 'instant' });
}
const invalidCount = computed(
  () => props.matches.filter((m, i) => (!m.field && m.manualOnly) || values.value[i]?.issue).length,
);
const bulkRows = computed(() =>
  props.matches.flatMap((m, i) => (canSelect(i) && m.field?.type !== 'password' ? [i] : [])),
);
function canSelect(idx: number) {
  return !!props.matches[idx]?.field && !values.value[idx]?.issue;
}
const selectedCount = computed(() => [...props.selectedIndices].filter(canSelect).length);
const edited = ref(new Set<number>());
const { dialog, trapTab } = useDialogFocus();
watch(
  () => props.open,
  () => edited.value.clear(),
);
function issueText(index: number) {
  const issue = values.value[index]?.issue;
  return issue ? props.t.formFillReview?.[issue] || 'Check this value' : '';
}
function editDraft(index: number, value: string) {
  edited.value.add(index);
  emit('edit-value', index, value);
}

const allChecked = computed(
  () => bulkRows.value.length > 0 && bulkRows.value.every((i) => props.selectedIndices.has(i)),
);
const someChecked = computed(
  () => bulkRows.value.some((i) => props.selectedIndices.has(i)) && !allChecked.value,
);

const summaryText = computed(() => {
  const tpl = props.t.formFillSummaryTemplate || '{matched} of {total} pairs matched';
  const total = props.matches.length;
  return tpl.replace('{matched}', String(matchedCount.value)).replace('{total}', String(total));
});

const tableSummaryText = computed(() => {
  if (!props.tableInfo) return '';
  const tpl =
    props.t.formFillTableSummary || 'Table mode · {dataRows} × {cols} → {formRows} form rows';
  const cols = props.tableInfo.headers.length;
  const usedFormRows = Math.max(0, props.tableInfo.dataRowCount - props.tableInfo.truncatedRows);
  return tpl
    .replace('{dataRows}', String(props.tableInfo.dataRowCount))
    .replace('{cols}', String(cols))
    .replace('{formRows}', String(usedFormRows));
});

const tableTruncatedText = computed(() => {
  if (!props.tableInfo) return '';
  const tpl =
    props.t.formFillTableTruncated ||
    '{n} pasted row(s) skipped — form has no slot (configure onAddRow to grow)';
  return tpl.replace('{n}', String(props.tableInfo.truncatedRows));
});

const confirmLabel = computed(() => {
  const tpl = props.t.formFillConfirmTemplate || 'Fill {n} field(s)';
  return tpl.replace('{n}', String(selectedCount.value));
});

const selectedCounterText = computed(() =>
  reviewCopy.value.selectedCount(selectedCount.value, matchedCount.value),
);

function isOverwritingRow(idx: number): boolean {
  const match = props.matches[idx];
  const field = match?.field;
  if (!field || !field.currentValue || field.type === 'password') return false;
  if (!canSelect(idx) || !props.selectedIndices.has(idx)) return false;
  const proposed = values.value[idx]?.value ?? match.pair.value;
  return field.currentValue !== proposed;
}

function onDialogKeydown(event: KeyboardEvent) {
  if (event.defaultPrevented || event.isComposing || event.keyCode === 229) return;
  if ((event.ctrlKey || event.metaKey) && event.key === 'Enter') {
    if (props.llmLoading || selectedCount.value === 0) return;
    const target = event.target as HTMLElement | null;
    if (
      target instanceof HTMLSelectElement ||
      target?.closest?.('details.ai-choice-options[open]')
    ) {
      return;
    }
    event.preventDefault();
    event.stopPropagation();
    emit('confirm');
    return;
  }
  if (event.key === 'Escape') {
    event.preventDefault();
    event.stopPropagation();
    emit('close');
  }
}

function onToggleAll(e: Event) {
  emit('toggle-all', (e.target as HTMLInputElement).checked);
}

function onPickField(pairIdx: number, fieldId: string) {
  edited.value.add(pairIdx);
  emit('override', { pairIdx, fieldId: fieldId === '' ? null : fieldId });
}

function rowCheckboxLabel(idx: number): string {
  const tpl = props.t.formFillSelectRowTemplate || 'Select row {n}';
  return tpl.replace('{n}', String(idx + 1));
}

function isFieldUsedElsewhere(fieldId: string, currentPairIdx: number): boolean {
  for (let i = 0; i < props.matches.length; i++) {
    if (i === currentPairIdx) continue;
    if (props.matches[i]?.field?.id === fieldId) return true;
  }
  return false;
}

const destinations = computed(() => {
  const names = props.availableFields.map((f) => f.destination || f.labels[0] || f.id);
  const counts = new Map<string, number>();
  const seen = new Map<string, number>();
  for (const name of names) counts.set(name, (counts.get(name) ?? 0) + 1);
  return new Map(
    props.availableFields.map((f, i) => {
      const name = names[i];
      const index = (seen.get(name) ?? 0) + 1;
      seen.set(name, index);
      return [f.id, counts.get(name)! > 1 ? name + ' · #' + index : name];
    }),
  );
});

function truncate(s: string, max = 60): string {
  if (!s) return '';
  if (s.length <= max) return s;
  return `${s.slice(0, max)}…`;
}

function confidenceLevel(score: number): 'high' | 'medium' | 'low' {
  if (score >= 80) return 'high';
  if (score >= 50) return 'medium';
  return 'low';
}

function confidenceLabel(score: number): string {
  const level = confidenceLevel(score);
  if (level === 'high') return reviewCopy.value.confHigh;
  if (level === 'medium') return reviewCopy.value.confMedium;
  return reviewCopy.value.confLow;
}

function confidenceDots(score: number): number {
  if (score >= 80) return 3;
  if (score >= 50) return 2;
  if (score >= 30) return 1;
  return 0;
}
</script>

<style src="./styles/form-fill-review.css"></style>
