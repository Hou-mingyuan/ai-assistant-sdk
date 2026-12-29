import { describe, expect, it } from 'vitest';
import { mount } from '@vue/test-utils';
import SessionTabs from './SessionTabs.vue';
import type { SessionEntry } from '../composables/useMultiSession';

function makeSessions(count = 2): SessionEntry[] {
  return Array.from({ length: count }, (_, idx) => ({
    id: `s-${idx + 1}`,
    title: idx === 0 ? '' : `Session ${idx + 1}`,
    createdAt: idx + 1,
    updatedAt: idx + 1,
  }));
}

describe('SessionTabs', () => {
  it('stays hidden when there is only one session', () => {
    const wrapper = mount(SessionTabs, {
      props: {
        sessions: makeSessions(1),
        activeId: 's-1',
        newLabel: 'New chat',
      },
    });

    expect(wrapper.find('.ai-session-tabs').exists()).toBe(false);
  });

  it('renders horizontal tab pills with status dots and active state for multiple sessions', () => {
    const wrapper = mount(SessionTabs, {
      props: {
        sessions: makeSessions(3),
        activeId: 's-2',
        newLabel: 'New chat',
      },
    });

    const tabs = wrapper.findAll('.ai-session-tab');
    expect(tabs).toHaveLength(3);
    expect(tabs[0].find('.ai-session-tab-dot').exists()).toBe(true);
    expect(tabs[0].find('.ai-session-tab-label').text()).toBe('New chat');
    expect(tabs[1].classes()).toContain('active');
    expect(tabs[1].attributes('aria-selected')).toBe('true');
    expect(tabs[0].classes()).not.toContain('active');
  });

  it('emits switch on tab click and delete on close click without switching', async () => {
    const wrapper = mount(SessionTabs, {
      props: {
        sessions: makeSessions(2),
        activeId: 's-1',
        newLabel: 'New chat',
        closeLabel: 'Close',
      },
    });

    await wrapper.findAll('.ai-session-tab')[1].trigger('click');
    expect(wrapper.emitted('switch')).toEqual([['s-2']]);

    await wrapper.findAll('.ai-session-tab-close')[0].trigger('click');
    expect(wrapper.emitted('delete')).toEqual([['s-1']]);
    expect(wrapper.emitted('switch')).toEqual([['s-2']]);
  });

  it('supports ArrowLeft, ArrowRight, Home, and End keyboard navigation across tabs', async () => {
    const wrapper = mount(SessionTabs, {
      attachTo: document.body,
      props: {
        sessions: makeSessions(3),
        activeId: 's-1',
        newLabel: 'New chat',
      },
    });

    try {
      const tabs = wrapper.findAll('.ai-session-tab');
      expect(tabs[0].attributes('tabindex')).toBe('0');
      expect(tabs[1].attributes('tabindex')).toBe('-1');
      expect(tabs[0].attributes('title')).toBe('New chat');

      await tabs[0].trigger('keydown', { key: 'ArrowRight' });
      expect(wrapper.emitted('switch')?.[0]).toEqual(['s-2']);
      expect(document.activeElement).toBe(tabs[1].element);

      await tabs[0].trigger('keydown', { key: 'ArrowLeft' });
      expect(wrapper.emitted('switch')?.[1]).toEqual(['s-3']);
      expect(document.activeElement).toBe(tabs[2].element);

      await tabs[1].trigger('keydown', { key: 'Home' });
      expect(wrapper.emitted('switch')?.[2]).toEqual(['s-1']);

      await tabs[0].trigger('keydown', { key: 'End' });
      expect(wrapper.emitted('switch')?.[3]).toEqual(['s-3']);
    } finally {
      wrapper.unmount();
    }
  });
});
