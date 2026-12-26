import { computed, onScopeDispose, ref, watch, type Ref } from 'vue';
import type { AiAssistantOptions } from '../types/options';
import {
  collectPageContextText,
  collectSmartPageContext,
  contextLimit,
} from '../utils/pageContextDom';
import {
  isDirectPageSnapshotRequest,
  isPageSnapshotContextRequest,
} from '../utils/pageSnapshotDom';
import { isDatabaseQuestion } from './privateDatabaseHistory';

export interface PageConsent {
  question: string;
  text: string;
}

function readPage(options: AiAssistantOptions, limit: number) {
  // A configured selector that misses must never enlarge the search to the whole page.
  const configured = options.pageContextBlocks !== undefined;
  const blocks = options.pageContextBlocks ?? [
    {
      selector: document.querySelector('main, article, [role="main"]')
        ? 'main, article, [role="main"]'
        : 'body',
      label: options.locale === 'zh' ? '本页正文' : 'Page text',
    },
  ];
  const capture =
    configured && options.smartPageContext ? collectSmartPageContext : collectPageContextText;
  return capture({
    blocks,
    maxTotalChars: limit,
    maxCharsPerBlock: options.pageContextMaxCharsPerBlock,
  }).replace(/^\[当前页面上下文\]\n/, '');
}

function resetOnNavigation(clear: () => void) {
  if (typeof window !== 'undefined') {
    window.addEventListener('pagehide', clear);
    window.addEventListener('popstate', clear);
    window.addEventListener('hashchange', clear);
  }
  onScopeDispose(() => {
    if (typeof window !== 'undefined') {
      window.removeEventListener('pagehide', clear);
      window.removeEventListener('popstate', clear);
      window.removeEventListener('hashchange', clear);
    }
    clear();
  });
}

function canOfferPage(value: string, options: AiAssistantOptions, explicit: boolean) {
  return (
    !!value &&
    !isDatabaseQuestion(value) &&
    !isDirectPageSnapshotRequest(value) &&
    !/^\/fill(?:\s|$)/i.test(value) &&
    (explicit ||
      (!!options.pageContextBlocks?.length &&
        value.length >= (options.pageContextMinUserChars ?? 0)))
  );
}

export function usePageReview(
  options: AiAssistantOptions,
  input: Ref<string>,
  permitted: () => boolean,
) {
  const phase = ref<'idle' | 'review' | 'attached' | 'omit'>('idle');
  const draft = ref('');
  const changed = ref(false);
  const limit = computed(() =>
    Math.min(12000, contextLimit(options.pageContextMaxTotalChars, 6000)),
  );
  const question = computed(() => input.value.trim());
  const explicit = computed(() => isPageSnapshotContextRequest(question.value));
  const available = computed(
    () => permitted() && canOfferPage(question.value, options, explicit.value),
  );
  const expanded = computed(() => phase.value === 'review');
  const attached = computed(() => phase.value === 'attached');
  const approvedChars = computed(() => (attached.value ? draft.value.length : 0));
  let original = '';
  let page = '';
  let approved = '';
  function clear() {
    original = '';
    page = '';
    approved = '';
    draft.value = '';
    changed.value = false;
    phase.value = 'idle';
  }
  const read = () => readPage(options, limit.value);
  function review(stale = false) {
    if (!available.value) {
      clear();
      return;
    }
    const snapshot = read();
    const same = snapshot === original && page === location.href;
    changed.value = stale || (attached.value && !same);
    original = snapshot;
    page = location.href;
    draft.value = attached.value && same ? approved : snapshot;
    if (!same) approved = '';
    phase.value = 'review';
  }
  function close(edited?: string) {
    if (!expanded.value) return false;
    if (
      approved &&
      approved === edited &&
      original &&
      page === location.href &&
      original === read()
    ) {
      phase.value = 'attached';
      draft.value = approved;
    } else clear();
    return true;
  }
  function omit() {
    clear();
    phase.value = 'omit';
  }
  function approve(text: string) {
    if (
      !available.value ||
      !expanded.value ||
      !original ||
      !text.trim() ||
      text.length > limit.value
    )
      return false;
    if (page !== location.href || original !== read()) {
      review(true);
      return false;
    }
    approved = text.trim();
    draft.value = approved;
    changed.value = false;
    phase.value = 'attached';
    return true;
  }
  /** false stops the send; null is an ordinary turn; consent is consumed exactly once. */
  function take(): PageConsent | null | false {
    if (!available.value) {
      clear();
      return null;
    }
    if (expanded.value) return false;
    if (attached.value) {
      if (!approved || page !== location.href || original !== read()) {
        review(true);
        return false;
      }
      const consent = { text: approved, question: question.value };
      clear();
      return consent;
    }
    if (phase.value !== 'omit' && explicit.value) {
      review();
      return false;
    }
    clear();
    return null;
  }
  watch(
    available,
    (ok) => {
      if (!ok) clear();
    },
    { flush: 'sync' },
  );
  watch(
    question,
    () => {
      // An approval belongs to the reviewed question, not to a later edit or shortcut.
      if (phase.value !== 'idle') clear();
    },
    { flush: 'sync' },
  );
  watch(
    () => [
      options.pageContextBlocks,
      options.smartPageContext,
      options.pageContextMaxCharsPerBlock,
      limit.value,
    ],
    clear,
    { deep: true, flush: 'sync' },
  );
  resetOnNavigation(clear);
  return {
    phase,
    available,
    expanded,
    attached,
    approvedChars,
    changed,
    limit,
    draft,
    clear,
    review,
    approve,
    close,
    omit,
    take,
  };
}
