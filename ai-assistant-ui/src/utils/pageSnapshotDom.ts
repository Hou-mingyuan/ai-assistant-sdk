/**
 * Build a user-visible Markdown snapshot of the host page.
 *
 * Unlike `pageContextDom`, this captures form control values as well as text
 * so users can ask "当前页面有什么内容" and get a concrete local answer.
 */

import {
  boundedPageText,
  contextLimit,
  hostText,
  isVisiblePageElement,
  pageOrigin,
} from './pageContextDom';

export interface PageSnapshotOptions {
  maxTextItems?: number;
  maxFormItems?: number;
  maxActionItems?: number;
  maxTableItems?: number;
  maxTableRows?: number;
  maxChars?: number;
}

const DEFAULT_MAX_TEXT_ITEMS = 24;
const DEFAULT_MAX_FORM_ITEMS = 80;
const DEFAULT_MAX_ACTION_ITEMS = 30;
const DEFAULT_MAX_TABLE_ITEMS = 6;
const DEFAULT_MAX_TABLE_ROWS = 8;
const DEFAULT_MAX_CHARS = 12000;

const SENSITIVE_RE =
  /password|passwd|pwd|token|secret|api[-_ ]?key|authorization|cookie|session|credential|one-time-code|cc-(?:number|csc|exp)|密码|密碼|密钥|密鑰|验证码|驗證碼|口令|令牌|安全码|安全碼|身份证|身分證|银行卡|銀行卡|信用卡/i;

function collapseWhitespace(text: string): string {
  return text.replace(/\s+/g, ' ').trim();
}

function visibleText(el: Element | null | undefined): string {
  return el ? collapseWhitespace(hostText(el)) : '';
}

function firstNonEmpty(...values: Array<string | null | undefined>): string {
  for (const value of values) {
    const text = collapseWhitespace(value ?? '');
    if (text) return text;
  }
  return '';
}

function labelForControl(
  control: HTMLInputElement | HTMLSelectElement | HTMLTextAreaElement,
): string {
  // Native label associations avoid interpreting arbitrary IDs as CSS selectors.
  const explicit = control.labels?.[0];
  const wrapping = control.closest('label');
  return firstNonEmpty(
    visibleText(explicit),
    visibleText(wrapping),
    control.getAttribute('aria-label'),
    control.getAttribute('placeholder'),
    control.getAttribute('name'),
    control.id,
  );
}

function isSensitiveControl(
  control: HTMLInputElement | HTMLSelectElement | HTMLTextAreaElement,
): boolean {
  if (control instanceof HTMLInputElement && control.type === 'password') return true;
  const haystack = [
    control.type,
    control.name,
    control.id,
    control.getAttribute('autocomplete'),
    control.getAttribute('aria-label'),
    control.getAttribute('placeholder'),
    labelForControl(control),
  ]
    .filter(Boolean)
    .join(' ');
  return SENSITIVE_RE.test(haystack);
}

function controlValue(control: HTMLInputElement | HTMLSelectElement | HTMLTextAreaElement): string {
  if (isSensitiveControl(control)) return '[已隐藏]';
  if (control instanceof HTMLInputElement) {
    if (control.type === 'checkbox') return control.checked ? '已勾选' : '未勾选';
    if (control.type === 'radio') return control.checked ? control.value || '已选中' : '';
    if (control.type === 'file')
      return control.files?.length ? `${control.files.length} 个文件` : '';
    return control.value;
  }
  if (control instanceof HTMLSelectElement) {
    return Array.from(control.selectedOptions)
      .filter(isVisiblePageElement)
      .map((option) => firstNonEmpty(option.textContent, option.value))
      .join(', ');
  }
  return control.value;
}

function escapeMarkdownCell(text: string): string {
  return collapseWhitespace(text).replace(/\|/g, '\\|');
}

function collectMainText(maxItems: number): string[] {
  const root =
    Array.from(document.querySelectorAll('main, article, [role="main"]')).find((el) =>
      isVisiblePageElement(el),
    ) ?? document.body;
  const candidates = Array.from(
    root.querySelectorAll('h1,h2,h3,h4,p,li,th,td,[data-ai-page-summary]'),
  );
  const seen = new Set<string>();
  const items: string[] = [];
  for (const el of candidates) {
    if (!(el instanceof Element) || !isVisiblePageElement(el)) continue;
    const text = visibleText(el);
    if (!text || text.length < 2 || seen.has(text)) continue;
    seen.add(text);
    items.push(text);
    if (items.length >= maxItems) break;
  }
  if (items.length) return items;

  const bodyText = visibleText(document.body);
  return bodyText ? [bodyText] : [];
}

function collectForms(maxItems: number): string[] {
  const controls = Array.from(document.querySelectorAll('input,select,textarea')).filter(
    (el): el is HTMLInputElement | HTMLSelectElement | HTMLTextAreaElement =>
      (el instanceof HTMLInputElement ||
        el instanceof HTMLSelectElement ||
        el instanceof HTMLTextAreaElement) &&
      isVisiblePageElement(el),
  );
  const lines: string[] = [];
  for (const control of controls) {
    if (control instanceof HTMLInputElement && control.type === 'hidden') continue;
    const value = controlValue(control);
    if (!value && control instanceof HTMLInputElement && control.type === 'radio') continue;
    const label = labelForControl(control) || '未命名字段';
    lines.push(`- ${label}: ${value || '(空)'}`);
    if (lines.length >= maxItems) break;
  }
  return lines;
}

function collectActions(maxItems: number): string[] {
  const actions = Array.from(document.querySelectorAll('button,a[href]')).filter(
    (el): el is HTMLButtonElement | HTMLAnchorElement =>
      (el instanceof HTMLButtonElement || el instanceof HTMLAnchorElement) &&
      isVisiblePageElement(el),
  );
  const lines: string[] = [];
  const seen = new Set<string>();
  for (const action of actions) {
    const label = firstNonEmpty(
      visibleText(action),
      action.getAttribute('aria-label'),
      action.title,
    );
    if (!label) continue;
    const line = `- ${label}`;
    if (seen.has(line)) continue;
    seen.add(line);
    lines.push(line);
    if (lines.length >= maxItems) break;
  }
  return lines;
}

function collectTables(maxTables: number, maxRows: number): string[] {
  const tables = Array.from(document.querySelectorAll('table')).filter(
    (el): el is HTMLTableElement => el instanceof HTMLTableElement && isVisiblePageElement(el),
  );
  const blocks: string[] = [];
  for (const table of tables.slice(0, maxTables)) {
    const rows = Array.from(table.querySelectorAll('tr'))
      .filter((row) => isVisiblePageElement(row))
      .map((row) =>
        Array.from(row.querySelectorAll('th,td'))
          .map((cell) => escapeMarkdownCell(visibleText(cell)))
          .filter(Boolean),
      )
      .filter((cells) => cells.length > 0);
    if (!rows.length) continue;
    const header = rows[0];
    const bodyRows = rows.slice(1, maxRows + 1);
    const separator = header.map(() => '---');
    const lines = [
      `| ${header.join(' | ')} |`,
      `| ${separator.join(' | ')} |`,
      ...bodyRows.map((row) => `| ${row.join(' | ')} |`),
    ];
    blocks.push(lines.join('\n'));
  }
  return blocks;
}

export function collectPageSnapshotMarkdown(options: PageSnapshotOptions = {}): string {
  if (typeof document === 'undefined') return '';
  const maxChars = contextLimit(options.maxChars, DEFAULT_MAX_CHARS);
  if (!maxChars) return '';
  const parts: string[] = ['# 当前页面内容'];

  if (document.title) parts.push(`- 页面标题: ${document.title}`);
  const origin = pageOrigin();
  if (origin) parts.push(`- 页面来源: ${origin}`);

  const textItems = collectMainText(options.maxTextItems ?? DEFAULT_MAX_TEXT_ITEMS);
  const forms = collectForms(options.maxFormItems ?? DEFAULT_MAX_FORM_ITEMS);
  const actions = collectActions(options.maxActionItems ?? DEFAULT_MAX_ACTION_ITEMS);
  const tables = collectTables(
    options.maxTableItems ?? DEFAULT_MAX_TABLE_ITEMS,
    options.maxTableRows ?? DEFAULT_MAX_TABLE_ROWS,
  );

  parts.push(
    '',
    '## 页面概览',
    `- 文本片段: ${textItems.length} 条`,
    `- 表单字段: ${forms.length} 个`,
    `- 表格: ${tables.length} 个`,
    `- 可交互元素: ${actions.length} 个`,
  );

  if (textItems.length) {
    parts.push('', '## 页面文本', ...textItems.map((item) => `- ${item}`));
  }

  if (forms.length) {
    parts.push('', '## 表单字段', ...forms);
  }

  if (tables.length) {
    parts.push('', '## 表格', ...tables);
  }

  if (actions.length) {
    parts.push('', '## 可交互元素', ...actions);
  }

  return boundedPageText(parts.join('\n'), maxChars);
}

export function isDirectPageSnapshotRequest(text: string): boolean {
  const normalized = collapseWhitespace(text).toLowerCase();
  if (/^\/(?:page|inspect)(?:\s|$)/i.test(normalized)) return true;
  if (
    /(分析|总结|提取|解释|归纳|审查).{0,8}(?:当前|本|这个|此)?页面/.test(normalized) ||
    /\bsummari[sz]e (this|the|current) page\b/.test(normalized)
  )
    return false;
  return (
    /(当前|本|这个|此).{0,6}页面.{0,8}(有什么|内容|结构|字段|信息)/.test(normalized) ||
    /页面.{0,4}(有什么|内容|结构|字段|信息).{0,8}(当前|本|这个|此)?/.test(normalized) ||
    /what('| i)?s on (this|current) page/.test(normalized)
  );
}

export function isPageSnapshotContextRequest(text: string): boolean {
  const normalized = collapseWhitespace(text).toLowerCase();
  return (
    isDirectPageSnapshotRequest(normalized) ||
    /(分析|总结|提取|解释|归纳|审查).{0,8}(当前|本|这个|此)?页面/.test(normalized) ||
    /\b(analy[sz]e|review|explain|summari[sz]e) (this|the|current) page\b/.test(normalized)
  );
}
