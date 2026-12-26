<template>
  <section
    v-if="review.available"
    class="ai-page-review"
    :class="{ 'is-active': review.attached, 'is-open': review.expanded }"
    :aria-label="copy.title"
    data-ai-private
  >
    <div class="ai-page-review-header">
      <button
        type="button"
        class="ai-page-review-toggle"
        :aria-expanded="review.expanded"
        :aria-controls="review.expanded ? uid + '-page-review' : undefined"
        @click="toggle"
      >
        <AssistantIcon name="book-open" :size="15" />
        <span>{{ copy.title }}</span>
        <b v-if="review.attached">{{ copy.added(review.approvedChars) }}</b>
        <span v-else-if="!review.expanded" class="ai-page-review-muted">{{
          review.phase === 'omit' ? copy.omitted : copy.off
        }}</span>
        <AssistantIcon name="chevron-down" :size="13" />
      </button>
      <button v-if="review.attached" class="ai-page-remove" type="button" @click="omit">
        {{ copy.remove }}
      </button>
    </div>
    <div
      v-if="review.expanded"
      :id="uid + '-page-review'"
      class="ai-page-review-body"
      @keydown.esc="escape"
    >
      <p v-if="review.changed" role="alert" class="ai-page-changed">{{ copy.changed }}</p>
      <p v-if="!review.draft" role="status">{{ copy.empty }}</p>
      <template v-else>
        <label :for="uid + '-page-material'">{{ copy.note }}</label>
        <p v-if="direct" class="ai-page-changed" role="status">{{ copy.direct }}</p>
        <textarea
          :id="uid + '-page-material'"
          ref="editor"
          v-model="edited"
          data-ai-fill-ignore
          autocomplete="off"
          spellcheck="false"
          :maxlength="review.limit"
          :aria-label="copy.text"
          rows="4"
          @paste.stop
          @input.stop
          @keydown.stop="escape"
        ></textarea>
        <small>{{ edited.length }} / {{ review.limit }}</small>
      </template>
      <div class="ai-page-review-actions">
        <button ref="skip" type="button" class="ai-page-skip" @click="omit">{{ copy.skip }}</button>
        <button
          v-if="review.draft"
          class="ai-page-approve"
          type="button"
          :disabled="!edited.trim() || edited.length > review.limit"
          @click="apply"
        >
          <AssistantIcon name="check" :size="15" />{{ copy.add }}
        </button>
        <button v-else type="button" class="ai-page-reload" @click="retry">
          {{ copy.findAgain }}
        </button>
      </div>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, nextTick, ref, watch, type UnwrapNestedRefs } from 'vue';
import type { usePageReview } from '../composables/usePageReview';
import type { Locale } from '../utils/i18n';
import AssistantIcon from './AssistantIcon.vue';

const props = defineProps<{
  review: UnwrapNestedRefs<ReturnType<typeof usePageReview>>;
  uid: string;
  locale?: Locale;
  direct?: boolean;
}>();
const emit = defineEmits<{ resume: [] }>();
const labels = {
  zh: {
    title: '本页资料',
    off: '未附上 · 点击查看',
    added: (n: number) => '已附 ' + n + ' 字',
    omitted: '本轮不发送',
    remove: '移除',
    note: '可删改下方文字。仅随本次提问发送。',
    direct: '当前直连模型服务，文字不会经过后端脱敏。',
    text: '核对准备发送的页面文字',
    empty: '没有找到可分享的正文。可以补充问题或重新查找。',
    changed: '页面内容已变化，问题还未发送。请重新核对。',
    skip: '不带资料',
    add: '附到本轮',
    findAgain: '重新查找',
  },
  en: {
    title: 'Page text',
    off: 'Not attached · Review',
    added: (n: number) => n + ' characters attached',
    omitted: 'Excluded',
    remove: 'Remove',
    note: 'Edit the text below. It is sent only with this question.',
    direct: 'Direct connection. Server-side redaction does not apply.',
    text: 'Review the page text to attach',
    empty: 'No shareable text found. Add details to your question or try again.',
    changed: 'The page changed. Nothing was sent. Review the updated text.',
    skip: 'Leave out',
    add: 'Attach once',
    findAgain: 'Try again',
  },
  ja: {
    title: 'ページの内容',
    off: '未添付・確認',
    added: (n: number) => n + ' 文字を添付',
    omitted: '今回は送信しない',
    remove: '削除',
    note: '下の文章を編集できます。今回だけ送信されます。',
    direct: 'モデルへの直接接続ではサーバー側のマスキングは適用されません。',
    text: '送信する内容の確認',
    empty: '共有できる本文がありません。質問を補うか再検索してください。',
    changed: 'ページが変わりました。未送信です。もう一度確認してください。',
    skip: '含めない',
    add: '今回のみ添付',
    findAgain: '再検索',
  },
  ko: {
    title: '페이지 내용',
    off: '첨부 안 됨 · 검토',
    added: (n: number) => n + '자 첨부됨',
    omitted: '이번에는 제외',
    remove: '삭제',
    note: '아래 내용을 편집하세요. 이 질문에만 첨부됩니다.',
    direct: '모델에 직접 연결되므로 서버의 개인정보 가림 처리가 적용되지 않습니다.',
    text: '첨부할 본문 검토',
    empty: '공유할 본문이 없습니다. 내용을 추가하거나 다시 찾아보세요.',
    changed: '페이지가 변경되어 보내지 않았습니다. 다시 확인하세요.',
    skip: '제외',
    add: '한 번 첨부',
    findAgain: '다시 찾기',
  },
};
const copy = computed(() => labels[props.locale || 'en']);
const editor = ref<HTMLTextAreaElement>();
const skip = ref<HTMLButtonElement>();
const edited = ref('');
function focus() {
  void nextTick(() => {
    (editor.value ?? skip.value)?.focus({ preventScroll: true });
  });
}
watch(
  () => [props.review.expanded, props.review.draft, props.review.changed],
  () => {
    edited.value = props.review.expanded ? props.review.draft : '';
    if (props.review.expanded) focus();
  },
  { immediate: true },
);
function closePreview() {
  if (!props.review.close(edited.value)) return false;
  edited.value = '';
  emit('resume');
  return true;
}
function toggle() {
  if (!closePreview()) props.review.review();
}
function retry() {
  props.review.review();
  focus();
}
function escape(event: KeyboardEvent) {
  if (event.key !== 'Escape' || event.isComposing || event.keyCode === 229) return;
  event.stopPropagation();
  event.preventDefault();
  closePreview();
}
function apply() {
  if (props.review.approve(edited.value)) emit('resume');
  else focus();
}
function omit() {
  props.review.omit();
  emit('resume');
}
defineExpose({ closePreview, focus });
</script>

<style scoped>
.ai-page-review {
  box-sizing: border-box;
  min-width: 0;
  max-width: 100%;
  margin: 3px 1px;
  color: var(--dock-muted, #53627b);
  font: inherit;
  font-size: 12px;
  line-height: 1.45;
}
.ai-page-review-header,
.ai-page-review-actions,
.ai-page-review button {
  display: flex;
  align-items: center;
  gap: 6px;
}
.ai-page-review button {
  border: 0;
  background: transparent;
  color: inherit;
  min-width: 0;
  min-height: 33px;
  font: inherit;
  font-weight: 560;
  cursor: pointer;
  padding: 4px 8px;
  border-radius: 9px;
}
.ai-page-review button:hover {
  background: #4779d610;
}
.ai-page-review button:focus-visible,
.ai-page-review textarea:focus-visible {
  outline: 2px solid #497ff2;
  outline-offset: 1px;
}
.ai-page-review-header {
  justify-content: space-between;
}
.ai-page-review-toggle {
  flex-wrap: wrap;
  text-align: left;
}
.ai-page-review-toggle[aria-expanded='true'] svg:last-child {
  transform: rotate(180deg);
}
.ai-page-review-muted {
  font-weight: 420;
}
.ai-page-review.is-active .ai-page-review-toggle,
.ai-page-review.is-open .ai-page-review-toggle {
  color: var(--dock-accent, #2454ba);
}
.ai-page-review.is-open {
  padding: 0 9px 9px;
  border: 1px solid #4779d647;
  background: #4779d608;
  border-radius: 13px;
  max-height: min(340px, 52dvh);
  overflow: auto;
}
.ai-page-review-body {
  display: grid;
  gap: 5px;
}
.ai-page-review-body p {
  font-size: 12px;
  margin: 0 0 5px;
  white-space: normal;
}
.ai-page-review-body textarea {
  display: block;
  box-sizing: border-box;
  width: 100%;
  min-width: 0;
  resize: vertical;
  min-height: 50px;
  height: clamp(72px, 22dvh, 152px);
  max-height: 160px;
  overflow: auto;
  padding: 8px 10px;
  line-height: 1.52;
  border: 1px solid #97a7c15e;
  border-radius: 9px;
  color: var(--dock-ink, #19283b);
  background: var(--dock-paper, #fff);
  font-size: 13px;
  font-family: inherit;
}
.ai-page-review-body small {
  text-align: right;
  font-variant-numeric: tabular-nums;
}
.ai-page-review-actions {
  justify-content: flex-end;
  flex-wrap: wrap;
}
.ai-page-review-actions .ai-page-approve {
  background: #244ba2;
  color: #fff;
  padding: 6px 12px;
  font-weight: 580;
}
.ai-page-review-actions .ai-page-approve:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}
.ai-page-review-body .ai-page-changed {
  color: var(--dock-ink, #924316);
  background: #cf8a2319;
  padding: 5px 8px;
  border-radius: 8px;
}
@media (max-width: 480px) {
  .ai-page-review button {
    min-height: 40px;
  }
  .ai-page-review-body textarea {
    font-size: 16px;
  }
}
</style>
