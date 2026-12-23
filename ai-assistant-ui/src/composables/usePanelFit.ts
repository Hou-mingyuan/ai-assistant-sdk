import { ref, watch, type Ref } from 'vue';

// Measure the natural content, never the flexed scroll viewport. The latter would
// feed its animated height back into geometry and prevent the panel shrinking.
export function usePanelFit(panel: Ref<HTMLElement | undefined>) {
  const height = ref(210);
  watch(
    panel,
    (el, _, cleanup) => {
      if (!el) return;
      if (typeof ResizeObserver === 'undefined') {
        height.value = window.innerHeight;
        return;
      }
      let blocks: HTMLElement[] = [];
      let menu: HTMLElement | null = null;
      const measure = () => {
        const total = blocks.reduce((sum, block) => sum + block.offsetHeight, 0);
        // A tool menu opens above the bottom row. Leave the title and trigger reachable.
        const clearance = menu ? menu.offsetHeight + 170 : 0;
        if (total) height.value = Math.max(total, clearance) + el.offsetHeight - el.clientHeight;
      };
      const sizes = new ResizeObserver(measure);
      const structure = new MutationObserver(() => observe());
      const observe = () => {
        sizes.disconnect();
        structure.disconnect();
        structure.observe(el, { childList: true });
        const footer = el.querySelector('.ai-footer');
        if (footer) structure.observe(footer, { childList: true, subtree: true });
        blocks = Array.from(
          el.querySelectorAll<HTMLElement>(
            ':scope > .ai-header, :scope > .ai-session-tabs, :scope > .ai-body > .ai-thread, :scope > .ai-status-toast, :scope > .ai-footer, :scope > .ai-db-editor',
          ),
        );
        blocks.forEach((block) => sizes.observe(block));
        menu = el.querySelector('.ai-tools-popover, .ai-composer-model-menu, .ai-effort-card');
        if (menu) sizes.observe(menu);
        measure();
      };
      observe();
      cleanup(() => {
        structure.disconnect();
        sizes.disconnect();
      });
    },
    { flush: 'post' },
  );
  return height;
}
