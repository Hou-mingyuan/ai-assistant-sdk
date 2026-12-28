import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { __clearApiCachesForTests } from '../utils/api';
import AiAssistant from './AiAssistant.vue';

function frame(value: string) {
  return new TextEncoder().encode('data: ' + value + '\n\n');
}

describe('Markdown in an active reply', () => {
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
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  it('keeps formatted text visible across both length thresholds and completion', async () => {
    let feed!: ReadableStreamDefaultController<Uint8Array>;
    const stream = new ReadableStream<Uint8Array>({
      start(controller) {
        feed = controller;
        feed.enqueue(frame('**Quarterly expenses** ' + 'item '.repeat(48) + 'phase-one'));
      },
    });
    vi.stubGlobal(
      'fetch',
      vi.fn(async (url: string) => {
        if (String(url).endsWith('/stream'))
          return new Response(stream, { headers: { 'Content-Type': 'text/event-stream' } });
        return Response.json({ success: true, models: ['local'], defaultModel: 'local' });
      }),
    );
    const wrapper = mount(AiAssistant, {
      attachTo: document.body,
      global: { provide: { 'ai-assistant-options': { locale: 'en', baseUrl: '/ai-assistant' } } },
    });
    try {
      await wrapper.get('.ai-fab').trigger('click', { detail: 0 });
      await flushPromises();
      const input = wrapper.get('.ai-footer-textarea');
      await input.setValue('Summarize the report');
      await input.trigger('keydown', { key: 'Enter' });
      const bubble = () => wrapper.get('.ai-msg.assistant .ai-bubble');
      const checkFormatting = () => {
        expect(bubble().find('.ai-stream-plain').exists()).toBe(false);
        expect(bubble().get('strong').text()).toBe('Quarterly expenses');
        expect(bubble().text()).not.toContain('**Quarterly expenses**');
      };
      await vi.waitFor(checkFormatting, { timeout: 3500 });
      for (const [size, marker] of [
        [800, 'phase-two'],
        [2400, 'phase-three'],
      ] as const) {
        feed.enqueue(frame(' ' + 'data '.repeat(size) + marker));
        await vi.waitFor(() => expect(bubble().text()).toContain(marker));
        expect(wrapper.emitted('response')).toBeUndefined();
        checkFormatting();
      }
      feed.close();
      await vi.waitFor(() => expect(wrapper.emitted('response')).toHaveLength(1));
      checkFormatting();
    } finally {
      wrapper.unmount();
    }
  });
});
