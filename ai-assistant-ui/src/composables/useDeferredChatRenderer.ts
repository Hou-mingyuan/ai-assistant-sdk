import { onScopeDispose, shallowRef, type ComputedRef } from 'vue';
import type { I18nMessages } from '../utils/i18n';
import type { AiAssistantOptions } from '../types/options';
import { escapeHtmlLite } from './useBubbleRenderer';

type Formatting = typeof import('./useAiMarkdownRenderer');

/** Keep parsing and code highlighting off the initial button and blank panel path. */
export function useDeferredChatRenderer(
  t: ComputedRef<I18nMessages>,
  options: AiAssistantOptions,
  load: () => Promise<Formatting> = () => import('./useAiMarkdownRenderer'),
) {
  const ready = shallowRef<ReturnType<Formatting['useAiMarkdownRenderer']>>();
  let pending: Promise<void> | undefined;
  let failed = false;
  let disposed = false;

  function prepare() {
    if (disposed || ready.value || pending) return pending;
    failed = false;
    pending = load()
      .then((module) => {
        if (!disposed) ready.value = module.useAiMarkdownRenderer(t, options);
      })
      .catch(() => {
        if (disposed) return;
        failed = true;
        // Network and parser errors must never expose a URL, an account or a message.
        try {
          options.onAssistantError?.({
            source: 'message-format',
            message: 'Rich formatting is unavailable. Showing plain text.',
          });
        } catch {
          // Continue displaying escaped text even if host telemetry is unavailable.
        }
      })
      .finally(() => {
        pending = undefined;
      });
    return pending;
  }

  function renderContent(text: string, copy: string, streaming: boolean) {
    if (ready.value) return ready.value.renderContent(text, copy, streaming);
    if (!text?.trim()) return '';
    if (!failed) void prepare();
    // Output is used only in an element's text context. Never pass through raw HTML.
    return escapeHtmlLite(text).replace(/\r\n?|\n/g, '<br>');
  }

  function clearRenderCache() {
    ready.value?.clearRenderCache();
    failed = false;
  }

  onScopeDispose(() => {
    disposed = true;
    clearRenderCache();
    ready.value = undefined;
  });

  return { renderContent, clearRenderCache, prepare };
}
