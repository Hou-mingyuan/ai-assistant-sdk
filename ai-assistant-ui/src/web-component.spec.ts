import { afterEach, describe, expect, it, vi } from 'vitest';

import { watch } from 'vue';
import type { AiAssistantOptions } from './index';
import './web-component';

type TestElement = HTMLElement & { _options: AiAssistantOptions | null };

async function mountElement(attributes: Record<string, string>): Promise<TestElement> {
  const element = document.createElement('ai-assistant') as TestElement;
  for (const [name, value] of Object.entries(attributes)) {
    element.setAttribute(name, value);
  }
  const ready = new Promise<void>((resolve) => {
    element.addEventListener('ai-assistant:ready', () => resolve(), { once: true });
  });
  document.body.appendChild(element);
  await ready;
  return element;
}

describe('AiAssistant Web Component attributes', () => {
  afterEach(() => {
    document.body.replaceChildren();
  });

  it('refreshes the local login scope when a cookie-based host changes the attribute', async () => {
    const element = await mountElement({ 'scope-key': 'first' });
    expect(element._options?.scopeKey).toBe('first');
    element.setAttribute('scope-key', 'second');
    expect(element._options?.scopeKey).toBe('second');
    element.removeAttribute('scope-key');
    expect(element._options?.scopeKey).toBeUndefined();
  });
  it('does not mount or emit ready if removed before the lazy imports settle', async () => {
    const element = document.createElement('ai-assistant');
    const ready = vi.fn();
    element.addEventListener('ai-assistant:ready', ready);

    document.body.appendChild(element);
    element.remove();
    await vi.dynamicImportSettled();

    expect(element.childElementCount).toBe(0);
    expect(ready).not.toHaveBeenCalled();
  });

  it('mounts only the current connection when quickly removed and reinserted', async () => {
    const element = document.createElement('ai-assistant');
    const ready = vi.fn();
    element.addEventListener('ai-assistant:ready', ready);

    document.body.appendChild(element);
    const staleMount = element.firstElementChild;
    element.remove();
    document.body.appendChild(element);
    const currentMount = element.firstElementChild;
    await vi.dynamicImportSettled();

    expect(currentMount).not.toBe(staleMount);
    expect(element.childElementCount).toBe(1);
    expect(element.querySelectorAll('.ai-fab')).toHaveLength(1);
    expect(ready).toHaveBeenCalledOnce();

    element.remove();
    expect(element.childElementCount).toBe(0);
    expect(element.querySelector('.ai-fab')).toBeNull();

    document.body.appendChild(element);
    const nextMount = element.firstElementChild;
    await vi.dynamicImportSettled();

    expect(nextMount).not.toBe(currentMount);
    expect(element.querySelectorAll('.ai-fab')).toHaveLength(1);
    expect(ready).toHaveBeenCalledTimes(2);
  });

  it('restores typed defaults and leaves drafts intact when a shadowed alias changes', async () => {
    const element = await mountElement({
      'access-token': 'current',
      'persist-history': 'true',
      'persist-panel-state': '0',
      'show-model-picker': 'false',
      'form-auto-fill': '',
      'max-messages': '12',
    });
    expect(element._options).toMatchObject({
      persistHistory: true,
      persistPanelState: false,
      showModelPicker: false,
      formAutoFill: true,
      maxMessagesInMemory: 12,
    });
    const changes = vi.fn();
    const stop = watch(() => element._options?.accessToken, changes, { flush: 'sync' });
    try {
      element.setAttribute('token', 'previous');
      for (const name of [
        'persist-history',
        'persist-panel-state',
        'show-model-picker',
        'form-auto-fill',
      ]) {
        element.removeAttribute(name);
      }
      element.setAttribute('max-messages', 'invalid');
      expect(changes).not.toHaveBeenCalled();
      expect(element._options).toMatchObject({
        persistHistory: false,
        persistPanelState: true,
        showModelPicker: true,
        formAutoFill: false,
        maxMessagesInMemory: 200,
      });
    } finally {
      stop();
    }
  });

  it('keeps legacy endpoint and token aliases when canonical aliases are absent', async () => {
    const element = await mountElement({ endpoint: '/legacy-api', token: 'legacy-token' });

    expect(element._options?.baseUrl).toBe('/legacy-api');
    expect(element._options?.accessToken).toBe('legacy-token');
  });

  it('prefers canonical aliases and falls back when they are removed', async () => {
    const element = await mountElement({
      endpoint: '/legacy-api',
      'base-url': '/canonical-api',
      token: 'legacy-token',
      'access-token': 'canonical-token',
    });

    expect(element._options?.baseUrl).toBe('/canonical-api');
    expect(element._options?.accessToken).toBe('canonical-token');

    element.removeAttribute('base-url');
    element.removeAttribute('access-token');

    expect(element._options?.baseUrl).toBe('/legacy-api');
    expect(element._options?.accessToken).toBe('legacy-token');
  });
});
