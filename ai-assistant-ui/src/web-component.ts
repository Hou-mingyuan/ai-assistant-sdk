/**
 * Framework-agnostic Web Component wrapper for the AI Assistant.
 *
 * Usage in any HTML page:
 *   <script src="ai-assistant-wc.umd.cjs"></script>
 *   <ai-assistant endpoint="/ai-assistant" token="xxx"></ai-assistant>
 *
 * Works in Vue 2, React, Angular, vanilla HTML — no framework dependency at runtime.
 */
import type { App } from 'vue';
import type { AiAssistantOptions } from './index';

const ATTR_MAP: Record<string, keyof AiAssistantOptions> = {
  endpoint: 'baseUrl',
  'base-url': 'baseUrl',
  token: 'accessToken',
  'access-token': 'accessToken',
  'tenant-id': 'tenantId',
  'scope-key': 'scopeKey',
  'primary-color': 'primaryColor',
  position: 'position',
  theme: 'theme',
  locale: 'locale',
  'persist-history': 'persistHistory',
  'persist-panel-state': 'persistPanelState',
  'panel-state-storage-key': 'panelStateStorageKey',
  'max-messages': 'maxMessagesInMemory',
  'toggle-shortcut': 'toggleShortcut',
  'show-model-picker': 'showModelPicker',
  'form-auto-fill': 'formAutoFill',
};

const BOOLEAN_ATTRS = new Set([
  'persist-history',
  'persist-panel-state',
  'show-model-picker',
  'form-auto-fill',
]);

const INT_ATTRS = new Set(['max-messages']);

const DEFAULT_OPTIONS: AiAssistantOptions = {
  baseUrl: '/ai-assistant',
  primaryColor: '#181818',
  position: 'bottom-right',
  theme: 'light',
  persistHistory: false,
  persistPanelState: true,
  locale: 'en',
  maxMessagesInMemory: 200,
  showModelPicker: true,
  formAutoFill: false,
  autoMountToBody: false,
};

class AiAssistantElement extends HTMLElement {
  private _app: App | null = null;
  private _mountEl: HTMLDivElement | null = null;
  private _options: AiAssistantOptions | null = null;

  static get observedAttributes() {
    return Object.keys(ATTR_MAP);
  }

  connectedCallback() {
    this._mountLazy();
  }

  disconnectedCallback() {
    this._unmount();
  }

  attributeChangedCallback(_name: string, oldVal: string | null, newVal: string | null) {
    if (oldVal === newVal) return;
    if (this._options) {
      this._syncOptions();
    }
  }

  private async _mountLazy() {
    const mountEl = document.createElement('div');
    mountEl.setAttribute('data-ai-assistant-wc', '');
    this._mountEl = mountEl;
    this.appendChild(mountEl);

    const [{ createApp, reactive }, { default: AiAssistant }] = await Promise.all([
      import('vue'),
      import('./components/AiAssistant.vue'),
    ]);

    // A reconnect creates a different mount node even if the element itself is
    // already connected again when these imports resolve.
    if (!this.isConnected || this._mountEl !== mountEl) return;

    this._options = reactive({ ...DEFAULT_OPTIONS }) as AiAssistantOptions;
    this._syncOptions();

    this._app = createApp(AiAssistant);
    this._app.provide('ai-assistant-options', this._options);
    this._app.provide('ai-assistant-events', {
      emit: (name: string, detail?: unknown) => this._dispatch(name, detail),
    });
    this._app.mount(mountEl);

    this._dispatch('ready');
  }

  private _dispatch(name: string, detail?: unknown) {
    this.dispatchEvent(
      new CustomEvent(`ai-assistant:${name}`, {
        bubbles: true,
        composed: true,
        detail,
      }),
    );
  }

  private _unmount() {
    if (this._app) {
      this._app.unmount();
      this._app = null;
    }
    if (this._mountEl) {
      this._mountEl.remove();
      this._mountEl = null;
    }
    this._options = null;
  }

  private _syncOptions() {
    if (!this._options) return;
    const target = this._options as Record<string, unknown>;
    const defaults = DEFAULT_OPTIONS as Record<string, unknown>;
    const entries = Object.entries(ATTR_MAP) as Array<[string, keyof AiAssistantOptions]>;
    const syncedProps = new Set<keyof AiAssistantOptions>();

    for (const [, prop] of entries) {
      if (syncedProps.has(prop)) continue;
      syncedProps.add(prop);

      // Later aliases are canonical (`base-url` over `endpoint`, `access-token` over `token`).
      // An absent alias must not erase a value supplied through its sibling alias.
      const sourceAttr = entries
        .filter(([, candidateProp]) => candidateProp === prop)
        .map(([attr]) => attr)
        .reverse()
        .find((attr) => this.hasAttribute(attr));
      if (!sourceAttr) {
        target[prop] = defaults[prop];
        continue;
      }

      const val = this.getAttribute(sourceAttr) ?? '';

      if (BOOLEAN_ATTRS.has(sourceAttr)) {
        target[prop] = val !== 'false' && val !== '0';
      } else if (INT_ATTRS.has(sourceAttr)) {
        const num = parseInt(val, 10);
        target[prop] = Number.isNaN(num) ? defaults[prop] : num;
      } else {
        target[prop] = val;
      }
    }
  }
}

export function registerAiAssistant(tagName = 'ai-assistant') {
  if (!customElements.get(tagName)) {
    customElements.define(tagName, AiAssistantElement);
  }
}

registerAiAssistant();

export { AiAssistantElement };
