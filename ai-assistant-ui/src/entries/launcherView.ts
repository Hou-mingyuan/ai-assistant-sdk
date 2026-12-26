import { createApp, nextTick } from 'vue';
import AiAssistant from '../components/AiAssistant.vue';
import '@ai-assistant/vue/dist/style.css';
import type { AiAssistantOptions } from '../types/options';
import type { KnowledgeDraftDocument } from './launcher';

export interface LauncherView {
  open(): Promise<void>;
  prepareDraft(text: string): boolean;
  prepareKnowledgeDraft(
    text: string,
    document: KnowledgeDraftDocument,
    active: () => boolean,
  ): Promise<boolean>;
  close(): void;
  destroy(): void;
}

export function mountLauncher(options: AiAssistantOptions): LauncherView {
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
  const destroy = () => {
    try {
      app.unmount();
    } finally {
      shell.remove();
    }
  };
  try {
    const panel = app.mount(shell) as InstanceType<typeof AiAssistant>;
    return {
      async open() {
        panel.isOpen = true;
        await nextTick();
      },
      prepareDraft(text) {
        return panel.prepareDraft(text);
      },
      prepareKnowledgeDraft(text, document, active) {
        return panel.prepareKnowledgeDraft(text, document, active);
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
