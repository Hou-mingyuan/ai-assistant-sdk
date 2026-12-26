import { computed, effectScope, watchEffect, nextTick } from 'vue';
import { describe, it, expect, vi } from 'vitest';
import { getMessages } from '../utils/i18n';
import { useDeferredChatRenderer } from './useDeferredChatRenderer';

const t = computed(() => getMessages('en'));
const question = '<img src="x" onerror="alert(1)">\n\n**total** &amp; <script>never()</script>';
type Module = typeof import('./useAiMarkdownRenderer');
function gate() {
  let release!: (m: Module) => void;
  const promise = new Promise<Module>((ok) => {
    release = ok;
  });
  return { load: vi.fn(() => promise), release };
}

describe('formatting without blocking the panel', () => {
  it('does not parse an empty panel, renders inert text during load and then sanitizes real markup', async () => {
    const scope = effectScope();
    const wait = gate();
    const renderer = scope.run(() => useDeferredChatRenderer(t, {}, wait.load))!;
    expect(renderer.renderContent('', 'Copy', false)).toBe('');
    expect(wait.load).not.toHaveBeenCalled();
    const p = document.createElement('div');
    scope.run(() =>
      watchEffect(() => {
        p.innerHTML = renderer.renderContent(question, 'Copy', false);
      }),
    );
    expect(p.textContent).toContain('<img');
    expect(p.querySelector('script,img,strong')).toBeNull();
    expect(p.querySelector('br')).not.toBeNull();
    const work = renderer.prepare();
    expect(wait.load).toHaveBeenCalledOnce();
    wait.release(await import('./useAiMarkdownRenderer'));
    await work;
    await nextTick();
    expect(p.querySelector('strong')?.textContent).toBe('total');
    expect(p.querySelector('script,[onerror],img')).toBeNull();
    scope.stop();
  });

  it('keeps text readable after an unavailable chunk, retries on new intent, and never sends content to telemetry', async () => {
    const load = vi
      .fn(() => import('./useAiMarkdownRenderer'))
      .mockRejectedValueOnce(new Error('private-url'));
    const onAssistantError = vi.fn(() => {
      throw new Error('host error');
    });
    const scope = effectScope();
    const renderer = scope.run(() => useDeferredChatRenderer(t, { onAssistantError }, load))!;
    await renderer.prepare();
    for (let i = 0; i < 6; i++) {
      const html = renderer.renderContent(question, 'Copy', true);
      expect(html).not.toContain('<img');
      expect(html).toContain('&lt;script&gt;');
    }
    expect(load).toHaveBeenCalledOnce();
    expect(onAssistantError).toHaveBeenCalledOnce();
    expect(JSON.stringify(onAssistantError.mock.calls)).not.toMatch(/private-url|img|never/);
    await renderer.prepare();
    expect(load).toHaveBeenCalledTimes(2);
    expect(renderer.renderContent('**total**', 'Copy', false)).toContain('<strong>total</strong>');
    scope.stop();
  });

  it('never resumes formatting for a disposed widget', async () => {
    const scope = effectScope();
    const wait = gate();
    const renderer = scope.run(() => useDeferredChatRenderer(t, {}, wait.load))!;
    const work = renderer.prepare();
    scope.stop();
    const useAiMarkdownRenderer = vi.fn();
    wait.release({ useAiMarkdownRenderer });
    await work;
    expect(useAiMarkdownRenderer).not.toHaveBeenCalled();
    expect(renderer.prepare()).toBeUndefined();
  });
});
