<template>
  <section
    class="ai-kb-picker"
    :class="{ 'is-open': open, 'is-pinned': document, 'is-stale': stale }"
    :aria-label="copy.scope"
    @keydown="navigate"
  >
    <div v-if="!open" class="ai-kb-pick-bar">
      <span>{{ copy.scope }}</span>
      <button
        ref="toggle"
        type="button"
        class="ai-kb-pick-toggle"
        :disabled="disabled"
        :aria-label="caption"
        :title="caption"
        @click="browse"
      >
        <AssistantIcon :name="document ? 'file-text' : 'library'" :size="15" />
        <b>{{ document?.sourceName ?? copy.allFiles }}</b>
        <small v-if="document">v{{ document.version }}</small>
        <AssistantIcon name="chevron-down" :size="14" />
      </button>
      <button
        v-if="document"
        type="button"
        class="ai-kb-pick-clear"
        :disabled="disabled"
        :aria-label="copy.clearFile"
        :title="copy.clearFile"
        @click="choose(null)"
      >
        <AssistantIcon name="x" :size="15" />
      </button>
    </div>
    <template v-else>
      <div class="ai-kb-pick-header">
        <strong>{{ copy.chooseFile }}</strong>
        <button
          type="button"
          :aria-label="copy.closeFiles"
          :title="copy.closeFiles"
          @click="close()"
        >
          <AssistantIcon name="x" :size="18" />
        </button>
      </div>
      <div class="ai-kb-pick-search">
        <AssistantIcon name="search" :size="16" />
        <input
          ref="search"
          v-model="query"
          type="text"
          autocomplete="off"
          data-ai-private
          data-ai-fill-ignore
          :placeholder="copy.fileSearch"
          :aria-label="copy.fileSearch"
          maxlength="240"
          @paste.stop
          @input.stop
        />
        <button v-if="query" type="button" :aria-label="copy.clearSearch" @click="resetQuery">
          <AssistantIcon name="x" :size="14" />
        </button>
      </div>
      <button
        v-if="!query.trim()"
        type="button"
        class="ai-kb-pick-all"
        :aria-pressed="!document"
        @click="choose(null)"
      >
        <AssistantIcon name="library" :size="17" /><b>{{ copy.allFiles }}</b>
        <AssistantIcon v-if="!document" name="check" :size="16" />
      </button>
      <p v-if="busy" role="status">{{ copy.listing }}</p>
      <p v-else-if="failed" role="alert">
        {{ copy.fileLoadError }}
        <button type="button" @click="load">{{ copy.again }}</button>
      </p>
      <p v-else-if="!filtered.length" role="status">
        {{ entries.length ? copy.noMatches : copy.noFiles }}
      </p>
      <div v-else ref="results" class="ai-kb-pick-files" role="group" :aria-label="copy.chooseFile">
        <button
          v-for="file in filtered"
          :key="file.id"
          type="button"
          :aria-pressed="file.id === document?.id && file.version === document.version && !stale"
          :title="file.sourceName + ' · v' + file.version"
          @click="choose(file)"
        >
          <span class="ai-kb-file-icon"><AssistantIcon name="file-text" :size="17" /></span>
          <span>
            <b>{{ file.sourceName }}</b>
            <small>
              v{{ file.version
              }}<template v-if="file.updatedAt"> · {{ file.updatedAt.slice(0, 10) }}</template>
              <template v-if="duplicates.has(file.sourceName)"> · {{ file.id.slice(-8) }}</template>
            </small>
          </span>
          <AssistantIcon
            v-if="file.id === document?.id && file.version === document.version && !stale"
            name="check"
            :size="16"
          />
        </button>
      </div>
    </template>
  </section>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch } from 'vue';
import { AiAssistantApiError, listKnowledgeDocuments, type KnowledgeDocument } from '../utils/api';
import type { KnowledgeLabels } from '../utils/knowledgeLabels';
import AssistantIcon from './AssistantIcon.vue';

type Selection = Pick<KnowledgeDocument, 'id' | 'version' | 'sourceName'>;
const props = defineProps<{
  baseUrl: string;
  token?: string;
  collection?: string;
  copy: KnowledgeLabels;
  document: Selection | null;
  disabled: boolean;
  stale: boolean;
}>();
const emit = defineEmits<{
  select: [document: Selection | null];
  browse: [open: boolean];
  denied: [error: AiAssistantApiError];
}>();
const toggle = ref<HTMLButtonElement>();
const search = ref<HTMLInputElement>();
const results = ref<HTMLElement>();
const open = ref(false);
const query = ref('');
const entries = shallowRef<KnowledgeDocument[]>([]);
const active = shallowRef<AbortController>();
const busy = computed(() => !!active.value);
const failed = ref(false);
const caption = computed(() =>
  props.document
    ? props.copy.changeFile + ' · ' + props.document.sourceName + ' · v' + props.document.version
    : props.copy.chooseFile + ' · ' + props.copy.allFiles,
);
const key = (v: string) => v.normalize('NFKC').trim().toLowerCase();
const filtered = computed(() => {
  const term = key(query.value);
  return term ? entries.value.filter((item) => key(item.sourceName).includes(term)) : entries.value;
});
const duplicates = computed(() => {
  const names = new Set<string>(),
    repeated = new Set<string>();
  for (const item of entries.value) {
    if (names.has(item.sourceName)) repeated.add(item.sourceName);
    names.add(item.sourceName);
  }
  return repeated;
});

function resetQuery() {
  query.value = '';
  search.value?.focus();
}
function stop() {
  const controller = active.value;
  active.value = undefined;
  controller?.abort();
  entries.value = [];
  query.value = '';
  failed.value = false;
}
function close(restore = true) {
  stop();
  if (!open.value) return;
  open.value = false;
  emit('browse', false);
  if (restore) void nextTick(() => toggle.value?.focus({ preventScroll: true }));
}
function choose(file: Selection | null) {
  if (props.disabled) return;
  close(false);
  emit('select', file ? { id: file.id, version: file.version, sourceName: file.sourceName } : null);
}
function browse() {
  if (props.disabled || open.value) return;
  open.value = true;
  emit('browse', true);
  void nextTick(() => search.value?.focus({ preventScroll: true }));
  void load();
}
async function load() {
  if (!open.value || active.value) return;
  const controller = new AbortController();
  active.value = controller;
  failed.value = false;
  try {
    const files = await listKnowledgeDocuments(props.baseUrl, props.collection, {
      token: props.token,
      signal: controller.signal,
    });
    if (active.value !== controller) return;
    const unique = new Set(files.map((f) => f.id));
    if (
      unique.size !== files.length ||
      files.some(
        (f) =>
          !f.sourceName.trim() ||
          !/^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$/.test(f.id) ||
          f.version > 2147483647,
      )
    ) {
      failed.value = true;
      return;
    }
    entries.value = files;
  } catch (error) {
    if (active.value !== controller) return;
    if (error instanceof AiAssistantApiError && (error.status === 401 || error.status === 403)) {
      close(false);
      emit('denied', error);
    } else failed.value = true;
  } finally {
    if (active.value === controller) active.value = undefined;
  }
}
function navigate(event: KeyboardEvent) {
  if (!open.value) return;
  if (event.isComposing || event.keyCode === 229) {
    if (event.key === 'Escape') event.stopPropagation();
    return;
  }
  if (event.key === 'Escape') {
    event.preventDefault();
    event.stopPropagation();
    close();
    return;
  }
  const rows = Array.from(results.value?.querySelectorAll('button') ?? []);
  if (event.key === 'Enter' && event.target === search.value) {
    event.preventDefault();
    event.stopPropagation();
    if (rows.length === 1) rows[0]?.click();
    else rows[0]?.focus();
    return;
  }
  if (!rows.length || !['ArrowDown', 'ArrowUp'].includes(event.key)) return;
  const at = rows.findIndex((el) => el === event.target);
  if (at < 0 && event.target !== search.value) return;
  event.preventDefault();
  event.stopPropagation();
  const next = event.key === 'ArrowDown' ? (at + 1) % rows.length : at - 1;
  if (next === -1) search.value?.focus();
  else rows[next < 0 ? rows.length - 1 : next]?.focus();
}
watch(
  () => [props.baseUrl, props.collection, props.token],
  () => close(false),
  { flush: 'sync' },
);
onBeforeUnmount(stop);
</script>
