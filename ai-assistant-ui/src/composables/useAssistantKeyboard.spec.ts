import { ref } from 'vue';
import { describe, expect, it, vi } from 'vitest';
import { useAssistantKeyboard } from './useAssistantKeyboard';

describe('useAssistantKeyboard', () => {
  it('closes overlays in strict top-to-bottom Escape priority before shrinking or closing panel', () => {
    const isOpen = ref(true);
    const panelExpanded = ref(true);
    const edgeDockSettingsOpen = ref(true);
    const formAutoFillDialogOpen = ref(true);
    const sessionsDrawerOpen = ref(true);
    const onCloseFormAutoFillDialog = vi.fn(() => {
      formAutoFillDialogOpen.value = false;
    });

    const { onEscKeydown } = useAssistantKeyboard({
      options: {},
      panelRef: ref(undefined),
      isOpen,
      panelExpanded,
      fabHidden: ref(false),
      sessionsDrawerOpen,
      edgeDockSettingsOpen,
      formAutoFillDialogOpen,
      onCloseFormAutoFillDialog,
      clearMessages: vi.fn(),
      startNewSession: vi.fn(),
    });

    const esc = () => new KeyboardEvent('keydown', { key: 'Escape', cancelable: true });

    // 1. Settings sheet closes first
    onEscKeydown(esc());
    expect(edgeDockSettingsOpen.value).toBe(false);
    expect(formAutoFillDialogOpen.value).toBe(true);
    expect(isOpen.value).toBe(true);

    // 2. FormAutoFillDialog closes before sessions drawer and panel
    onEscKeydown(esc());
    expect(onCloseFormAutoFillDialog).toHaveBeenCalledTimes(1);
    expect(formAutoFillDialogOpen.value).toBe(false);
    expect(sessionsDrawerOpen.value).toBe(true);
    expect(isOpen.value).toBe(true);

    // 3. Sessions drawer closes next
    onEscKeydown(esc());
    expect(sessionsDrawerOpen.value).toBe(false);
    expect(panelExpanded.value).toBe(true);

    // 4. Expanded panel restores, then panel closes
    onEscKeydown(esc());
    expect(panelExpanded.value).toBe(false);
    expect(isOpen.value).toBe(true);

    onEscKeydown(esc());
    expect(isOpen.value).toBe(false);
  });

  function keyboard(toggleShortcut?: string | false) {
    const wrapper = document.createElement('div');
    wrapper.className = 'ai-assistant-wrapper';
    const panel = document.createElement('section');
    panel.id = 'this-panel';
    wrapper.append(panel);
    const host = document.createElement('input');
    document.body.append(wrapper, host);
    const state = {
      options: { toggleShortcut },
      panelRef: ref(panel),
      wrapperRef: ref(wrapper),
      isOpen: ref(true),
      panelExpanded: ref(false),
      fabHidden: ref(false),
      sessionsDrawerOpen: ref(false),
      edgeDockSettingsOpen: ref(false),
      clearMessages: vi.fn(),
      startNewSession: vi.fn(),
    };
    const listener = useAssistantKeyboard(state).onEscKeydown;
    function press(el: HTMLElement, key: string, init: KeyboardEventInit = {}) {
      const event = new KeyboardEvent('keydown', {
        key,
        bubbles: true,
        cancelable: true,
        composed: true,
        ...init,
      });
      window.addEventListener('keydown', listener, { once: true });
      try {
        el.dispatchEvent(event);
        return event.defaultPrevented;
      } finally {
        window.removeEventListener('keydown', listener);
      }
    }
    return {
      state,
      host,
      panel,
      wrapper,
      press,
      dispose() {
        wrapper.remove();
        host.remove();
      },
    };
  }

  it('leaves host commands untouched and keeps global toggle configurable', () => {
    for (const key of [undefined, 'ctrl+k', false] as const) {
      const { state, host, panel, press, dispose } = keyboard(key);
      try {
        const ctrl = { ctrlKey: true, shiftKey: true };
        // Focus alone cannot claim a key that originated in another subtree.
        const field = document.createElement('input');
        panel.append(field);
        field.focus();
        expect(press(host, 'Escape')).toBe(false);
        expect(press(host, 'L', ctrl)).toBe(false);
        expect(press(host, 'n', { metaKey: true, shiftKey: true })).toBe(false);
        expect(state.clearMessages).not.toHaveBeenCalled();
        expect(state.startNewSession).not.toHaveBeenCalled();
        expect(state.isOpen.value).toBe(true);
        expect(press(field, 'L', ctrl)).toBe(true);
        expect(press(field, 'n', { metaKey: true, shiftKey: true })).toBe(true);
        expect(state.clearMessages).toHaveBeenCalledTimes(1);
        expect(state.startNewSession).toHaveBeenCalledTimes(1);
        const mac = navigator.platform?.startsWith('Mac') || navigator.userAgent.includes('Mac');
        const modifier = key === 'ctrl+k' || !mac ? { ctrlKey: true } : { metaKey: true };
        const trigger = key === 'ctrl+k' ? 'k' : '/';
        expect(press(host, trigger, { ...modifier, isComposing: true })).toBe(false);
        expect(press(host, trigger, modifier)).toBe(key !== false);
        expect(state.isOpen.value).toBe(key === false);
      } finally {
        dispose();
      }
    }
  });

  it('handles Escape inside the owning dialog only, leaving session rename to its input', () => {
    const { state, host, panel, press, dispose } = keyboard();
    const overlay = document.createElement('div');
    const input = document.createElement('input');
    overlay.append(input);
    document.body.append(overlay);
    try {
      state.sessionsDrawerOpen.value = true;
      overlay.dataset.aiPanel = 'another-panel';
      expect(press(input, 'Escape')).toBe(false);
      expect(press(host, 'Escape')).toBe(false);
      overlay.dataset.aiPanel = panel.id;
      input.addEventListener('keydown', (event) => event.stopPropagation(), { once: true });
      expect(press(input, 'Escape')).toBe(false);
      expect(state.sessionsDrawerOpen.value).toBe(true);
      expect(press(input, 'Escape')).toBe(true);
      expect(state.sessionsDrawerOpen.value).toBe(false);
      expect(state.isOpen.value).toBe(true);
      expect(press(document.body, 'Escape')).toBe(false);
      state.edgeDockSettingsOpen.value = true;
      expect(press(document.body, 'Escape')).toBe(false);
      expect(state.edgeDockSettingsOpen.value).toBe(true);
      expect(press(panel, 'Escape')).toBe(true);
      expect(state.edgeDockSettingsOpen.value).toBe(false);
    } finally {
      overlay.remove();
      dispose();
    }
  });

  it('does not toggle a different instance or act on a shortcut consumed by the host', () => {
    const a = keyboard('ctrl+k');
    const b = keyboard('ctrl+k');
    b.panel.id = 'second';
    const overlay = document.createElement('div');
    overlay.dataset.aiPanel = b.panel.id;
    document.body.append(overlay);
    try {
      const ctrl = { ctrlKey: true };
      a.host.addEventListener('keydown', (event) => event.preventDefault(), { once: true });
      expect(a.press(a.host, 'k', ctrl)).toBe(true);
      expect(a.press(b.panel, 'k', ctrl)).toBe(false);
      expect(a.press(overlay, 'k', ctrl)).toBe(false);
      expect(a.state.isOpen.value).toBe(true);
      b.state.sessionsDrawerOpen.value = true;
      expect(b.press(overlay, 'l', { ...ctrl, shiftKey: true })).toBe(false);
      expect(b.state.clearMessages).not.toHaveBeenCalled();
      expect(b.press(overlay, 'k', ctrl)).toBe(true);
      expect(b.state.isOpen.value).toBe(false);
    } finally {
      a.dispose();
      b.dispose();
      overlay.remove();
    }
  });

  it('uses the real event path in shadow DOM and lets editors consume the first Escape', () => {
    const { state, panel, press, dispose } = keyboard();
    const root = document.createElement('div');
    document.body.append(root);
    const shadow = root.attachShadow({ mode: 'open' });
    const input = document.createElement('textarea');
    shadow.append(panel);
    panel.append(input);
    try {
      input.addEventListener('keydown', (event) => event.preventDefault(), { once: true });
      expect(press(input, 'Escape')).toBe(true);
      expect(state.isOpen.value).toBe(true);
      expect(press(input, 'Escape', { isComposing: true })).toBe(false);
      expect(press(input, 'Escape')).toBe(true);
      expect(state.isOpen.value).toBe(false);
    } finally {
      root.remove();
      dispose();
    }
  });
});
