import { describe, expect, it } from 'vitest';
import { mount } from '@vue/test-utils';
import ChatContextReview from './ChatContextReview.vue';

describe('ChatContextReview', () => {
  it('renders exchange count, numbered preview items, Escape dismissal, and separate toggle', async () => {
    const wrapper = mount(ChatContextReview, {
      attachTo: document.body,
      props: {
        uid: 'ctx',
        locale: 'zh',
        choice: 'include',
        context: {
          limited: true,
          pairs: [
            { question: '第一问', answer: '第一答' },
            { question: '第二问', answer: '第二答' },
          ],
        },
      },
    });

    try {
      expect(wrapper.find('.ai-context-count').text()).toContain('2');
      await wrapper.find('.ai-context-trigger').trigger('click');
      const list = wrapper.find('.ai-context-list');
      expect(list.exists()).toBe(true);
      expect(list.findAll('.ai-context-item-index').map((n) => n.text())).toEqual(['#1', '#2']);

      await list.trigger('keydown', { key: 'Escape' });
      expect(wrapper.find('.ai-context-list').exists()).toBe(false);

      await wrapper.find('.ai-context-switch').trigger('click');
      expect(wrapper.emitted('choose')).toEqual([['separate']]);
    } finally {
      wrapper.unmount();
    }
  });
});
