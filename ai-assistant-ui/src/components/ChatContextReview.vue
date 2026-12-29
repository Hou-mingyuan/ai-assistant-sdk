<template>
  <section
    class="ai-context"
    :class="{ 'is-included': included, 'is-separate': !included }"
    :aria-label="copy.title"
  >
    <p v-if="!context.pairs.length" class="ai-context-note" role="status">
      {{ copy.tooLong }}
    </p>
    <template v-else>
      <div class="ai-context-bar">
        <button
          ref="trigger"
          type="button"
          class="ai-context-trigger"
          :aria-expanded="expanded"
          :aria-controls="expanded ? uid + '-history' : undefined"
          @click="expanded = !expanded"
        >
          <AssistantIcon name="history" :size="15" />
          <span class="ai-context-count" aria-live="polite">{{
            included ? countLabel : copy.separate
          }}</span>
          <AssistantIcon name="chevron-down" :size="14" class="ai-context-chevron" />
        </button>
        <button
          type="button"
          class="ai-context-switch"
          @click="emit('choose', included ? 'separate' : 'include')"
        >
          {{ included ? copy.exclude : copy.restore }}
        </button>
      </div>
      <div
        v-if="expanded"
        :id="uid + '-history'"
        class="ai-context-list"
        role="region"
        tabindex="0"
        :aria-label="copy.title"
        @keydown.esc.stop.prevent="closePreview"
      >
        <p v-if="!included" class="ai-context-note">{{ copy.explain }}</p>
        <template v-else>
          <p v-if="context.limited" class="ai-context-note">{{ copy.limited }}</p>
          <ol>
            <li v-for="(pair, i) in context.pairs" :key="i">
              <div class="ai-context-item-head">
                <span class="ai-context-item-index" aria-hidden="true">#{{ i + 1 }}</span>
                <strong>{{ pair.question }}</strong>
              </div>
              <div class="ai-context-item-answer">{{ pair.answer }}</div>
            </li>
          </ol>
        </template>
      </div>
    </template>
  </section>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue';
import type { ContextWindow, HistoryChoice } from '../composables/chatContext';
import type { Locale } from '../utils/i18n/types';
import AssistantIcon from './AssistantIcon.vue';

const props = defineProps<{
  context: ContextWindow;
  choice: HistoryChoice;
  uid: string;
  locale?: Locale;
}>();
const emit = defineEmits<{ choose: [choice: HistoryChoice] }>();
const trigger = ref<HTMLButtonElement>();
const expanded = ref(false);
const included = computed(() => props.choice === 'include');
const copy = computed(() => labels[props.locale ?? 'en'] ?? labels.en);
const countLabel = computed(() => copy.value.count(props.context.pairs.length));

function closePreview() {
  if (!expanded.value) return false;
  expanded.value = false;
  trigger.value?.focus({ preventScroll: true });
  return true;
}
defineExpose({ closePreview, expanded });

const labels = {
  zh: {
    title: '本次引用的对话',
    count: (n: number) => '引用最近 ' + n + ' 轮',
    separate: '本轮不引用历史',
    exclude: '单独提问',
    restore: '恢复引用',
    explain: '本轮不发送对话历史或会话编号，后续提问也不会引用这一轮。',
    limited: '仅显示本次会发送的完整问答。更早的对话已省略。',
    tooLong: '最近一轮过长，未引用历史。请在问题中补充必要条件。',
  },
  en: {
    title: 'Conversation context',
    count: (n: number) => (n === 1 ? 'Using last exchange' : 'Using last ' + n + ' exchanges'),
    separate: 'No chat history',
    exclude: 'Ask separately',
    restore: 'Include history',
    explain:
      'This question sends no history or session ID. Later questions will skip this exchange.',
    limited: 'Only the complete exchanges shown here will be sent. Earlier ones were omitted.',
    tooLong:
      'The last exchange is too long. No history will be sent. Include any details you need.',
  },
  ja: {
    title: '参照する会話',
    count: (n: number) => '直近の' + n + '往復を参照',
    separate: '履歴を参照しない',
    exclude: '個別に質問',
    restore: '履歴を参照',
    explain: '履歴とセッションIDを送信せず、以降の質問でもこのやり取りを参照しません。',
    limited: '表示された会話のみ送信します。それ以前の履歴は省略されました。',
    tooLong: '直近の会話が長すぎるため、履歴は送信されません。必要な条件を入力してください。',
  },
  ko: {
    title: '참조할 대화',
    count: (n: number) => '최근 대화 ' + n + '개 참조',
    separate: '대화 기록 제외',
    exclude: '따로 질문',
    restore: '기록 포함',
    explain: '대화 기록과 세션 ID를 보내지 않습니다. 이후 질문에서도 이 문답은 제외됩니다.',
    limited: '여기에 표시된 문답만 전송합니다. 이전 기록은 생략되었습니다.',
    tooLong: '최근 문답이 너무 길어 기록을 보내지 않습니다. 필요한 조건을 질문에 적어 주세요.',
  },
};
</script>

<style scoped>
:global(.ai-fluid) .ai-context {
  order: 4;
}
.ai-context {
  margin: 6px 3px 0;
  min-width: 0;
  color: var(--dock-muted, #475569);
  font-size: 12px;
  line-height: 1.55;
}
:global(.ai-dark) .ai-context {
  color: var(--dock-muted, #cbd5e1);
}
.ai-context-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 4px;
}
.ai-context-bar button {
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-height: 32px;
  padding: 4px 8px;
  border-radius: 8px;
  background: transparent;
  border: 1px solid transparent;
  color: inherit;
  font: inherit;
  transition:
    transform 120ms cubic-bezier(0.23, 1, 0.32, 1),
    background-color 140ms ease-out,
    border-color 140ms ease-out,
    color 140ms ease-out;
}
.ai-context-bar button:active {
  transform: scale(0.97);
}
.ai-context-bar .ai-context-trigger {
  color: var(--dock-ink, #0f172a);
  font-weight: 560;
}
:global(.ai-dark) .ai-context-bar .ai-context-trigger {
  color: var(--dock-ink, #f8fafc);
}
.ai-context.is-separate .ai-context-trigger {
  color: var(--dock-muted, #475569);
}
:global(.ai-dark) .ai-context.is-separate .ai-context-trigger {
  color: var(--dock-muted, #cbd5e1);
}
.ai-context-count {
  font-variant-numeric: tabular-nums;
}
.ai-context-chevron {
  transition: transform 150ms cubic-bezier(0.23, 1, 0.32, 1);
}
.ai-context-trigger[aria-expanded='true'] .ai-context-chevron {
  transform: rotate(180deg);
}
.ai-context button:is(:hover, :focus-visible, [aria-expanded='true']) {
  border-color: var(--dock-line, rgba(15, 23, 42, 0.14));
  background: var(--dock-paper, #ffffff);
  color: var(--dock-ink, #0f172a);
}
:global(.ai-dark) .ai-context button:is(:hover, :focus-visible, [aria-expanded='true']) {
  border-color: var(--dock-line, rgba(148, 163, 184, 0.26));
  background: var(--dock-paper, #252a37);
  color: var(--dock-ink, #f8fafc);
}
.ai-context :focus-visible {
  outline: 2px solid var(--dock-accent, var(--ai-theme-via, #2457d6));
  outline-offset: 1px;
}
:global(.ai-dark) .ai-context :focus-visible {
  outline-color: var(--ai-theme-mark-dark, #8fb4ff);
}
.ai-context-list {
  margin-top: 6px;
  border-radius: 12px;
  max-height: min(21dvh, 170px);
  overflow: auto;
  overscroll-behavior: contain;
  border: 1px solid var(--dock-line, rgba(15, 23, 42, 0.14));
  background: var(--dock-paper, #ffffff);
  box-shadow: 0 1px 3px rgba(15, 23, 42, 0.05);
  padding: 2px 12px;
  overflow-wrap: anywhere;
}
:global(.ai-dark) .ai-context-list {
  border-color: var(--dock-line, rgba(148, 163, 184, 0.24));
  background: var(--dock-paper, #1e2432);
  box-shadow: 0 2px 8px rgba(0, 0, 0, 0.26);
}
.ai-context-list ol {
  list-style: none;
  padding: 0;
  margin: 0;
}
.ai-context-list li {
  padding: 9px 0;
  white-space: pre-wrap;
}
.ai-context-list li + li {
  border-top: 1px solid var(--dock-line, rgba(15, 23, 42, 0.08));
}
:global(.ai-dark) .ai-context-list li + li {
  border-top-color: var(--dock-line, rgba(148, 163, 184, 0.16));
}
.ai-context-item-head {
  display: flex;
  align-items: baseline;
  gap: 6px;
  margin-bottom: 3px;
}
.ai-context-item-index {
  flex-shrink: 0;
  font-size: 10.5px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  padding: 0 5px;
  border-radius: 999px;
  background: rgba(15, 23, 42, 0.07);
  color: #475569;
}
:global(.ai-dark) .ai-context-item-index {
  background: rgba(148, 163, 184, 0.18);
  color: #cbd5e1;
}
.ai-context-list strong {
  font-weight: 600;
  color: var(--dock-ink, #0f172a);
}
:global(.ai-dark) .ai-context-list strong {
  color: var(--dock-ink, #f8fafc);
}
.ai-context-item-answer {
  color: var(--dock-muted, #475569);
}
:global(.ai-dark) .ai-context-item-answer {
  color: var(--dock-muted, #cbd5e1);
}
.ai-context .ai-context-note {
  margin: 8px 0;
}
@media (max-width: 600px) {
  .ai-context-bar button {
    min-height: 36px;
    padding-inline: 6px;
    gap: 4px;
  }
}
@media (prefers-reduced-motion: reduce) {
  .ai-context-bar button,
  .ai-context-chevron {
    transition: none;
  }
  .ai-context-bar button:active {
    transform: none;
  }
}
</style>
