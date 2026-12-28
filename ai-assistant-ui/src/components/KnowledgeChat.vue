<template>
  <KnowledgeDocumentPicker
    :base-url="baseUrl"
    :token="token"
    :collection="collection"
    :copy="copy"
    :document="selected"
    :disabled="pending || editingParty || !!replacement"
    :stale="!!stale"
    @browse="browse"
    @select="choose"
    @denied="failed"
  />
  <div
    ref="viewport"
    class="ai-body ai-kb-body"
    :class="{ 'ai-kb-offstage': browsing }"
    :inert="browsing"
  >
    <div class="ai-thread ai-kb-thread">
      <div v-if="!turns.length && !pending" class="ai-kb-intro">
        <span><AssistantIcon name="library" :size="20" /></span>
        <div>
          <strong>{{ label || collection || copy.defaultName }}</strong>
          <p>{{ copy.hint }}</p>
        </div>
      </div>
      <article v-for="(turn, index) in turns" :key="turn.id" class="ai-kb-turn">
        <div class="ai-kb-question">
          <small v-if="turn.document" class="ai-kb-turn-doc" :title="turn.document.sourceName">
            <AssistantIcon name="file-text" :size="12" />{{ turn.document.sourceName }} · v{{
              turn.document.version
            }}
          </small>
          {{ turn.question
          }}<small v-if="turn.asOf && turn.asOf !== turn.result.refinement?.asOf"
            >{{ copy.date }} · {{ turn.asOf }}</small
          >
        </div>
        <div
          class="ai-kb-state"
          :class="{ checked: turn.result.groundingStatus === 'claims_model_checked' }"
        >
          <AssistantIcon
            :name="
              turn.result.groundingStatus === 'claims_model_checked'
                ? 'square-check-big'
                : 'book-open'
            "
            :size="14"
          />
          {{ copy[turn.result.groundingStatus] }}
          <time
            v-if="turn.result.refinement?.asOf"
            :datetime="turn.result.refinement.asOf"
            :title="copy.date"
          >
            {{ turn.result.refinement.asOf }}
          </time>
        </div>
        <KnowledgeSources
          :result="turn.result"
          :copy="copy"
          :can-choose="!pending && !editingParty && !replacement"
          @choose="
            (s) => choose({ id: s.documentId, version: s.version, sourceName: s.sourceName })
          "
        />
        <div v-if="!pending && !suggestion && !editingParty" class="ai-kb-actions">
          <button type="button" @click="prepare(turn, false)">
            <AssistantIcon name="pen-line" :size="13" />{{ copy.edit }}
          </button>
          <button
            v-if="turn.result.modelCalled && index === turns.length - 1"
            type="button"
            @click="prepare(turn, true)"
          >
            <AssistantIcon name="message-circle" :size="13" />{{ copy.follow }}
          </button>
        </div>
      </article>
      <p v-if="turns.length >= 6" class="ai-kb-window-note" role="status">
        {{
          copy.turnWindowHint
            .replace('{n}', String(turns.length))
            .replace('{max}', '8')
        }}
      </p>
      <div v-if="pending" class="ai-kb-pending" role="status"><span></span>{{ copy.loading }}</div>
    </div>
  </div>

  <div
    class="ai-footer ai-kb-footer"
    :class="{ 'ai-kb-offstage': browsing }"
    :inert="browsing"
    @keydown.esc="dismissEditor"
  >
    <div
      v-if="suggestion"
      class="ai-kb-suggestion"
      role="group"
      :aria-label="copy.followSuggestion"
    >
      <div class="ai-kb-suggestion-heading">
        <AssistantIcon name="message-circle" :size="15" />
        <strong>{{ copy.followSuggestion }}</strong>
        <span :class="{ 'is-updated': changedDay }" :title="copy.date">{{
          suggestion.currentYear ? copy.newThisYear : suggestion.asOf || copy.today
        }}</span>
      </div>
      <p aria-live="polite">
        <template v-for="(part, index) in preview" :key="index">
          <mark v-if="part.changed">{{ part.text }}</mark
          ><template v-else>{{ part.text }}</template>
        </template>
      </p>
      <div class="ai-kb-suggestion-actions">
        <button type="button" class="ai-kb-keep" @click="keepOriginal">
          {{ copy.keepOriginal }}
        </button>
        <button ref="useDraft" type="button" class="ai-kb-use" @click="apply(suggestion)">
          <AssistantIcon name="check" :size="14" />{{ copy.reviewDraft }}
        </button>
      </div>
    </div>
    <div v-if="replacement" class="ai-kb-replace" role="group">
      <span>{{ copy.replace }}</span>
      <button ref="keepButton" type="button" @click="keepDraft">
        {{ copy.keep }}
      </button>
      <button type="button" @click="apply(replacement)">{{ copy.use }}</button>
    </div>
    <div
      v-if="!suggestion && (notice || stale || tooLong || missingDate)"
      class="ai-kb-hint"
      role="status"
    >
      {{ stale || (tooLong ? copy.limit : missingDate ? dateHint : notice) }}
      <button
        v-if="retry && !tooLong && !editingParty && !replacement && !browsing"
        type="button"
        @click="ask"
      >
        {{ copy.again }}
      </button>
    </div>
    <div class="ai-footer-input-row">
      <textarea
        ref="input"
        v-model="question"
        class="ai-footer-textarea"
        :placeholder="copy.placeholder"
        :aria-label="copy.placeholder"
        :readonly="pending || editingParty"
        :aria-invalid="tooLong"
        rows="2"
        autocomplete="off"
        @keydown="keydown"
        @paste.stop
        @input="edited"
      />
      <div
        v-if="editingParty"
        class="ai-kb-party-editor"
        role="group"
        :aria-label="copy.adjustPeople"
      >
        <div class="ai-kb-stepper">
          <button
            type="button"
            :aria-label="copy.fewerPeople"
            :disabled="!count || count <= 1"
            @click="step(-1)"
          >
            −
          </button>
          <input
            ref="numberInput"
            v-model="countText"
            type="text"
            inputmode="numeric"
            data-ai-fill-ignore
            autocomplete="off"
            :aria-label="copy.people"
            :aria-invalid="!count"
            @keydown="editKey"
            @paste.stop
            @input.stop
          />
          <button
            type="button"
            class="ai-kb-party-plus"
            :aria-label="copy.morePeople"
            :disabled="!count || count >= 9999"
            @click="step(1)"
          >
            +
          </button>
        </div>
        <button type="button" class="ai-kb-keep" @click="cancelParty">{{ copy.cancel }}</button>
        <button
          type="button"
          class="ai-kb-party-apply"
          :disabled="!updatedQuestion"
          @click="commitParty"
        >
          {{ copy.apply }}
        </button>
        <small v-if="!updatedQuestion" role="status">{{
          count ? copy.limit : copy.invalidPeople
        }}</small>
      </div>
      <div v-show="!editingParty" class="ai-kb-tools">
        <label class="ai-kb-calendar" :class="{ required: missingDate }">
          <span>{{ copy.date }}</span>
          <input
            ref="calendar"
            v-model="asOf"
            type="date"
            :required="requireDate"
            :title="requireDate ? copy.clarify : copy.today"
            min="0001-01-01"
            max="9999-12-31"
            :disabled="pending"
            :aria-label="copy.date"
            @input="dateEdited"
          />
        </label>
        <button
          v-if="asOf"
          :disabled="pending"
          type="button"
          :aria-label="copy.clearDate"
          :title="copy.clearDate"
          @click="
            asOf = '';
            clearFixedDay();
          "
        >
          <AssistantIcon name="x" :size="14" />
        </button>
        <button
          v-if="party && !pending && !suggestion && !replacement"
          ref="partyToggle"
          class="ai-kb-party-toggle"
          type="button"
          :aria-label="copy.adjustPeople + ' · ' + party.size"
          :title="copy.adjustPeople"
          @click="openParty"
        >
          <AssistantIcon name="user" :size="14" />
          <span>{{ copy.people }}</span
          ><b>{{ party.size }}</b>
          <AssistantIcon name="pencil" :size="12" />
        </button>
        <span v-if="question.length > 460">{{ question.length }}/512</span>
        <span class="ai-send-control">
          <button
            v-if="pending"
            type="button"
            class="ai-send ai-kb-stop"
            :aria-label="stopLabel"
            :title="stopLabel"
            @click="cancel"
          >
            <span></span>
          </button>
          <button
            v-else
            type="button"
            class="ai-send"
            :aria-label="sendLabel"
            :title="sendLabel"
            :disabled="
              !question.trim() ||
              !!stale ||
              missingDate ||
              tooLong ||
              !!replacement ||
              !!suggestion ||
              editingParty
            "
            @click="ask"
          >
            <AssistantIcon name="arrow-up" :size="19" />
          </button>
        </span>
      </div>
    </div>
    <div class="ai-sr-only" aria-live="polite">{{ announcement }}</div>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue';
import {
  AiAssistantApiError,
  answerKnowledge,
  type KnowledgeAnswerResult,
  type KnowledgeDocument,
} from '../utils/api';
import {
  findParty,
  followUpDraft,
  replaceParty,
  partyValue,
  type KnowledgeDraft as Draft,
} from '../utils/knowledgeDraft';
import type { KnowledgeLabels } from '../utils/knowledgeLabels';
import AssistantIcon from './AssistantIcon.vue';
import KnowledgeSources from './KnowledgeSources.vue';
import KnowledgeDocumentPicker from './KnowledgeDocumentPicker.vue';
import type { KnowledgeDraftDocument } from '../entries/launcher';

const props = defineProps<{
  initialDraft?: { text: string; source: KnowledgeDraftDocument };
  baseUrl: string;
  token?: string;
  collection?: string;
  label?: string;
  copy: KnowledgeLabels;
  sendLabel: string;
  stopLabel: string;
}>();
type Selection = Pick<KnowledgeDocument, 'id' | 'version' | 'sourceName'>;
type Turn = Draft & { id: number; result: KnowledgeAnswerResult; document: Selection | null };
const selected = shallowRef<Selection | null>(null);
const browsing = ref(false);
// Old turns can still contain buttons for a deleted or superseded version.
// Keep their status in memory for this panel, even after choosing another file.
const invalidVersions = new Map<string, string>();
const versionKey = (file: Pick<Selection, 'id' | 'version'>) => file.id + ':' + file.version;
const stale = ref('');
const viewport = ref<HTMLElement>();
const input = ref<HTMLTextAreaElement>();
const calendar = ref<HTMLInputElement>();
const turns = shallowRef<Turn[]>([]);
// Each of the eight retained turns can link to six sources. Keep those warnings
// plus the eight most recent failures that no longer have a visible citation.
function trimInvalidVersions() {
  if (invalidVersions.size <= 8) return;
  const visible = new Set<string>();
  for (const turn of turns.value) {
    for (const source of turn.result.evidence) {
      visible.add(versionKey({ id: source.documentId, version: source.version }));
    }
  }
  const hidden = [...invalidVersions.keys()].filter((key) => !visible.has(key));
  for (const key of hidden.slice(0, -8)) invalidVersions.delete(key);
}
const question = ref('');
const asOf = ref('');
const requireDate = ref(false);
const missingDate = computed(() => requireDate.value && !asOf.value);
const restoredSubject = ref('');
const dateHint = computed(() =>
  restoredSubject.value && restoredSubject.value === question.value
    ? props.copy.clarifyPrevious
    : props.copy.clarify,
);
const tooLong = computed(() => question.value.length > 512);
const replacement = ref<Draft | null>(null);
const notice = ref('');
const announcement = ref('');
const retry = ref(false);
const active = shallowRef<AbortController | null>(null);
const pending = computed(() => !!active.value);
const useDraft = ref<HTMLButtonElement>();
const keepButton = ref<HTMLButtonElement>();
const partyToggle = ref<HTMLButtonElement>();
const numberInput = ref<HTMLInputElement>();
const countText = ref('');
const count = computed(() => partyValue(countText.value));
const party = computed(() => findParty(question.value));
const editingParty = ref(false);
const updatedQuestion = computed(() =>
  party.value && count.value ? replaceParty(question.value, party.value, count.value) : null,
);
const keepShort = ref(false);
const dayCleared = ref(false);
function sameSource(a: Selection | null, b: Selection | null) {
  return a?.id === b?.id && a?.version === b?.version;
}
function browse(value: boolean) {
  browsing.value = value;
}
function choose(file: Selection | null) {
  if (pending.value || editingParty.value || replacement.value) return;
  if (!sameSource(selected.value, file)) {
    restoredSubject.value = '';
    keepShort.value = true;
  }
  selected.value = file;
  notice.value = '';
  stale.value = file ? invalidVersions.get(versionKey(file)) || '' : '';
  retry.value = false;
  announcement.value = file
    ? props.copy.useFile + ' · ' + file.sourceName + ' · v' + file.version
    : props.copy.allFiles;
  focus();
}
const lastAnswer = computed(() => {
  const last = turns.value[turns.value.length - 1];
  return last && !stale.value && sameSource(last.document, selected.value)
    ? last.result
    : undefined;
});
const suggestion = computed(() => {
  const last = lastAnswer.value;
  if (
    !last?.modelCalled ||
    !last.refinement ||
    keepShort.value ||
    pending.value ||
    editingParty.value ||
    replacement.value ||
    requireDate.value ||
    tooLong.value ||
    !['claims_model_checked', 'evidence_provided_unverified'].includes(last.groundingStatus)
  )
    return null;
  const basis = last.refinement;
  return followUpDraft(
    question.value,
    asOf.value,
    dayCleared.value ? { ...basis, basis: 'DEFAULT' } : basis,
  );
});
const preview = computed(() => {
  const draft = suggestion.value;
  if (!draft) return [];
  const parts: { text: string; changed: boolean }[] = [];
  let offset = 0;
  for (const change of draft.changes || []) {
    if (offset < change.start)
      parts.push({ text: draft.question.slice(offset, change.start), changed: false });
    parts.push({ text: draft.question.slice(change.start, change.end), changed: true });
    offset = change.end;
  }
  if (offset < draft.question.length)
    parts.push({ text: draft.question.slice(offset), changed: false });
  return parts;
});
const changedDay = computed(
  () =>
    suggestion.value?.currentYear ||
    (!!suggestion.value?.asOf && suggestion.value.asOf !== lastAnswer.value?.refinement?.asOf),
);
let sequence = 0;

function focus() {
  void nextTick(() => input.value?.focus({ preventScroll: true }));
}
function scroll() {
  void nextTick(() => {
    if (viewport.value) viewport.value.scrollTop = viewport.value.scrollHeight;
  });
}
function keepOriginal() {
  keepShort.value = true;
  focus();
}
function dateEdited(event: Event) {
  dayCleared.value = !(event.target as HTMLInputElement).value;
  edited();
}
function clearFixedDay() {
  dayCleared.value = true;
  edited();
}
function openParty() {
  if (!party.value || active.value) return;
  countText.value = String(party.value.size);
  editingParty.value = true;
  void nextTick(() => {
    numberInput.value?.focus();
    numberInput.value?.select();
  });
}
function step(delta: number) {
  if (!count.value) return;
  const next = count.value + delta;
  if (next >= 1 && next <= 9999) countText.value = String(next);
}
function cancelParty() {
  editingParty.value = false;
  void nextTick(() => partyToggle.value?.focus({ preventScroll: true }));
}
function keepDraft() {
  replacement.value = null;
  focus();
}
function dismissEditor(event: KeyboardEvent) {
  if (event.isComposing || event.keyCode === 229) return;
  if (!suggestion.value && !editingParty.value && !replacement.value) return;
  event.preventDefault();
  event.stopPropagation();
  if (replacement.value) keepDraft();
  else if (editingParty.value) cancelParty();
  else keepOriginal();
}
function editKey(event: KeyboardEvent) {
  if (event.isComposing || event.keyCode === 229) return;
  if (!['ArrowUp', 'ArrowDown', 'Enter'].includes(event.key)) return;
  event.preventDefault();
  if (event.key === 'Enter') commitParty();
  else step(event.key === 'ArrowUp' ? 1 : -1);
}
function commitParty() {
  if (!editingParty.value || !updatedQuestion.value) return;
  question.value = updatedQuestion.value;
  edited();
  keepShort.value = true;
  focus();
}
function edited() {
  editingParty.value = false;
  keepShort.value = false;
  notice.value = '';
  retry.value = false;
  replacement.value = null;
}
function apply(draft: Draft, fromAnswer = false) {
  edited();
  restoredSubject.value = draft.fromPrevious ? draft.question : '';
  dayCleared.value = false;
  keepShort.value = true;
  question.value = draft.question;
  asOf.value = draft.asOf;
  requireDate.value = !!draft.requireDate;
  void nextTick(() => {
    // A late clarification can update the draft but must not interrupt another field.
    if (fromAnswer && !input.value?.matches(':focus')) return;
    if (missingDate.value) calendar.value?.focus({ preventScroll: true });
    else {
      input.value?.focus({ preventScroll: true });
      input.value?.setSelectionRange(question.value.length, question.value.length);
    }
  });
}
function previousSubject(turn: Turn) {
  const before = turns.value[turns.value.findIndex((row) => row.id === turn.id) - 1];
  if (
    !before ||
    !sameSource(turn.document, before.document) ||
    !sameSource(turn.document, selected.value)
  )
    return '';
  const previous = before.result;
  if (
    !previous?.modelCalled ||
    !previous.refinement ||
    previous.refinement.effectiveYear != null ||
    !['claims_model_checked', 'evidence_provided_unverified'].includes(previous.groundingStatus)
  )
    return '';
  return previous.refinement.query;
}
function prepare(turn: Turn, follow: boolean, fromAnswer = false) {
  const resolved = turn.result.refinement;
  // A year cohort is not equivalent to one day. Preserve its original wording.
  const retainText = !resolved || resolved.effectiveYear != null;
  const restored =
    resolved?.basis === 'CLARIFY' && !resolved.query.trim() && turn.question.length <= 64
      ? previousSubject(turn)
      : '';
  const base = retainText ? turn.question : resolved.query || restored;
  const date = retainText ? turn.asOf : resolved.basis === 'DEFAULT' ? '' : resolved.asOf || '';
  const clarify = turn.result.groundingStatus === 'date_clarification';
  const next = {
    question: base + (follow && base ? '\n' : ''),
    asOf: clarify && !resolved ? '' : date,
    requireDate: clarify && !resolved?.asOf,
    fromPrevious: !!restored,
  };
  if (
    (question.value.trim() || asOf.value) &&
    (question.value !== next.question || asOf.value !== next.asOf)
  ) {
    replacement.value = next;
    void nextTick(() => keepButton.value?.focus({ preventScroll: true }));
    return;
  }
  apply(next, fromAnswer);
}
function keydown(e: KeyboardEvent) {
  if (
    e.isComposing ||
    e.keyCode === 229 ||
    e.key !== 'Enter' ||
    e.shiftKey ||
    e.ctrlKey ||
    e.metaKey
  )
    return;
  e.preventDefault();
  if (suggestion.value) {
    useDraft.value?.focus();
    return;
  }
  void ask();
}
function cancel() {
  const controller = active.value;
  active.value = null;
  controller?.abort();
  notice.value = props.copy.cancelled;
  retry.value = true;
  focus();
}
function failed(error: unknown) {
  const copy = props.copy;
  if (error instanceof AiAssistantApiError) {
    if (error.status === 401 || error.status === 403) {
      invalidVersions.clear();
      selected.value = null;
      stale.value = '';
      edited();
      turns.value = [];
      question.value = '';
      restoredSubject.value = '';
      dayCleared.value = false;
      asOf.value = '';
      requireDate.value = false;
      announcement.value = '';
      notice.value = copy.denied;
      return;
    }
    if (selected.value && (error.status === 404 || error.status === 409)) {
      stale.value = error.status === 409 ? copy.fileChanged : copy.fileMissing;
      invalidVersions.set(versionKey(selected.value), stale.value);
      trimInvalidVersions();
      retry.value = false;
      return;
    }
    if (error.status === 404) {
      notice.value = copy.unavailable;
      return;
    }
    if (error.status === 502 && error.errorCode === 'KNOWLEDGE_OUTPUT_LIMIT') {
      notice.value = copy.outputLimit;
      retry.value = true;
      return;
    }
    if (error.status === 502 && error.errorCode === 'KNOWLEDGE_CITATION_MISMATCH') {
      notice.value = copy.citationMismatch;
      retry.value = true;
      return;
    }

    if (error.errorCode === 'INVALID_KNOWLEDGE_RESPONSE') {
      notice.value = copy.unsafe;
      return;
    }
    if (error.status === 400 || error.status === 413) {
      notice.value = copy.invalid;
      return;
    }
  }
  notice.value = copy.failure;
  retry.value = true;
}

async function ask() {
  if (
    browsing.value ||
    stale.value ||
    active.value ||
    !question.value.trim() ||
    tooLong.value ||
    replacement.value ||
    suggestion.value ||
    editingParty.value
  )
    return;
  if (missingDate.value) {
    calendar.value?.focus();
    return;
  }
  if (!calendar.value?.checkValidity() || (asOf.value && !/^\d{4}-\d{2}-\d{2}$/.test(asOf.value))) {
    notice.value = props.copy.invalid;
    return;
  }
  const draft = { question: question.value.trim(), asOf: asOf.value, document: selected.value };
  // Keep focus when the send/retry button is removed. Never reclaim it on completion.
  input.value?.focus({ preventScroll: true });
  const controller = new AbortController();
  active.value = controller;
  edited();
  keepShort.value = true;
  announcement.value = '';
  scroll();
  const timeout = setTimeout(() => {
    if (active.value !== controller) return;
    active.value = null;
    controller.abort();
    failed(undefined);
  }, 300000);
  controller.signal.addEventListener('abort', () => clearTimeout(timeout), { once: true });
  try {
    const result = await answerKnowledge(
      props.baseUrl,
      { question: draft.question, collection: props.collection, asOf: draft.asOf || undefined },
      { token: props.token, signal: controller.signal, document: draft.document ?? undefined },
    );
    if (controller !== active.value) return;
    if (controller.signal.aborted) {
      failed(undefined);
      return;
    }
    const turn = { ...draft, id: ++sequence, result };
    turns.value = [...turns.value.slice(-7), turn];
    trimInvalidVersions();
    question.value = '';
    restoredSubject.value = '';
    dayCleared.value = false;
    keepShort.value = false;
    asOf.value = '';
    requireDate.value = false;
    announcement.value = props.copy[result.groundingStatus] + ' ' + result.answer.slice(0, 320);
    if (
      result.groundingStatus === 'date_clarification' ||
      result.groundingStatus === 'audience_clarification'
    ) {
      prepare(turn, false, true);
      if (!question.value) notice.value = props.copy.subject;
    }
    scroll();
  } catch (error) {
    if (controller === active.value) failed(error);
  } finally {
    clearTimeout(timeout);
    if (controller === active.value) active.value = null;
  }
}
watch(
  () => [props.baseUrl, props.token, props.collection],
  () => {
    const controller = active.value;
    active.value = null;
    controller?.abort();
    invalidVersions.clear();
    selected.value = null;
    stale.value = '';
    browsing.value = false;
    turns.value = [];
    question.value = '';
    asOf.value = '';
    countText.value = '';
    restoredSubject.value = '';
    requireDate.value = false;
    dayCleared.value = false;
    announcement.value = '';
    edited();
  },
  { flush: 'sync' },
);
const emit = defineEmits<{ received: [] }>();
function offer(text: string, source: KnowledgeDraftDocument) {
  if (
    browsing.value ||
    pending.value ||
    question.value ||
    asOf.value ||
    requireDate.value ||
    editingParty.value ||
    replacement.value ||
    !text.trim() ||
    text.length > 512 ||
    source.collection !== (props.collection?.trim() || 'default')
  )
    return false;
  question.value = text;
  choose({ id: source.id, version: source.version, sourceName: source.sourceName });
  keepShort.value = true;
  return true;
}
// An outside click is often the user going back to check the host document.
// Keep unsent work in this panel only. Explicit close and identity changes still reset it.
const hasWork = computed(() =>
  Boolean(
    question.value ||
    asOf.value ||
    requireDate.value ||
    selected.value ||
    browsing.value ||
    pending.value ||
    editingParty.value ||
    replacement.value,
  ),
);
defineExpose({ offer, hasWork });
onMounted(() => {
  if (props.initialDraft) {
    offer(props.initialDraft.text, props.initialDraft.source);
    emit('received');
  }
  focus();
});
onBeforeUnmount(() => {
  const controller = active.value;
  active.value = null;
  controller?.abort();
});
</script>
