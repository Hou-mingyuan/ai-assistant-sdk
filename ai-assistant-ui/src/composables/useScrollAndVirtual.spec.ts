import { mount, type VueWrapper } from '@vue/test-utils';
import { computed, defineComponent, h, nextTick, shallowRef } from 'vue';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { useScrollAndVirtual } from './useScrollAndVirtual';

class MutationWatch {
  static all: MutationWatch[] = [];
  observe = vi.fn();
  disconnect = vi.fn();
  constructor(readonly notify: () => void) {
    MutationWatch.all.push(this);
  }
}

class ResizeWatch {
  static all: ResizeWatch[] = [];
  observe = vi.fn();
  unobserve = vi.fn();
  disconnect = vi.fn();
  constructor(readonly notify: () => void) {
    ResizeWatch.all.push(this);
  }
}

function scrollbox(height = 600, viewport = 300, top = height - viewport) {
  const element = document.createElement('div');
  const message = document.createElement('div');
  element.append(message);
  document.body.append(element);
  const metrics = { height, viewport, top };
  const writes: number[] = [];
  Object.defineProperties(element, {
    scrollHeight: { get: () => metrics.height },
    clientHeight: { get: () => metrics.viewport },
    scrollTop: {
      get: () => metrics.top,
      set: (value: number) => {
        metrics.top = Math.max(0, Math.min(value, metrics.height - metrics.viewport));
        writes.push(metrics.top);
      },
    },
  });
  element.scrollTo = vi.fn();
  return {
    element,
    message,
    metrics,
    writes,
    scrollTo(top: number) {
      metrics.top = top;
      element.dispatchEvent(new Event('scroll'));
    },
    wheel(deltaY: number) {
      element.dispatchEvent(new WheelEvent('wheel', { deltaY }));
    },
  };
}

let frames = new Map<number, FrameRequestCallback>();
let nextFrame = 0;
const mounted: VueWrapper[] = [];

function flushFrame() {
  const ready = [...frames.values()];
  frames.clear();
  for (const callback of ready) callback(0);
}

function setup(box = scrollbox(), virtual = false) {
  const bodyRef = shallowRef<HTMLElement | undefined>(box.element);
  const virtualOption = shallowRef(virtual ? { threshold: 10, estimatedItemHeight: 50 } : null);
  let scroll!: ReturnType<typeof useScrollAndVirtual>;
  const wrapper = mount(
    defineComponent({
      setup() {
        scroll = useScrollAndVirtual({
          bodyRef,
          displayedMessageCount: computed(() => 100),
          virtualScrollOption: computed(() => virtualOption.value),
        });
        return () => h('div');
      },
    }),
  );
  mounted.push(wrapper);
  flushFrame();
  box.writes.length = 0;
  return { box, bodyRef, virtualOption, scroll, wrapper };
}

beforeEach(() => {
  frames = new Map();
  nextFrame = 0;
  MutationWatch.all = [];
  ResizeWatch.all = [];
  vi.stubGlobal('MutationObserver', MutationWatch);
  vi.stubGlobal('ResizeObserver', ResizeWatch);
  vi.stubGlobal('requestAnimationFrame', (callback: FrameRequestCallback) => {
    frames.set(++nextFrame, callback);
    return nextFrame;
  });
  vi.stubGlobal('cancelAnimationFrame', (id: number) => frames.delete(id));
});

afterEach(() => {
  for (const wrapper of mounted.splice(0)) wrapper.unmount();
  document.body.replaceChildren();
  vi.unstubAllGlobals();
});

describe('message scroll following', () => {
  it.each([168, 500])('follows a final answer that grows by %ipx in one mutation', (growth) => {
    const { box, scroll } = setup();
    box.metrics.height += growth;
    MutationWatch.all[0].notify();

    expect(scroll.shouldFollowToBottom()).toBe(true);
    flushFrame();

    expect(box.metrics.top).toBe(box.metrics.height - box.metrics.viewport);
    expect(box.writes).toHaveLength(1);
    expect(scroll.showScrollToBottomBtn.value).toBe(false);
  });

  it('coalesces mutation/resize bursts and does not write again for unchanged content', () => {
    const { box } = setup();
    box.metrics.height += 500;
    for (let i = 0; i < 10; i++) {
      MutationWatch.all[0].notify();
      ResizeWatch.all[0].notify();
    }
    expect(frames.size).toBe(1);
    flushFrame();
    expect(box.writes).toEqual([800]);
    ResizeWatch.all[0].notify();
    flushFrame();
    expect(box.writes).toEqual([800]);
    expect(frames.size).toBe(0);
  });

  it('updates the existing return button even when overflow grows without a scroll event', () => {
    const { box, scroll } = setup(scrollbox(1000, 300, 400));
    expect(scroll.shouldFollowToBottom()).toBe(false);
    box.metrics.height = 1400;
    MutationWatch.all[0].notify();
    flushFrame();
    expect(box.metrics.top).toBe(400);
    expect(scroll.showScrollToBottomBtn.value).toBe(true);
  });

  it('respects upward intent between a queued follow and the browser scroll event', () => {
    const { box, scroll } = setup();
    box.metrics.height += 500;
    MutationWatch.all[0].notify();
    box.wheel(-20);
    // The input event can precede the browser's default scrolling action.
    expect(scroll.shouldFollowToBottom()).toBe(false);
    flushFrame();
    expect(box.writes).toEqual([]);
    box.scrollTo(280);
    expect(scroll.shouldFollowToBottom()).toBe(false);
  });

  it('respects upward input at the top when a formerly short message first overflows', () => {
    const { box, scroll } = setup(scrollbox(200, 300, 0));
    box.metrics.height = 800;
    MutationWatch.all[0].notify();
    box.wheel(-20);
    expect(scroll.shouldFollowToBottom()).toBe(false);
    flushFrame();
    expect(box.metrics.top).toBe(0);
  });

  it('protects a small 20px upward move from the parent soft-scroll decision', () => {
    const { box, scroll } = setup();
    box.wheel(-20);
    box.scrollTo(280);
    box.metrics.height += 10;
    expect(scroll.shouldFollowToBottom()).toBe(false);
    MutationWatch.all[0].notify();
    flushFrame();
    expect(box.metrics.top).toBe(280);
    box.scrollTo(310);
    expect(scroll.shouldFollowToBottom()).toBe(true);
    box.metrics.height += 500;
    ResizeWatch.all[0].notify();
    flushFrame();
    expect(box.metrics.top).toBe(810);
  });

  it('recognizes upward scrollbar movement even before its scroll event dispatches', () => {
    const { box, scroll } = setup();
    box.metrics.top = 280;
    box.metrics.height += 10;
    expect(scroll.shouldFollowToBottom()).toBe(false);
    ResizeWatch.all[0].notify();
    flushFrame();
    expect(box.metrics.top).toBe(280);
  });

  it('lets upward input cancel an earlier explicit force request before its queued frame', () => {
    const { box, scroll } = setup();
    expect(scroll.shouldFollowToBottom(true)).toBe(true);
    box.wheel(-20);
    expect(scroll.shouldFollowToBottom()).toBe(false);
    box.scrollTo(280);
    box.metrics.height += 500;
    MutationWatch.all[0].notify();
    flushFrame();
    expect(box.writes).toEqual([]);
  });

  it('does not let an earlier parent scroll write with a late event undo upward input', () => {
    const { box, scroll } = setup();
    box.metrics.height = 1100;
    expect(scroll.shouldFollowToBottom()).toBe(true);
    // The parent flush writes scrollTop, while the browser scroll event is still queued.
    box.element.scrollTop = box.metrics.height;
    box.wheel(-20);
    box.element.dispatchEvent(new Event('scroll'));
    expect(scroll.shouldFollowToBottom()).toBe(false);
    MutationWatch.all[0].notify();
    flushFrame();
    expect(scroll.shouldFollowToBottom()).toBe(false);
  });

  it('samples a delegated parent write before a scrollbar drag that has no wheel event', () => {
    const { box, scroll } = setup();
    box.metrics.height = 1100;
    scroll.scrollToBottomIfFollowing();
    expect(box.metrics.top).toBe(800);
    box.metrics.top = 780;
    box.metrics.height += 10;
    scroll.scrollToBottomIfFollowing();
    expect(box.metrics.top).toBe(780);
    expect(scroll.shouldFollowToBottom()).toBe(false);
    flushFrame();
    expect(box.metrics.top).toBe(780);
  });

  it('restores following for a new explicit send and for the existing smooth return button', () => {
    const { box, scroll } = setup(scrollbox(1000, 300, 200));
    expect(scroll.shouldFollowToBottom()).toBe(false);
    expect(scroll.shouldFollowToBottom(true)).toBe(true);
    box.scrollTo(700);
    box.scrollTo(600);
    expect(scroll.shouldFollowToBottom()).toBe(false);
    scroll.scrollToBottomClick();
    expect(box.element.scrollTo).toHaveBeenCalledWith({ top: 1000, behavior: 'smooth' });
    box.scrollTo(650);
    expect(scroll.shouldFollowToBottom()).toBe(true);
    box.metrics.height += 500;
    MutationWatch.all[0].notify();
    flushFrame();
    expect(box.metrics.top).toBe(1200);
  });

  it('follows image/font resize and a smaller viewport without a text mutation', () => {
    const { box } = setup();
    box.metrics.height += 250;
    ResizeWatch.all[0].notify();
    flushFrame();
    expect(box.metrics.top).toBe(550);
    box.metrics.viewport = 200;
    ResizeWatch.all[0].notify();
    flushFrame();
    expect(box.metrics.top).toBe(650);
  });

  it('keeps following when the panel grows and a full answer lands before the clamp event', () => {
    const { box } = setup(scrollbox(124, 120, 4));
    box.metrics.viewport = 313;
    box.metrics.height = 875;
    box.scrollTo(0);
    ResizeWatch.all[0].notify();
    flushFrame();
    expect(box.metrics.top).toBe(562);
  });

  it('does not mistake layout clamping for an upward user scroll or resume a paused reader', () => {
    const { box, scroll } = setup();
    box.metrics.viewport = 500;
    box.metrics.top = 100;
    box.element.dispatchEvent(new Event('scroll'));
    expect(scroll.shouldFollowToBottom()).toBe(true);
    box.scrollTo(80);
    expect(scroll.shouldFollowToBottom()).toBe(false);
    box.metrics.height = 520;
    box.metrics.top = 20;
    box.element.dispatchEvent(new Event('scroll'));
    expect(scroll.shouldFollowToBottom()).toBe(false);
    box.metrics.height = 1200;
    ResizeWatch.all[0].notify();
    flushFrame();
    expect(box.metrics.top).toBe(20);
  });

  it('preserves follow through a zero-height hidden container and its next visible resize', () => {
    const { box } = setup();
    box.metrics.viewport = 0;
    box.metrics.height = 0;
    box.metrics.top = 0;
    ResizeWatch.all[0].notify();
    flushFrame();
    expect(box.writes).toEqual([]);
    box.metrics.viewport = 300;
    box.metrics.height = 1100;
    ResizeWatch.all[0].notify();
    flushFrame();
    expect(box.metrics.top).toBe(800);
  });

  it('pauses touch/keyboard reading but ignores editing keys', () => {
    const { box, scroll } = setup();
    const input = document.createElement('textarea');
    box.message.append(input);
    input.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowUp', bubbles: true }));
    expect(scroll.shouldFollowToBottom()).toBe(true);
    box.element.dispatchEvent(new KeyboardEvent('keydown', { key: 'PageUp' }));
    expect(scroll.shouldFollowToBottom()).toBe(false);
    scroll.shouldFollowToBottom(true);
    for (const [type, y] of [
      ['touchstart', 100],
      ['touchmove', 120],
    ] as const) {
      const event = new Event(type);
      Object.defineProperty(event, 'touches', { value: [{ clientY: y }] });
      box.element.dispatchEvent(event);
    }
    expect(scroll.shouldFollowToBottom()).toBe(false);
  });

  it('observes new direct messages incrementally and releases removed messages', () => {
    const { box } = setup();
    const resize = ResizeWatch.all[0];
    expect(resize.observe).toHaveBeenCalledTimes(2);
    const nextMessage = document.createElement('div');
    box.element.append(nextMessage);
    MutationWatch.all[0].notify();
    expect(resize.observe).toHaveBeenCalledTimes(3);
    MutationWatch.all[0].notify();
    expect(resize.observe).toHaveBeenCalledTimes(3);
    box.message.remove();
    MutationWatch.all[0].notify();
    expect(resize.unobserve).toHaveBeenCalledWith(box.message);
  });

  it('cancels old container work and rejects late callbacks after switching or unmounting', async () => {
    const { box, bodyRef, scroll, wrapper } = setup();
    const oldResize = ResizeWatch.all[0];
    const oldMutation = MutationWatch.all[0];
    box.metrics.height += 500;
    oldMutation.notify();
    const oldFrame = [...frames.values()][0];
    const next = scrollbox(1200, 300, 200);
    bodyRef.value = next.element;
    await nextTick();
    expect(oldResize.disconnect).toHaveBeenCalledOnce();
    expect(oldMutation.disconnect).toHaveBeenCalledOnce();
    oldResize.notify();
    oldMutation.notify();
    oldFrame(0);
    box.scrollTo(800);
    flushFrame();
    expect(next.metrics.top).toBe(200);
    expect(scroll.shouldFollowToBottom()).toBe(false);
    ResizeWatch.all[1].notify();
    expect(frames.size).toBe(1);
    wrapper.unmount();
    mounted.splice(mounted.indexOf(wrapper), 1);
    expect(frames.size).toBe(0);
    ResizeWatch.all[1].notify();
    MutationWatch.all[1].notify();
    expect(frames.size).toBe(0);
    expect(ResizeWatch.all[1].disconnect).toHaveBeenCalledOnce();
    expect(MutationWatch.all[1].disconnect).toHaveBeenCalledOnce();
  });

  it('coalesces scroll bursts before updating the virtual viewport to the final position', () => {
    const { box, scroll } = setup(scrollbox(5000, 300, 4700), true);
    for (const top of [4600, 4500, 4400]) {
      box.scrollTo(top);
      scroll.onBodyScrollForVirtual();
    }
    box.metrics.viewport = 280;
    box.element.dispatchEvent(new Event('scroll'));
    expect(scroll.shouldFollowToBottom()).toBe(false);
    expect(scroll.showScrollToBottomBtn.value).toBe(true);
    expect(scroll.virtualScrollTop.value).toBe(4700);
    expect(scroll.virtualViewportHeight.value).toBe(300);
    expect(frames.size).toBe(1);
    flushFrame();
    expect(scroll.virtualScrollTop.value).toBe(4400);
    expect(scroll.virtualViewportHeight.value).toBe(280);
    expect(box.writes).toEqual([]);
    expect(frames.size).toBe(0);
  });

  it('updates virtual viewport after following and preserves compensation while reading older rows', () => {
    const { box, scroll } = setup(scrollbox(5000, 300, 4700), true);
    box.metrics.height = 5500;
    ResizeWatch.all[0].notify();
    flushFrame();
    expect(scroll.virtualScrollTop.value).toBe(5200);
    expect(scroll.virtualViewportHeight.value).toBe(300);
    box.scrollTo(1000);
    expect(scroll.shouldFollowToBottom()).toBe(false);
    scroll.onVirtualMeasureHeight(2, 80);
    expect(box.metrics.top).toBe(1030);
    MutationWatch.all[0].notify();
    flushFrame();
    expect(box.metrics.top).toBe(1030);
    expect(scroll.shouldFollowToBottom()).toBe(false);
    expect(scroll.virtualScrollTop.value).toBe(1030);
  });

  it('keeps basic scroll decisions working if optional browser observers are unavailable', () => {
    vi.stubGlobal('ResizeObserver', undefined);
    vi.stubGlobal('MutationObserver', undefined);
    const { box, scroll } = setup();
    box.metrics.height += 500;
    expect(scroll.shouldFollowToBottom()).toBe(true);
    box.scrollTo(280);
    expect(scroll.shouldFollowToBottom()).toBe(false);
  });
});
