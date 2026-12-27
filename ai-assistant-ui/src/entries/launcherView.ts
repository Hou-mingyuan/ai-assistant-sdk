import { createApp, nextTick, watch } from 'vue';
import AiAssistant from '../components/AiAssistant.vue';
import '@ai-assistant/vue/dist/style.css';
import type { AiAssistantOptions } from '../types/options';
import type { KnowledgeDraftDocument } from './launcher';
import type { loadKnowledgeChat } from '../components/loadKnowledgeChat';

export interface LauncherView {
  open(): Promise<void>;
  isOpen(): boolean;
  prepareDraft(text: string): boolean;
  prepareKnowledgeDraft(
    text: string,
    document: KnowledgeDraftDocument,
    active: () => boolean,
    component: Awaited<ReturnType<typeof loadKnowledgeChat>>,
  ): Promise<boolean>;
  close(): void;
  destroy(): void;
}

export function mountLauncher(
  options: AiAssistantOptions,
  onClose: () => void,
  onLoginChange: () => void,
): LauncherView {
  const shell = document.createElement('div');
  shell.setAttribute('data-ai-assistant-auto-mount', '');
  document.body.appendChild(shell);
  const app = createApp(AiAssistant);
  app.provide('ai-assistant-options', options);
  app.config.errorHandler = () =>
    options.onAssistantError?.({
      source: 'vue-error-boundary',
      message: 'The assistant could not finish this action.',
    });
  let stopWatching: (() => void) | undefined;
  let stopLogin: (() => void) | undefined;
  const destroy = () => {
    stopWatching?.();
    stopLogin?.();
    try {
      app.unmount();
    } finally {
      shell.remove();
    }
  };
  try {
    const panel = app.mount(shell) as InstanceType<typeof AiAssistant>;
    stopLogin = watch(() => panel.accountEpoch, onLoginChange, { flush: 'sync' });
    stopWatching = watch(
      () => panel.isOpen,
      (value) => {
        if (!value) onClose();
      },
      { flush: 'sync' },
    );
    return {
      isOpen: () => panel.isOpen,
      async open() {
        panel.isOpen = true;
        await nextTick();
      },
      prepareDraft(text) {
        return panel.prepareDraft(text);
      },
      async prepareKnowledgeDraft(text, document, active, component) {
        // Set the mode and draft before Vue renders the newly opened panel.
        panel.isOpen = true;
        const accepted = await panel.prepareKnowledgeDraft(text, document, active, component);
        await nextTick();
        return accepted;
      },
      close() {
        panel.isOpen = false;
      },
      destroy,
    };
  } catch (error) {
    destroy();
    throw error;
  }
}
