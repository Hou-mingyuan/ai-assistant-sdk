<template>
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
          @click="inspect($event, row, target)"
        >
          {{ target.source + 1 }}
        </button></span
      ></span
    ><template v-if="view.tail">{{ view.tail }}</template>
  </p>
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
import { computed, nextTick, ref, shallowRef, watch } from 'vue';
import {
  answerLinks,
  excerptParts,
  type CitationTarget,
  type QuoteRange,
} from '../utils/knowledgeLinks';
import AssistantIcon from './AssistantIcon.vue';
import type { KnowledgeAnswerResult, KnowledgeEvidence } from '../utils/api';
import type { KnowledgeLabels } from '../utils/knowledgeLabels';

const props = defineProps<{
  result: KnowledgeAnswerResult;
  copy: KnowledgeLabels;
  canChoose?: boolean;
}>();
const emit = defineEmits<{ choose: [source: KnowledgeEvidence] }>();
const sources = ref<HTMLElement>();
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
watch(
  () => props.result,
  () => {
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
