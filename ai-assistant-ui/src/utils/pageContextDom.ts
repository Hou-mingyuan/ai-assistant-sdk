/** Public text regions explicitly selected by a host. Form values stay out of these extracts. */
export interface PageContextBlock {
  /** CSS selector that identifies a page region. */
  selector: string;
  /** Human-readable label prepended as a heading in the context text. */
  label: string;
}

export interface PageContextOptions {
  blocks: PageContextBlock[];
  /** Maximum characters per region after whitespace collapse, default 3000. */
  maxCharsPerBlock?: number;
  /** Maximum length including headings, metadata and truncation markers, default 6000. */
  maxTotalChars?: number;
}

const assistantSelector = [
  '.ai-assistant-wrapper',
  '[data-ai-assistant-auto-mount]',
  '.ai-assistant-fab',
  '.ai-page-sel-bar',
  '.assistant-loader-fab',
  '.assistant-launch-status',
  '.ai-form-fill-overlay',
  '.ai-cmd-palette-backdrop',
  '.ai-sessions-drawer-overlay',
  '.ai-personalize-overlay',
  '.ai-image-lightbox-overlay',
  '.ai-form-fill-toast',
].join(',');

const excluded = [
  assistantSelector,
  '[hidden]',
  '[inert]',
  '[data-ai-private]',
  '[data-ai-context-ignore]',
  '[data-ai-fill-ignore]',
  '.sr-only',
  '.visually-hidden',
  'head',
  'script',
  'style',
  'template',
  'noscript',
  'iframe',
  'object',
  'embed',
  'canvas',
  'svg',
  'dialog:not([open])',
  '[contenteditable]:not([contenteditable="false" i])',
].join(',');
const controls =
  'input,textarea,select,option,datalist,output,[role="textbox"],[role="searchbox"],[role="combobox"]';
const blockTags =
  /^(?:ADDRESS|ARTICLE|BR|BLOCKQUOTE|DIV|H[1-6]|HR|LI|MAIN|P|PRE|SECTION|TD|TH|TR)$/;
const MAX_NODES = 12000;

export function isInsideAssistant(el: Element): boolean {
  return Boolean(el.closest(assistantSelector));
}

function visibleSelf(el: Element) {
  if (el.matches(excluded) || el.getAttribute('aria-hidden')?.trim().toLowerCase() === 'true')
    return false;
  const parent = el.parentElement;
  if (parent?.matches('details:not([open])') && parent.querySelector(':scope > summary') !== el)
    return false;
  const css = el.ownerDocument.defaultView?.getComputedStyle(el);
  return (
    !!css &&
    css.display !== 'none' &&
    css.visibility !== 'hidden' &&
    css.visibility !== 'collapse' &&
    css.contentVisibility !== 'hidden' &&
    Number.parseFloat(css.opacity) !== 0
  );
}

/** Also used for the local snapshot's structured sections, including native controls. */
export function isVisiblePageElement(el: Element): boolean {
  if (!el.isConnected) return false;
  for (let parent: Element | null = el; parent; parent = parent.parentElement) {
    if (!visibleSelf(parent)) return false;
  }
  return true;
}

export function contextLimit(value: number | undefined, fallback: number) {
  return value === undefined
    ? fallback
    : Number.isFinite(value)
      ? Math.max(0, Math.min(120000, Math.floor(value)))
      : 0;
}

/** Do not turn the front of a price, reference, date or quantity into a different value. */
export function boundedPageText(s: string, limit: number) {
  if (limit <= 0) return '';
  if (s.length <= limit) return s;
  let end = limit - 1;
  if (end && /[\ud800-\udbff]/.test(s[end - 1])) end--;
  const part =
    /[a-zA-Z0-9０-９$¥￥.%％:：_/／,，．+~～—–年月日号百千万亿人位名晚天小时分秒元角倍-]/;
  if (end && part.test(s[end - 1]) && part.test(s[end])) {
    let start = end;
    while (start > 0 && part.test(s[start - 1])) start--;
    if (/[0-9０-９]/.test(s.slice(start, end + 1))) end = start;
  }
  return s.slice(0, end) + '…';
}

function collapseWhitespace(text: string) {
  return text
    .replace(/[ \t]+/g, ' ')
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter(Boolean)
    .join('\n');
}

export function hostText(el: Element, limit = 12000): string {
  if (!limit || el.closest(controls) || !isVisiblePageElement(el)) return '';
  const { Node, NodeFilter } = el.ownerDocument.defaultView!;
  const walker = el.ownerDocument.createTreeWalker(
    el,
    NodeFilter.SHOW_ELEMENT | NodeFilter.SHOW_TEXT,
    {
      acceptNode(node) {
        if (node.nodeType === Node.ELEMENT_NODE) {
          const child = node as Element;
          if (child.matches(controls) || !visibleSelf(child)) return NodeFilter.FILTER_REJECT;
        }
        if (node.nodeType === Node.TEXT_NODE && node.parentElement?.matches('details:not([open])'))
          return NodeFilter.FILTER_REJECT;
        return NodeFilter.FILTER_ACCEPT;
      },
    },
  );
  let text = '',
    count = 0;
  const budget = limit * 4 + 256;
  for (let node = walker.nextNode(); node; node = walker.nextNode()) {
    if (++count > MAX_NODES || text.length > budget) break;
    if (node.nodeType === Node.TEXT_NODE)
      text += (node.nodeValue || '').slice(0, budget + 1 - text.length);
    else if (blockTags.test(node.nodeName)) text += '\n';
  }
  return boundedPageText(collapseWhitespace(text), limit);
}

export function pageOrigin(): string {
  if (typeof location === 'undefined') return '';
  try {
    const current = new URL(location.href);
    return ['https:', 'http:'].includes(current.protocol) ? current.origin : '';
  } catch {
    return '';
  }
}

export function collectPageContextText(options: PageContextOptions): string {
  if (typeof document === 'undefined') return '';
  const maxPer = contextLimit(options.maxCharsPerBlock, 3000);
  const maxTotal = contextLimit(options.maxTotalChars, 6000);
  if (!maxPer || !maxTotal) return '';
  let result = '';
  const used = new Set<Element>();
  for (const block of options.blocks) {
    if (result.length >= maxTotal) break;
    const prefix =
      (result ? '\n\n' : '[当前页面上下文]\n') +
      '【' +
      boundedPageText(collapseWhitespace(block.label), 100) +
      '】\n';
    const remaining = maxTotal - result.length - prefix.length;
    if (remaining <= 0) continue;
    let targets: NodeListOf<Element>;
    try {
      targets = document.querySelectorAll(block.selector);
    } catch {
      continue;
    }
    for (const element of targets) {
      if (used.has(element)) continue;
      const body = hostText(element, Math.min(maxPer, remaining));
      if (!body) continue;
      result += prefix + body;
      used.add(element);
      break;
    }
  }
  return result;
}

/** Metadata is optional, never a fallback when every configured region is unavailable. */
export function collectSmartPageContext(options: PageContextOptions): string {
  const text = collectPageContextText(options);
  if (!text) return '';
  const total = contextLimit(options.maxTotalChars, 6000);
  const origin = pageOrigin();
  const title = boundedPageText(collapseWhitespace(document.title), 120);
  const meta = [origin ? '页面来源: ' + origin : '', title ? '页面标题: ' + title : '']
    .filter(Boolean)
    .join('\n');
  // Prefer approved facts to metadata. Do not cut a date or amount to make room for a title.
  if (!meta || meta.length + 1 + text.length > total) return text;
  return text + '\n' + meta;
}
