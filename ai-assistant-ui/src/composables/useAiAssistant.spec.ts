import { createApp, reactive, watch, type App } from 'vue';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AiAssistantPlugin } from '../core-plugin';
import { useAiAssistant } from './useAiAssistant';

const apps = new Set<App>();
afterEach(() => {
  for (const app of apps) app.unmount();
  apps.clear();
  vi.unstubAllGlobals();
});

// Deliberately complete requests even after abort. A late adapter must never win.
function host(plugin = true) {
  const options = reactive({
    baseUrl: '/one',
    tenantId: 'north',
    accessToken: 'test-one',
    knowledge: { scopeKey: 'first' },
    scopeKey: 'login-1',
  });
  const requests: {
    url: string;
    init: RequestInit;
    reply: (response: Response) => void;
    fail: (reason: Error) => void;
  }[] = [];
  vi.stubGlobal(
    'fetch',
    (url: string, init: RequestInit) =>
      new Promise<Response>((reply, fail) => {
        requests.push({ url, init, reply, fail });
      }),
  );
  let sdk!: ReturnType<typeof useAiAssistant>;
  const app = createApp({
    setup() {
      sdk = useAiAssistant();
      return () => null;
    },
  });
  if (plugin) app.use(AiAssistantPlugin, options);
  else app.provide('ai-assistant-options', options);
  app.mount(document.createElement('div'));
  apps.add(app);
  function unmount() {
    apps.delete(app);
    app.unmount();
  }
  return { sdk, options, requests, unmount };
}
const file = () => new File(['synthetic'], 'test.txt', { type: 'text/plain' });
const ok = (result: string) => Response.json({ success: true, result });
const chunks = (s: string) => new Response('data: ' + s + '\n\n');

describe('useAiAssistant in a host app', () => {
  it.each(['summarize', 'translate'] as const)(
    'keeps tenant headers on file %s and refuses invalid tenants',
    async (action) => {
      const { sdk, options, requests } = host();
      const pending = sdk.upload(file(), action, 'fr');
      expect(requests[0].url).toBe('/one/file/' + action);
      expect(requests[0].init.headers).toMatchObject({
        'X-AI-Token': 'test-one',
        'X-Tenant-Id': 'north',
      });
      const form = requests[0].init.body as FormData;
      expect(form.get('targetLang')).toBe(action === 'translate' ? 'fr' : null);
      requests[0].reply(ok('done'));
      await pending;
      expect(sdk.result.value).toBe('done');
      options.tenantId = 'bad tenant';
      expect(sdk.result.value).toBe('');
      await sdk.upload(file());
      expect(sdk.error.value).toContain('tenantId');
      expect(requests).toHaveLength(1);
    },
  );
  it.each(['chat', 'summarize', 'translate', 'upload', 'stream'] as const)(
    'cancels %s on a scope change and ignores a late completion',
    async (kind) => {
      const { sdk, options, requests } = host();
      const pending = kind === 'upload' ? sdk.upload(file()) : sdk[kind]('查库：7 月订单');
      expect(sdk.loading.value).toBe(true);
      options.tenantId = 'south';
      expect(requests[0].init.signal?.aborted).toBe(true);
      expect(sdk.loading.value).toBe(false);
      options.baseUrl = '/two/';
      options.accessToken = 'test-two';
      const fresh = sdk.chat('new');
      expect(requests[1].url).toBe('/two/chat');
      expect(requests[1].init.headers).toMatchObject({
        'X-AI-Token': 'test-two',
        'X-Tenant-Id': 'south',
      });
      requests[0].reply(kind === 'stream' ? chunks('prior') : ok('prior'));
      await pending;
      expect(sdk.result.value).toBe('');
      expect(sdk.error.value).toBe('');
      expect(sdk.loading.value).toBe(true);
      requests[1].reply(ok('current'));
      await fresh;
      expect(sdk.result.value).toBe('current');
      expect(sdk.loading.value).toBe(false);
    },
  );
  it.each([
    'baseUrl',
    'accessToken',
    'tenantId',
    'knowledge',
    'scopeKey',
    'knowledgeScope',
    'pagehide',
  ] as const)('clears completed results and prior errors when %s changes', async (key) => {
    const { sdk, options, requests } = host();
    function change(v: string) {
      if (key === 'knowledge') options.knowledge = { scopeKey: v };
      else if (key === 'knowledgeScope') options.knowledge.scopeKey = v;
      else if (key === 'pagehide') window.dispatchEvent(new Event('pagehide'));
      else options[key] = v;
    }
    const old = sdk.chat('查库：收入');
    requests[0].reply(ok('private'));
    await old;
    expect(sdk.result.value).toBe('private');
    change('second');
    expect(sdk.result.value).toBe('');
    const next = sdk.chat('new');
    requests[1].fail(new Error('old error'));
    await next;
    expect(sdk.error.value).toBe('old error');
    change('third');
    expect(sdk.error.value).toBe('');
  });
  it('keeps an explicit cancellation separate from the next request and blocks duplicate calls', async () => {
    const { sdk, requests } = host(false);
    const old = sdk.upload(file());
    await sdk.chat('ignored');
    expect(requests).toHaveLength(1);
    sdk.cancel();
    sdk.cancel();
    expect(requests[0].init.signal?.aborted).toBe(true);
    const next = sdk.translate('text', 'es');
    requests[1].reply(ok('hola'));
    await next;
    requests[0].fail(new Error('late'));
    await old;
    expect(sdk.result.value).toBe('hola');
    expect(sdk.error.value).toBe('');
    expect(sdk.loading.value).toBe(false);
    sdk.cancel();
    expect(sdk.result.value).toBe('hola');
  });
  it('drops the partial stream on cancellation, then accepts another stream', async () => {
    const { sdk, requests } = host();
    const states: string[] = [];
    const stop = watch(
      sdk.result,
      (value) => {
        states.push(value);
        if (value === 'first') sdk.cancel();
      },
      { flush: 'sync' },
    );
    const old = sdk.stream('question');
    requests[0].reply(new Response('data: first\n\ndata: second\n\n'));
    await old;
    stop();
    expect(states).toEqual(['first', '']);
    expect(requests[0].init.signal?.aborted).toBe(true);
    const next = sdk.stream('again');
    requests[1].reply(chunks('fresh'));
    await next;
    expect(sdk.result.value).toBe('fresh');
    expect(sdk.error.value).toBe('');
  });
  it('discards a late failure even if the host switches away and back synchronously', async () => {
    const { sdk, requests, options } = host(false);
    const old = sdk.chat('old');
    options.knowledge.scopeKey = 'second';
    options.knowledge.scopeKey = 'first';
    requests[0].fail(new Error('late'));
    await old;
    expect(sdk.error.value).toBe('');
    expect(requests[0].init.signal?.aborted).toBe(true);
  });
  it('aborts in-flight work on unmount and refuses reuse of the detached handle', async () => {
    const { sdk, requests, unmount } = host();
    const old = sdk.chat('old');
    unmount();
    expect(requests[0].init.signal?.aborted).toBe(true);
    requests[0].reply(ok('late'));
    await old;
    expect(sdk.result.value).toBe('');
    expect(sdk.loading.value).toBe(false);
    await sdk.chat('detached');
    expect(requests).toHaveLength(1);
  });
});
