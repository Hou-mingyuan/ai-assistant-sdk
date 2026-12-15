import { computed, ref, watch, onUnmounted, type ComputedRef, type Ref } from 'vue';
import { useMessageVirtualScroll } from './useMessageVirtualScroll';
import type { AiAssistantOptions } from '../index';

/**
 * Refactor (T1-Wave3)：把 AiAssistant.vue 里"消息区滚动 + 显示 scrollToBottom 按钮 +
 * C10 虚拟滚动接入"三块零散逻辑整合到一个 composable。
 *
 * 调用契约：
 *
 * - 父组件持有 `bodyRef` HTMLElement ref（消息容器 div）
 * - 父组件持有 `displayedMessages.length`（已经过 session search 折叠的可视消息数）
 * - 父组件需要把模板的 `@scroll.passive` 绑到本 composable 暴露的 `onBodyScrollForVirtual`
 * - 父组件需要把 `MessageList` 的 `:virtual-slice` 绑到 `virtualSliceForList`
 * - 父组件需要把 `MessageList` 的 `:on-measure-height` 绑到（启用时）`onVirtualMeasureHeight`
 *
 * 滚动约定：
 *
 * - 保存内容增长前的跟随选择；向上阅读暂停，回到底部或主动发送恢复
 * - 内容/尺寸观察只调度 rAF，不在 ResizeObserver 内写布局
 * - bodyRef 切换与卸载时取消全部监听、观察与待执行帧
 * - showScrollToBottomBtn 距底 300px 触发
 * - 虚拟滚动通过 rAF 合并 scroll 事件，避免主线程阻塞
 * - 测量到的真实高度 > 估算时自动修正 scrollTop，保持 viewport 稳定
 */

interface UseScrollAndVirtualOptions {
  bodyRef: Ref<HTMLElement | undefined>;
  displayedMessageCount: ComputedRef<number>;
  /** 来自 reactive(options) 的 virtualScroll 配置；本 composable 只读 */
  virtualScrollOption: ComputedRef<{ threshold: number; estimatedItemHeight: number } | null>;
}

const BOTTOM_EPSILON = 1;
const INITIAL_STICKY_PX = 80;

function listenForReading(el: HTMLElement, pauseForUpwardInput: () => void) {
  let touchY: number | undefined;
  function onWheel(event: WheelEvent) {
    if (event.deltaY < 0) pauseForUpwardInput();
  }
  function onTouchStart(event: TouchEvent) {
    touchY = event.touches[0]?.clientY;
  }
  function onTouchMove(event: TouchEvent) {
    const nextY = event.touches[0]?.clientY;
    if (nextY !== undefined && touchY !== undefined && nextY > touchY) pauseForUpwardInput();
    touchY = nextY;
  }
  function onTouchEnd() {
    touchY = undefined;
  }
  function onKeydown(event: KeyboardEvent) {
    const target = event.target;
    if (
      event.defaultPrevented ||
      (target instanceof Element &&
        target.closest('input,textarea,select,[contenteditable]:not([contenteditable="false"])'))
    ) {
      return;
    }
    if (
      ['ArrowUp', 'PageUp', 'Home'].includes(event.key) ||
      (event.key === ' ' && event.shiftKey)
    ) {
      pauseForUpwardInput();
    }
  }

  el.addEventListener('wheel', onWheel, { passive: true });
  el.addEventListener('touchstart', onTouchStart, { passive: true });
  el.addEventListener('touchmove', onTouchMove, { passive: true });
  el.addEventListener('touchend', onTouchEnd, { passive: true });
  el.addEventListener('touchcancel', onTouchEnd, { passive: true });
  el.addEventListener('keydown', onKeydown);

  return () => {
    el.removeEventListener('wheel', onWheel);
    el.removeEventListener('touchstart', onTouchStart);
    el.removeEventListener('touchmove', onTouchMove);
    el.removeEventListener('touchend', onTouchEnd);
    el.removeEventListener('touchcancel', onTouchEnd);
    el.removeEventListener('keydown', onKeydown);
  };
}

function bindScroll(
  el: HTMLElement,
  opts: UseScrollAndVirtualOptions,
  showScrollToBottomBtn: Ref<boolean>,
  virtualScrollTop: Ref<number>,
  virtualViewportHeight: Ref<number>,
) {
  const { bodyRef, virtualScrollOption } = opts;
  let disposed = false;
  let frame = 0;
  let contentPending = false;
  let lastTop = el.scrollTop;
  let lastHeight = el.scrollHeight;
  let lastViewport = el.clientHeight;
  let following = lastHeight - lastTop - lastViewport <= INITIAL_STICKY_PX;

  const observedChildren = new Set<Element>();
  const isCurrent = () => !disposed && bodyRef.value === el;
  const distance = () => Math.max(0, el.scrollHeight - el.clientHeight - el.scrollTop);

  function rememberPosition() {
    lastTop = el.scrollTop;
    lastHeight = el.scrollHeight;
    lastViewport = el.clientHeight;
  }

  function refreshMetrics() {
    showScrollToBottomBtn.value = distance() > 300;
    if (virtualScrollOption.value) {
      virtualScrollTop.value = el.scrollTop;
      virtualViewportHeight.value = el.clientHeight;
    }
  }

  function readScrollChoice() {
    // A shrinking list or a larger viewport can clamp scrollTop without user input.
    // The panel can grow and clamp to the previous content's bottom before the
    // browser delivers scroll. A whole reply may have arrived by that event.
    const grew = el.clientHeight > lastViewport;
    const previousEnd = Math.max(0, lastHeight - el.clientHeight);
    const clamped =
      ((el.scrollHeight < lastHeight || grew) && distance() <= BOTTOM_EPSILON) ||
      (grew &&
        el.scrollHeight > lastHeight &&
        lastTop > previousEnd &&
        Math.abs(el.scrollTop - previousEnd) <= BOTTOM_EPSILON);
    if (el.scrollTop < lastTop && !clamped) following = false;
    else if (!clamped && el.scrollTop > lastTop && distance() <= BOTTOM_EPSILON) {
      following = true;
    }
    rememberPosition();
  }

  const shouldFollow = (force: boolean) => {
    if (!isCurrent()) return false;
    if (force) {
      following = true;
      rememberPosition();
    } else {
      readScrollChoice();
    }
    return following;
  };

  function schedule(contentChanged: boolean) {
    if (!isCurrent()) return;
    contentPending ||= contentChanged;
    if (frame) return;
    frame = requestAnimationFrame(() => {
      frame = 0;
      if (!isCurrent()) return;
      const followContent = contentPending;
      contentPending = false;
      readScrollChoice();
      // Use the choice made before growth, including an upward gesture since it queued.
      if (followContent && following && el.clientHeight > 0 && distance() > BOTTOM_EPSILON) {
        el.scrollTop = Math.max(0, el.scrollHeight - el.clientHeight);
      }
      rememberPosition();
      refreshMetrics();
    });
  }

  function onScroll() {
    if (!isCurrent()) return;
    readScrollChoice();
    showScrollToBottomBtn.value = distance() > 300;
    if (virtualScrollOption.value) schedule(false);
  }

  function pauseForUpwardInput() {
    if (el.scrollHeight > el.clientHeight) {
      following = false;
      // A parent scroll write may precede its scroll event; it must not undo this gesture.
      rememberPosition();
    }
  }

  const stopReading = listenForReading(el, pauseForUpwardInput);
  const resizeObserver =
    typeof ResizeObserver === 'undefined' ? undefined : new ResizeObserver(() => schedule(true));
  function observeChildren() {
    if (!resizeObserver) return;
    const children = new Set(el.children);
    for (const child of observedChildren) {
      if (!children.has(child)) {
        resizeObserver.unobserve(child);
        observedChildren.delete(child);
      }
    }
    for (const child of children) {
      if (!observedChildren.has(child)) {
        observedChildren.add(child);
        resizeObserver.observe(child);
      }
    }
  }
  const mutationObserver =
    typeof MutationObserver === 'undefined'
      ? undefined
      : new MutationObserver(() => {
          if (!isCurrent()) return;
          observeChildren();
          schedule(true);
        });

  el.addEventListener('scroll', onScroll, { passive: true });

  resizeObserver?.observe(el);
  observeChildren();
  mutationObserver?.observe(el, { childList: true, characterData: true, subtree: true });
  refreshMetrics();
  schedule(true);

  function dispose() {
    disposed = true;
    if (frame) cancelAnimationFrame(frame);
    resizeObserver?.disconnect();
    mutationObserver?.disconnect();
    observedChildren.clear();
    el.removeEventListener('scroll', onScroll);

    stopReading();
  }
  return { shouldFollow, schedule, rememberPosition, dispose };
}

export function useScrollAndVirtual(opts: UseScrollAndVirtualOptions) {
  const { bodyRef, displayedMessageCount, virtualScrollOption } = opts;
  const showScrollToBottomBtn = ref(false);
  // ── 虚拟滚动（C10：opt-in）──
  const virtualScrollTop = ref(0);
  const virtualViewportHeight = ref(0);

  const virtualScroll = useMessageVirtualScroll({
    messageCount: displayedMessageCount,
    scrollTop: virtualScrollTop,
    viewportHeight: virtualViewportHeight,
    estimatedItemHeight: virtualScrollOption.value?.estimatedItemHeight ?? 90,
    minActivationCount: virtualScrollOption.value?.threshold ?? 60,
  });

  const virtualSliceForList = computed(() =>
    virtualScrollOption.value ? virtualScroll.window.value : null,
  );

  let current: ReturnType<typeof bindScroll> | undefined;
  function bindBody(el: HTMLElement | undefined) {
    current?.dispose();
    showScrollToBottomBtn.value = false;
    virtualScrollTop.value = 0;
    virtualViewportHeight.value = 0;
    current = el
      ? bindScroll(el, opts, showScrollToBottomBtn, virtualScrollTop, virtualViewportHeight)
      : undefined;
  }
  /** Force is applied when requested, so a later upward gesture wins before the queued frame. */
  function shouldFollowToBottom(force = false) {
    return current?.shouldFollow(force) ?? false;
  }

  function scrollToBottomIfFollowing() {
    const el = bodyRef.value;
    if (!el || !shouldFollowToBottom() || el.clientHeight <= 0) return;
    const target = Math.max(0, el.scrollHeight - el.clientHeight);
    if (Math.abs(el.scrollTop - target) > BOTTOM_EPSILON) el.scrollTop = target;
    // Keep a later scrollbar drag comparable even before the browser emits scroll.
    current?.rememberPosition();
    current?.schedule(false);
  }

  function scrollToBottomClick() {
    const el = bodyRef.value;
    if (el && shouldFollowToBottom(true)) {
      el.scrollTo({ top: el.scrollHeight, behavior: 'smooth' });
    }
  }

  watch(bodyRef, bindBody, { immediate: true, flush: 'post' });
  watch(virtualScrollOption, () => current?.schedule(true));
  onUnmounted(() => {
    current?.dispose();
    current = undefined;
  });

  function onVirtualMeasureHeight(index: number, height: number) {
    const delta = virtualScroll.updateMeasuredHeight(index, height);
    const slice = virtualScroll.window.value;
    const el = bodyRef.value;
    if (!delta || !slice.enabled || !el || index >= slice.startIndex) return;
    el.scrollTop += delta;
    current?.rememberPosition();
    virtualScrollTop.value = el.scrollTop;
  }

  function onBodyScrollForVirtual() {
    if (!virtualScrollOption.value) return;
    current?.schedule(false);
  }

  return {
    showScrollToBottomBtn,
    shouldFollowToBottom,
    scrollToBottomIfFollowing,
    scrollToBottomClick,
    virtualScrollTop,
    virtualViewportHeight,
    virtualSliceForList,
    onVirtualMeasureHeight,
    onBodyScrollForVirtual,
    /** 暴露原始 virtualScroll 实例供调用方在 panel resize 等场景手动 sync viewport */
    virtualScroll,
  };
}

/**
 * 辅助：从 AiAssistantOptions.virtualScroll 解析出标准化的 {threshold, estimatedItemHeight}
 * 配置；undefined/false → null（关闭虚拟滚动）。抽出来便于调用方在 watch options 时复用。
 */
export function resolveVirtualScrollOption(
  v: AiAssistantOptions['virtualScroll'],
): { threshold: number; estimatedItemHeight: number } | null {
  if (v === true) return { threshold: 60, estimatedItemHeight: 90 };
  if (v && typeof v === 'object')
    return { threshold: v.threshold ?? 60, estimatedItemHeight: v.estimatedItemHeight ?? 90 };
  return null;
}
