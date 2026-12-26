import { describe, it, expect, vi } from 'vitest';
import { computed } from 'vue';
import DOMPurify from 'dompurify';
import { useAiMarkdownRenderer } from './useAiMarkdownRenderer';

import { getMessages } from '../utils/i18n';
const t = computed(() => getMessages('en'));

const options = { openCodeInIde: undefined };

describe('useAiMarkdownRenderer', () => {
  const { renderContent, renderStreamIncremental, resetStreamState, clearRenderCache } =
    useAiMarkdownRenderer(t, options);

  it('renders plain text as HTML', () => {
    const html = renderContent('Hello world', 'Copy', false);
    expect(html).toContain('Hello world');
    expect(html).toContain('<p>');
  });

  it('renders markdown bold', () => {
    const html = renderContent('**bold text**', 'Copy', false);
    expect(html).toContain('<strong>bold text</strong>');
  });

  it('preserves Unicode diagram source when rendering a completed Mermaid fence', () => {
    const source = 'flowchart LR\n  A[甲] --> B[乙]';
    const html = renderContent(['```mermaid', source, '```'].join('\n'), 'Copy', false);
    const parsed = new DOMParser().parseFromString(html, 'text/html');
    const node = parsed.querySelector('.ai-mermaid-placeholder');
    expect(node?.getAttribute('data-mermaid-src')).toBe(btoa(unescape(encodeURIComponent(source))));
    expect(node?.textContent).toBe(source);
  });

  it('renders code blocks with toolbar', () => {
    const html = renderContent('```js\nconsole.log("hi")\n```', 'Copy', false);
    expect(html).toContain('ai-code-wrap');
    expect(html).toContain('ai-code-copy');
    expect(html).toContain('console');
    expect(html).toContain('log');
  });

  it('renders code blocks without a language chip when no language is provided', () => {
    const html = renderContent('<pre>plain text</pre>', 'Copy', false);

    expect(html).toContain('ai-code-wrap');
    expect(html).not.toContain('ai-code-lang');
    expect(html).not.toContain('data-lang=');
  });

  it('renders long code blocks as foldable', () => {
    const source = Array.from({ length: 22 }, (_, index) => `line ${index + 1}`).join('\n');

    const html = renderContent(`\`\`\`ts\n${source}\n\`\`\``, 'Copy', false);

    expect(html).toContain('ai-code-foldable');
    expect(html).toContain('ai-code-fold-btn');
  });

  it('renders IDE toolbar action when enabled', () => {
    const { renderContent: renderWithIde } = useAiMarkdownRenderer(t, { openCodeInIde: true });

    const html = renderWithIde('```ts\nconst ok = true\n```', `Copy's <code>`, false);

    const parsed = new DOMParser().parseFromString(html, 'text/html');
    const copy = parsed.querySelector('button.ai-code-copy');
    expect(parsed.querySelector('button.ai-code-ide')).not.toBeNull();
    expect(copy?.getAttribute('aria-label')).toBe("Copy's <code>");
    expect(copy?.textContent).toBe("Copy's <code>");
    expect(copy?.childElementCount).toBe(0);
  });

  it('returns empty string for whitespace-only input', () => {
    expect(renderContent('   ', 'Copy', false)).toBe('');
    expect(renderContent('', 'Copy', false)).toBe('');
    expect(renderContent(null as unknown as string, 'Copy', false)).toBe('');
  });

  it('adds stream caret for streaming last', () => {
    const html = renderContent('streaming...', 'Copy', true);
    expect(html).toContain('ai-stream-caret');
  });

  it('does not add caret for non-streaming', () => {
    const html = renderContent('done', 'Copy', false);
    expect(html).not.toContain('ai-stream-caret');
  });

  it('caches non-streaming renders', () => {
    clearRenderCache();
    const first = renderContent('cache test', 'Copy', false);
    const second = renderContent('cache test', 'Copy', false);
    expect(first).toBe(second);
  });

  it('evicts the oldest non-streaming render when cache reaches capacity', () => {
    clearRenderCache();
    const sanitizeSpy = vi.spyOn(DOMPurify, 'sanitize');

    renderContent('cache entry 0', 'Copy', false);
    for (let i = 1; i <= 250; i += 1) {
      renderContent(`cache entry ${i}`, 'Copy', false);
    }
    const callsBeforeRerender = sanitizeSpy.mock.calls.length;
    renderContent('cache entry 0', 'Copy', false);

    expect(sanitizeSpy.mock.calls.length).toBe(callsBeforeRerender + 1);
  });

  it('never shares a cached message across two independently mounted assistants', () => {
    const first = useAiMarkdownRenderer(t, options);
    const second = useAiMarkdownRenderer(t, options);
    const spy = vi.spyOn(DOMPurify, 'sanitize');
    const before = spy.mock.calls.length;
    first.renderContent('tenant memo', 'Copy', false);
    first.renderContent('tenant memo', 'Copy', false);
    second.renderContent('tenant memo', 'Copy', false);
    expect(spy.mock.calls.length).toBe(before + 2);
    first.clearRenderCache();
    second.renderContent('tenant memo', 'Copy', false);
    expect(spy.mock.calls.length).toBe(before + 2);
  });

  it('evicts by total characters and never retains oversized output', () => {
    const renderer = useAiMarkdownRenderer(t, options);
    const spy = vi.spyOn(DOMPurify, 'sanitize');
    const nearLimit = 'x'.repeat(74000);
    renderer.renderContent(nearLimit, 'Copy', false);
    renderer.renderContent(nearLimit + '2', 'Copy', false);
    const before = spy.mock.calls.length;
    renderer.renderContent(nearLimit, 'Copy', false);
    expect(spy.mock.calls.length).toBe(before + 1);
    for (const huge of ['y'.repeat(145000), 'z'.repeat(300000)]) {
      const calls = spy.mock.calls.length;
      renderer.renderContent(huge, 'Copy', false);
      renderer.renderContent(huge, 'Copy', false);
      expect(spy.mock.calls.length).toBe(calls + 2);
    }
  });

  it('does not cache streaming renders', () => {
    const a = renderContent('stream A', 'Copy', true);
    const b = renderContent('stream B', 'Copy', true);
    expect(a).not.toBe(b);
  });

  it('sanitizes dangerous HTML', () => {
    const html = renderContent('<script>alert(1)</script>', 'Copy', false);
    expect(html).not.toContain('<script>');
  });

  it.each([true, false])(
    'does not fetch resources from message markup (streaming %s)',
    (streaming) => {
      const sample = [
        '![报销说明](https://files.example.invalid/guide.png)',
        '',
        '<img src="https://img.example.invalid/a" srcset="https://img.example.invalid/b 2x">',
        '<video poster="https://files.example.invalid/poster"></video>',
        '<div style="background:url(https://files.example.invalid/fill)">text</div>',
        '<svg><image href="https://img.example.invalid/c"></image></svg>',
        '<form action="/write"><input name="memo"></form>',
      ].join('\n');
      const doc = new DOMParser().parseFromString(
        renderContent(sample, 'Copy', streaming),
        'text/html',
      );
      expect(
        doc.querySelector('img,source,video,audio,form,input,svg,[style],[src],[srcset],[poster]'),
      ).toBeNull();
      const target = doc.querySelector('a')!;
      expect(target.href).toBe('https://files.example.invalid/guide.png');
      expect(target.rel).toContain('noreferrer');
      expect(target.textContent).toContain('报销说明');
      expect(target.textContent).toContain('files.example.invalid');
    },
  );

  it.each([
    'javascript:alert(0)',
    'data:text/html,hello',
    '/private/1',
    'https://name:example@files.example.invalid/a',
  ])('discards an unsupported image destination %s', (href) => {
    const html = renderContent('![illustration](' + href + ')', 'Copy', false);
    expect(html).toContain('illustration');
    expect(html).not.toMatch(/<img|href=|src=/i);
  });

  it('renders links in markdown', () => {
    const html = renderContent('[Google](https://google.com)', 'Copy', false);
    expect(html).toContain('href="https://google.com"');
    expect(html).toContain('Google');
  });

  it('renderStreamIncremental handles small appends', () => {
    resetStreamState();
    const first = renderStreamIncremental('Hello', 'Copy');
    expect(first).toContain('Hello');
    const second = renderStreamIncremental('Hello world', 'Copy');
    expect(second).toContain('world');
  });

  it('renderStreamIncremental returns empty for null or blank input', () => {
    resetStreamState();

    expect(renderStreamIncremental(null as unknown as string, 'Copy')).toBe('');
    expect(renderStreamIncremental('   ', 'Copy')).toBe('');
  });

  it('renderStreamIncremental inserts small appends before the stream caret', () => {
    resetStreamState();
    const initial = `${'a'.repeat(80)}\nready`;
    const first = renderStreamIncremental(initial, 'Copy');
    expect(first).toContain('ai-stream-caret');

    const second = renderStreamIncremental(`${initial}!`, 'Copy');

    expect(second).toContain('!');
    expect(second.indexOf('!')).toBeLessThan(second.indexOf('ai-stream-caret'));
  });

  it('renderStreamIncremental falls back to full parse on code blocks', () => {
    resetStreamState();
    const html = renderStreamIncremental('```js\ncode\n```', 'Copy');
    expect(html).toContain('ai-code-wrap');
  });

  it('clearRenderCache resets everything', () => {
    renderContent('test clear', 'Copy', false);
    clearRenderCache();
    const html = renderContent('test clear', 'Copy', false);
    expect(html).toContain('test clear');
  });
});
