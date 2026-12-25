import type { App } from 'vue';
import { createApp } from 'vue';
import AiAssistant from './components/AiAssistant.vue';
import type { AiAssistantOptions } from './types/options';

export type { AiAssistantOptions } from './types/options';

const defaultOptions: AiAssistantOptions = {
  baseUrl: '/ai-assistant',
  primaryColor: '#181818',
  position: 'bottom-right',
  theme: 'light',
  persistHistory: false,
  locale: 'en',
  accessToken: undefined,
  maxMessagesInMemory: 200,
  maxTotalCharsInMemory: 4_000_000,
  maxUserMessageChars: 120_000,
  showModelPicker: true,
  selectedModelStorageKey: 'ai-assistant-selected-model',
};

type AutoMountState = {
  app: App<Element>;
  shell: HTMLDivElement;
};

type AppWithAiAssistantAutoMount = App<Element> & {
  _aiAssistantAutoMount?: AutoMountState;
};

export const AiAssistantPlugin = {
  install(app: App, options: AiAssistantOptions = {}) {
    const assistantApp = app as AppWithAiAssistantAutoMount;
    // Reading these properties through the host keeps reactive account changes
    // visible to the widget, auto-mounted child and composables alike.
    const merged: AiAssistantOptions = {
      ...defaultOptions,
      ...options,
      get baseUrl() {
        return options.baseUrl ?? defaultOptions.baseUrl;
      },
      get accessToken() {
        return options.accessToken;
      },
      get tenantId() {
        return options.tenantId;
      },
      get scopeKey() {
        return options.scopeKey;
      },
      get knowledge() {
        return options.knowledge;
      },
      get formAutoFill() {
        return options.formAutoFill;
      },
      get maxHistoryChars() {
        return options.maxHistoryChars;
      },
      get maxUserMessageChars() {
        return options.maxUserMessageChars ?? defaultOptions.maxUserMessageChars;
      },
    };
    app.provide('ai-assistant-options', merged);
    app.component('AiAssistant', AiAssistant);
    const prevHandler = app.config.errorHandler;
    app.config.errorHandler = (err, instance, info) => {
      const isAssistant = instance?.$el?.closest?.('.ai-assistant-wrapper');
      if (isAssistant) {
        console.error('[AI Assistant] Uncaught error:', err, info);
        merged.onAssistantError?.({ source: 'vue-error-boundary', message: String(err) });
        return;
      }
      if (prevHandler) prevHandler(err, instance, info);
      else throw err;
    };
    let disposed = false;
    if (merged.autoMountToBody && typeof document !== 'undefined') {
      queueMicrotask(() => {
        if (disposed) return;
        const shell = document.createElement('div');
        shell.setAttribute('data-ai-assistant-auto-mount', '');
        document.body.appendChild(shell);
        const child = createApp(AiAssistant);
        child.provide('ai-assistant-options', merged);
        child.mount(shell);
        assistantApp._aiAssistantAutoMount = { app: child, shell };
      });
    }
    const origUnmount = app.unmount.bind(app);
    app.unmount = () => {
      disposed = true;
      const mount = assistantApp._aiAssistantAutoMount;
      if (mount) {
        mount.app.unmount();
        mount.shell.remove();
        delete assistantApp._aiAssistantAutoMount;
      }
      origUnmount();
    };
  },
};

export { AiAssistant };
export default AiAssistantPlugin;
