<template>
  <div ref="viewport" class="ai-body ai-kb-body">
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
          {{ turn.question }}<small v-if="turn.asOf">{{ copy.date }} · {{ turn.asOf }}</small>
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
          <time v-if="turn.result.refinement?.asOf">{{ turn.result.refinement.asOf }}</time>
        </div>
        <p class="ai-kb-answer">
          {{ turn.result.answer.slice(0, turn.result.refinement?.sourceListStart) }}
        </p>
        <KnowledgeSources :result="turn.result" :copy="copy" />
        <div v-if="!pending" class="ai-kb-actions">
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
      <div v-if="pending" class="ai-kb-pending" role="status"><span></span>{{ copy.loading }}</div>
    </div>
  </div>

  <div class="ai-footer ai-kb-footer">
    <div v-if="replacement" class="ai-kb-replace" role="group">
      <span>{{ copy.replace }}</span>
      <button
        type="button"
        @click="
          replacement = null;
          focus();
        "
      >
        {{ copy.keep }}
      </button>
      <button type="button" @click="apply(replacement)">{{ copy.use }}</button>
    </div>
    <div v-if="notice || tooLong || missingDate" class="ai-kb-hint" role="status">
      {{ tooLong ? copy.limit : missingDate ? copy.clarify : notice }}
      <button v-if="retry && !tooLong" type="button" @click="ask">{{ copy.again }}</button>
    </div>
    <div class="ai-footer-input-row">
      <textarea
        ref="input"
        v-model="question"
        class="ai-footer-textarea"
        :placeholder="copy.placeholder"
        :aria-label="copy.placeholder"
        :readonly="pending"
        :aria-invalid="tooLong"
        rows="2"
        autocomplete="off"
        @keydown="keydown"
        @paste.stop
        @input="edited"
      />
      <div class="ai-kb-tools">
        <label class="ai-kb-calendar" :class="{ required: missingDate }"
          >{{ copy.date }}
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
            @input="edited"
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
            edited();
          "
        >
          <AssistantIcon name="x" :size="14" />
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
            :disabled="!question.trim() || missingDate || tooLong || !!replacement"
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
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue';
import { AiAssistantApiError, answerKnowledge, type KnowledgeAnswerResult } from '../utils/api';
import type { KnowledgeLabels } from '../utils/knowledgeLabels';
import AssistantIcon from './AssistantIcon.vue';
import KnowledgeSources from './KnowledgeSources.vue';

const props = defineProps<{
  baseUrl: string;
  token?: string;
  collection?: string;
  label?: string;
  copy: KnowledgeLabels;
  sendLabel: string;
  stopLabel: string;
}>();
type Draft = { question: string; asOf: string; requireDate?: boolean };
type Turn = Draft & { id: number; result: KnowledgeAnswerResult };
const viewport = ref<HTMLElement>();
const input = ref<HTMLTextAreaElement>();
const calendar = ref<HTMLInputElement>();
const turns = shallowRef<Turn[]>([]);
const question = ref('');
const asOf = ref('');
const requireDate = ref(false);
const missingDate = computed(() => requireDate.value && !asOf.value);
const tooLong = computed(() => question.value.length > 512);
const replacement = ref<Draft | null>(null);
const notice = ref('');
const announcement = ref('');
const retry = ref(false);
const active = shallowRef<AbortController | null>(null);
const pending = computed(() => !!active.value);
let sequence = 0;

function focus() {
  void nextTick(() => input.value?.focus({ preventScroll: true }));
}
function scroll() {
  void nextTick(() => {
    if (viewport.value) viewport.value.scrollTop = viewport.value.scrollHeight;
  });
}
function edited() {
  notice.value = '';
  retry.value = false;
  replacement.value = null;
}
function apply(draft: Draft) {
  edited();
  question.value = draft.question;
  asOf.value = draft.asOf;
  requireDate.value = !!draft.requireDate;
  void nextTick(() => {
    if (missingDate.value) calendar.value?.focus({ preventScroll: true });
    else {
      input.value?.focus({ preventScroll: true });
      input.value?.setSelectionRange(question.value.length, question.value.length);
    }
  });
}
function prepare(turn: Turn, follow: boolean) {
  const resolved = turn.result.refinement;
  // A year cohort is not equivalent to one day. Preserve its original wording.
  const retainText = !resolved || resolved.effectiveYear != null;
  const base = retainText ? turn.question : resolved.query;
  const date = retainText ? turn.asOf : resolved.basis === 'DEFAULT' ? '' : resolved.asOf || '';
  const clarify = turn.result.groundingStatus === 'date_clarification';
  const next = {
    question: base + (follow && base ? '\n' : ''),
    asOf: clarify && !resolved ? '' : date,
    requireDate: clarify && !resolved?.asOf,
  };
  if (
    (question.value.trim() || asOf.value) &&
    (question.value !== next.question || asOf.value !== next.asOf)
  ) {
    replacement.value = next;
    return;
  }
  apply(next);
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
      turns.value = [];
      question.value = '';
      asOf.value = '';
      requireDate.value = false;
      announcement.value = '';
      notice.value = copy.denied;
      return;
    }
    if (error.status === 404) {
      notice.value = copy.unavailable;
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
  if (active.value || !question.value.trim() || tooLong.value || replacement.value) return;
  if (missingDate.value) {
    calendar.value?.focus();
    return;
  }
  if (!calendar.value?.checkValidity() || (asOf.value && !/^\d{4}-\d{2}-\d{2}$/.test(asOf.value))) {
    notice.value = props.copy.invalid;
    return;
  }
  const draft = { question: question.value.trim(), asOf: asOf.value };
  const controller = new AbortController();
  active.value = controller;
  edited();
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
      { token: props.token, signal: controller.signal },
    );
    if (controller !== active.value) return;
    if (controller.signal.aborted) {
      failed(undefined);
      return;
    }
    const turn = { ...draft, id: ++sequence, result };
    turns.value = [...turns.value.slice(-7), turn];
    question.value = '';
    asOf.value = '';
    requireDate.value = false;
    announcement.value = props.copy[result.groundingStatus] + ' ' + result.answer.slice(0, 320);
    if (
      result.groundingStatus === 'date_clarification' ||
      result.groundingStatus === 'audience_clarification'
    ) {
      prepare(turn, false);
      if (!question.value) notice.value = props.copy.subject;
    }
    scroll();
  } catch (error) {
    if (controller === active.value) failed(error);
  } finally {
    clearTimeout(timeout);
    if (controller === active.value) {
      active.value = null;
      if (!missingDate.value) focus();
    }
  }
}
onMounted(focus);
onBeforeUnmount(() => {
  const controller = active.value;
  active.value = null;
  controller?.abort();
});
</script>
