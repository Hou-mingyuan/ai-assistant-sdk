import { describe, expect, it } from 'vitest';
import { mount } from '@vue/test-utils';
import ChatEmptyState from './ChatEmptyState.vue';

describe('ChatEmptyState', () => {
  it('renders greeting and subtitle without default starter shortcut cards', () => {
    const wrapper = mount(ChatEmptyState, {
      props: {
        greeting: '您好，有什么可以帮您？',
        subtitle: '支持对话、翻译、摘要、表单自动填充与页面上下文分析',
        formAutoFillEnabled: true,
        isZh: true,
      },
    });

    expect(wrapper.find('.ai-empty-greeting').text()).toBe('您好，有什么可以帮您？');
    expect(wrapper.find('.ai-empty-subtitle').text()).toBe(
      '支持对话、翻译、摘要、表单自动填充与页面上下文分析',
    );
    expect(wrapper.find('.ai-empty-launcher-popover').exists()).toBe(false);
    expect(wrapper.findAll('.ai-empty-starter')).toHaveLength(0);
    expect(wrapper.find('.ai-empty-featured').exists()).toBe(false);
  });

  it('uses explicit host quickPrompts when provided and emits apply-prompt', async () => {
    const wrapper = mount(ChatEmptyState, {
      props: {
        greeting: 'Hello',
        formAutoFillEnabled: false,
        quickPrompts: [{ label: 'Quick Ask', text: 'Summarize docs' }],
      },
    });

    const cards = wrapper.findAll('.ai-empty-starter');
    expect(cards).toHaveLength(1);
    expect(cards[0]!.text()).toContain('Quick Ask');
    await cards[0]!.trigger('click');
    expect(wrapper.emitted('apply-prompt')?.[0]).toEqual(['Summarize docs']);
  });
});
