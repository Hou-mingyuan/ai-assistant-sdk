<template>
  <div class="ai-kb-sources">
    <details
      v-for="(source, index) in result.evidence"
      :key="index"
      class="ai-kb-source"
      @toggle="reveal"
    >
      <summary :aria-label="copy.inspect + ' ' + (index + 1) + ' ' + source.sourceName">
        <span class="ai-kb-number">{{ index + 1 }}</span>
        <span class="ai-kb-name" :title="source.sourceName">{{ source.sourceName }}</span>
        <span class="ai-kb-locator">{{ location(source) }}</span>
        <AssistantIcon name="chevron-down" :size="14" />
      </summary>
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
            ><mark v-if="part.quoted">{{ part.text }}</mark
            ><template v-else>{{ part.text }}</template></template
          >
        </p>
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
import { computed } from 'vue';
import AssistantIcon from './AssistantIcon.vue';
import type { KnowledgeAnswerResult, KnowledgeEvidence } from '../utils/api';
import type { KnowledgeLabels } from '../utils/knowledgeLabels';

const props = defineProps<{ result: KnowledgeAnswerResult; copy: KnowledgeLabels }>();
function location(source: KnowledgeEvidence) {
  const labels = new Set<string>();
  for (const span of source.location?.spans ?? []) {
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

// Offsets refer to the original normalized document, not to the returned snippet.
// Use only structured citations, never bracketed text emitted by the model.
const passages = computed(() =>
  props.result.evidence.map((source, index) => {
    const ranges = (props.result.claims ?? [])
      .flatMap((claim) => claim.citations)
      .filter((c) => c.source === '来源' + (index + 1))
      .map((c) => ({
        start: c.quoteCharStart - source.charStart,
        end: c.quoteCharEnd - source.charStart,
      }))
      .sort((a, b) => a.start - b.start);
    const parts: { text: string; quoted: boolean }[] = [];
    let offset = 0;
    for (const range of ranges) {
      if (range.end <= offset) continue;
      if (range.start > offset)
        parts.push({ text: source.text.slice(offset, range.start), quoted: false });
      parts.push({
        text: source.text.slice(Math.max(offset, range.start), range.end),
        quoted: true,
      });
      offset = range.end;
    }
    if (offset < source.text.length) parts.push({ text: source.text.slice(offset), quoted: false });
    return parts;
  }),
);
function reveal(e: Event) {
  const element = e.currentTarget as HTMLDetailsElement;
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
