import { onBeforeUnmount, ref, watch, type Ref } from 'vue';

// The assistant dialogs are teleported to the document, outside the panel's Tab loop.
export function useDialogFocus(initial?: Ref<HTMLElement | undefined>) {
  const dialog = ref<HTMLElement>();
  let returnFocus: HTMLElement | null = null;

  function releaseFocus(previous = dialog.value) {
    const origin = returnFocus;
    returnFocus = null;
    if (
      origin?.isConnected &&
      (document.activeElement === document.body || previous?.contains(document.activeElement))
    ) {
      origin.focus({ preventScroll: true });
    }
  }
  onBeforeUnmount(() => releaseFocus());
  watch(
    dialog,
    (el, previous) => {
      if (!el) {
        if (previous) releaseFocus(previous);
        return;
      }
      let active = document.activeElement;
      while (active?.shadowRoot?.activeElement) active = active.shadowRoot.activeElement;
      returnFocus = active instanceof HTMLElement ? active : null;
      (initial?.value ?? el).focus({ preventScroll: true });
    },
    { flush: 'post' },
  );

  function trapTab(event: KeyboardEvent) {
    const el = dialog.value;
    if (!el || event.defaultPrevented) return;
    const focusable = Array.from(
      el.querySelectorAll<HTMLElement>(
        'button:enabled,input:enabled,select:enabled,textarea:enabled,summary,[tabindex="0"]',
      ),
    ).filter(
      (item) =>
        !item.matches('[tabindex="-1"],[type="hidden"]') &&
        !item.closest('[hidden],[inert]') &&
        (item.tagName === 'SUMMARY' || !item.closest('details:not([open])')),
    );
    const first = focusable[0];
    const last = focusable[focusable.length - 1];
    if (!first || !last) return;
    if (event.shiftKey && (document.activeElement === first || document.activeElement === el)) {
      event.preventDefault();
      last.focus();
    } else if (!event.shiftKey && document.activeElement === last) {
      event.preventDefault();
      first.focus();
    }
  }

  return { dialog, trapTab };
}
