<template>
  <Teleport to="body">
    <div
      v-if="open"
      class="ai-cmd-palette-backdrop"
      :class="{ 'ai-dark': isDark }"
      role="dialog"
      aria-modal="true"
      :aria-label="effectiveTitle"
      @click.self="close"
      @keydown.esc.stop.prevent="close"
      @keydown.tab="trapTab"
      @keydown.ctrl.k.stop.prevent="close"
      @keydown.meta.k.stop.prevent="close"
    >
      <div
        ref="dialog"
        tabindex="-1"
        class="ai-cmd-palette"
        @keydown.down.prevent="moveDown"
        @keydown.up.prevent="moveUp"
        @keydown.enter.prevent="runActive"
      >
        <div class="ai-cmd-palette-search">
          <AssistantIcon class="ai-cmd-palette-icon" name="search" :size="17" />
          <input
            ref="searchInput"
            v-model="query"
            type="text"
            class="ai-cmd-palette-input"
            :placeholder="effectivePlaceholder"
            spellcheck="false"
            autocomplete="off"
            @input="activeIndex = 0"
          />
          <kbd class="ai-cmd-palette-kbd">Esc</kbd>
        </div>

        <ul class="ai-cmd-palette-list" role="listbox">
          <li
            v-for="(cmd, idx) in filteredCommands"
            :key="cmd.id"
            role="option"
            :aria-selected="idx === activeIndex"
            :class="['ai-cmd-palette-item', { active: idx === activeIndex }]"
            @click="run(cmd)"
            @mouseenter="activeIndex = idx"
          >
            <span class="ai-cmd-palette-item-icon" aria-hidden="true">
              <AssistantIcon
                :name="cmd.icon ?? 'circle'"
                :fallback-text="cmd.icon ?? ''"
                :size="15"
              />
            </span>
            <span class="ai-cmd-palette-item-label">{{ cmd.label }}</span>
            <span v-if="cmd.group" class="ai-cmd-palette-item-group">{{ cmd.group }}</span>
            <kbd v-if="cmd.shortcut" class="ai-cmd-palette-item-kbd">{{ cmd.shortcut }}</kbd>
          </li>
          <li v-if="!filteredCommands.length" class="ai-cmd-palette-empty">
            {{ effectiveEmptyText }}
          </li>
        </ul>

        <div class="ai-cmd-palette-foot">
          <span class="ai-cmd-palette-hint"><kbd>↑↓</kbd> {{ paletteCopy.navigate }}</span>
          <span class="ai-cmd-palette-hint"><kbd>Enter</kbd> {{ paletteCopy.select }}</span>
          <span class="ai-cmd-palette-hint"><kbd>Esc</kbd> {{ paletteCopy.close }}</span>
        </div>
      </div>
    </div>
  </Teleport>
</template>

<script setup lang="ts">
import { ref, computed, watch, nextTick } from 'vue';
import AssistantIcon from './AssistantIcon.vue';
import { useDialogFocus } from '../composables/useDialogFocus';
import type { CommandItem } from '../types/command-palette';
import type { Locale } from '../utils/i18n';

interface Props {
  open: boolean;
  commands: CommandItem[];
  isDark?: boolean;
  locale?: Locale;
  title?: string;
  placeholder?: string;
  emptyText?: string;
}

const PALETTE_COPY: Record<
  Locale,
  {
    title: string;
    placeholder: string;
    emptyText: string;
    navigate: string;
    select: string;
    close: string;
  }
> = {
  zh: {
    title: '命令面板 / Command Palette',
    placeholder: '搜索命令...',
    emptyText: '没有匹配的命令',
    navigate: '导航',
    select: '执行',
    close: '关闭',
  },
  en: {
    title: 'Command Palette',
    placeholder: 'Search commands…',
    emptyText: 'No matching commands',
    navigate: 'Navigate',
    select: 'Select',
    close: 'Close',
  },
  ja: {
    title: 'コマンドパレット',
    placeholder: 'コマンドを検索…',
    emptyText: '一致するコマンドがありません',
    navigate: '移動',
    select: '実行',
    close: '閉じる',
  },
  ko: {
    title: '명령 팔레트',
    placeholder: '명령 검색…',
    emptyText: '일치하는 명령이 없습니다',
    navigate: '이동',
    select: '실행',
    close: '닫기',
  },
};

const props = withDefaults(defineProps<Props>(), {
  isDark: false,
  locale: undefined,
  title: undefined,
  placeholder: undefined,
  emptyText: undefined,
});

const effectiveLocale = computed<Locale>(() => {
  if (props.locale) return props.locale;
  const sample = `${props.placeholder ?? ''} ${props.emptyText ?? ''}`;
  if (/[\u3040-\u30ff]/.test(sample)) return 'ja';
  if (/[\uac00-\ud7af]/.test(sample)) return 'ko';
  if (sample.trim() && !/[\u4e00-\u9fff]/.test(sample)) return 'en';
  return 'zh';
});

const paletteCopy = computed(() => PALETTE_COPY[effectiveLocale.value]);
const effectiveTitle = computed(() => props.title ?? paletteCopy.value.title);
const effectivePlaceholder = computed(() => props.placeholder ?? paletteCopy.value.placeholder);
const effectiveEmptyText = computed(() => props.emptyText ?? paletteCopy.value.emptyText);

const emit = defineEmits<{
  (e: 'update:open', value: boolean): void;
}>();

const query = ref('');
const activeIndex = ref(0);
const searchInput = ref<HTMLInputElement | undefined>(undefined);
const { dialog, trapTab } = useDialogFocus(searchInput);

const filteredCommands = computed(() => {
  const q = query.value.trim().toLowerCase();
  if (!q) return props.commands;
  return props.commands.filter((c) => {
    const hay = [c.label, c.group ?? '', c.shortcut ?? '', ...(c.keywords ?? [])]
      .join(' ')
      .toLowerCase();
    return hay.includes(q);
  });
});

watch(
  () => props.open,
  async (v) => {
    if (v) {
      query.value = '';
      activeIndex.value = 0;
      await nextTick();
      searchInput.value?.focus();
    }
  },
  { immediate: true },
);

watch(filteredCommands, (list) => {
  if (activeIndex.value >= list.length) {
    activeIndex.value = Math.max(0, list.length - 1);
  }
});

function close() {
  emit('update:open', false);
}

function moveDown() {
  if (!filteredCommands.value.length) return;
  activeIndex.value = (activeIndex.value + 1) % filteredCommands.value.length;
}

function moveUp() {
  if (!filteredCommands.value.length) return;
  activeIndex.value =
    activeIndex.value === 0 ? filteredCommands.value.length - 1 : activeIndex.value - 1;
}

function runActive() {
  const cmd = filteredCommands.value[activeIndex.value];
  if (cmd) run(cmd);
}

async function run(cmd: CommandItem) {
  close();
  try {
    await cmd.action();
  } catch (e) {
    console.warn('[CommandPalette] action threw', e);
  }
}
</script>

<style scoped>
.ai-cmd-palette-backdrop {
  position: fixed;
  inset: 0;
  z-index: 999999;
  background: rgba(15, 23, 42, 0.45);
  backdrop-filter: blur(4px);
  -webkit-backdrop-filter: blur(4px);
  display: flex;
  align-items: flex-start;
  justify-content: center;
  padding-top: 12vh;
}

.ai-cmd-palette {
  background: #ffffff;
  color: #171717;
  border: 1px solid #e5e5e5;
  border-radius: 14px;
  box-shadow:
    0 24px 64px -16px rgba(15, 23, 42, 0.32),
    0 12px 32px rgba(15, 23, 42, 0.14),
    0 1px 4px rgba(15, 23, 42, 0.08);
  width: min(580px, calc(100vw - 32px));
  max-height: calc(76vh);
  display: flex;
  flex-direction: column;
  overflow: hidden;
  font-family:
    'Inter',
    'SF Pro Text',
    -apple-system,
    BlinkMacSystemFont,
    'PingFang SC',
    'Microsoft YaHei',
    sans-serif;
}

.ai-cmd-palette-backdrop.ai-dark .ai-cmd-palette {
  background: #171717;
  color: #fafafa;
  border-color: #2e2e2e;
  box-shadow:
    0 24px 64px -16px rgba(0, 0, 0, 0.65),
    0 12px 32px rgba(0, 0, 0, 0.42),
    0 1px 4px rgba(0, 0, 0, 0.32);
}

.ai-cmd-palette-search {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 14px 16px;
  border-bottom: 1px solid #e5e5e5;
}

.ai-cmd-palette-backdrop.ai-dark .ai-cmd-palette-search {
  border-bottom-color: #2e2e2e;
}

.ai-cmd-palette-icon {
  flex: 0 0 auto;
  color: #525252;
}

.ai-cmd-palette-backdrop.ai-dark .ai-cmd-palette-icon {
  color: #a3a3a3;
}

.ai-cmd-palette-input {
  flex: 1;
  border: none;
  outline: none;
  background: transparent;
  font-size: 15px;
  color: inherit;
  letter-spacing: 0;
}

.ai-cmd-palette-input::placeholder {
  color: #6b7280;
  opacity: 1;
}

.ai-cmd-palette-backdrop.ai-dark .ai-cmd-palette-input::placeholder {
  color: #a3a3a3;
}

.ai-cmd-palette-kbd,
.ai-cmd-palette-item-kbd {
  padding: 2px 6px;
  background: #f5f5f5;
  border: 1px solid #d4d4d4;
  border-radius: 5px;
  font-size: 11px;
  line-height: 1.3;
  font-family: ui-monospace, Menlo, Consolas, monospace;
  font-variant-numeric: tabular-nums;
  color: #404040;
  font-weight: 500;
}

.ai-cmd-palette-backdrop.ai-dark .ai-cmd-palette-kbd,
.ai-cmd-palette-backdrop.ai-dark .ai-cmd-palette-item-kbd {
  background: #262626;
  border-color: #404040;
  color: #d4d4d4;
}

.ai-cmd-palette-list {
  list-style: none;
  margin: 0;
  padding: 6px;
  overflow-y: auto;
  flex: 1;
  scrollbar-width: thin;
}

.ai-cmd-palette-item {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 12px;
  border-radius: 8px;
  cursor: pointer;
  font-size: 13.5px;
  transition: background-color 100ms cubic-bezier(0.23, 1, 0.32, 1);
}

.ai-cmd-palette-item.active {
  background: rgba(17, 17, 17, 0.07);
  color: #171717;
}

.ai-cmd-palette-backdrop.ai-dark .ai-cmd-palette-item.active {
  background: rgba(255, 255, 255, 0.1);
  color: #fafafa;
}

.ai-cmd-palette-item-icon {
  width: 18px;
  height: 18px;
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  color: currentColor;
}

.ai-cmd-palette-item-icon svg {
  display: block;
}

.ai-cmd-palette-item-label {
  flex: 1;
}

.ai-cmd-palette-item-group {
  font-size: 11px;
  color: #525252;
  text-transform: uppercase;
  letter-spacing: 0.04em;
}

.ai-cmd-palette-backdrop.ai-dark .ai-cmd-palette-item-group {
  color: #a3a3a3;
}

.ai-cmd-palette-empty {
  padding: 24px;
  text-align: center;
  color: #525252;
  font-size: 13px;
}

.ai-cmd-palette-backdrop.ai-dark .ai-cmd-palette-empty {
  color: #a3a3a3;
}

.ai-cmd-palette-foot {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 14px;
  padding: 9px 16px;
  border-top: 1px solid #e5e5e5;
  background: #fafafa;
  font-size: 11.5px;
  line-height: 1.4;
  color: #525252;
}

.ai-cmd-palette-backdrop.ai-dark .ai-cmd-palette-foot {
  border-top-color: #2e2e2e;
  background: #1c1c1c;
  color: #a3a3a3;
}

.ai-cmd-palette-hint {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}

.ai-cmd-palette-foot kbd {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 18px;
  padding: 1px 5px;
  background: #ffffff;
  border: 1px solid #d4d4d4;
  border-radius: 5px;
  box-shadow: 0 1px 0 rgba(17, 17, 17, 0.05);
  color: #404040;
  font-family: ui-monospace, Menlo, Consolas, monospace;
  font-variant-numeric: tabular-nums;
  font-size: 10.5px;
  font-weight: 500;
  line-height: 1.35;
}

.ai-cmd-palette-backdrop.ai-dark .ai-cmd-palette-foot kbd {
  background: #262626;
  border-color: #404040;
  box-shadow: 0 1px 0 rgba(0, 0, 0, 0.25);
  color: #d4d4d4;
}

@media (prefers-reduced-motion: reduce) {
  .ai-cmd-palette-backdrop,
  .ai-cmd-palette,
  .ai-cmd-palette-item {
    animation: none;
    transition: none;
  }
}

@media (max-width: 820px) {
  .ai-cmd-palette-search,
  .ai-cmd-palette-item {
    min-height: 44px;
  }

  .ai-cmd-palette-input {
    min-height: 44px;
  }
}
</style>
