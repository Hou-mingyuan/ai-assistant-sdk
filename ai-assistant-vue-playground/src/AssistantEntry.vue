<template>
  <div
    v-if="!assistantMounted && (delayed || assistantLoadError)"
    class="assistant-launch-status"
    :class="{ 'needs-reload': offerReload }"
  >
    <template v-if="offerReload">
      <div role="alert">
        <strong>助手仍未能加载</strong>
        <p>刷新会清除本页未保存的输入，请先保存需要的内容。</p>
      </div>
      <button type="button" @click="dismissLaunchError">返回编辑</button>
      <button type="button" data-assistant-reload @click="reloadPage">
        确认刷新
      </button>
    </template>
    <template v-else>
      <span role="status">{{
        assistantLoadError ? "暂时无法打开助手" : "正在打开助手…"
      }}</span>
      <button
        type="button"
        @click="
          assistantLoadError ? requestAssistantOpen() : cancelAssistantOpen()
        "
      >
        {{ assistantLoadError ? "重试" : "取消" }}
      </button>
      <button
        v-if="assistantLoadError"
        type="button"
        class="dismiss-launch-error"
        aria-label="关闭提示"
        @click="dismissLaunchError"
      >
        ×
      </button>
    </template>
  </div>
  <button
    v-if="!assistantMounted"
    ref="loaderFabRef"
    type="button"
    class="assistant-loader-fab"
    :class="{
      'is-loading': assistantLoading,
      'has-error': assistantLoadError,
    }"
    :aria-label="
      assistantLoadError
        ? '加载助手失败，点击重试'
        : assistantLoading
          ? '正在加载 AI 助手'
          : '打开 AI 助手'
    "
    :aria-busy="assistantLoading"
    :disabled="assistantLoading"
    @click="requestAssistantOpen"
    @pointerenter="prepareAssistant"
    @focus="prepareAssistant"
    @blur="stopWarming"
    @pointermove="onLoaderFabPointerMove"
    @pointerleave="leaveLauncher"
    @pointercancel="leaveLauncher"
  >
    <LoaderCircle
      v-if="assistantLoading"
      :size="22"
      class="assistant-loader-spin"
      aria-hidden="true"
    />
    <TriangleAlert
      v-else-if="assistantLoadError"
      :size="22"
      aria-hidden="true"
    />
    <svg
      v-else
      class="assistant-loader-bot"
      width="27"
      height="27"
      viewBox="0 0 24 24"
      fill="none"
      aria-hidden="true"
    >
      <rect
        x="3.5"
        y="5.5"
        width="17"
        height="13"
        rx="6"
        stroke="currentColor"
        stroke-width="1.75"
        fill="currentColor"
        fill-opacity="0.14"
      />
      <path
        d="M12 3V5.5"
        stroke="currentColor"
        stroke-width="1.7"
        stroke-linecap="round"
      />
      <circle
        class="assistant-loader-beacon"
        cx="12"
        cy="2.6"
        r="1.15"
        fill="currentColor"
      />
      <g class="assistant-loader-eyes-track" :style="loaderEyeStyle">
        <g class="assistant-loader-eyes">
          <rect
            x="8.1"
            y="10.3"
            width="2.2"
            height="3.5"
            rx="1.1"
            fill="currentColor"
          />
          <rect
            x="13.7"
            y="10.3"
            width="2.2"
            height="3.5"
            rx="1.1"
            fill="currentColor"
          />
        </g>
      </g>
    </svg>
  </button>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from "vue";
import { LoaderCircle, TriangleAlert } from "@lucide/vue";
import type { AssistantLauncher } from "@ai-assistant/vue/launcher";

const props = defineProps<{ launcher?: AssistantLauncher }>();
const assistantMounted = ref(false);
const assistantLoading = ref(false);
const assistantLoadError = ref(false);
const failedOpens = ref(0);
const offerReload = computed(
  () => assistantLoadError.value && failedOpens.value >= 2,
);
const loaderFabRef = ref<HTMLButtonElement>();
const loaderEyeX = ref(0);
const loaderEyeY = ref(0);
const loaderEyeStyle = computed(() => ({
  transform: `translate(${loaderEyeX.value}px, ${loaderEyeY.value}px)`,
}));

function resetLoaderEyes(): void {
  loaderEyeX.value = 0;
  loaderEyeY.value = 0;
}

function onLoaderFabPointerMove(event: PointerEvent): void {
  if (assistantLoading.value || assistantLoadError.value) {
    resetLoaderEyes();
    return;
  }
  if (
    typeof window !== "undefined" &&
    window.matchMedia?.("(prefers-reduced-motion: reduce)").matches
  ) {
    resetLoaderEyes();
    return;
  }
  const el = loaderFabRef.value;
  if (!el) return;
  const rect = el.getBoundingClientRect();
  if (!rect.width || !rect.height) return;
  const nx = Math.max(
    -1,
    Math.min(1, ((event.clientX - rect.left) / rect.width - 0.5) * 2),
  );
  const ny = Math.max(
    -1,
    Math.min(1, ((event.clientY - rect.top) / rect.height - 0.5) * 2),
  );
  loaderEyeX.value = Number((nx * 2.1).toFixed(2));
  loaderEyeY.value = Number((ny * 1.6).toFixed(2));
}

let launchAttempt = 0;
let warming: ReturnType<typeof setTimeout> | undefined;
let notice: ReturnType<typeof setTimeout> | undefined;
const delayed = ref(false);

function stopWarming() {
  clearTimeout(warming);
  warming = undefined;
}
function leaveLauncher() {
  stopWarming();
  resetLoaderEyes();
}
function prepareAssistant(event: PointerEvent | FocusEvent): void {
  if (
    !props.launcher ||
    assistantMounted.value ||
    assistantLoading.value ||
    assistantLoadError.value
  )
    return;
  if ("pointerType" in event && event.pointerType !== "mouse") return;
  if (event.type === "focus" && !loaderFabRef.value?.matches(":focus-visible"))
    return;
  const connection = (
    navigator as Navigator & {
      connection?: { saveData?: boolean; effectiveType?: string };
    }
  ).connection;
  if (connection?.saveData || connection?.effectiveType?.includes("2g")) return;
  stopWarming();
  warming = setTimeout(() => {
    void props.launcher?.preload();
  }, 100);
}
function requestAssistantOpen(): void {
  if (assistantLoading.value || assistantMounted.value) return;
  stopWarming();
  assistantLoading.value = true;
  assistantLoadError.value = false;
  const attempt = ++launchAttempt;
  notice = setTimeout(() => {
    delayed.value = true;
  }, 300);
  if (!props.launcher) {
    window.dispatchEvent(
      new CustomEvent("ai-assistant-load", { detail: { open: true } }),
    );
    return;
  }
  void props.launcher.open().then(
    (opened) => {
      if (attempt !== launchAttempt) return;
      if (opened) onAssistantReady();
      else onAssistantLoadError();
    },
    () => {
      if (attempt === launchAttempt) onAssistantLoadError();
    },
  );
}
function completeLaunch() {
  clearTimeout(notice);
  delayed.value = false;
  assistantLoading.value = false;
}
function cancelAssistantOpen() {
  if (!assistantLoading.value) return;
  launchAttempt++;
  props.launcher?.close();
  completeLaunch();
  void nextTick(() => loaderFabRef.value?.focus({ preventScroll: true }));
}
function dismissLaunchError() {
  assistantLoadError.value = false;
  void nextTick(() => loaderFabRef.value?.focus({ preventScroll: true }));
}
function reloadPage() {
  // Some browser module maps remember a failed import. Never discard host
  // form contents on a network error or retry without an explicit choice.
  if (offerReload.value) window.location.reload();
}
function onAssistantReady(): void {
  completeLaunch();
  assistantMounted.value = true;
  assistantLoadError.value = false;
}
function onAssistantLoadError(): void {
  completeLaunch();
  failedOpens.value++;
  assistantLoadError.value = true;
}
function onAssistantLoaderShortcut(event: KeyboardEvent): void {
  if (
    assistantMounted.value ||
    event.defaultPrevented ||
    event.isComposing ||
    event.keyCode === 229 ||
    event.repeat
  )
    return;
  if (assistantLoadError.value && event.key === "Escape") {
    event.preventDefault();
    dismissLaunchError();
  } else if (assistantLoading.value && event.key === "Escape") {
    event.preventDefault();
    cancelAssistantOpen();
  } else if ((event.ctrlKey || event.metaKey) && event.key === "/") {
    event.preventDefault();
    requestAssistantOpen();
  }
}
onMounted(() => {
  if (!props.launcher) {
    window.addEventListener("ai-assistant-ready", onAssistantReady);
    window.addEventListener("ai-assistant-load-error", onAssistantLoadError);
  }
  window.addEventListener("keydown", onAssistantLoaderShortcut);
});
onBeforeUnmount(() => {
  launchAttempt++;
  stopWarming();
  completeLaunch();
  props.launcher?.destroy();
  window.removeEventListener("ai-assistant-ready", onAssistantReady);
  window.removeEventListener("ai-assistant-load-error", onAssistantLoadError);
  window.removeEventListener("keydown", onAssistantLoaderShortcut);
});
</script>

<style scoped>
.assistant-launch-status {
  position: fixed;
  right: max(96px, env(safe-area-inset-right));
  bottom: calc(30px + env(safe-area-inset-bottom));
  display: flex;
  align-items: center;
  gap: 8px;
  z-index: 2147483000;
  max-width: calc(100vw - 108px);
  min-height: 44px;
  padding: 5px 6px 5px 14px;
  border: 1px solid #e2e5ec;
  border-radius: 16px;
  background: #fff;
  box-shadow: 0 6px 20px #192b4617;
  color: #30364a;
  font-size: 14px;
  line-height: 1.45;
  box-sizing: border-box;
}
.assistant-launch-status button {
  flex-shrink: 0;
  font: inherit;
  font-weight: 600;
  color: #204fb4;
  background: #edf3ff;
  min-height: 36px;
  min-width: 48px;
  cursor: pointer;
  border: 0;
  border-radius: 10px;
}
.assistant-launch-status button:focus-visible {
  outline: 2px solid #2457d6;
  outline-offset: 2px;
}
.assistant-launch-status.needs-reload {
  flex-wrap: wrap;
  justify-content: flex-end;
  width: 302px;
  padding: 16px;
}
.assistant-launch-status.needs-reload p {
  margin: 6px 0;
  color: #4e5c73;
}
.assistant-launch-status.needs-reload button {
  padding: 0 12px;
}
.assistant-launch-status.needs-reload button:first-of-type {
  background: transparent;
  color: #323d52;
}
.assistant-launch-status .dismiss-launch-error {
  color: #47546c;
  font-size: 21px;
  min-width: 36px;
  background: transparent;
}
@media (max-width: 480px) {
  .assistant-launch-status {
    right: 16px;
    max-width: calc(100vw - 32px);
    bottom: calc(94px + env(safe-area-inset-bottom));
  }
  .assistant-launch-status button,
  .assistant-launch-status .dismiss-launch-error {
    min-height: 44px;
    min-width: 44px;
  }
}
.assistant-loader-fab {
  position: fixed;
  right: calc(24px + env(safe-area-inset-right));
  bottom: calc(24px + env(safe-area-inset-bottom));
  z-index: 2147483000;
  display: grid;
  place-items: center;
  box-sizing: border-box;
  padding: 0;
  cursor: pointer;
  transition:
    transform 160ms ease,
    box-shadow 160ms ease;
  width: 58px;
  height: 58px;
  border: 2px solid transparent;
  border-radius: 999px;
  color: #ffffff;
  background:
    linear-gradient(145deg, var(--demo-primary-from, #30384f), #101220 75%)
      padding-box,
    linear-gradient(111deg, #79cafa, #9686fc 33%, #e3a4dc 63%, #ffbc83 90%)
      border-box;
  background-size:
    100% 100%,
    160% 160%;
  box-shadow:
    0 8px 20px #18285530,
    -3px 1px 14px #6e8cf855,
    4px -1px 12px #ffa38655;
  animation:
    assistantLoaderFloat 3.8s ease-in-out infinite,
    assistantLoaderAurora 5.2s ease-in-out infinite;
}

.assistant-loader-fab:disabled {
  cursor: wait;
  opacity: 0.86;
}

.assistant-loader-fab:not(:disabled):hover {
  color: #ffffff;
  transform: translateY(-3px) scale(1.06);
  box-shadow:
    0 20px 36px -10px rgba(17, 17, 17, 0.52),
    inset 0 2px 4px rgba(255, 255, 255, 0.62),
    inset 0 -6px 12px rgba(0, 0, 0, 0.28);
}

.assistant-loader-fab > svg {
  filter: drop-shadow(0 2px 6px rgba(0, 0, 0, 0.28));
  transition: transform 220ms cubic-bezier(0.22, 1, 0.36, 1);
}

.assistant-loader-fab:not(:disabled):hover > svg {
  transform: scale(1.06);
}

.assistant-loader-eyes-track {
  transition: transform 95ms ease-out;
  will-change: transform;
}

.assistant-loader-eyes,
.assistant-loader-beacon {
  transform-box: fill-box;
  transform-origin: center;
}

.assistant-loader-eyes {
  animation: assistantLoaderBlink 4.6s ease-in-out infinite;
}

.assistant-loader-beacon {
  animation: assistantLoaderGlow 3.2s ease-in-out infinite;
}

.assistant-loader-fab:focus-visible {
  border-radius: 999px;
  outline: 2px solid var(--demo-primary-from, #171717);
  outline-offset: 3px;
}

.assistant-loader-fab.has-error {
  color: #ffffff;
  background: linear-gradient(135deg, #dc2626, #f97316);
}

@keyframes assistantLoaderFloat {
  0%,
  100% {
    transform: translateY(0);
  }
  50% {
    transform: translateY(-4px);
  }
}

@keyframes assistantLoaderAurora {
  0%,
  100% {
    background-position: 0% 50%;
  }
  50% {
    background-position: 100% 50%;
  }
}

@keyframes assistantLoaderBlink {
  0%,
  44%,
  48%,
  92%,
  96%,
  100% {
    transform: scaleY(1);
  }
  46%,
  94% {
    transform: scaleY(0.12);
  }
}

@keyframes assistantLoaderGlow {
  0%,
  100% {
    transform: scale(0.75);
    opacity: 0.48;
  }
  50% {
    transform: scale(1.25);
    opacity: 1;
  }
}

@media (prefers-reduced-motion: reduce) {
  .assistant-loader-fab,
  .assistant-loader-eyes,
  .assistant-loader-beacon,
  .assistant-loader-eyes-track,
  .assistant-loader-fab > svg {
    animation: none;
    transition: none;
  }
}

.assistant-loader-spin {
  animation: assistantLoaderSpin 800ms linear infinite;
}

@keyframes assistantLoaderSpin {
  to {
    transform: rotate(360deg);
  }
}
</style>
