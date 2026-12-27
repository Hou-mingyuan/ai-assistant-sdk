import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { __clearApiCachesForTests } from '../utils/api';
import {
  CONNECTION_CONFIG_KEY,
  createDefaultConnectionConfig,
} from '../composables/useConnectionConfig';
import { getMessages } from '../utils/i18n';
import AiAssistant from './AiAssistant.vue';

const cleanups: Array<() => void> = [];
const zh = getMessages('zh');
const encode = (s: string) => new TextEncoder().encode('data: ' + s + '\n\n');
const token = (content: string) => encode(JSON.stringify({ choices: [{ delta: { content } }] }));

beforeEach(() => {
  localStorage.clear();
  __clearApiCachesForTests();
  vi.stubGlobal('matchMedia', () => ({
    matches: false,
    addListener: vi.fn(),
    removeListener: vi.fn(),
    addEventListener: vi.fn(),
    removeEventListener: vi.fn(),
  }));
});
afterEach(() => {
  for (const cleanup of cleanups.splice(0)) cleanup();
  vi.unstubAllGlobals();
  localStorage.clear();
});

async function askFile(reply: () => Response, direct = false, maxTotalCharsInMemory?: number) {
  if (direct) {
    const config = createDefaultConnectionConfig();
    config.mode = 'direct';
    config.directProxyViaBackend = false;
    config.providers[0].baseUrl = 'https://test.invalid/v1';
    config.providers[0].activeModel = 'test';
    config.providers[0].models = ['test'];
    localStorage.setItem(CONNECTION_CONFIG_KEY, JSON.stringify(config));
  }
  vi.stubGlobal(
    'fetch',
    vi.fn(async (url: string) => {
      if (String(url).endsWith('/models'))
        return Response.json({ success: true, models: ['test'] });
      return reply();
    }),
  );
  const wrapper = mount(AiAssistant, {
    attachTo: document.body,
    global: {
      provide: {
        'ai-assistant-options': {
          locale: 'zh',
          baseUrl: '/ai-assistant',
          formAutoFill: true,
          maxTotalCharsInMemory,
        },
      },
    },
  });
  cleanups.push(() => wrapper.unmount());
  await wrapper.get('.ai-fab').trigger('click', { detail: 0 });
  await flushPromises();
  const file = wrapper.get('.ai-footer input[type="file"]');
  Object.defineProperty(file.element, 'files', {
    value: [new File(['test'], 'budget.txt', { type: 'text/plain' })],
    configurable: true,
  });
  await file.trigger('change');
  const input = wrapper.get('.ai-footer-textarea');
  await input.setValue('核对预算');
  await input.trigger('keydown', { key: 'Enter' });
  await flushPromises();
  return wrapper;
}

describe('file answer integrity', () => {
  it.each([true, false])('marks an oversized final file answer, direct %s', async (direct) => {
    const result = '预算 503.01 元，429 人';
    const wrapper = await askFile(
      () =>
        direct
          ? new Response(token(result), { headers: { 'Content-Type': 'text/event-stream' } })
          : Response.json({ success: true, result }),
      direct,
      7,
    );
    expect(wrapper.emitted('response')).toEqual([[result]]);
    expect(wrapper.vm.messages.at(-1)).toMatchObject({
      content: '预算 503…',
      meta: { replyStatus: 'truncated' },
    });
    expect(wrapper.get('.ai-answer-interrupted').text()).toContain('截短');
    expect(wrapper.find('.ai-msg-form-fill').exists()).toBe(false);
  });

  it.each([true, false])(
    'only publishes complete body text for a file, direct %s',
    async (direct) => {
      const message = '预算 503.01 元，429 人';
      const text = '<think>草算</think>' + message;
      const wrapper = await askFile(
        () =>
          direct
            ? new Response(token(text), { headers: { 'Content-Type': 'text/event-stream' } })
            : Response.json({ success: true, result: text }),
        direct,
      );
      expect(wrapper.emitted('response')).toEqual([[message]]);
      expect(wrapper.vm.messages.at(-1)).toMatchObject({
        content: message,
        meta: { replyStatus: 'complete' },
      });
      expect(wrapper.find('.ai-msg-form-fill').exists()).toBe(true);
    },
  );

  it.each([false, true])(
    'never offers failed uploads or empty results as form inputs, success %s',
    async (success) => {
      const wrapper = await askFile(() =>
        Response.json({
          success,
          error: 'internal-diagnostic',
          result: '<think>暂估 503.01</think>',
        }),
      );
      expect(wrapper.vm.messages.at(-1)?.meta?.replyStatus).toBe('failed');
      expect(wrapper.text()).not.toMatch(/internal-diagnostic|暂估/);
      expect(wrapper.find('.ai-msg-form-fill').exists()).toBe(false);
      expect(wrapper.emitted('response')).toBeUndefined();
      expect(wrapper.emitted('error')).toHaveLength(1);
    },
  );

  it.each(['stopped', 'interrupted'] as const)(
    'labels the file reply as %s and keeps it out of forms',
    async (reason) => {
      let feed!: ReadableStreamDefaultController<Uint8Array>;
      const body = new ReadableStream<Uint8Array>({
        start(controller) {
          feed = controller;
          controller.enqueue(token('<think>草算</think>预算 503.01'));
        },
      });
      const wrapper = await askFile(
        () => new Response(body, { headers: { 'Content-Type': 'text/event-stream' } }),
        true,
      );
      await vi.waitFor(() => expect(wrapper.text()).toContain('预算 503.01'));
      expect(wrapper.find('.ai-msg-form-fill').exists()).toBe(false);
      if (reason === 'stopped') {
        await wrapper.get('.ai-msg-stop').trigger('click');
        if (feed.desiredSize !== null && feed.desiredSize !== 0) {
          feed.enqueue(token('不应追加'));
          feed.close();
        }
      } else {
        feed.error(new Error('internal-diagnostic'));
      }
      await flushPromises();
      expect(wrapper.vm.messages).toHaveLength(2);
      expect(wrapper.vm.messages.at(-1)).toMatchObject({
        content: '预算 503.01',
        meta: { replyStatus: reason },
      });
      expect(wrapper.text()).toContain(
        reason === 'stopped' ? zh.answerStopped : zh.answerInterrupted,
      );
      expect(wrapper.text()).not.toMatch(/草算|不应追加|internal-diagnostic/);
      expect(wrapper.find('.ai-msg-form-fill').exists()).toBe(false);
      expect(wrapper.emitted('response')).toBeUndefined();
      if (reason === 'stopped') expect(wrapper.emitted('error')).toBeUndefined();
      else expect(wrapper.emitted('error')).toHaveLength(1);
    },
  );
});
