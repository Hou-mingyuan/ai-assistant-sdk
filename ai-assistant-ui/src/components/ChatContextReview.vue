<template>
  <section class="ai-context" :aria-label="copy.title">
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
          <span aria-live="polite">{{ included ? countLabel : copy.separate }}</span>
          <AssistantIcon name="chevron-down" :size="14" />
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
      >
        <p v-if="!included" class="ai-context-note">{{ copy.explain }}</p>
        <template v-else>
          <p v-if="context.limited" class="ai-context-note">{{ copy.limited }}</p>
          <ol>
            <li v-for="(pair, i) in context.pairs" :key="i">
              <strong>{{ pair.question }}</strong>
              <div>{{ pair.answer }}</div>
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
.ai-fluid .ai-context {
  order: 4;
  margin: 6px 3px 0;
  min-width: 0;
  color: var(--dock-muted);
  font-size: 12px;
  line-height: 1.55;
}
.ai-fluid .ai-context-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 4px;
}
.ai-fluid .ai-context-bar button {
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-height: 32px;
  padding: 4px 8px;
  border-radius: 10px;
  background: transparent;
  border: 1px solid transparent;
  color: inherit;
  font: inherit;
}
.ai-fluid .ai-context-bar .ai-context-trigger {
  color: var(--dock-ink);
  font-weight: 550;
}
.ai-fluid .ai-context-trigger[aria-expanded='true'] svg:last-child {
  transform: rotate(180deg);
}
.ai-fluid .ai-context button:is(:hover, :focus-visible, [aria-expanded='true']) {
  border-color: var(--dock-line);
  background: var(--dock-paper);
  color: var(--dock-accent);
}
.ai-fluid .ai-context :focus-visible {
  outline: 2px solid var(--dock-accent);
  outline-offset: 1px;
}
.ai-fluid .ai-context-list {
  margin-top: 5px;
  border-radius: 13px;
  max-height: min(21dvh, 170px);
  overflow: auto;
  overscroll-behavior: contain;
  border: 1px solid var(--dock-line);
  background: var(--dock-paper);
  padding-inline: 12px;
  overflow-wrap: anywhere;
}
.ai-fluid .ai-context-list ol {
  list-style: none;
  padding: 0;
  margin: 0;
}
.ai-fluid .ai-context-list li {
  padding: 10px 0;
  white-space: pre-wrap;
}
.ai-fluid .ai-context-list li + li {
  border-top: 1px solid var(--dock-line);
}
.ai-fluid .ai-context-list strong {
  font-weight: 600;
  display: block;
  color: var(--dock-ink);
  margin-bottom: 3px;
}
.ai-fluid .ai-context .ai-context-note {
  margin: 8px 0;
}
@media (max-width: 600px) {
  .ai-fluid .ai-context-bar button {
    min-height: 36px;
    padding-inline: 5px;
    gap: 4px;
  }
}
</style>
