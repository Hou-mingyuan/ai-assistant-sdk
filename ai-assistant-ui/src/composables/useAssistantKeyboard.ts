import type { Ref } from 'vue';
import type { AiAssistantOptions } from '../index';

export interface UseAssistantKeyboardOptions {
  options: AiAssistantOptions;
  panelRef: Ref<HTMLElement | undefined>;
  wrapperRef?: Ref<HTMLElement | undefined>;
  isOpen: Ref<boolean>;
  panelExpanded: Ref<boolean>;
  fabHidden: Ref<boolean>;
  sessionsDrawerOpen: Ref<boolean>;
  edgeDockSettingsOpen?: Ref<boolean>;
  formAutoFillDialogOpen?: Ref<boolean>;
  onCloseFormAutoFillDialog?: () => void;
  closeContextPreview?: () => boolean;
  clearMessages: () => void;
  startNewSession: () => void;
}

export function useAssistantKeyboard(opts: UseAssistantKeyboardOptions) {
  function trapFocus(e: KeyboardEvent) {
    if (e.key !== 'Tab' || !opts.panelRef.value) return;
    const focusable = Array.from(
      opts.panelRef.value.querySelectorAll<HTMLElement>(
        'button, [href], input, select, textarea, summary, [tabindex]',
      ),
    ).filter(
      (el) =>
        !el.matches(':disabled,[tabindex="-1"],[type="hidden"]') &&
        !el.closest('[hidden],[inert]') &&
        el.getClientRects().length > 0,
    );
    if (!focusable.length) return;
    const first = focusable[0];
    const last = focusable[focusable.length - 1];
    if (e.shiftKey) {
      if (document.activeElement === first) {
        e.preventDefault();
        last.focus();
      }
    } else if (document.activeElement === last) {
      e.preventDefault();
      first.focus();
    }
  }

  function matchesToggleShortcut(e: KeyboardEvent): boolean {
    const shortcut = opts.options.toggleShortcut;
    if (shortcut === false) return false;
    const raw = shortcut || '/';
    const parts = raw.split('+');
    const mainKey = parts[parts.length - 1];
    if (e.key !== mainKey && e.key.toLowerCase() !== mainKey.toLowerCase()) return false;
    const modifiers = parts.slice(0, -1).map((m) => m.toLowerCase());
    const isMac = navigator.platform?.startsWith('Mac') || navigator.userAgent?.includes('Mac');
    const needCtrl = modifiers.includes('ctrl') || (!modifiers.some((m) => m === 'meta') && !isMac);
    const needMeta = modifiers.includes('meta') || (!modifiers.some((m) => m === 'ctrl') && isMac);
    const needShift = modifiers.includes('shift');
    const needAlt = modifiers.includes('alt');
    return (
      (needCtrl ? e.ctrlKey : !e.ctrlKey || isMac) &&
      (needMeta ? e.metaKey : !e.metaKey || !isMac) &&
      needShift === e.shiftKey &&
      needAlt === e.altKey
    );
  }

  // Local handlers run after the focused child but before host document listeners.
  function onEscKeydown(e: KeyboardEvent) {
    if (e.defaultPrevented) return;
    handleKey(e);
    if (e.defaultPrevented) e.stopPropagation();
  }

  function onGlobalShortcut(e: KeyboardEvent) {
    if (!e.defaultPrevented && matchesToggleShortcut(e)) handleKey(e);
  }

  function handleKey(e: KeyboardEvent) {
    if (e.defaultPrevented || e.isComposing || e.keyCode === 229) return;
    const toggle = matchesToggleShortcut(e);
    const command = (e.ctrlKey || e.metaKey) && e.shiftKey && !e.altKey && opts.isOpen.value;
    if (!toggle && !command && e.key !== 'Escape') return;

    // composedPath includes the original controls inside a web component.
    // Teleported dialogs identify the panel that opened them.
    const path = e.composedPath();
    const panel = opts.panelRef.value;
    const owner = path.find(
      (node): node is HTMLElement =>
        node instanceof HTMLElement &&
        (node.classList.contains('ai-assistant-wrapper') || !!node.dataset.aiPanel),
    );
    const inside = !!panel && path.includes(panel);
    if (
      owner &&
      owner !== opts.wrapperRef?.value &&
      (!panel?.id || owner.dataset.aiPanel !== panel.id)
    )
      return;
    if (toggle) {
      if (opts.fabHidden.value) return;
      e.preventDefault();
      opts.isOpen.value = !opts.isOpen.value;
      return;
    }
    if (e.target && !inside && !owner) return;
    const modal = opts.sessionsDrawerOpen.value || opts.formAutoFillDialogOpen?.value;
    if (command && inside && !modal && !opts.edgeDockSettingsOpen?.value) {
      if (e.key.toLowerCase() === 'l') {
        e.preventDefault();
        opts.clearMessages();
        return;
      }
      if (e.key.toLowerCase() === 'n') {
        e.preventDefault();
        opts.startNewSession();
        return;
      }
    }

    if (e.key !== 'Escape') return;
    if (opts.edgeDockSettingsOpen?.value) {
      e.preventDefault();
      opts.edgeDockSettingsOpen.value = false;
      panel?.querySelector<HTMLElement>('.ai-header-settings')?.focus({ preventScroll: true });
      return;
    }
    if (opts.formAutoFillDialogOpen?.value) {
      e.preventDefault();
      opts.onCloseFormAutoFillDialog?.();
      return;
    }
    if (opts.sessionsDrawerOpen.value) {
      e.preventDefault();
      opts.sessionsDrawerOpen.value = false;
      return;
    }
    if (opts.closeContextPreview?.()) {
      e.preventDefault();
      return;
    }
    if (opts.isOpen.value && opts.panelExpanded.value) {
      e.preventDefault();
      opts.panelExpanded.value = false;
      return;
    }
    if (opts.isOpen.value) {
      e.preventDefault();
      opts.isOpen.value = false;
    }
  }

  return { trapFocus, matchesToggleShortcut, onEscKeydown, onGlobalShortcut };
}
