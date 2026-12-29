import { mount } from '@vue/test-utils';
import { describe, expect, it } from 'vitest';

import ColorThemeSwitcher from './ColorThemeSwitcher.vue';

describe('ColorThemeSwitcher', () => {
  it('renders accessible technology presets and emits the selected tone', async () => {
    const wrapper = mount(ColorThemeSwitcher, {
      props: { modelValue: 'graphite' },
    });

    const group = wrapper.get('[role="radiogroup"]');
    const radios = group.findAll('[role="radio"]');

    expect(group.attributes('aria-label')).toBe('界面色调 / Interface tone');
    expect(radios).toHaveLength(5);
    expect(radios.map((radio) => radio.attributes('title'))).toEqual([
      'Obsidian',
      'Cobalt',
      'Pulse',
      'Circuit',
      'Ember',
    ]);
    expect(radios[0]?.attributes('aria-checked')).toBe('true');

    await radios[1]?.trigger('click');
    expect(wrapper.emitted('update:modelValue')).toEqual([['sky']]);
  });

  it('supports radiogroup keyboard navigation with roving tabindex and an active checkmark', async () => {
    const wrapper = mount(ColorThemeSwitcher, {
      attachTo: document.body,
      props: { modelValue: 'graphite' },
    });

    try {
      const radios = wrapper.findAll('[role="radio"]');
      expect(radios[0]?.attributes('tabindex')).toBe('0');
      expect(radios[1]?.attributes('tabindex')).toBe('-1');
      expect(radios[0]?.find('.ai-theme-swatch-check').exists()).toBe(true);
      expect(radios[1]?.find('.ai-theme-swatch-check').exists()).toBe(false);

      await radios[0]?.trigger('keydown', { key: 'ArrowRight' });
      expect(wrapper.emitted('update:modelValue')?.[0]).toEqual(['sky']);
      expect(document.activeElement).toBe(radios[1]?.element);

      await radios[0]?.trigger('keydown', { key: 'ArrowLeft' });
      expect(wrapper.emitted('update:modelValue')?.[1]).toEqual(['sunset']);
      expect(document.activeElement).toBe(radios[4]?.element);

      await radios[2]?.trigger('keydown', { key: 'Home' });
      expect(wrapper.emitted('update:modelValue')?.[2]).toEqual(['graphite']);

      await radios[0]?.trigger('keydown', { key: 'End' });
      expect(wrapper.emitted('update:modelValue')?.[3]).toEqual(['sunset']);
    } finally {
      wrapper.unmount();
    }
  });
});
