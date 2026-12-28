<template>
  <div ref="answerWrap" class="ai-kb-answer-wrap">
    <p class="ai-kb-answer">
      <span v-for="(line, row) in view.lines" :key="row" class="ai-kb-statement"
        >{{ line.body
        }}<span class="ai-kb-closing"
          >{{ line.ending
          }}<button
            v-for="target in line.targets"
            :key="target.source"
            type="button"
            class="ai-kb-cite"
            :aria-label="targetLabel(target)"
            :title="targetLabel(target)"
            :aria-expanded="active?.row === row && active.target.source === target.source"
            :aria-describedby="isPreviewing(row, target.source) ? previewId : undefined"
            @pointerenter="schedulePreview($event, row, target)"
            @pointerleave="scheduleClosePreview"
            @focus="openPreviewFromFocus($event, row, target)"
            @blur="closePreviewFromBlur"
            @keydown.esc="onCiteEscape"
            @click="inspect($event, row, target)"
          >
            {{ target.source + 1 }}
          </button></span
        ></span
      ><template v-if="view.tail">{{ view.tail }}</template>
    </p>
    <div
      v-if="preview && previewSource"
      :id="previewId"
      class="ai-kb-cite-preview"
      :class="preview.placement === 'below' ? 'is-below' : 'is-above'"
      :style="previewStyle"
      role="tooltip"
      @pointerenter="cancelClosePreview"
      @pointerleave="scheduleClosePreview"
    >
      <div class="ai-kb-cite-preview-head">
        <span class="ai-kb-cite-preview-num">{{ preview.target.source + 1 }}</span>
        <span class="ai-kb-cite-preview-title">{{ previewSource.sourceName }}</span>
        <span class="ai-kb-cite-preview-loc">{{
          location(previewSource, preview.target.ranges)
        }}</span>
      </div>
      <div v-if="previewSource.heading || previewSource.policy" class="ai-kb-cite-preview-meta">
        <span v-if="previewSource.heading" class="ai-kb-cite-preview-heading">{{
          previewSource.heading
        }}</span>
        <span v-if="previewSource.policy" class="ai-kb-cite-preview-policy"
          >[{{ previewSource.policy.effectiveFrom }},
          {{ previewSource.policy.effectiveUntil || '∞' }})</span
        >
      </div>
      <p v-if="previewExcerpt" class="ai-kb-cite-preview-quote">{{ previewExcerpt }}</p>
      <div class="ai-kb-cite-preview-foot">
        <span v-if="preview.target.ranges.length > 1" class="ai-kb-cite-preview-count"
          >{{ copy.matchedQuotes }} · {{ preview.target.ranges.length }}</span
        >
        <span class="ai-kb-cite-preview-action">{{ copy.inspect }}</span>
      </div>
    </div>
  </div>
  <div ref="sources" class="ai-kb-sources">
    <details
      v-for="(source, index) in result.evidence"
      :key="index"
      class="ai-kb-source"
      :data-inspecting="active?.target.source === index ? '' : undefined"
      @keydown.esc="escape($event, index)"
      @keydown.left="moveQuote($event, index, -1)"
      @keydown.right="moveQuote($event, index, 1)"
      @keydown.up="moveQuote($event, index, -1)"
      @keydown.down="moveQuote($event, index, 1)"
      @toggle="reveal"
    >
      <summary :aria-label="copy.inspect + ' ' + (index + 1) + ' ' + source.sourceName">
        <span class="ai-kb-number">{{ index + 1 }}</span>
        <span class="ai-kb-name" :title="source.sourceName">{{ source.sourceName }}</span>
        <span class="ai-kb-locator">{{ location(source) }}</span>
        <span
          v-if="result.groundingStatus === 'evidence_provided_unverified'"
          class="ai-kb-inspect"
        >
          {{ copy.inspect }}
        </span>
        <AssistantIcon name="chevron-down" :size="14" />
      </summary>
      <div
        v-if="active && active.target.source === index"
        class="ai-kb-quote-tools"
        role="group"
        :aria-label="copy.matchedQuotes"
      >
        <button type="button" class="ai-kb-return" @click="back">
          <AssistantIcon name="arrow-up" :size="13" />{{ copy.returnToAnswer }}
        </button>
        <span class="ai-kb-active-source" :title="source.sourceName" aria-live="polite">
          <span>{{ source.sourceName }}</span>
          <span>{{ location(source, [active.target.ranges[active.position]]) }}</span>
        </span>
        <div v-if="active.target.ranges.length > 1">
          <button
            type="button"
            class="ai-kb-quote-prev"
            aria-keyshortcuts="ArrowUp ArrowLeft"
            :aria-label="copy.previousQuote"
            :disabled="active.position === 0"
            @click="step(-1)"
          >
            <AssistantIcon name="chevron-up" :size="14" />
          </button>
          <span role="status" :aria-label="copy.matchedQuotes"
            >{{ active.position + 1 }} / {{ active.target.ranges.length }}</span
          >
          <button
            type="button"
            class="ai-kb-quote-next"
            aria-keyshortcuts="ArrowDown ArrowRight"
            :aria-label="copy.nextQuote"
            :disabled="active.position === active.target.ranges.length - 1"
            @click="step(1)"
          >
            <AssistantIcon name="chevron-down" :size="14" />
          </button>
        </div>
      </div>
      <div class="ai-kb-excerpt">
        <strong v-if="source.heading">{{ source.heading }}</strong>
        <span v-if="source.policy"
          >{{ copy.date }} · [{{ source.policy.effectiveFrom }},
          {{ source.policy.effectiveUntil || '∞' }})</span
        >
        <span :title="'UTF-16 [' + source.charStart + ', ' + source.charEnd + ')'"
          >{{ copy.excerpt }} · {{ source.charStart }}–{{ source.charEnd }}</span
        >
        <p>
          <template v-for="(part, i) in passages[index]" :key="i"
            ><mark
              v-if="part.quote !== undefined"
              tabindex="-1"
              :data-current="
                active?.target.source === index && active.position === part.quote ? '' : undefined
              "
              >{{ part.text }}</mark
            ><template v-else>{{ part.text }}</template></template
          >
        </p>
        <button
          v-if="canChoose"
          type="button"
          class="ai-kb-ask-file"
          @click="emit('choose', source)"
        >
          <AssistantIcon name="message-circle" :size="14" />{{ copy.useFile }}
        </button>
      </div>
    </details>
    <details v-if="result.limitations.length" class="ai-kb-notes" @toggle="reveal">
      <summary>{{ copy.details }}</summary>
      <ul>
        <li v-for="(note, i) in result.limitations" :key="i">{{ note }}</li>
      </ul>
    </details>
  </div>
</template>

<script setup lang="ts">
import {
  computed,
  getCurrentInstance,
  nextTick,
  onBeforeUnmount,
  ref,
  shallowRef,
  watch,
} from 'vue';
import {
  answerLinks,
  excerptParts,
  type CitationTarget,
  type QuoteRange,
} from '../utils/knowledgeLinks';
import AssistantIcon from './AssistantIcon.vue';
import type { KnowledgeAnswerResult, KnowledgeEvidence } from '../utils/api';
import type { KnowledgeLabels } from '../utils/knowledgeLabels';

const HOVER_OPEN_DELAY = 160;
const HOVER_CLOSE_DELAY = 120;
const HOVER_WARM_WINDOW = 260;
const PREVIEW_MAX_CHARS = 180;

interface CitationPreview {
  row: number;
  target: CitationTarget;
  left: number;
  top?: number;
  bottom?: number;
  placement: 'above' | 'below';
  originX: number;
}

const props = defineProps<{
  result: KnowledgeAnswerResult;
  copy: KnowledgeLabels;
  canChoose?: boolean;
}>();
const emit = defineEmits<{ choose: [source: KnowledgeEvidence] }>();
const answerWrap = ref<HTMLElement>();
const sources = ref<HTMLElement>();
const previewId = 'ai-kb-cite-preview-' + (getCurrentInstance()?.uid ?? 0);
const view = computed(() => answerLinks(props.result));
const active = shallowRef<{
  row: number;
  target: CitationTarget;
  position: number;
  origin: HTMLButtonElement;
  section: HTMLDetailsElement;
  wasOpen: boolean;
  top: number;
} | null>(null);
const preview = shallowRef<CitationPreview | null>(null);
let openTimer: ReturnType<typeof setTimeout> | null = null;
let closeTimer: ReturnType<typeof setTimeout> | null = null;
let lastClosedAt = 0;
let suppressNextFocusPreview = false;

const previewSource = computed(() =>
  preview.value ? (props.result.evidence[preview.value.target.source] ?? null) : null,
);

const previewExcerpt = computed(() => {
  const current = preview.value;
  const source = previewSource.value;
  if (!current || !source) return '';
  const slices = current.target.ranges
    .map((range) => source.text.slice(range.start, range.end).trim())
    .filter(Boolean);
  const combined = (slices.length ? slices.join(' … ') : source.text.trim()).replace(/\s+/g, ' ');
  if (combined.length <= PREVIEW_MAX_CHARS) return combined;
  return Array.from(combined).slice(0, PREVIEW_MAX_CHARS).join('').trimEnd() + '…';
});

const previewStyle = computed(() => {
  const current = preview.value;
  if (!current) return undefined;
  return {
    left: `${current.left}px`,
    ...(current.placement === 'below'
      ? { top: `${current.top ?? 0}px` }
      : { bottom: `${current.bottom ?? 0}px` }),
    '--ai-preview-origin': `${current.originX}px ${current.placement === 'below' ? '0%' : '100%'}`,
  };
});

function isPreviewing(row: number, source: number) {
  return preview.value?.row === row && preview.value.target.source === source;
}

function clearPreviewTimers() {
  if (openTimer !== null) {
    clearTimeout(openTimer);
    openTimer = null;
  }
  if (closeTimer !== null) {
    clearTimeout(closeTimer);
    closeTimer = null;
  }
}

function dismissPreview(recordWarm = false) {
  clearPreviewTimers();
  if (preview.value && recordWarm) lastClosedAt = Date.now();
  preview.value = null;
}

function showPreview(trigger: HTMLButtonElement, row: number, target: CitationTarget) {
  clearPreviewTimers();
  const wrap = answerWrap.value;
  if (!wrap) {
    preview.value = { row, target, left: 0, bottom: 0, placement: 'above', originX: 16 };
    return;
  }
  const wrapRect = wrap.getBoundingClientRect();
  const btnRect = trigger.getBoundingClientRect();
  const cardWidth = wrapRect.width > 0 ? Math.min(296, wrapRect.width) : 296;
  const triggerCenter = btnRect.left - wrapRect.left + btnRect.width / 2;
  const rawLeft = btnRect.left - wrapRect.left - 8;
  const left =
    wrapRect.width > 0
      ? Math.max(0, Math.min(Math.round(rawLeft), Math.round(wrapRect.width - cardWidth)))
      : 0;
  const originX = Math.max(
    12,
    Math.min(Math.round(cardWidth - 12), Math.round(triggerCenter - left)),
  );
  const viewport = trigger.closest<HTMLElement>('.ai-body');
  const spaceAbove = btnRect.top - (viewport?.getBoundingClientRect().top ?? 0);
  const placement: 'above' | 'below' = viewport && spaceAbove < 148 ? 'below' : 'above';
  preview.value =
    placement === 'below'
      ? {
          row,
          target,
          left,
          top: Math.max(0, Math.round(btnRect.bottom - wrapRect.top + 8)),
          placement,
          originX,
        }
      : {
          row,
          target,
          left,
          bottom: Math.max(0, Math.round(wrapRect.bottom - btnRect.top + 8)),
          placement,
          originX,
        };
}

function schedulePreview(event: PointerEvent, row: number, target: CitationTarget) {
  if (event.pointerType === 'touch') return;
  const trigger = event.currentTarget as HTMLButtonElement | null;
  if (!trigger) return;
  if (closeTimer !== null) {
    clearTimeout(closeTimer);
    closeTimer = null;
  }
  if (isPreviewing(row, target.source)) return;
  const warm = preview.value !== null || Date.now() - lastClosedAt <= HOVER_WARM_WINDOW;
  if (warm) {
    showPreview(trigger, row, target);
    return;
  }
  if (openTimer !== null) clearTimeout(openTimer);
  openTimer = setTimeout(() => {
    openTimer = null;
    if (trigger.isConnected) showPreview(trigger, row, target);
  }, HOVER_OPEN_DELAY);
}

function scheduleClosePreview() {
  if (openTimer !== null) {
    clearTimeout(openTimer);
    openTimer = null;
  }
  if (!preview.value) return;
  if (closeTimer !== null) clearTimeout(closeTimer);
  closeTimer = setTimeout(() => {
    closeTimer = null;
    dismissPreview(true);
  }, HOVER_CLOSE_DELAY);
}

function cancelClosePreview() {
  if (closeTimer !== null) {
    clearTimeout(closeTimer);
    closeTimer = null;
  }
}

function openPreviewFromFocus(event: FocusEvent, row: number, target: CitationTarget) {
  if (suppressNextFocusPreview) {
    suppressNextFocusPreview = false;
    return;
  }
  const trigger = event.currentTarget as HTMLButtonElement | null;
  if (!trigger) return;
  showPreview(trigger, row, target);
}

function closePreviewFromBlur() {
  dismissPreview(false);
}

function onCiteEscape(event: KeyboardEvent) {
  if (event.isComposing || event.keyCode === 229 || !preview.value) return;
  event.preventDefault();
  event.stopPropagation();
  dismissPreview(false);
}

function onDocumentEscape(event: KeyboardEvent) {
  if (event.key !== 'Escape' || event.isComposing || event.keyCode === 229 || !preview.value)
    return;
  event.preventDefault();
  event.stopPropagation();
  dismissPreview(false);
}

watch(
  preview,
  (next, prev) => {
    if (typeof document === 'undefined') return;
    if (next && !prev) document.addEventListener('keydown', onDocumentEscape, true);
    else if (!next && prev) document.removeEventListener('keydown', onDocumentEscape, true);
  },
  { flush: 'sync' },
);

onBeforeUnmount(() => {
  clearPreviewTimers();
  if (typeof document !== 'undefined')
    document.removeEventListener('keydown', onDocumentEscape, true);
});

watch(
  () => props.result,
  () => {
    dismissPreview(false);
    active.value = null;
    sources.value?.querySelectorAll<HTMLDetailsElement>('details[open]').forEach((element) => {
      element.open = false;
    });
  },
  { flush: 'sync' },
);
function location(source: KnowledgeEvidence, ranges?: QuoteRange[]) {
  const labels = new Set<string>();
  for (const span of source.location?.spans ?? []) {
    if (
      ranges &&
      !ranges.some(
        (range) =>
          source.charStart + range.start < span.charEnd &&
          source.charStart + range.end > span.charStart,
      )
    )
      continue;
    if (span.physicalPage) labels.add(props.copy.page.replace('{n}', String(span.physicalPage)));
    else if (span.sheetName)
      labels.add(
        span.sheetName +
          (span.rowStart
            ? ' · ' +
              props.copy.rows +
              ' ' +
              span.rowStart +
              (span.rowEnd && span.rowEnd !== span.rowStart ? '–' + span.rowEnd : '')
            : ''),
      );
  }
  const suffix = Array.from(labels).slice(0, 2).join(', ');
  return (
    'v' +
    source.version +
    (suffix ? ' · ' + suffix : '') +
    (source.location?.truncated || labels.size > 2 ? ' …' : '')
  );
}

const passages = computed(() =>
  props.result.evidence.map((source, index) =>
    excerptParts(
      source.text,
      active.value?.target.source === index ? active.value.target.ranges : view.value.all[index],
    ),
  ),
);

function targetLabel(target: CitationTarget) {
  const source = props.result.evidence[target.source];
  return (
    props.copy.inspect +
    ' ' +
    (target.source + 1) +
    ' · ' +
    source.sourceName +
    ' · ' +
    location(source, target.ranges)
  );
}

function relativeTop(el: HTMLElement, viewport: HTMLElement | null) {
  return el.getBoundingClientRect().top - (viewport?.getBoundingClientRect().top ?? 0);
}
async function showQuote() {
  const selected = active.value;
  await nextTick();
  if (!selected || selected !== active.value || !selected.section.open) return;
  const mark = selected.section.querySelector<HTMLElement>('mark[data-current]');
  if (!mark) return;
  mark.focus({ preventScroll: true });
  const viewport = selected.section.closest<HTMLElement>('.ai-body');
  if (!viewport) return;
  const space = viewport.clientHeight;
  const top = relativeTop(selected.section, viewport);
  const height = selected.section.getBoundingClientRect().height;
  if (height + 12 <= space) {
    // Keep the heading, passage and return control together when they fit.
    if (top < 6) viewport.scrollTop += top - 6;
    else if (top + height > space - 6) viewport.scrollTop += top + height - space + 6;
    return;
  }
  // Move only the inner reader. scrollIntoView would also scroll the host application.
  const controls =
    selected.section.querySelector('.ai-kb-quote-tools')?.getBoundingClientRect().height ?? 0;
  const offset = Math.min(Math.max(controls + 12, space / 3), Math.max(0, space - 24));
  viewport.scrollTop += relativeTop(mark, viewport) - offset;
}
function inspect(event: MouseEvent, row: number, target: CitationTarget) {
  dismissPreview(false);
  const section =
    sources.value?.querySelectorAll<HTMLDetailsElement>('.ai-kb-source')[target.source];
  const origin = event.currentTarget as HTMLButtonElement;
  if (!section) return;
  const previous = active.value;
  if (previous?.origin === origin) {
    back();
    return;
  }
  if (previous && previous.section !== section && !previous.wasOpen) previous.section.open = false;
  active.value = {
    row,
    target,
    position: 0,
    origin,
    section,
    wasOpen: previous?.section === section ? previous.wasOpen : section.open,
    top: relativeTop(origin, section.closest('.ai-body')),
  };
  section.open = true;
  void showQuote();
}
function step(delta: number) {
  const previous = active.value;
  if (!previous) return;
  const position = previous.position + delta;
  if (position < 0 || position >= previous.target.ranges.length) return;
  active.value = { ...previous, position };
  void showQuote();
}
function moveQuote(event: KeyboardEvent, index: number, delta: number) {
  if (
    event.isComposing ||
    event.keyCode === 229 ||
    event.altKey ||
    event.ctrlKey ||
    event.shiftKey ||
    event.metaKey ||
    active.value?.target.source !== index ||
    active.value.target.ranges.length < 2
  )
    return;
  event.preventDefault();
  event.stopPropagation();
  step(delta);
}
function escape(event: KeyboardEvent, index: number) {
  if (event.isComposing || event.keyCode === 229 || active.value?.target.source !== index) return;
  event.stopPropagation();
  event.preventDefault();
  back();
}
function back() {
  const selected = active.value;
  active.value = null;
  if (!selected) return;
  if (!selected.wasOpen) selected.section.open = false;
  void nextTick(() => {
    if (active.value || !selected.origin.isConnected) return;
    const viewport = selected.origin.closest<HTMLElement>('.ai-body');
    if (viewport) viewport.scrollTop += relativeTop(selected.origin, viewport) - selected.top;
    suppressNextFocusPreview = true;
    selected.origin.focus({ preventScroll: true });
  });
}
function reveal(e: Event) {
  const element = e.currentTarget as HTMLDetailsElement;
  if (active.value?.section === element) {
    if (!element.open) active.value = null;
    return;
  }
  if (!element.open) return;
  const viewport = element.closest<HTMLElement>('.ai-body');
  if (!viewport) return;
  const extra = element.getBoundingClientRect().bottom - viewport.getBoundingClientRect().bottom;
  if (extra > 0)
    viewport.scrollTop += Math.min(
      extra,
      Math.max(0, element.getBoundingClientRect().top - viewport.getBoundingClientRect().top - 8),
    );
}
</script>

<style scoped>
.ai-kb-inspect {
  flex: none;
  color: var(--dock-accent);
  font-size: 12px;
  font-weight: 600;
}
.ai-kb-source summary:has(.ai-kb-inspect) {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr) auto auto;
  grid-auto-flow: column;
  row-gap: 0;
}
.ai-kb-source summary:has(.ai-kb-inspect) > :is(.ai-kb-number, .ai-kb-inspect, svg) {
  grid-row: span 2;
}
.ai-kb-source summary:has(.ai-kb-inspect) .ai-kb-locator {
  max-width: none;
}
</style>
