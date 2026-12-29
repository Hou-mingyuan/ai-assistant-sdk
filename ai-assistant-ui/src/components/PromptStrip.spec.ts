import { describe, expect, it } from 'vitest';
import { mount } from '@vue/test-utils';
import PromptStrip from './PromptStrip.vue';
import { getMessages } from '../utils/i18n';

describe('PromptStrip', () => {
  it('renders starter upload + 3 starter prompts and supports arrow-key navigation', async () => {
    const wrapper = mount(PromptStrip, {
      attachTo: document.body,
      props: { t: getMessages('zh'), followUp: false },
    });

    try {
      const chips = wrapper.findAll('.ai-suggestion');
      expect(chips).toHaveLength(4);

      (chips[0]!.element as HTMLButtonElement).focus();
      await wrapper.find('.ai-prompts').trigger('keydown', { key: 'ArrowRight' });
      expect(document.activeElement).toBe(chips[1]!.element);

      await wrapper.find('.ai-prompts').trigger('keydown', { key: 'End' });
      expect(document.activeElement).toBe(chips[3]!.element);

      await wrapper.find('.ai-prompts').trigger('keydown', { key: 'Home' });
      expect(document.activeElement).toBe(chips[0]!.element);

      await chips[0]!.trigger('click');
      expect(wrapper.emitted('upload')).toHaveLength(1);

      await chips[1]!.trigger('click');
      expect(wrapper.emitted('apply')).toHaveLength(1);
    } finally {
      wrapper.unmount();
    }
  });

  it('switches to 3 follow-up suggestions without the upload button', () => {
    const wrapper = mount(PromptStrip, {
      props: { t: getMessages('en'), followUp: true },
    });

    expect(wrapper.findAll('.ai-suggestion')).toHaveLength(3);
  });
});
