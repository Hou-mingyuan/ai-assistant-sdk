<template>
  <div v-if="selectedModel" class="ai-composer-model-picker" :title="selectedModel">
    <button
      v-if="showModelPicker"
      ref="modelTriggerRef"
      type="button"
      class="ai-composer-model-trigger"
      :disabled="loading"
      :aria-label="`${label}: ${selectedModel}`"
      :aria-expanded="modelMenuOpen ? 'true' : 'false'"
      :aria-controls="`${uid}-model-menu`"
      aria-haspopup="menu"
      @pointerdown.stop
      @dblclick.stop
      @click.stop="toggleModelMenu"
      @keydown.down.stop.prevent="openModelMenu"
      @keydown.up.stop.prevent="openModelMenu"
    >
      <span class="ai-composer-model-name">{{ selectedModel }}</span>
      <AssistantIcon class="ai-composer-model-chevron" name="chevron-down" :size="13" />
    </button>
    <span v-else class="ai-composer-model-name">{{ selectedModel }}</span>
    <div
      v-if="modelMenuOpen"
      :id="`${uid}-model-menu`"
      ref="modelMenuRef"
      class="ai-composer-model-menu"
      role="menu"
      :aria-label="label"
      @pointerdown.stop
      @dblclick.stop
      @keydown.esc.stop.prevent="closeModelMenu"
      @keydown.down.stop.prevent="moveModelFocus(1)"
      @keydown.up.stop.prevent="moveModelFocus(-1)"
      @keydown.home.stop.prevent="focusModelOption(0)"
      @keydown.end.stop.prevent="focusModelOption(selectableModels.length - 1)"
      @keydown.tab="modelMenuOpen = false"
    >
      <button
        v-for="model in selectableModels"
        :key="model"
        type="button"
        class="ai-composer-model-option"
        role="menuitemradio"
        :aria-checked="model === selectedModel ? 'true' : 'false'"
        :title="model"
        @click.stop="selectModel(model)"
      >
        <span>{{ model }}</span>
        <AssistantIcon v-if="model === selectedModel" name="check" :size="14" />
      </button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import AssistantIcon from './AssistantIcon.vue';

const props = defineProps<{
  uid: string;
  selectedModel: string;
  modelChoices: string[];
  showModelPicker: boolean;
  loading: boolean;
  label: string;
}>();
const emit = defineEmits<{ 'update:selectedModel': [model: string] }>();

const selectableModels = computed(() =>
  Array.from(new Set([props.selectedModel, ...props.modelChoices].filter(Boolean))),
);
const modelTriggerRef = ref<HTMLButtonElement | null>(null);
const modelMenuRef = ref<HTMLElement | null>(null);
const modelMenuOpen = ref(false);

function focusModelOption(index: number) {
  modelMenuRef.value?.querySelectorAll<HTMLButtonElement>('button')[index]?.focus();
}

async function openModelMenu() {
  if (props.loading || !props.showModelPicker) return;
  modelMenuOpen.value = true;
  await nextTick();
  focusModelOption(Math.max(0, selectableModels.value.indexOf(props.selectedModel)));
}

function closeModelMenu() {
  modelMenuOpen.value = false;
  modelTriggerRef.value?.focus();
}

function toggleModelMenu() {
  if (modelMenuOpen.value) closeModelMenu();
  else void openModelMenu();
}

function moveModelFocus(delta: number) {
  const buttons = Array.from(modelMenuRef.value?.querySelectorAll('button') ?? []);
  const index = buttons.findIndex((button) => button === document.activeElement);
  focusModelOption((index + delta + buttons.length) % buttons.length);
}

function selectModel(model: string) {
  emit('update:selectedModel', model);
  closeModelMenu();
}

function onOutsidePointerDown(event: PointerEvent) {
  if (
    modelMenuOpen.value &&
    event.target instanceof Node &&
    !modelTriggerRef.value?.contains(event.target) &&
    !modelMenuRef.value?.contains(event.target)
  ) {
    modelMenuOpen.value = false;
  }
}

watch(
  () => [props.loading, props.showModelPicker, props.selectedModel],
  () => {
    modelMenuOpen.value = false;
  },
);
onMounted(() => document.addEventListener('pointerdown', onOutsidePointerDown));
onBeforeUnmount(() => document.removeEventListener('pointerdown', onOutsidePointerDown));
</script>
