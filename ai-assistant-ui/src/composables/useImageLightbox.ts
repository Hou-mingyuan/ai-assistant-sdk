import { watch, onUnmounted, type Ref } from 'vue';

/**
 * Refactor (T1)：从 AiAssistant.vue 抽出的 #18 图片点击放大功能。
 *
 * - 监听 panel 内任何 img 的点击，命中条件（消息正文 / 待发送图片）时弹全屏预览
 * - 单一 overlay 实例复用，DOM 直接挂 document.body，摆脱 panel 的层级限制
 * - Esc 键和点击 overlay 关闭
 * - 排除 FAB、avatar、自身 overlay 上的 img
 */

interface UseImageLightboxOptions {
  panelRef: Ref<HTMLElement | undefined>;
  closeAriaLabel: () => string;
}

export function useImageLightbox(opts: UseImageLightboxOptions) {
  const { panelRef, closeAriaLabel } = opts;
  let overlayEl: HTMLDivElement | null = null;
  let opener: HTMLElement | null = null;

  function closeImageLightbox() {
    if (!overlayEl) return;
    const restore =
      overlayEl.contains(document.activeElement) || document.activeElement === document.body;
    overlayEl.remove();
    overlayEl = null;
    if (restore && opener?.isConnected) opener.focus({ preventScroll: true });
    opener = null;
  }

  function openImageLightbox(src: string, source?: HTMLImageElement) {
    if (typeof document === 'undefined' || !src) return;
    closeImageLightbox();
    opener =
      source?.closest<HTMLElement>('.ai-pending-image-preview') ??
      panelRef.value?.querySelector<HTMLElement>('.ai-footer-textarea') ??
      null;
    const overlay = document.createElement('div');
    overlay.className = 'ai-image-lightbox-overlay';
    overlay.dataset.aiPanel = panelRef.value?.id ?? '';
    overlay.setAttribute('role', 'dialog');
    overlay.setAttribute('aria-modal', 'true');
    overlay.setAttribute('aria-label', source?.alt || closeAriaLabel());
    const img = document.createElement('img');
    img.src = src;
    img.alt = source?.alt ?? '';
    const closeBtn = document.createElement('button');
    closeBtn.type = 'button';
    closeBtn.className = 'ai-image-lightbox-close';
    closeBtn.setAttribute('aria-label', closeAriaLabel() || 'Close');
    closeBtn.textContent = '×';
    overlay.appendChild(img);
    overlay.appendChild(closeBtn);
    overlay.addEventListener('click', (ev) => {
      if (ev.target === overlay || ev.target === closeBtn) closeImageLightbox();
    });
    overlay.addEventListener('keydown', (ev) => {
      if (ev.defaultPrevented || ev.isComposing || ev.keyCode === 229) return;
      if (ev.key !== 'Escape' && ev.key !== 'Tab') return;
      ev.preventDefault();
      ev.stopPropagation();
      if (ev.key === 'Escape') closeImageLightbox();
    });
    document.body.appendChild(overlay);
    overlayEl = overlay;
    closeBtn.focus({ preventScroll: true });
  }

  function onPanelImageClick(ev: MouseEvent) {
    const target = ev.target as HTMLElement;
    const img =
      target instanceof HTMLImageElement
        ? target
        : target.closest('.ai-pending-image-preview')?.querySelector('img');
    if (!img?.src) return;
    if (img.closest('.ai-fab, .ai-assistant-avatar, .ai-image-lightbox-overlay')) return;
    ev.preventDefault();
    ev.stopPropagation();
    openImageLightbox(img.src, img);
  }

  watch(
    panelRef,
    (el, oldEl) => {
      if (oldEl) oldEl.removeEventListener('click', onPanelImageClick);
      if (el) el.addEventListener('click', onPanelImageClick);
    },
    { immediate: true },
  );

  onUnmounted(() => {
    if (panelRef.value) panelRef.value.removeEventListener('click', onPanelImageClick);
    closeImageLightbox();
  });

  return {
    openImageLightbox,
    closeImageLightbox,
  };
}
