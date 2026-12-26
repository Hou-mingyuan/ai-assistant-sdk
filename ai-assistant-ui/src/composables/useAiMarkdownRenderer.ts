import type { ComputedRef } from 'vue';
import { Marked } from 'marked';
import { markedHighlight } from 'marked-highlight';
import hljs, { ensureLanguage } from '../utils/hljsRegistered';
import DOMPurify from 'dompurify';
import type { AiAssistantOptions } from '../index';
import type { I18nMessages } from '../utils/i18n';

const CACHE_CAP = 250;
const MAX_CACHE_CHARS = 256 * 1024;

/**
 * Mermaid sentinel：highlight 阶段无法直接返回非高亮内容（marked-highlight 会
 * 把返回值塞进 `<code class="language-mermaid">`），因此我们在源码上做识别，
 * 把 ```mermaid 代码块替换为带 source 的 placeholder div，绕过 marked 解析。
 * 真正的 SVG 渲染在浏览器侧由 `useMermaidRenderer` 负责（动态 import）。
 */
const MERMAID_FENCE_RE = /(^|\n)```mermaid\s*\n([\s\S]*?)\n?```\s*(?=\n|$)/g;

function encodeMermaidSource(src: string): string {
  /* 用 base64 避免 source 里的 HTML / 引号转义 */
  if (typeof btoa === 'function') {
    try {
      return btoa(unescape(encodeURIComponent(src)));
    } catch {
      /* fallthrough */
    }
  }
  return encodeURIComponent(src);
}

function extractMermaidBlocks(src: string): string {
  return src.replace(MERMAID_FENCE_RE, (_, lead: string, body: string) => {
    const encoded = encodeMermaidSource(body);
    return `${lead}\n<div class="ai-mermaid-placeholder" data-mermaid-src="${encoded}">${escapeHtml(body)}</div>\n`;
  });
}

// Markdown must not trigger network requests or introduce controls in a host form.
// Image links are inert until the user chooses the displayed destination.
function imageLink(href: string, title: string | null, text: string) {
  const label = escapeHtml(text || title || '');
  try {
    const target = new URL(href);
    if (!['https:', 'http:'].includes(target.protocol) || target.username || target.password)
      return label;
    return `<a href="${escapeAttr(target.href)}" rel="noopener noreferrer">${label ? label + ' · ' : ''}${escapeHtml(target.host)}</a>`;
  } catch {
    return label;
  }
}

function messageHtml(source: string) {
  const pre = /^\s*<pre>([\s\S]*)<\/pre>\s*$/i.exec(source);
  if (pre) return '<pre>' + escapeHtml(pre[1]) + '</pre>';
  if (/^<\/?(?:br|kbd|mark|sup|sub|b|i|em|strong|code)\s*\/?>$/i.test(source)) return source;
  // extractMermaidBlocks emits this exact wrapper with escaped body text.
  if (
    /^<div class="ai-mermaid-placeholder" data-mermaid-src="[A-Za-z0-9+/=%._~-]+">[^<>]*<\/div>\s*$/.test(
      source,
    )
  )
    return source;
  return escapeHtml(source);
}

const markdownOptions = {
  gfm: true,
  breaks: true,
  renderer: { image: imageLink, html: messageHtml },
};
const markedFull = new Marked(
  markedHighlight({
    emptyLangClass: 'hljs',
    langPrefix: 'language-',
    highlight(code, lang) {
      if (lang && !hljs.getLanguage(lang)) ensureLanguage(lang);
      const language = lang && hljs.getLanguage(lang) ? lang : 'plaintext';
      try {
        return hljs.highlight(code, { language, ignoreIllegals: true }).value;
      } catch {
        return hljs.highlightAuto(code).value;
      }
    },
  }),
  markdownOptions,
);

const markedStreamOnly = new Marked(markdownOptions);

function escapeHtml(s: string): string {
  return s
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

function escapeAttr(s: string): string {
  return escapeHtml(s).replace(/'/g, '&#39;');
}

function toolbarHtml(
  copyLabel: string,
  showIde: boolean,
  lang: string,
  foldable: boolean,
  foldLabel: string,
): string {
  const langChip = lang
    ? `<span class="ai-code-lang" aria-label="language: ${escapeAttr(lang)}">${escapeHtml(lang)}</span>`
    : '';
  const fold = foldable
    ? `<button type="button" class="ai-code-fold-btn" data-fold-toggle="true" aria-label="${escapeAttr(foldLabel)}" aria-expanded="true">${escapeHtml(foldLabel)}</button>`
    : '';
  const copy = `<button type="button" class="ai-code-copy" data-copy="true" aria-label="${escapeAttr(copyLabel)}">${escapeHtml(copyLabel)}</button>`;
  const ide = showIde
    ? '<button type="button" class="ai-code-ide" data-ide="true" aria-label="IDE">IDE</button>'
    : '';
  return `<div class="ai-code-toolbar">${langChip}<span class="ai-code-toolbar-spacer"></span>${fold}${copy}${ide}</div>`;
}

/** F4: 行数 ≥ 此值时默认显示折叠按钮（折叠展开是用户的事，默认仍展开） */
const FOLDABLE_LINE_THRESHOLD = 20;

function wrapPreBlocks(
  html: string,
  copyLabel: string,
  showIde: boolean,
  foldLabel: string,
): string {
  return html.replace(/<pre(\s[^>]*)?>([\s\S]*?)<\/pre>/gi, (_full, attrs, inner) => {
    const a = attrs ?? '';
    const lineCount = (inner.match(/\n/g)?.length ?? 0) + 1;
    /* F4: 从 <code class="language-xxx"> 解析语言名给 toolbar 显示 chip */
    const langMatch = inner.match(/<code[^>]*\bclass="[^"]*\blanguage-([\w+-]+)/i);
    const lang = langMatch ? langMatch[1] : '';
    const foldable = lineCount >= FOLDABLE_LINE_THRESHOLD;
    /* 行号使用 CSS counter（见 styles）。逻辑行 ≥ 2 才显示行号，
       避免单行片段被加上多余的「1」前缀。 */
    const classes = ['ai-code-wrap'];
    if (lineCount >= 2) classes.push('ai-code-lineno');
    if (foldable) classes.push('ai-code-foldable');
    const wrapClass = classes.join(' ');
    return `<div class="${wrapClass}" data-line-count="${lineCount}"${lang ? ` data-lang="${escapeAttr(lang)}"` : ''}>${toolbarHtml(copyLabel, showIde, lang, foldable, foldLabel)}<pre${a}>${inner}</pre></div>`;
  });
}

const PURIFY = {
  FORBID_TAGS: [
    'img',
    'image',
    'svg',
    'style',
    'iframe',
    'form',
    'input',
    'video',
    'audio',
    'source',
    'object',
    'embed',
    'link',
    'base',
  ],
  FORBID_ATTR: [
    'style',
    'src',
    'srcset',
    'poster',
    'background',
    'ping',
    'form',
    'formaction',
    'autofocus',
    'name',
    'id',
  ],
  ADD_TAGS: ['button', 'mark'],
  ADD_ATTR: [
    'data-ide',
    'data-copy',
    'data-fold-toggle',
    'data-highlighted',
    'data-line-count',
    'data-lang',
    'data-mermaid-src',
    'aria-label',
    'aria-expanded',
    'class',
    'type',
  ],
};

export function useAiMarkdownRenderer(t: ComputedRef<I18nMessages>, options: AiAssistantOptions) {
  // Keep rendered content local to this instance. Bound the source and HTML together.
  const renderCache = new Map<string, string>();
  let cacheChars = 0;
  function getFoldLabel(): string {
    return t.value.codeFold || 'Fold';
  }
  function renderContent(raw: string, copyCodeLabel: string, isStreamingLast: boolean): string {
    const src = raw ?? '';
    if (!src.trim()) {
      return '';
    }

    const ide = Boolean(options.openCodeInIde);
    const foldLabel = getFoldLabel();
    /* 流式最后一气泡每帧变化，不进缓存，避免缓存膨胀与逐帧淘汰 */
    const cacheKey =
      !isStreamingLast && src.length <= MAX_CACHE_CHARS
        ? `${src}\0${copyCodeLabel}\0${ide}\0${foldLabel}`
        : null;
    if (cacheKey !== null) {
      const hit = renderCache.get(cacheKey);
      if (hit !== undefined) {
        renderCache.delete(cacheKey);
        renderCache.set(cacheKey, hit);
        return hit;
      }
    }

    /* 非流式时把 mermaid 围栏先抽走，避免被 marked-highlight 当成普通代码块。
       流式期间保留未闭合的代码，等回复完成后再生成图表。 */
    const preprocessed = isStreamingLast ? src : extractMermaidBlocks(src);

    let html: string;
    try {
      html = (
        isStreamingLast
          ? markedStreamOnly.parse(preprocessed, { async: false })
          : markedFull.parse(preprocessed, { async: false })
      ) as string;
    } catch {
      html = `<pre class="ai-md-fallback">${escapeHtml(src)}</pre>`;
    }

    html = wrapPreBlocks(html, copyCodeLabel, ide, foldLabel);

    if (isStreamingLast) {
      html += '<span class="ai-stream-caret" aria-hidden="true"></span>';
    }

    html = String(DOMPurify.sanitize(html, PURIFY));

    if (cacheKey !== null) {
      const size = cacheKey.length + html.length;
      if (size > MAX_CACHE_CHARS) return html;
      while (renderCache.size >= CACHE_CAP || cacheChars + size > MAX_CACHE_CHARS) {
        const oldest = renderCache.entries().next().value;
        if (!oldest) break;
        cacheChars -= oldest[0].length + oldest[1].length;
        renderCache.delete(oldest[0]);
      }
      renderCache.set(cacheKey, html);
      cacheChars += size;
    }
    return html;
  }

  let lastStreamSrc = '';
  let lastStreamHtml = '';

  /**
   * Optimized streaming render: only re-parses when content changes significantly.
   * For small appends (< 80 chars delta), appends escaped text to avoid full re-parse.
   */
  function renderStreamIncremental(raw: string, copyCodeLabel: string): string {
    const src = raw ?? '';
    if (!src.trim()) return '';

    const delta = src.length - lastStreamSrc.length;
    const ide = Boolean(options.openCodeInIde);

    if (delta > 0 && delta < 80 && src.startsWith(lastStreamSrc) && !src.includes('```')) {
      const appended = src.slice(lastStreamSrc.length);
      const escapedDelta = escapeHtml(appended).replace(/\n/g, '<br>');
      lastStreamSrc = src;
      const caretIdx = lastStreamHtml.lastIndexOf('<span class="ai-stream-caret"');
      let candidate: string;
      if (caretIdx >= 0) {
        candidate =
          lastStreamHtml.slice(0, caretIdx) +
          escapedDelta +
          '<span class="ai-stream-caret" aria-hidden="true"></span>';
      } else {
        candidate = lastStreamHtml + escapedDelta;
      }
      lastStreamHtml = String(DOMPurify.sanitize(candidate, PURIFY));
      return lastStreamHtml;
    }

    lastStreamSrc = src;
    let html: string;
    try {
      html = markedStreamOnly.parse(src, { async: false }) as string;
    } catch {
      html = `<pre class="ai-md-fallback">${escapeHtml(src)}</pre>`;
    }
    html = wrapPreBlocks(html, copyCodeLabel, ide, getFoldLabel());
    html += '<span class="ai-stream-caret" aria-hidden="true"></span>';
    html = String(DOMPurify.sanitize(html, PURIFY));
    lastStreamHtml = html;
    return html;
  }

  function resetStreamState() {
    lastStreamSrc = '';
    lastStreamHtml = '';
  }

  function clearRenderCache() {
    renderCache.clear();
    cacheChars = 0;
    resetStreamState();
  }

  return { renderContent, renderStreamIncremental, resetStreamState, clearRenderCache };
}
