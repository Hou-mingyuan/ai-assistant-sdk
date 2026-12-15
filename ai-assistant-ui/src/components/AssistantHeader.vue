<template>
  <div
    class="ai-header"
    :class="{ 'ai-header-dragging': panelDragging }"
    @pointerdown="emit('pointerdown-header', $event)"
    @dblclick="onHeaderDblclick"
  >
    <span :id="`${uid}-title`" class="ai-title" :title="privateTitle || t.title">
      <span class="ai-header-brand-badge" aria-hidden="true">
        <BrandMark
          class="ai-header-brand-icon"
          :size="19"
          :active="loading"
          data-assistant-icon="sparkles"
        />
      </span>
      <span class="ai-title-meta">
        <span class="ai-title-text">{{ privateTitle || t.title }}</span>
      </span>
    </span>
    <slot name="mode" />
    <span class="ai-header-spacer" aria-hidden="true" />
    <div class="ai-header-actions">
      <button
        type="button"
        class="ai-new-session"
        :title="t.newSession"
        :aria-label="t.newSession"
        @click.stop="emit('start-new-session')"
      >
        <AssistantIcon name="plus" :size="15" :stroke-width="1.9" />
      </button>
      <button
        v-if="!privateTitle"
        type="button"
        class="ai-header-sessions"
        :title="t.sessionsDrawerTitle || 'All sessions'"
        :aria-label="t.sessionsDrawerTitle || 'All sessions'"
        @click.stop="emit('open-sessions-drawer')"
      >
        <AssistantIcon name="history" :size="15" :stroke-width="1.9" />
      </button>
      <button
        v-if="!privateTitle"
        type="button"
        class="ai-header-settings"
        :class="{ 'ai-header-settings-active': settingsOpen }"
        :title="settingsTitleLabel"
        :aria-label="settingsTitleLabel"
        :aria-pressed="settingsOpen ? 'true' : 'false'"
        @click.stop="emit('toggle-dock-settings')"
      >
        <AssistantIcon name="sliders-horizontal" :size="15" :stroke-width="1.9" />
      </button>
      <button
        type="button"
        class="ai-panel-expand"
        :class="{ 'ai-panel-expand-active': panelExpanded }"
        :title="panelExpanded ? t.shrinkPanel : t.expandPanel"
        :aria-label="panelExpanded ? t.shrinkPanel : t.expandPanel"
        :aria-pressed="panelExpanded ? 'true' : 'false'"
        @click.stop="emit('toggle-panel-expand')"
      >
        <AssistantIcon
          :name="panelExpanded ? 'minimize-2' : 'maximize-2'"
          :size="15"
          :stroke-width="1.9"
        />
      </button>
      <button
        type="button"
        class="ai-close"
        :aria-label="t.closePanel"
        @click="emit('close-panel')"
      >
        <AssistantIcon name="x" :size="15" :stroke-width="1.9" />
      </button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, type PropType } from 'vue';
import AssistantIcon from './AssistantIcon.vue';
import BrandMark from './BrandMark.vue';
import type { I18nMessages } from '../utils/i18n/types';

const props = defineProps({
  privateTitle: { type: String, default: '' },
  uid: {
    type: String,
    required: true,
  },
  panelDragging: {
    type: Boolean,
    required: true,
  },
  panelExpanded: {
    type: Boolean,
    default: false,
  },
  hasMessages: {
    type: Boolean,
    required: true,
  },
  loading: {
    type: Boolean,
    required: true,
  },
  settingsOpen: {
    type: Boolean,
    default: false,
  },
  t: {
    type: Object as PropType<I18nMessages>,
    required: true,
  },
});

const emit = defineEmits<{
  (e: 'pointerdown-header', event: PointerEvent): void;
  (e: 'open-sessions-drawer'): void;
  (e: 'toggle-panel-expand'): void;
  (e: 'toggle-dock-settings'): void;
  (e: 'start-new-session'): void;
  (e: 'close-panel'): void;
}>();

const settingsTitleLabel = computed(
  () => props.t.assistantSettingsTitle || props.t.edgeDockSettingsTitle || 'Settings',
);
function onHeaderDblclick(event: MouseEvent) {
  const target = event.target as HTMLElement | null;
  if (target?.closest('button, a, input, textarea, select')) return;
  emit('toggle-panel-expand');
}
</script>
