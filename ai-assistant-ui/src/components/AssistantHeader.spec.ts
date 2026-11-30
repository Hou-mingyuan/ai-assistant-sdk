import { describe, expect, it } from 'vitest';
import { mount } from '@vue/test-utils';
import AssistantHeader from './AssistantHeader.vue';
import { getMessages } from '../utils/i18n';

function mountHeader(overrides: Partial<Record<string, unknown>> = {}) {
  return mount(AssistantHeader, {
    props: {
      uid: 'ai-test',
      selectedModel: 'gpt-4o-mini',
      panelDragging: false,
      hasMessages: true,
      loading: false,
      t: getMessages('en'),
      ...overrides,
    },
  });
}

describe('AssistantHeader', () => {
  it('keeps primary controls in the chat header and secondary actions in settings', () => {
    const wrapper = mountHeader();

    expect(wrapper.find('.ai-header-settings').exists()).toBe(true);
    expect(wrapper.find('.ai-new-session').exists()).toBe(true);
    expect(wrapper.find('.ai-header-sessions').exists()).toBe(true);
    expect(wrapper.find('.ai-header-more').exists()).toBe(false);
    expect(wrapper.find('.ai-close').exists()).toBe(true);

    expect(wrapper.find('.ai-panel-expand').exists()).toBe(true);
    const actions = wrapper.findAll('.ai-header-actions > button');
    expect(actions[2]!.classes()).toContain('ai-header-settings');
    expect(actions[3]!.classes()).toContain('ai-panel-expand');
    expect(wrapper.find('.ai-header-theme-toggle').exists()).toBe(false);
    expect(wrapper.find('.ai-header-clear').exists()).toBe(false);
    wrapper.unmount();
  });

  it('emits primary actions and still expands on a header double click', async () => {
    const wrapper = mountHeader();

    await wrapper.find('.ai-new-session').trigger('click');
    await wrapper.find('.ai-header-sessions').trigger('click');
    await wrapper.find('.ai-header-settings').trigger('click');
    await wrapper.find('.ai-panel-expand').trigger('click');

    await wrapper.find('.ai-header').trigger('dblclick');
    await wrapper.find('.ai-close').trigger('click');

    expect(wrapper.emitted('start-new-session')).toHaveLength(1);
    expect(wrapper.emitted('open-sessions-drawer')).toHaveLength(1);
    expect(wrapper.emitted('toggle-panel-expand')).toHaveLength(2);
    expect(wrapper.emitted('toggle-dock-settings')).toHaveLength(1);
    expect(wrapper.emitted('close-panel')).toHaveLength(1);
    wrapper.unmount();
  });

  it('shows the restore action when the panel is expanded', () => {
    const wrapper = mountHeader({ panelExpanded: true });
    expect(wrapper.find('.ai-panel-expand').attributes('aria-pressed')).toBe('true');
    expect(wrapper.find('.ai-panel-expand').attributes('title')).toBe(
      getMessages('en').shrinkPanel,
    );
    expect(wrapper.find('[data-assistant-icon="minimize-2"]').exists()).toBe(true);
    wrapper.unmount();
  });
});
