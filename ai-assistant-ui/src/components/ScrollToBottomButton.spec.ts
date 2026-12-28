import { describe, expect, it } from 'vitest';
import { mount } from '@vue/test-utils';
import ScrollToBottomButton from './ScrollToBottomButton.vue';

describe('ScrollToBottomButton', () => {
  it('renders a clean circular button when idle and preserves aria-label', async () => {
    const wrapper = mount(ScrollToBottomButton, {
      props: { label: 'Scroll to bottom' },
    });

    const btn = wrapper.get('button.ai-scroll-bottom-btn');
    expect(btn.classes()).not.toContain('is-streaming');
    expect(btn.attributes('aria-label')).toBe('Scroll to bottom');
    expect(wrapper.find('.ai-scroll-bottom-dot').exists()).toBe(false);
    expect(wrapper.find('.ai-scroll-bottom-text').exists()).toBe(false);

    await btn.trigger('click');
    expect(wrapper.emitted('click')).toHaveLength(1);
    wrapper.unmount();
  });

  it('morphs into a streaming pill with a live dot and localized label while preserving aria-label', async () => {
    const wrapper = mount(ScrollToBottomButton, {
      props: {
        label: '滚动到底部',
        streaming: true,
        streamingLabel: '正在生成',
      },
    });

    const btn = wrapper.get('button.ai-scroll-bottom-btn');
    expect(btn.classes()).toContain('is-streaming');
    expect(btn.attributes('aria-label')).toBe('滚动到底部');
    expect(wrapper.get('.ai-scroll-bottom-dot').attributes('aria-hidden')).toBe('true');
    expect(wrapper.get('.ai-scroll-bottom-text').text()).toBe('正在生成');

    await btn.trigger('click');
    expect(wrapper.emitted('click')).toHaveLength(1);
    wrapper.unmount();
  });
});
