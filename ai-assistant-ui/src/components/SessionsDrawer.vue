<template>
  <Teleport to="body">
    <Transition name="ai-modal">
      <div
        v-if="open"
        class="ai-personalize-overlay ai-sessions-drawer-overlay"
        :data-ai-panel="panelId"
        :class="{ 'ai-dark': isDark }"
        role="presentation"
        @keydown="$emit('panel-keydown', $event)"
        @click.self="$emit('close')"
      >
        <div
          ref="dialog"
          class="ai-personalize-dialog ai-sessions-drawer"
          tabindex="-1"
          role="dialog"
          aria-modal="true"
          :aria-labelledby="titleId"
          @keydown.tab="trapTab"
          @keydown="onDrawerKeydown"
          @click.stop="onDrawerSurfaceClick"
        >
          <div class="ai-personalize-head">
            <h2 :id="titleId" class="ai-personalize-title">
              {{ t.sessionsDrawerTitle || 'All sessions' }}
              <span class="ai-sessions-drawer-count">{{ sessions.length }}</span>
            </h2>
            <button
              type="button"
              class="ai-personalize-close"
              :aria-label="t.closePanel"
              @click="$emit('close')"
            >
              <AssistantIcon name="x" :size="16" />
            </button>
          </div>

          <div class="ai-sessions-drawer-search">
            <span class="ai-sessions-drawer-search-icon" aria-hidden="true">
              <AssistantIcon name="search" :size="15" />
            </span>
            <input
              ref="search"
              v-model="filterText"
              type="search"
              :placeholder="t.sessionsDrawerSearch || 'Filter by title…'"
              :aria-label="t.sessionsDrawerSearch || 'Filter sessions'"
              class="ai-sessions-drawer-input"
              :class="{ 'has-clear': filterText.length > 0 }"
            />
            <div class="ai-sessions-drawer-search-end">
              <span
                v-if="crossSearch.effectiveQuery.value && crossSearch.totalMatches.value > 0"
                class="ai-sessions-drawer-search-count"
                role="status"
                aria-live="polite"
              >
                {{
                  (t.sessionsDrawerMatchesCount || '{count} matches').replace(
                    '{count}',
                    String(crossSearch.totalMatches.value),
                  )
                }}
              </span>
              <button
                v-if="filterText.length > 0"
                type="button"
                class="ai-sessions-drawer-search-clear"
                :aria-label="drawerCopy.clearSearchAria"
                @click.stop="clearSearch"
              >
                <AssistantIcon name="x" :size="13" />
              </button>
            </div>
          </div>

          <div v-if="grouped.length === 0" class="ai-sessions-drawer-empty" role="status">
            <span class="ai-sessions-drawer-empty-icon" aria-hidden="true">
              <AssistantIcon :name="hasActiveFilter ? 'search' : 'history'" :size="20" />
            </span>
            <p class="ai-sessions-drawer-empty-text">
              {{
                hasActiveFilter
                  ? t.sessionsDrawerEmpty || 'No sessions match this filter.'
                  : drawerCopy.emptyNoSessions
              }}
            </p>
            <button
              v-if="hasActiveFilter"
              type="button"
              class="ai-sessions-drawer-clear-btn"
              @click.stop="clearSearch"
            >
              {{ drawerCopy.clearSearch }}
            </button>
          </div>

          <div v-else ref="listRef" class="ai-sessions-drawer-list">
            <div v-for="group in grouped" :key="group.label" class="ai-sessions-drawer-group">
              <div class="ai-sessions-drawer-group-title">{{ group.label }}</div>
              <div
                v-for="s in group.items"
                :key="s.id"
                :data-session-id="s.id"
                class="ai-sessions-drawer-item"
                :class="{
                  'is-active': s.id === activeId,
                  'is-highlighted': highlightedId === s.id && !editingId,
                  'is-editing': editingId === s.id,
                  'is-confirming-delete': confirmDeleteId === s.id,
                }"
                @mouseenter="onRowHover(s.id)"
              >
                <button
                  v-if="editingId !== s.id"
                  type="button"
                  class="ai-sessions-drawer-item-main"
                  :aria-current="s.id === activeId ? 'true' : undefined"
                  @click="onPick(s.id)"
                  @focus="onRowFocus(s.id)"
                >
                  <span class="ai-sessions-drawer-item-title">
                    <span
                      v-if="s.pinned"
                      class="ai-sessions-drawer-item-pin"
                      :aria-label="t.sessionsDrawerPinned || 'Pinned'"
                    >
                      <AssistantIcon name="star" :size="12" />
                    </span>
                    {{ s.title || t.newSession || 'New chat' }}
                  </span>
                  <span class="ai-sessions-drawer-item-meta">
                    <span class="ai-sessions-drawer-item-time">{{ formatTime(s.createdAt) }}</span>
                    <span class="ai-sessions-drawer-item-sep" aria-hidden="true">·</span>
                    <span class="ai-sessions-drawer-item-msgs">
                      {{ s.messages.length }} {{ t.sessionsDrawerMsgUnit || 'msgs' }}
                    </span>
                  </span>
                </button>
                <form
                  v-else
                  class="ai-sessions-drawer-item-edit"
                  @submit.prevent="commitRename(s.id)"
                >
                  <input
                    ref="renameInputRef"
                    v-model="editingTitle"
                    type="text"
                    maxlength="80"
                    class="ai-sessions-drawer-rename-input"
                    :aria-label="t.sessionsDrawerRename || 'Rename session'"
                    @keydown.escape="cancelRename"
                    @blur="commitRename(s.id)"
                  />
                </form>
                <div class="ai-sessions-drawer-item-actions" @click.stop>
                  <template v-if="confirmDeleteId === s.id">
                    <div
                      class="ai-sessions-drawer-delete-confirm"
                      role="group"
                      :aria-label="
                        drawerCopy.confirmDeleteAria(s.title || t.newSession || 'New chat')
                      "
                    >
                      <button
                        ref="confirmDeleteBtnRef"
                        type="button"
                        class="ai-sessions-drawer-confirm-delete"
                        :aria-label="
                          drawerCopy.confirmDeleteAria(s.title || t.newSession || 'New chat')
                        "
                        @click.stop="confirmDelete(s.id)"
                      >
                        {{ drawerCopy.confirmDelete }}
                      </button>
                      <button
                        type="button"
                        class="ai-sessions-drawer-confirm-cancel"
                        :aria-label="drawerCopy.cancelDelete"
                        @click.stop="cancelDelete"
                      >
                        {{ drawerCopy.cancelDelete }}
                      </button>
                    </div>
                  </template>
                  <template v-else>
                    <button
                      type="button"
                      class="ai-sessions-drawer-item-act"
                      :class="{ active: s.pinned }"
                      :title="t.sessionsDrawerPin || 'Pin'"
                      :aria-label="t.sessionsDrawerPin || 'Pin'"
                      :aria-pressed="s.pinned ? 'true' : 'false'"
                      @click.stop="changeSession('toggle-pin', s.id)"
                    >
                      <AssistantIcon name="star" :size="15" />
                    </button>
                    <button
                      type="button"
                      class="ai-sessions-drawer-item-act"
                      :title="t.sessionsDrawerRename || 'Rename'"
                      :aria-label="t.sessionsDrawerRename || 'Rename'"
                      @click.stop="startRename(s, $event)"
                    >
                      <AssistantIcon name="pencil" :size="15" />
                    </button>
                    <button
                      v-if="sessions.length > 1"
                      type="button"
                      class="ai-sessions-drawer-item-act ai-sessions-drawer-item-delete"
                      :title="t.closeSession || 'Delete'"
                      :aria-label="t.closeSession || 'Delete'"
                      @click.stop="requestDelete(s.id, $event)"
                    >
                      <AssistantIcon name="x" :size="15" />
                    </button>
                  </template>
                </div>
                <!-- K39: matched-message snippets shown under each session
                     when filterText is active and message bodies contain it.
                     Up to maxPerSession entries (3 by default) with HTML-safe
                     highlight; click jumps the host into that session + scrolls
                     to the message via the pick-message emit. -->
                <ul
                  v-if="
                    crossSearch.effectiveQuery.value &&
                    crossSearch.matchesBySession.value.get(s.id)?.length
                  "
                  class="ai-sessions-drawer-match-list"
                >
                  <li
                    v-for="match in crossSearch.matchesBySession.value.get(s.id) ?? []"
                    :key="match.sessionId + ':' + match.msgIndex"
                    class="ai-sessions-drawer-match"
                  >
                    <button
                      type="button"
                      class="ai-sessions-drawer-match-btn"
                      :title="match.rawText"
                      @click.stop="onPickMessage(match.sessionId, match.msgIndex)"
                    >
                      <span class="ai-sessions-drawer-match-role">
                        <AssistantIcon :name="match.role === 'user' ? 'user' : 'bot'" :size="14" />
                      </span>
                      <!-- match.snippet is escaped in useCrossSessionSearch; only <mark> is injected. -->
                      <!-- eslint-disable vue/no-v-html -->
                      <span class="ai-sessions-drawer-match-snippet" v-html="match.snippet" />
                      <!-- eslint-enable vue/no-v-html -->
                    </button>
                  </li>
                </ul>
              </div>
            </div>
          </div>

          <div class="ai-sessions-drawer-footer" aria-hidden="true">
            <span class="ai-sessions-drawer-kbd-hint">
              <kbd>↑↓</kbd> {{ drawerCopy.navHint }}
            </span>
            <span class="ai-sessions-drawer-kbd-hint">
              <kbd>Enter</kbd> {{ drawerCopy.openHint }}
            </span>
            <span class="ai-sessions-drawer-kbd-hint">
              <kbd>Esc</kbd>
              {{ confirmDeleteId ? drawerCopy.cancelDeleteHint : drawerCopy.closeHint }}
            </span>
          </div>
        </div>
      </div>
    </Transition>
  </Teleport>
</template>

<script setup lang="ts">
import { computed, nextTick, ref, toRef, watch } from 'vue';
import AssistantIcon from './AssistantIcon.vue';
import type { I18nMessages, Locale } from '../utils/i18n';
import type { SessionEntry } from '../composables/useMultiSession';
import { useCrossSessionSearch } from '../composables/useCrossSessionSearch';
import { useDialogFocus } from '../composables/useDialogFocus';

const props = defineProps<{
  open: boolean;
  panelId?: string;
  isDark: boolean;
  t: I18nMessages;
  sessions: SessionEntry[];
  activeId: string;
}>();

const emit = defineEmits<{
  (e: 'panel-keydown', event: KeyboardEvent): void;
  (e: 'close'): void;
  (e: 'pick', id: string): void;
  /** K39: jump to a specific message inside a (possibly different) session. */
  (e: 'pick-message', sessionId: string, msgIndex: number): void;
  (e: 'delete', id: string): void;
  (e: 'toggle-pin', id: string): void;
  (e: 'rename', id: string, title: string): void;
}>();

const DRAWER_COPY: Record<
  Locale,
  {
    clearSearch: string;
    clearSearchAria: string;
    emptyNoSessions: string;
    confirmDelete: string;
    confirmDeleteAria: (title: string) => string;
    cancelDelete: string;
    navHint: string;
    openHint: string;
    closeHint: string;
    cancelDeleteHint: string;
  }
> = {
  zh: {
    clearSearch: '清空搜索',
    clearSearchAria: '清空搜索关键词',
    emptyNoSessions: '暂无会话',
    confirmDelete: '确认删除',
    confirmDeleteAria: (title) => `确认删除「${title}」`,
    cancelDelete: '取消',
    navHint: '导航',
    openHint: '打开',
    closeHint: '关闭',
    cancelDeleteHint: '取消删除',
  },
  en: {
    clearSearch: 'Clear search',
    clearSearchAria: 'Clear search filter',
    emptyNoSessions: 'No sessions yet.',
    confirmDelete: 'Delete',
    confirmDeleteAria: (title) => `Confirm delete ${title}`,
    cancelDelete: 'Cancel',
    navHint: 'Navigate',
    openHint: 'Open',
    closeHint: 'Close',
    cancelDeleteHint: 'Cancel delete',
  },
  ja: {
    clearSearch: '検索をクリア',
    clearSearchAria: '検索条件をクリア',
    emptyNoSessions: 'セッションがありません。',
    confirmDelete: '削除する',
    confirmDeleteAria: (title) => `「${title}」を削除確定`,
    cancelDelete: 'キャンセル',
    navHint: '移動',
    openHint: '開く',
    closeHint: '閉じる',
    cancelDeleteHint: '削除を取消',
  },
  ko: {
    clearSearch: '검색 지우기',
    clearSearchAria: '검색어 지우기',
    emptyNoSessions: '세션이 없습니다.',
    confirmDelete: '삭제',
    confirmDeleteAria: (title) => `${title} 삭제 확인`,
    cancelDelete: '취소',
    navHint: '이동',
    openHint: '열기',
    closeHint: '닫기',
    cancelDeleteHint: '삭제 취소',
  },
};

const effectiveLocale = computed<Locale>(() => {
  const sample = `${props.t.sessionsDrawerTitle ?? ''} ${props.t.sessionsDrawerSearch ?? ''} ${props.t.sessionsDrawerEmpty ?? ''}`;
  if (/[\u3040-\u30ff]/.test(sample)) return 'ja';
  if (/[\uac00-\ud7af]/.test(sample)) return 'ko';
  if (/[\u4e00-\u9fff]/.test(sample)) return 'zh';
  return 'en';
});

const drawerCopy = computed(() => DRAWER_COPY[effectiveLocale.value]);

const titleId = `ai-sessions-drawer-title-${Math.random().toString(36).slice(2, 8)}`;
const filterText = ref('');
const hasActiveFilter = computed(() => filterText.value.trim().length > 0);
const search = ref<HTMLInputElement>();
const listRef = ref<HTMLElement>();
const { dialog, trapTab } = useDialogFocus(search);
let renameButton: HTMLElement | null = null;
let deleteTriggerButton: HTMLElement | null = null;

/**
 * K39: feeds the live filterText into the cross-session search composable.
 * Returned `matchesBySession` is consumed inline above to render the snippet
 * list under each session item; `totalMatches` shows the badge next to the
 * search input.
 */
const crossSearch = useCrossSessionSearch({
  sessions: toRef(props, 'sessions'),
  query: filterText,
});

const editingId = ref<string | null>(null);
const editingTitle = ref('');
const renameInputRef = ref<HTMLInputElement | HTMLInputElement[] | null>(null);
const confirmDeleteId = ref<string | null>(null);
const confirmDeleteBtnRef = ref<HTMLButtonElement | HTMLButtonElement[] | null>(null);
const highlightedId = ref<string | null>(null);

interface SessionGroup {
  label: string;
  items: SessionEntry[];
}

/** 把 sessions 按时间桶分组；pinned 会话统一在最顶部 "Pinned" 分组，按 createdAt 倒序 */
const grouped = computed<SessionGroup[]>(() => {
  const q = filterText.value.trim().toLowerCase();
  const filtered = q
    ? props.sessions.filter(
        (s) =>
          (s.title || '').toLowerCase().includes(q) ||
          s.messages.some((m) => (m.content || '').toLowerCase().includes(q)),
      )
    : props.sessions.slice();
  filtered.sort((a, b) => b.createdAt - a.createdAt);

  const now = new Date();
  const startOfToday = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
  const startOfYesterday = startOfToday - 24 * 60 * 60 * 1000;
  const startOfWeek = startOfToday - 7 * 24 * 60 * 60 * 1000;

  const pinnedLabel = props.t.sessionsDrawerPinned || 'Pinned';
  const todayLabel = props.t.sessionsDrawerToday || 'Today';
  const yesterdayLabel = props.t.sessionsDrawerYesterday || 'Yesterday';
  const weekLabel = props.t.sessionsDrawerThisWeek || 'This week';
  const olderLabel = props.t.sessionsDrawerOlder || 'Older';

  const buckets = new Map<string, SessionEntry[]>();
  for (const s of filtered) {
    let label: string;
    if (s.pinned) label = pinnedLabel;
    else if (s.createdAt >= startOfToday) label = todayLabel;
    else if (s.createdAt >= startOfYesterday) label = yesterdayLabel;
    else if (s.createdAt >= startOfWeek) label = weekLabel;
    else label = olderLabel;
    const arr = buckets.get(label) ?? [];
    arr.push(s);
    buckets.set(label, arr);
  }
  /* Display order: Pinned 永远在最顶，其他按时间桶 */
  const order = [pinnedLabel, todayLabel, yesterdayLabel, weekLabel, olderLabel];
  return order
    .filter((label) => buckets.has(label))
    .map((label) => ({ label, items: buckets.get(label)! }));
});

const flatItems = computed<SessionEntry[]>(() => grouped.value.flatMap((g) => g.items));

watch(
  () => props.open,
  (isOpen) => {
    editingId.value = null;
    editingTitle.value = '';
    confirmDeleteId.value = null;
    deleteTriggerButton = null;
    if (isOpen) {
      const hasActive = flatItems.value.some((s) => s.id === props.activeId);
      highlightedId.value = hasActive ? props.activeId : (flatItems.value[0]?.id ?? null);
    }
  },
  { immediate: true },
);

watch(flatItems, (items) => {
  if (confirmDeleteId.value && !items.some((s) => s.id === confirmDeleteId.value)) {
    confirmDeleteId.value = null;
    deleteTriggerButton = null;
  }
  if (items.length === 0) {
    highlightedId.value = null;
    return;
  }
  if (!highlightedId.value || !items.some((s) => s.id === highlightedId.value)) {
    highlightedId.value = items[0].id;
  }
});

watch(filterText, () => {
  confirmDeleteId.value = null;
  deleteTriggerButton = null;
});

function onPickMessage(sessionId: string, msgIndex: number) {
  confirmDeleteId.value = null;
  emit('pick-message', sessionId, msgIndex);
  emit('close');
}

function onPick(id: string) {
  confirmDeleteId.value = null;
  emit('pick', id);
  emit('close');
}

function onRowHover(id: string) {
  if (!editingId.value) highlightedId.value = id;
}

function onRowFocus(id: string) {
  if (!editingId.value) highlightedId.value = id;
}

function onDrawerSurfaceClick() {
  if (confirmDeleteId.value) {
    confirmDeleteId.value = null;
    deleteTriggerButton = null;
  }
}

function clearSearch() {
  filterText.value = '';
  confirmDeleteId.value = null;
  deleteTriggerButton = null;
  void nextTick(() => {
    search.value?.focus({ preventScroll: true });
  });
}

function startRename(s: SessionEntry, event: MouseEvent) {
  confirmDeleteId.value = null;
  deleteTriggerButton = null;
  renameButton = event.currentTarget as HTMLElement;
  editingId.value = s.id;
  editingTitle.value = s.title || '';
  void nextTick(() => {
    const refEl = renameInputRef.value;
    const el = Array.isArray(refEl) ? refEl[0] : refEl;
    if (el) {
      el.focus();
      el.select();
    }
  });
}

function cancelRename(event: KeyboardEvent) {
  if (event.isComposing || event.keyCode === 229) return;
  event.preventDefault();
  event.stopPropagation();
  editingId.value = null;
  editingTitle.value = '';
  renameButton?.focus({ preventScroll: true });
  renameButton = null;
}

function requestDelete(id: string, event: MouseEvent) {
  editingId.value = null;
  editingTitle.value = '';
  deleteTriggerButton = event.currentTarget as HTMLElement;
  confirmDeleteId.value = id;
  highlightedId.value = id;
  void nextTick(() => {
    const refEl = confirmDeleteBtnRef.value;
    const el = Array.isArray(refEl) ? refEl[0] : refEl;
    el?.focus({ preventScroll: true });
  });
}

function cancelDelete() {
  const origin = deleteTriggerButton;
  confirmDeleteId.value = null;
  deleteTriggerButton = null;
  void nextTick(() => {
    if (origin?.isConnected) origin.focus({ preventScroll: true });
    else search.value?.focus({ preventScroll: true });
  });
}

function confirmDelete(id: string) {
  confirmDeleteId.value = null;
  deleteTriggerButton = null;
  emit('delete', id);
  restoreAfterUpdate();
}

function findRowElement(id: string): HTMLElement | null {
  if (!listRef.value) return null;
  const rows = listRef.value.querySelectorAll<HTMLElement>('.ai-sessions-drawer-item');
  for (const row of rows) {
    if (row.dataset.sessionId === id) return row;
  }
  return null;
}

function moveHighlight(step: 1 | -1, syncListFocus: boolean) {
  const items = flatItems.value;
  if (items.length === 0) return;
  confirmDeleteId.value = null;
  deleteTriggerButton = null;
  const currentIndex = items.findIndex((s) => s.id === highlightedId.value);
  const nextIndex =
    currentIndex < 0
      ? step > 0
        ? 0
        : items.length - 1
      : (currentIndex + step + items.length) % items.length;
  const nextItem = items[nextIndex];
  highlightedId.value = nextItem.id;
  void nextTick(() => {
    const row = findRowElement(nextItem.id);
    row?.scrollIntoView?.({ block: 'nearest' });
    if (syncListFocus) {
      row?.querySelector<HTMLElement>('.ai-sessions-drawer-item-main')?.focus({
        preventScroll: true,
      });
    }
  });
}

function onDrawerKeydown(event: KeyboardEvent) {
  if (event.defaultPrevented || event.isComposing || event.keyCode === 229) return;
  if (editingId.value) return;

  if (event.key === 'Escape') {
    event.preventDefault();
    event.stopPropagation();
    if (confirmDeleteId.value) {
      cancelDelete();
      return;
    }
    emit('close');
    return;
  }

  if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
    if (flatItems.value.length === 0) return;
    const target = event.target as HTMLElement | null;
    const inSearch = target === search.value;
    const inList = !!target && !!listRef.value?.contains(target);
    const onDialog = target === dialog.value;
    if (!inSearch && !inList && !onDialog) return;
    event.preventDefault();
    moveHighlight(event.key === 'ArrowDown' ? 1 : -1, inList);
    return;
  }

  if (event.key === 'Enter') {
    if (confirmDeleteId.value) return;
    const target = event.target as HTMLElement | null;
    if (target !== search.value && target !== dialog.value) return;
    const targetId = highlightedId.value;
    if (!targetId || !flatItems.value.some((s) => s.id === targetId)) return;
    event.preventDefault();
    event.stopPropagation();
    onPick(targetId);
  }
}

// Moving a row between groups or removing its editor can detach the focused control.
function restoreAfterUpdate(preferred?: HTMLElement | null) {
  void nextTick(() => {
    if (dialog.value && document.activeElement === document.body) {
      (preferred?.isConnected ? preferred : search.value)?.focus({ preventScroll: true });
    }
  });
}

function changeSession(action: 'toggle-pin' | 'delete', id: string) {
  confirmDeleteId.value = null;
  deleteTriggerButton = null;
  if (action === 'delete') emit('delete', id);
  else emit('toggle-pin', id);
  restoreAfterUpdate();
}

function commitRename(id: string) {
  if (editingId.value !== id) return;
  const button = renameButton;
  renameButton = null;
  const newTitle = editingTitle.value.trim();
  if (newTitle) emit('rename', id, newTitle);
  editingId.value = null;
  editingTitle.value = '';
  restoreAfterUpdate(button);
}

function formatTime(ts: number): string {
  const d = new Date(ts);
  const hh = String(d.getHours()).padStart(2, '0');
  const mm = String(d.getMinutes()).padStart(2, '0');
  return `${hh}:${mm}`;
}
</script>
