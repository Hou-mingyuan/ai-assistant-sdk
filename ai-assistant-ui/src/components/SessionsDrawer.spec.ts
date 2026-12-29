import { nextTick } from 'vue';
import { mount } from '@vue/test-utils';
import { afterEach, describe, expect, it, vi } from 'vitest';

import { getMessages } from '../utils/i18n';
import SessionsDrawer from './SessionsDrawer.vue';

afterEach(() => {
  vi.useRealTimers();
  document.body.innerHTML = '';
});

describe('SessionsDrawer icons', () => {
  it('renders session actions and search roles with semantic icons', async () => {
    vi.useFakeTimers();
    const wrapper = mount(SessionsDrawer, {
      props: {
        open: true,
        isDark: false,
        t: getMessages('en'),
        sessions: [
          {
            id: 'session-1',
            title: 'Pinned session',
            createdAt: Date.now(),
            pinned: true,
            messages: [{ role: 'user', content: 'hello from the user' }],
          },
          {
            id: 'session-2',
            title: 'Other session',
            createdAt: Date.now() - 1000,
            messages: [{ role: 'assistant', content: 'hello from the assistant' }],
          },
        ],
        activeId: 'session-1',
      },
      attachTo: document.body,
      global: {
        stubs: {
          Teleport: true,
        },
      },
    });

    expect(wrapper.find('.ai-sessions-drawer-item-pin svg').exists()).toBe(true);
    expect(wrapper.findAll('.ai-sessions-drawer-item-actions svg')).toHaveLength(6);

    await wrapper.find('.ai-sessions-drawer-input').setValue('hello');
    await vi.advanceTimersByTimeAsync(201);
    expect(wrapper.findAll('.ai-sessions-drawer-match-role svg')).toHaveLength(2);

    wrapper.unmount();
  });
});

describe('SessionsDrawer keyboard navigation, inline delete confirm, and empty recovery', () => {
  function mountDrawer(locale: 'zh' | 'en' = 'zh') {
    const now = Date.now();
    return mount(SessionsDrawer, {
      props: {
        open: true,
        isDark: false,
        t: getMessages(locale),
        sessions: [
          {
            id: 'session-1',
            title: 'Pinned release plan',
            createdAt: now,
            pinned: true,
            messages: [{ role: 'user', content: 'release checklist' }],
          },
          {
            id: 'session-2',
            title: 'Database query notes',
            createdAt: now - 1000,
            messages: [{ role: 'assistant', content: 'SELECT 1' }],
          },
          {
            id: 'session-3',
            title: 'UI craft review',
            createdAt: now - 2000,
            messages: [{ role: 'user', content: 'tabular numbers' }],
          },
        ],
        activeId: 'session-1',
      },
      attachTo: document.body,
      global: {
        stubs: {
          Teleport: true,
        },
      },
    });
  }

  it('navigates sessions with ArrowDown/ArrowUp and opens highlighted row on Enter', async () => {
    const wrapper = mountDrawer('zh');
    try {
      const input = wrapper.find<HTMLInputElement>('.ai-sessions-drawer-input');
      input.element.focus();

      // Initially active session-1 is highlighted
      expect(wrapper.find('[data-session-id="session-1"]').classes()).toContain('is-highlighted');

      // ArrowDown moves highlight to session-2 while keeping focus on search input
      await input.trigger('keydown', { key: 'ArrowDown' });
      expect(wrapper.find('[data-session-id="session-2"]').classes()).toContain('is-highlighted');

      // Enter opens session-2
      await input.trigger('keydown', { key: 'Enter' });
      expect(wrapper.emitted('pick')?.[0]).toEqual(['session-2']);
      expect(wrapper.emitted('close')).toHaveLength(1);

      // ArrowUp from session-2 back to session-1, then wrap to session-3
      await input.trigger('keydown', { key: 'ArrowUp' });
      expect(wrapper.find('[data-session-id="session-1"]').classes()).toContain('is-highlighted');
      await input.trigger('keydown', { key: 'ArrowUp' });
      expect(wrapper.find('[data-session-id="session-3"]').classes()).toContain('is-highlighted');

      // Sync list focus when navigating from inside the list
      const firstRowBtn = wrapper.find<HTMLButtonElement>(
        '[data-session-id="session-1"] .ai-sessions-drawer-item-main',
      );
      firstRowBtn.element.focus();
      await firstRowBtn.trigger('focus');
      await firstRowBtn.trigger('keydown', { key: 'ArrowDown' });
      await nextTick();
      const secondRowBtn = wrapper.find<HTMLButtonElement>(
        '[data-session-id="session-2"] .ai-sessions-drawer-item-main',
      );
      expect(document.activeElement).toBe(secondRowBtn.element);
    } finally {
      wrapper.unmount();
    }
  });

  it('does not interfere during inline rename or IME composition', async () => {
    const wrapper = mountDrawer('zh');
    try {
      const input = wrapper.find<HTMLInputElement>('.ai-sessions-drawer-input');
      input.element.focus();

      // IME composition must not move highlight or submit
      const imeDown = new KeyboardEvent('keydown', { key: 'ArrowDown', bubbles: true });
      Object.defineProperty(imeDown, 'isComposing', { value: true });
      input.element.dispatchEvent(imeDown);
      await nextTick();
      expect(wrapper.find('[data-session-id="session-1"]').classes()).toContain('is-highlighted');

      const imeEnter = new KeyboardEvent('keydown', { key: 'Enter', bubbles: true });
      Object.defineProperty(imeEnter, 'isComposing', { value: true });
      input.element.dispatchEvent(imeEnter);
      await nextTick();
      expect(wrapper.emitted('pick')).toBeUndefined();

      // Start inline rename on session-1
      const renameBtn = wrapper.findAll(
        '[data-session-id="session-1"] .ai-sessions-drawer-item-act',
      )[1];
      await renameBtn.trigger('click');
      await nextTick();
      const renameInput = wrapper.find<HTMLInputElement>('.ai-sessions-drawer-rename-input');
      expect(renameInput.exists()).toBe(true);

      // ArrowDown while renaming does not emit pick or change highlight
      await renameInput.trigger('keydown', { key: 'ArrowDown' });
      expect(wrapper.emitted('pick')).toBeUndefined();

      // Escape cancels rename without closing the drawer
      await renameInput.trigger('keydown', { key: 'Escape' });
      expect(wrapper.find('.ai-sessions-drawer-rename-input').exists()).toBe(false);
      expect(wrapper.emitted('close')).toBeUndefined();
    } finally {
      wrapper.unmount();
    }
  });

  it('uses a safe 2-step inline delete confirm with Esc cancel and click-away reset', async () => {
    const wrapper = mountDrawer('zh');
    try {
      const deleteBtn = wrapper.find(
        '[data-session-id="session-2"] .ai-sessions-drawer-item-delete',
      );
      await deleteBtn.trigger('click');
      await nextTick();

      // First click enters inline confirmation without emitting delete
      expect(wrapper.emitted('delete')).toBeUndefined();
      expect(wrapper.find('[data-session-id="session-2"]').classes()).toContain(
        'is-confirming-delete',
      );
      expect(wrapper.find('.ai-sessions-drawer-confirm-delete').text()).toBe('确认删除');

      // Pressing Esc cancels inline confirmation without closing the drawer
      await wrapper.find('.ai-sessions-drawer').trigger('keydown', { key: 'Escape' });
      await nextTick();
      expect(wrapper.find('.ai-sessions-drawer-confirm-delete').exists()).toBe(false);
      expect(wrapper.emitted('delete')).toBeUndefined();
      expect(wrapper.emitted('close')).toBeUndefined();

      // Trigger delete again, then click elsewhere on drawer surface to auto-reset
      await wrapper
        .find('[data-session-id="session-2"] .ai-sessions-drawer-item-delete')
        .trigger('click');
      await nextTick();
      expect(wrapper.find('.ai-sessions-drawer-confirm-delete').exists()).toBe(true);
      await wrapper.find('.ai-sessions-drawer').trigger('click');
      await nextTick();
      expect(wrapper.find('.ai-sessions-drawer-confirm-delete').exists()).toBe(false);
      expect(wrapper.emitted('delete')).toBeUndefined();

      // Trigger delete and confirm
      await wrapper
        .find('[data-session-id="session-2"] .ai-sessions-drawer-item-delete')
        .trigger('click');
      await nextTick();
      await wrapper.find('.ai-sessions-drawer-confirm-delete').trigger('click');
      expect(wrapper.emitted('delete')?.[0]).toEqual(['session-2']);
    } finally {
      wrapper.unmount();
    }
  });

  it('provides an honest empty-search state with 1-click Clear search recovery and keyboard footer', async () => {
    const wrapper = mountDrawer('zh');
    try {
      const kbds = wrapper.findAll('.ai-sessions-drawer-footer kbd').map((el) => el.text());
      expect(kbds).toEqual(['↑↓', 'Enter', 'Esc']);

      const input = wrapper.find<HTMLInputElement>('.ai-sessions-drawer-input');
      await input.setValue('nonexistent-session-xyz');
      await nextTick();

      expect(wrapper.find('.ai-sessions-drawer-empty').exists()).toBe(true);
      const clearBtn = wrapper.find('.ai-sessions-drawer-clear-btn');
      expect(clearBtn.exists()).toBe(true);
      expect(clearBtn.text()).toBe('清空搜索');

      await clearBtn.trigger('click');
      await nextTick();
      expect(input.element.value).toBe('');
      expect(wrapper.findAll('.ai-sessions-drawer-item')).toHaveLength(3);
      expect(document.activeElement).toBe(input.element);
    } finally {
      wrapper.unmount();
    }
  });
});
