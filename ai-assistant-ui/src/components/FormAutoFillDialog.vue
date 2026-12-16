<template>
  <Teleport to="body">
    <Transition name="ai-modal">
      <div
        v-if="open"
        class="ai-personalize-overlay ai-form-fill-overlay"
        :class="{ 'ai-dark': isDark }"
        role="presentation"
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
              &times;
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
              {{ t.formFillReview?.invalid || 'Needs correction' }} · {{ invalidCount }}
              <span aria-hidden="true">↓</span>
            </button>
            <span class="ai-form-fill-counter"> {{ selectedCount }} / {{ matchedCount }} </span>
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
                  <th class="ai-form-fill-col-check"></th>
                  <th>{{ t.formFillColField || 'Field' }}</th>
                  <th>{{ t.formFillColCurrent || 'Current' }}</th>
                  <th>{{ t.formFillColNew || 'New value' }}</th>
                  <th class="ai-form-fill-col-conf">
                    {{ t.formFillColConfidence || 'Confidence' }}
                  </th>
                </tr>
              </thead>
              <tbody>
                <tr
                  v-for="(m, idx) in matches"
                  :key="m.pair.raw + '-' + idx"
                  :class="{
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
                      {{ m.pair.key }}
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
                      class="ai-form-fill-issue ai-choice-destination"
                    >
                      {{
                        t.formFillReview?.chooseTarget ||
                        'Several fields match. Choose a destination first.'
                      }}
                    </div>
                  </td>
                  <td
                    class="ai-form-fill-cell-current"
                    :data-label="t.formFillColCurrent || 'Current'"
                  >
                    <span v-if="m.field?.currentValue" class="ai-form-fill-value-text">
                      {{ currentLabel(m.field) }}
                    </span>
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
                        <span v-if="values[idx]?.issue" class="ai-form-fill-issue">{{
                          issueText(idx)
                        }}</span>
                        <span v-else-if="values[idx]?.value !== m.pair.value"
                          >{{ t.formFillReview?.preview || 'Will fill' }} ·
                          <strong>{{ values[idx]?.value }}</strong></span
                        >
                        <span
                          v-if="!values[idx]?.issue && !selectedIndices.has(idx) && edited.has(idx)"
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
                    <span v-if="!m.field" class="ai-form-fill-issue">{{
                      t.formFillReview?.targetRequired || 'Choose field'
                    }}</span>
                    <span v-else-if="values[idx]?.issue" class="ai-form-fill-issue">{{
                      t.formFillReview?.invalid || 'Needs correction'
                    }}</span>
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
                      <span class="ai-form-fill-conf-num">{{ Math.round(m.confidence) }}</span>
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
    </Transition>
  </Teleport>
</template>

<script setup lang="ts">
import { computed, ref, watch, onBeforeUnmount } from 'vue';
import { prepareTypedValue } from '../utils/formAutoFill/typedValue';
import FormChoicePicker from './FormChoicePicker.vue';
import { isChoice, describeChoice } from '../utils/formAutoFill/choiceValue';
import type { I18nMessages } from '../utils/i18n';
import type { FormField } from '../utils/formAutoFill/scanner';
import type { MatchResult } from '../utils/formAutoFill/matcher';

const props = defineProps<{
  open: boolean;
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
  (e: 'close'): void;
  (e: 'toggle', idx: number): void;
  (e: 'toggle-all', checked: boolean): void;
  (e: 'override', payload: { pairIdx: number; fieldId: string | null }): void;
  (e: 'edit-value', idx: number, value: string): void;
  (e: 'confirm'): void;
  (e: 'llm-match'): void;
}>();

const titleId = `ai-form-fill-title-${Math.random().toString(36).slice(2, 8)}`;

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
const dialog = ref<HTMLElement>();
let returnFocus: HTMLElement | null = null;
function releaseFocus(previous = dialog.value) {
  const origin = returnFocus;
  returnFocus = null;
  if (
    origin?.isConnected &&
    (document.activeElement === document.body || previous?.contains(document.activeElement))
  ) {
    origin.focus({ preventScroll: true });
  }
}
onBeforeUnmount(() => releaseFocus());
watch(
  dialog,
  (el, previous) => {
    if (el) {
      returnFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null;
      el.focus({ preventScroll: true });
    } else if (previous) {
      releaseFocus(previous);
    }
  },
  { flush: 'post' },
);
function trapTab(event: KeyboardEvent) {
  const el = dialog.value;
  if (!el) return;
  const focusable = Array.from(
    el.querySelectorAll<HTMLElement>(
      'button:enabled,input:enabled,select:enabled,summary,[tabindex="0"]',
    ),
  ).filter((item) => item.tagName === 'SUMMARY' || !item.closest('details:not([open])'));
  const first = focusable[0],
    last = focusable[focusable.length - 1];
  if (!first || !last) return;
  if (event.shiftKey && (document.activeElement === first || document.activeElement === el)) {
    event.preventDefault();
    last.focus();
  } else if (!event.shiftKey && document.activeElement === last) {
    event.preventDefault();
    first.focus();
  }
}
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

function confidenceDots(score: number): number {
  if (score >= 80) return 3;
  if (score >= 50) return 2;
  if (score >= 30) return 1;
  return 0;
}
</script>

<style>
.ai-form-fill-dialog {
  max-width: 720px;
  width: 92vw;
  max-height: 85vh;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.ai-form-fill-summary {
  margin: 0 16px 12px;
  font-size: 13px;
  color: var(--ai-color-text-secondary, #6b7280);
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.ai-form-fill-llm-hint {
  color: #d97706;
  font-size: 12px;
}
.ai-form-fill-ai-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  margin: 0 16px 12px;
  color: var(--ai-color-text-secondary);
  font-size: 12px;
}
.ai-form-fill-ai-error {
  margin: 0 16px 12px;
  color: var(--ai-color-danger, #dc2626);
  overflow-wrap: anywhere;
}
.ai-form-fill-table-badge {
  display: inline-block;
  padding: 1px 8px;
  border-radius: 999px;
  font-size: 11px;
  background: rgba(17, 17, 17, 0.12);
  color: #090909;
  width: fit-content;
}
.ai-form-fill-table-warn {
  color: #b45309;
  font-size: 12px;
}
.ai-form-fill-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 16px 12px;
  font-size: 13px;
}
.ai-form-fill-check {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  cursor: pointer;
}
.ai-form-fill-counter {
  color: var(--ai-color-text-tertiary, #9ca3af);
  font-variant-numeric: tabular-nums;
}
.ai-form-fill-table-wrapper {
  flex: 1;
  overflow: auto;
  overscroll-behavior: contain;
  -webkit-overflow-scrolling: touch;
  margin: 0 16px;
  border: 1px solid var(--ai-color-border, #e5e7eb);
  border-radius: 8px;
}
.ai-form-fill-table {
  width: 100%;
  min-width: 600px;
  border-collapse: collapse;
  font-size: 13px;
}
.ai-form-fill-table th,
.ai-form-fill-table td {
  padding: 8px 10px;
  text-align: left;
  vertical-align: top;
  border-bottom: 1px solid var(--ai-color-border, #e5e7eb);
}
.ai-form-fill-table th {
  background: var(--ai-color-surface, #f9fafb);
  font-weight: 500;
  font-size: 12px;
  color: var(--ai-color-text-secondary, #6b7280);
  position: sticky;
  top: 0;
  z-index: 1;
}
.ai-form-fill-col-check {
  width: 32px;
}
.ai-form-fill-col-conf {
  width: 110px;
  text-align: right;
}
.ai-form-fill-cell-field {
  min-width: 180px;
}
.ai-form-fill-pair-key {
  font-weight: 500;
}
.ai-form-fill-matched-label {
  margin-left: 4px;
  font-weight: 400;
  font-size: 12px;
  color: var(--ai-color-text-tertiary, #9ca3af);
}
.ai-form-fill-field-picker {
  margin-top: 4px;
  width: 100%;
  font-size: 12px;
  padding: 2px 4px;
  border: 1px solid var(--ai-color-border, #e5e7eb);
  border-radius: 4px;
  background: transparent;
  color: inherit;
}
.ai-form-fill-cell-current,
.ai-form-fill-cell-new {
  max-width: 220px;
  word-break: break-word;
}
.ai-form-fill-empty {
  color: var(--ai-color-text-tertiary, #9ca3af);
  font-style: italic;
}
.ai-form-fill-value-text {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12px;
}
.ai-form-fill-row-unmatched {
  opacity: 0.6;
}
.ai-form-fill-conf-badge {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 2px 6px;
  border-radius: 999px;
  font-size: 11px;
  font-variant-numeric: tabular-nums;
}
.ai-form-fill-conf-badge[data-level='high'] {
  background: rgba(34, 197, 94, 0.12);
  color: #15803d;
}
.ai-form-fill-conf-badge[data-level='medium'] {
  background: rgba(245, 158, 11, 0.14);
  color: #b45309;
}
.ai-form-fill-conf-badge[data-level='low'] {
  background: rgba(239, 68, 68, 0.14);
  color: #b91c1c;
}
.ai-form-fill-conf-dots {
  display: inline-flex;
  gap: 2px;
}
.ai-form-fill-conf-dots span {
  width: 6px;
  height: 6px;
  border-radius: 999px;
  background: currentColor;
  opacity: 0.25;
}
.ai-form-fill-conf-dots span.on {
  opacity: 1;
}
.ai-form-fill-empty-row {
  text-align: center;
  color: var(--ai-color-text-tertiary, #9ca3af);
  padding: 24px;
}
.ai-form-fill-footer {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  padding: 12px 16px;
  border-top: 1px solid var(--ai-color-border, #e5e7eb);
  margin-top: 12px;
}
.ai-form-fill-btn-secondary,
.ai-form-fill-btn-primary {
  padding: 6px 14px;
  border-radius: 6px;
  font-size: 13px;
  cursor: pointer;
  border: 1px solid transparent;
  background: transparent;
  color: inherit;
}
.ai-form-fill-btn-secondary {
  border-color: var(--ai-color-border, #e5e7eb);
}
.ai-form-fill-btn-primary {
  background: var(--ai-color-primary, #181818);
  color: #fff;
}
.ai-form-fill-btn-primary:disabled {
  background: var(--ai-color-border, #d1d5db);
  color: #6b7280;
  cursor: not-allowed;
}
@media (max-width: 700px) {
  .ai-form-fill-dialog {
    width: calc(100vw - 24px);
    max-height: calc(100dvh - 24px);
  }
  .ai-form-fill-summary {
    margin-inline: 12px;
  }
  .ai-form-fill-toolbar {
    padding-inline: 12px;
  }
  .ai-form-fill-check,
  .ai-form-fill-field-picker {
    min-height: 32px;
  }
  .ai-form-fill-table-wrapper {
    margin-inline: 12px;
  }
  .ai-form-fill-footer {
    padding: 10px 12px;
  }
  .ai-form-fill-btn-secondary,
  .ai-form-fill-btn-primary {
    min-height: 40px;
  }
}
.ai-dark.ai-form-fill-overlay .ai-form-fill-table th {
  background: rgba(255, 255, 255, 0.04);
}
.ai-dark.ai-form-fill-overlay .ai-form-fill-table th,
.ai-dark.ai-form-fill-overlay .ai-form-fill-table td {
  border-bottom-color: rgba(255, 255, 255, 0.08);
}
.ai-dark.ai-form-fill-overlay .ai-form-fill-field-picker {
  border-color: rgba(255, 255, 255, 0.12);
}
</style>
<style src="./styles/form-fill-review.css"></style>
