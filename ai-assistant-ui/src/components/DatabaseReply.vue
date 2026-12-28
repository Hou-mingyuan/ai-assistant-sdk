<template>
  <section v-if="table" ref="root" class="ai-db-result" :aria-label="copy.title">
    <div class="ai-db-top">
      <div class="ai-db-count">
        <AssistantIcon name="columns-3" :size="15" />
        <span>{{ copy.title }}</span>
        <span class="ai-db-size">{{ copy.count.replace('{n}', String(table.rows.length)) }}</span>
      </div>
      <div class="ai-db-modes" role="group" :aria-label="copy.title">
        <button type="button" :aria-pressed="detail" @click="changeView(true)">
          {{ copy.details }}
        </button>
        <button type="button" :aria-pressed="!detail" @click="changeView(false)">
          {{ copy.table }}
        </button>
      </div>
    </div>
    <div v-if="table.rows.length > pageSize" class="ai-db-search">
      <AssistantIcon name="search" :size="14" />
      <input
        ref="search"
        v-model="query"
        :placeholder="copy.find"
        :aria-label="copy.find"
        autocomplete="off"
        spellcheck="false"
        maxlength="240"
        @keydown.esc="clearOnEscape"
      />
      <span v-if="query.trim()" role="status">{{
        copy.matches.replace('{n}', String(filtered.length))
      }}</span>
      <button v-if="query" type="button" :aria-label="copy.clear" @click="clearSearch">
        <AssistantIcon name="x" :size="14" />
      </button>
    </div>
    <div v-if="!filtered.length" class="ai-db-empty" role="status">{{ copy.noMatches }}</div>
    <template v-else>
      <div
        v-if="detail"
        class="ai-db-fields-scroll"
        tabindex="0"
        role="region"
        :aria-label="copy.details"
      >
        <dl class="ai-db-fields">
          <div
            v-for="(column, i) in table.columns"
            :key="i"
            :class="{ 'ai-db-span': wideField(column, filtered[position][i]) }"
          >
            <dt>{{ column }}</dt>
            <dd :class="{ 'ai-db-digits': numericCell(filtered[position][i]) }">
              {{ filtered[position][i] }}
            </dd>
          </div>
        </dl>
      </div>
      <div
        v-else
        class="ai-db-grid-wrap"
        :class="{ 'ai-db-more-right': moreRight, 'ai-db-more-left': moreLeft }"
      >
        <div
          ref="grid"
          class="ai-db-grid"
          role="region"
          tabindex="0"
          :aria-label="copy.table"
          :class="{ 'ai-db-more-right': moreRight, 'ai-db-more-left': moreLeft }"
          @scroll.passive="measureOverflow"
        >
          <table :aria-label="copy.title">
            <thead>
              <tr>
                <th
                  v-for="(column, i) in table.columns"
                  :key="i"
                  scope="col"
                  :class="{ 'ai-db-digits': numeric[i] }"
                  :aria-sort="
                    sortCol === i ? (sortDir === 'asc' ? 'ascending' : 'descending') : 'none'
                  "
                >
                  <button type="button" class="ai-db-sort-btn" @click="toggleSort(i)">
                    <span>{{ column }}</span>
                    <span
                      class="ai-db-sort-arrow"
                      :class="{ 'is-active': sortCol === i }"
                      aria-hidden="true"
                    >
                      <svg
                        v-if="sortCol === i && sortDir === 'asc'"
                        viewBox="0 0 16 16"
                        width="11"
                        height="11"
                        fill="none"
                        stroke="currentColor"
                        stroke-width="1.8"
                        stroke-linecap="round"
                        stroke-linejoin="round"
                      >
                        <path d="M8 12.5v-9M4.5 7 8 3.5 11.5 7" />
                      </svg>
                      <svg
                        v-else-if="sortCol === i && sortDir === 'desc'"
                        viewBox="0 0 16 16"
                        width="11"
                        height="11"
                        fill="none"
                        stroke="currentColor"
                        stroke-width="1.8"
                        stroke-linecap="round"
                        stroke-linejoin="round"
                      >
                        <path d="M8 3.5v9M4.5 9 8 12.5 11.5 9" />
                      </svg>
                      <svg
                        v-else
                        viewBox="0 0 16 16"
                        width="11"
                        height="11"
                        fill="none"
                        stroke="currentColor"
                        stroke-width="1.6"
                        stroke-linecap="round"
                        stroke-linejoin="round"
                      >
                        <path d="M5.5 6 8 3.5 10.5 6M5.5 10 8 12.5 10.5 10" />
                      </svg>
                    </span>
                  </button>
                </th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="item in sortedPageRows"
                :key="item.origIdx"
                :class="{ 'ai-db-current': visited && position === item.origIdx }"
              >
                <td v-for="(value, i) in item.row" :key="i" :class="{ 'ai-db-digits': numeric[i] }">
                  <button
                    v-if="i === 0"
                    type="button"
                    class="ai-db-drill"
                    :aria-label="copy.details + ' · ' + (item.origIdx + 1) + ' · ' + value"
                    @click="inspect(item.origIdx)"
                  >
                    <span>{{ value }}</span>
                    <AssistantIcon name="chevron-right" :size="13" />
                  </button>
                  <template v-else>{{ value }}</template>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>
      <div v-if="detail ? filtered.length > 1 : filtered.length > pageSize" class="ai-db-pages">
        <button
          type="button"
          :aria-label="detail ? copy.previous : copy.previousPage"
          :disabled="atStart"
          @click="move(-1)"
        >
          <AssistantIcon name="chevron-right" :size="16" />
        </button>
        <span role="status" aria-live="polite"
          >{{ detail ? position + 1 : pageStart + 1 + '–' + (pageStart + pageRows.length) }} /
          {{ filtered.length }}</span
        >
        <button
          type="button"
          :aria-label="detail ? copy.next : copy.nextPage"
          :disabled="atEnd"
          @click="move(1)"
        >
          <AssistantIcon name="chevron-right" :size="16" />
        </button>
      </div>
    </template>
    <p v-if="table.rows.length === 100" class="ai-db-limit">{{ copy.more }}</p>
  </section>
  <div v-else class="ai-bubble ai-db-text">{{ plain }}</div>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue';
import { parseDatabaseTable, numericCell } from '../utils/databaseResult';
import { en, type I18nMessages } from '../utils/i18n';
import AssistantIcon from './AssistantIcon.vue';

const props = defineProps<{ content: string; t: I18nMessages }>();
const copy = computed(() => props.t.database ?? en.database!);
const root = ref<HTMLElement>();
const grid = ref<HTMLElement>();
const moreRight = ref(false);
const moreLeft = ref(false);
const visited = ref(false);
const search = ref<HTMLInputElement>();
const query = ref('');
const position = ref(0);
const width = ref(440);
const selectedView = ref<boolean>();
const sortCol = ref<number | null>(null);
const sortDir = ref<'asc' | 'desc' | null>(null);
const pageSize = 5;
const table = computed(() => parseDatabaseTable(props.content));
const plain = computed(() => props.content.replace(/^(`{3,})text\n([\s\S]*?)\n\1$/, '$2'));
const detail = computed(
  () => selectedView.value ?? (table.value?.rows.length === 1 || width.value < 365),
);
const numeric = computed(
  () =>
    table.value?.columns.map((_, i) =>
      table.value!.rows.every((row) => row[i] === '—' || numericCell(row[i])),
    ) ?? [],
);
const filtered = computed(() => {
  const rows = table.value?.rows ?? [];
  const term = query.value.trim().toLowerCase();
  return term
    ? rows.filter((row) => row.some((value) => value.toLowerCase().includes(term)))
    : rows;
});
const pageStart = computed(() => Math.floor(position.value / pageSize) * pageSize);
const pageRows = computed(() => filtered.value.slice(pageStart.value, pageStart.value + pageSize));
// numericCell guarantees plain decimals. Compare digits to retain cents at any magnitude.
function compareDecimals(left: string, right: string) {
  const [a = '', fractionA = ''] = left.replace(/^[+-]?0*/, '').split('.');
  const [b = '', fractionB = ''] = right.replace(/^[+-]?0*/, '').split('.');
  const negativeA = left.startsWith('-') && (a !== '' || /[1-9]/.test(fractionA));
  const negativeB = right.startsWith('-') && (b !== '' || /[1-9]/.test(fractionB));
  if (negativeA !== negativeB) return negativeA ? -1 : 1;
  const scale = Math.max(fractionA.length, fractionB.length);
  const lhs = a + fractionA.padEnd(scale, '0');
  const rhs = b + fractionB.padEnd(scale, '0');
  const order = a.length - b.length || (lhs < rhs ? -1 : lhs > rhs ? 1 : 0);
  return negativeA ? -order : order;
}

const sortedPageRows = computed(() => {
  const items = pageRows.value.map((row, idx) => ({ row, origIdx: pageStart.value + idx }));
  const col = sortCol.value;
  const dir = sortDir.value;
  if (col == null || !dir) return items;
  const isNum = !!numeric.value[col];
  const factor = dir === 'asc' ? 1 : -1;
  return items.slice().sort((a, b) => {
    const va = a.row[col] ?? '';
    const vb = b.row[col] ?? '';
    if (va === vb) return a.origIdx - b.origIdx;
    if (va === '—') return 1;
    if (vb === '—') return -1;
    if (isNum) return compareDecimals(va, vb) * factor;
    return va.localeCompare(vb, undefined, { numeric: true }) * factor;
  });
});

function toggleSort(col: number) {
  if (sortCol.value !== col) {
    sortCol.value = col;
    sortDir.value = 'asc';
  } else if (sortDir.value === 'asc') {
    sortDir.value = 'desc';
  } else {
    sortCol.value = null;
    sortDir.value = null;
  }
}
const atStart = computed(() => (detail.value ? position.value : pageStart.value) === 0);
const atEnd = computed(
  () => filtered.value.length <= (detail.value ? position.value + 1 : pageStart.value + pageSize),
);

function wideField(label: string, value: string) {
  return label.length > 12 || value.length > (width.value < 365 ? 12 : 17);
}
function changeView(showDetail: boolean) {
  if (!showDetail) visited.value = true;
  selectedView.value = showDetail;
}
function measureOverflow() {
  const scroller = grid.value;
  moreLeft.value = !!scroller && scroller.scrollLeft > 1;
  moreRight.value =
    !!scroller && scroller.scrollWidth - scroller.clientWidth - scroller.scrollLeft > 1;
}
watch(
  [grid, pageRows, width],
  () => {
    measureOverflow();
  },
  { flush: 'post' },
);
function inspect(index: number) {
  position.value = index;
  changeView(true);
  void nextTick(() =>
    root.value
      ?.querySelector<HTMLButtonElement>('.ai-db-modes button')
      ?.focus({ preventScroll: true }),
  );
}
function move(direction: number) {
  if ((direction === 1 && atEnd.value) || (direction === -1 && atStart.value)) return;
  visited.value = detail.value;
  position.value = detail.value
    ? position.value + direction
    : pageStart.value + direction * pageSize;
  const region = root.value?.querySelector<HTMLElement>('.ai-db-fields-scroll, .ai-db-grid');
  if (region) region.scrollTop = 0;
}
function clearSearch() {
  query.value = '';
  search.value?.focus({ preventScroll: true });
}
function clearOnEscape(event: KeyboardEvent) {
  if (!query.value || event.isComposing || event.keyCode === 229) return;
  event.preventDefault();
  event.stopPropagation();
  clearSearch();
}
watch(
  query,
  () => {
    position.value = 0;
    visited.value = false;
    const region = root.value?.querySelector<HTMLElement>('.ai-db-fields-scroll, .ai-db-grid');
    if (region) {
      region.scrollTop = 0;
      region.scrollLeft = 0;
    }
  },
  { flush: 'sync' },
);
watch(
  () => props.content,
  () => {
    query.value = '';
    visited.value = false;
    position.value = 0;
    selectedView.value = undefined;
    sortCol.value = null;
    sortDir.value = null;
  },
  { flush: 'sync' },
);
let observer: ResizeObserver | undefined;
watch(
  root,
  (el) => {
    observer?.disconnect();
    if (!el) return;
    if (el.clientWidth) width.value = el.clientWidth;
    if (typeof ResizeObserver !== 'undefined') {
      observer = new ResizeObserver(([entry]) => {
        if (entry?.contentRect.width) width.value = entry.contentRect.width;
      });
      observer.observe(el);
    }
  },
  { flush: 'post' },
);
onBeforeUnmount(() => observer?.disconnect());
</script>
