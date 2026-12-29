import { describe, expect, it } from 'vitest';
import { mount } from '@vue/test-utils';
import AssistantSettings from './AssistantSettings.vue';
import { createDefaultConnectionConfig } from '../composables/useConnectionConfig';
import { getMessages } from '../utils/i18n';

function mountSettings(overrides: Record<string, unknown> = {}) {
  return mount(AssistantSettings, {
    props: {
      modelValue: 'handle-bar',
      connectionConfig: createDefaultConnectionConfig(),
      isDark: false,
      isZh: true,
      hasMessages: true,
      loading: false,
      t: getMessages('zh'),
      ...overrides,
    },
    global: {
      stubs: { DirectProviderPanel: true, EdgeDockSettingsTab: true, ColorThemeSwitcher: true },
    },
  });
}

describe('AssistantSettings more actions', () => {
  it('opens model configuration from More and returns to appearance', async () => {
    const wrapper = mountSettings();
    try {
      expect(wrapper.find('.ai-appearance-section').exists()).toBe(true);
      expect(wrapper.find('.ai-conn-section').exists()).toBe(false);
      expect(wrapper.findAll('.ai-settings-tab')).toHaveLength(2);
      await wrapper.find('.ai-settings-more').trigger('click');
      expect(wrapper.find('[data-assistant-icon="maximize-2"]').exists()).toBe(false);
      await wrapper.find('.ai-settings-model-config').trigger('click');
      expect(wrapper.find('[role="menu"]').exists()).toBe(false);
      expect(wrapper.find('.ai-conn-section').exists()).toBe(true);
      expect(wrapper.find('.ai-settings-title').text()).toBe('模型配置');
      await wrapper.findAll('.ai-settings-tab')[0]!.trigger('click');
      expect(wrapper.find('.ai-appearance-section').exists()).toBe(true);
    } finally {
      wrapper.unmount();
    }
  });

  it('renders the icon beside appearance and emits each secondary action', async () => {
    const wrapper = mountSettings();
    try {
      const button = wrapper.find('.ai-settings-head .ai-settings-more');
      expect(button.find('svg[data-assistant-icon="ellipsis-vertical"]').exists()).toBe(true);
      expect(wrapper.find('[data-assistant-icon-fallback]').exists()).toBe(false);

      for (const [index, event] of ['toggle-theme', 'clear-messages'].entries()) {
        await button.trigger('click');
        await wrapper.findAll('[role="menuitem"]')[index + 1]!.trigger('click');
        expect(wrapper.emitted(event)).toHaveLength(1);
        expect(wrapper.find('[role="menu"]').exists()).toBe(false);
      }
    } finally {
      wrapper.unmount();
    }
  });

  it('only offers clear when the conversation has messages and is idle', async () => {
    const wrapper = mountSettings({ hasMessages: false });
    try {
      await wrapper.find('.ai-settings-more').trigger('click');
      expect(wrapper.find('.ai-settings-clear').exists()).toBe(false);
      await wrapper.setProps({ hasMessages: true, loading: false });
      expect(wrapper.find('.ai-settings-clear').exists()).toBe(true);
      await wrapper.setProps({ loading: true });
      expect(wrapper.find('.ai-settings-clear').exists()).toBe(false);
    } finally {
      wrapper.unmount();
    }
  });

  it('dismisses with Escape or a pointer outside the menu', async () => {
    const wrapper = mountSettings();
    try {
      const button = wrapper.find('.ai-settings-more');
      await button.trigger('click');
      await wrapper.find('.ai-settings-more-wrap').trigger('keydown', { key: 'Escape' });
      expect(wrapper.find('[role="menu"]').exists()).toBe(false);
      await button.trigger('click');
      document.body.dispatchEvent(new Event('pointerdown', { bubbles: true }));
      await wrapper.vm.$nextTick();
      expect(wrapper.find('[role="menu"]').exists()).toBe(false);
    } finally {
      wrapper.unmount();
    }
  });

  it('renders semantic status icons alongside connection validation and reset notices', async () => {
    const config = createDefaultConnectionConfig();
    config.providers[0]!.baseUrl = '';
    const wrapper = mountSettings({ connectionConfig: config });
    try {
      await wrapper.findAll('.ai-settings-tab')[1]!.trigger('click');
      await wrapper.find('.ai-conn-btn-primary').trigger('click');
      const errStatus = wrapper.find('.ai-conn-status.is-err');
      expect(errStatus.exists()).toBe(true);
      expect(errStatus.find('[data-assistant-icon="triangle-alert"]').exists()).toBe(true);
      expect(errStatus.text()).toContain('Base URL');

      await wrapper.find('.ai-conn-btn-secondary').trigger('click');
      const okStatus = wrapper.find('.ai-conn-status.is-ok');
      expect(okStatus.exists()).toBe(true);
      expect(okStatus.find('[data-assistant-icon="check"]').exists()).toBe(true);
    } finally {
      wrapper.unmount();
    }
  });
});
