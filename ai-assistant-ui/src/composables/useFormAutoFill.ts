/**
 * useFormAutoFill
 * ---------------
 * Phase 1：把剪贴板里的 `A: 234 / B: 1234` 类键值对解析后，按字段名/语义自动
 * 写入页面表单。本 composable 串起 parser → scanner → matcher → filler 四个
 * pure-function 模块，并提供：
 *   - `dialogOpen` 等响应式状态，给 `<FormAutoFillDialog>` 当 props 用
 *   - `inspectPasteText(text)`：粘贴自动检测入口（用户在聊天输入框 Ctrl+V）
 *   - `triggerFromText(text)`：斜杠命令 `/fill` 手动入口
 *   - `confirmFill()` / `undoLastFill()`：用户在对话框点确认/撤销时调用
 *
 * 设计要点：
 *   - 不直接 import `i18n` 模块；调用方传入 `t` 即可。
 *   - LLM 仅提供字段名映射，填入前仍需用户确认。
 *   - 不监听全局 `paste` 事件，由调用方在合适时机（如 ChatInputArea 的 paste
 *     回调）显式调用 `inspectPasteText`，避免污染宿主页面其它输入框。
 *   - 复选框逐项等待宿主刷新，完成后再核对本次确认的结果。
 */

import { computed, nextTick, ref, getCurrentScope, onScopeDispose, watch } from 'vue';
import {
  applyLlmMatches,
  buildLlmMatchPrompt,
  type FormMatchRequest,
} from '../utils/formAutoFill/llm';
import type { ComputedRef, Ref } from 'vue';
import { parseFormData, parseFormDataAsTable } from '../utils/formAutoFill/parser';
import type { ParsedPair, ParsedTable } from '../utils/formAutoFill/parser';
import {
  canStillFill,
  inFillableScope,
  scanFormFields,
  scanFormRows,
} from '../utils/formAutoFill/scanner';
import type { FormField, FormRow, ScanFormFieldsOptions } from '../utils/formAutoFill/scanner';
import { matchFields } from '../utils/formAutoFill/matcher';
import type { MatchResult, MatcherOptions } from '../utils/formAutoFill/matcher';
import {
  captureFieldTarget,
  fillGuardedField,
  highlightFilledField,
  undoFills,
  clearFillHighlights,
} from '../utils/formAutoFill/filler';
import type { FillRecord } from '../utils/formAutoFill/filler';
import { prepareTypedValue } from '../utils/formAutoFill/typedValue';

import { isChoice, prepareChoices } from '../utils/formAutoFill/choiceValue';

export interface FormAutoFillOptions {
  /** CSS selector 限定扫描根节点。默认 `body`。若页面里有 `[data-ai-fillable]` 元素，会优先扫那些。 */
  target?: string;
  /** 排除字段的 selector 列表（如全局搜索框） */
  excludeSelectors?: string[];
  /** 用户自定义同义词字典：每组（key 不重要）里的字符串视为同义 */
  synonyms?: Record<string, string[]>;
  /** 关闭内置同义词字典 */
  disableBuiltinSynonyms?: boolean;
  /**
   * Option alias 字典：把 `<option value="gz">广州</option>` 之类的 option
   * 与用户可能写的别名（`'guangzhou'`、`'canton'` 等）打通。键是 canonical
   * 值（通常是 option 的 label 或 value），值是别名列表。与内置字典合并。
   *
   * 例：
   * ```ts
   * optionAliases: {
   *   '广州': ['canton', 'guang-zhou'],
   *   'admin': ['root', '管理员'],
   * }
   * ```
   */
  optionAliases?: Record<string, string[]>;
  /** 匹配最低置信度，默认 30；低于此值的字段在预览里不会被默认勾选 */
  minConfidence?: number;
  /** 在预览里默认勾选所需的置信度（一般高于 minConfidence），默认 50 */
  defaultPickConfidence?: number;
  /** 粘贴时自动检测并弹横幅/对话框，默认 true */
  autoDetectPaste?: boolean;
  /** 触发自动检测所需的最少键值对数，默认 2 */
  autoDetectMinPairs?: number;
  /**
   * 在预览里提供「AI 匹配」：用当前模型匹配遗漏/低置信度字段。
   * 仅发送来源字段名与候选标签，不发送新旧值；确认后才写入。
   */
  allowLlmFallback?: boolean;
  /**
   * Phase 2: 表格批量填入。开启时粘贴 TSV / CSV / Markdown / 多空格对齐的
   * 多行数据会被识别为「N 行 × M 列表格」，每行依次填入页面上 `[data-ai-
   * fillable-row]` 标记的行容器（按 DOM 顺序）。
   *
   * - `false` / `undefined`（默认）：关闭表格模式，多行粘贴仍按单 pair 解析
   * - `true`：开启，使用所有默认值
   * - 对象：精细配置
   */
  tableMode?: boolean | TableModeOptions;
}

export interface TableModeOptions {
  /** 行容器 selector，默认 `[data-ai-fillable-row]` */
  rowSelector?: string;
  /**
   * 仅在用户单独确认补行后串行调用。每次只追加一行，异步实现须在渲染完成后返回。
   * 仅配置 onAddRow 不会自动新增，需同时接入 onRowsMissing。
   */
  onAddRow?: () => void | Promise<void>;
  /**
   * 预览行数不足时通知宿主。宿主应展示缺少的行数，用户明确同意后再调用 confirm()。
   * 它只补空行并刷新预览，填值仍需另行确认。预览关闭或替换时 signal 会中止。
   */
  onRowsMissing?: (request: {
    readonly count: number;
    readonly signal: AbortSignal;
    readonly confirm: () => Promise<void>;
  }) => void | Promise<void>;
  /** 检测表格的最少数据行，默认 2 */
  minDataRows?: number;
}

export interface TableModeInfo {
  /** 列名（来源于粘贴文本的首行） */
  headers: string[];
  /** 数据行数 */
  dataRowCount: number;
  /** 当前页面上 `[data-ai-fillable-row]` 行数（开 dialog 时快照） */
  formRowCount: number;
  /** 预览中因页面行数不够而暂未匹配的数据行数 */
  truncatedRows: number;
}

export type FormFillTriggerFailure = 'empty' | 'clipboard-denied' | 'no-pairs';

export interface UseFormAutoFillReturn {
  /** 预览对话框是否打开 */
  dialogOpen: Ref<boolean>;
  /** 当前模式：`pair`（单条键值对）或 `table`（多行表格批量） */
  mode: Ref<'pair' | 'table'>;
  /** 表格模式的元信息（mode === 'table' 时非 null） */
  tableInfo: Ref<TableModeInfo | null>;
  /** 当前所有匹配结果（顺序 = 用户粘贴/输入顺序；表格模式下是行 × 列扁平展开） */
  matches: Ref<MatchResult[]>;
  /** 没有匹配到字段的 pair（field === null） */
  unmatched: ComputedRef<ParsedPair[]>;
  /** 可供「手动指认字段」用的全部已扫到字段（包含未被匹配的） */
  availableFields: Ref<FormField[]>;
  /** 用户在预览里实际勾选要填的 match index */
  selectedIndices: Ref<Set<number>>;
  previewAliases: Ref<Record<string, string[]>>;
  /** 最近一次填入的所有 FillRecord，供 `undoLastFill` 使用 */
  lastFillRecords: Ref<FillRecord[]>;
  /** 填完后的轻量 toast 是否显示（15s 内可撤销） */
  toastVisible: Ref<boolean>;
  /** toast 上展示的总结字符串（{filled}/{failed}） */
  toastSummary: Ref<{ filled: number; failed: number } | null>;
  /** 当 unmatched 数量 ≥ 1 且全部匹配都低于 minConfidence 时为 true，便于 UI 提示 “可调 LLM” */
  llmFallbackHinted: Ref<boolean>;
  llmLoading: Ref<boolean>;
  llmError: Ref<string>;
  matchWithLlm: () => Promise<void>;
  /** 最近一次 triggerFromText 失败原因，便于 UI 给用户明确反馈 */
  lastTriggerFailure: Ref<FormFillTriggerFailure | null>;
  /** 粘贴检测入口：返回 true 表示已发起建议（autoDetectPaste 关闭则永远 false） */
  inspectPasteText: (text: string) => boolean;
  /** 斜杠命令入口：用 text 直接尝试匹配并打开对话框；空 text 时尝试读 navigator.clipboard */
  triggerFromText: (text: string) => Promise<boolean>;
  /** 关闭预览对话框，清空当前匹配状态 */
  closeDialog: () => void;
  /** 切换某条 match 的勾选 */
  toggleSelection: (idx: number) => void;
  setAllSelections: (checked: boolean) => void;
  /** 手动把某条 pair 重新指认到另一个字段（fieldId 为 null 取消指认） */
  overrideMatch: (pairIdx: number, fieldId: string | null) => void;
  /** Correct a typed value in the preview. A correction always requires a fresh selection. */
  editValue: (pairIdx: number, value: string) => void;
  /** 确认填入。同步返回受理数和失败数，异步选项的最终结果见 toastSummary。 */
  confirmFill: () => { filled: number; failed: number };
  /** 撤销最近一次填入 */
  undoLastFill: () => void;
  /** 隐藏 toast（手动关闭） */
  dismissToast: () => void;
}

export interface UseFormAutoFillDeps {
  /** A login change invalidates previews, deferred operations and undo ownership. */
  scope?: () => unknown;
  /** Revoking permission invalidates the current preview and any queued clicks. */
  enabled?: ComputedRef<boolean>;
  /** 选项配置；可为 ref/computed 以响应宿主配置热更新 */
  options: ComputedRef<FormAutoFillOptions> | Ref<FormAutoFillOptions>;
  requestLlm?: FormMatchRequest;
}

const TOAST_AUTO_DISMISS_MS = 15_000;

function matchesPreview(field: FormField, current?: FormField, checkValue = true): boolean {
  return (
    !!current &&
    current.type === field.type &&
    (!checkValue || canStillFill(field)) &&
    current.els.length === field.els.length &&
    current.els.every((el, i) => el === field.els[i]) &&
    current.labels.length === field.labels.length &&
    current.labels.every((label, i) => label === field.labels[i]) &&
    current.options.length === field.options.length &&
    current.options.every(
      (o, i) =>
        o.value === field.options[i].value &&
        o.label === field.options[i].label &&
        o.disabled === field.options[i].disabled,
    )
  );
}

// eslint-disable-next-line max-lines-per-function
export function useFormAutoFill(deps: UseFormAutoFillDeps): UseFormAutoFillReturn {
  const dialogOpen = ref(false);
  const previewAliases = ref<Record<string, string[]>>({});
  function snapshotAliases() {
    const entries = Object.entries(resolveOptions().optionAliases ?? {});
    previewAliases.value = Object.fromEntries(
      entries
        .filter(([, values]) => Array.isArray(values))
        .map(([key, values]) => [key, [...values]]),
    );
  }
  function selectable(match: MatchResult | undefined): boolean {
    return (
      !!match?.field &&
      !prepareTypedValue(match.field, match.pair.value, previewAliases.value)?.issue
    );
  }
  function sameChoices(field: FormField, raw: string, aliases: Record<string, string[]>) {
    if (!isChoice(field)) return true;
    const original = prepareChoices(field, raw, aliases);
    const now = prepareChoices(field, raw, resolveOptions().optionAliases);
    return (
      !original.issue &&
      !now.issue &&
      original.selectedIndices.length === now.selectedIndices.length &&
      original.selectedIndices.every((idx, i) => now.selectedIndices[i] === idx)
    );
  }
  const mode = ref<'pair' | 'table'>('pair');
  const tableInfo = ref<TableModeInfo | null>(null);
  const matches = ref<MatchResult[]>([]);
  const availableFields = ref<FormField[]>([]);
  let previewRows: FormRow[] = [];
  let previewTargets = new Map<HTMLElement, () => boolean>();
  let latestConfirmation = 0;
  let rowRequest: AbortController | null = null;
  let addingRows = false;
  function cancelRows() {
    const pending = rowRequest;
    if (!pending) return;
    rowRequest = null;
    // AbortSignal 的监听器同步执行，不能在撤销或刷新预览时重入填入操作。
    addingRows = true;
    try {
      pending.abort();
    } finally {
      addingRows = false;
    }
  }
  const selectedIndices = ref(new Set<number>());
  const lastFillRecords = ref<FillRecord[]>([]);
  let undoScope: { root?: HTMLElement; rows: FormRow[] | null; expires: number } | null = null;
  const toastVisible = ref(false);
  const toastSummary = ref<{ filled: number; failed: number } | null>(null);
  const llmFallbackHinted = ref(false);
  const llmLoading = ref(false);
  const llmError = ref('');
  let llmController: AbortController | null = null;
  let revision = 0;
  let disposed = false;
  let permissionRevision = 0;
  const enabled = () => !disposed && deps.enabled?.value !== false;
  function cancelLlm() {
    revision += 1;
    llmController?.abort();
    llmController = null;
    llmLoading.value = false;
    llmError.value = '';
  }
  const lastTriggerFailure = ref<FormFillTriggerFailure | null>(null);
  let toastTimer: ReturnType<typeof setTimeout> | null = null;
  function revoke() {
    permissionRevision++;
    latestConfirmation++;
    closeDialog();
    dismissToast();
  }
  if (deps.scope) watch(deps.scope, revoke, { flush: 'sync' });
  if (deps.enabled)
    watch(
      deps.enabled,
      (active) => {
        if (!active) revoke();
      },
      { flush: 'sync' },
    );
  if (getCurrentScope())
    onScopeDispose(() => {
      disposed = true;
      revoke();
    });

  const unmatched = computed<ParsedPair[]>(() =>
    matches.value.filter((m) => !m.field).map((m) => m.pair),
  );

  function resolveOptions(): FormAutoFillOptions {
    const v = deps.options.value;
    return v ?? {};
  }

  function buildScannerOptions(): ScanFormFieldsOptions | null {
    const o = resolveOptions();
    const out: ScanFormFieldsOptions = {};
    if (o.target && typeof document !== 'undefined') {
      try {
        const root = document.querySelector(o.target);
        if (!(root instanceof HTMLElement)) return null;
        out.root = root;
      } catch {
        return null;
      }
    }
    if (o.excludeSelectors?.length) out.excludeSelectors = [...o.excludeSelectors];
    return out;
  }

  function buildMatcherOptions(): MatcherOptions {
    const o = resolveOptions();
    return {
      minConfidence: o.minConfidence,
      synonyms: o.synonyms,
      disableBuiltinSynonyms: o.disableBuiltinSynonyms,
    };
  }

  function tableModeEnabled(): TableModeOptions | null {
    const o = resolveOptions();
    if (!o.tableMode) return null;
    return o.tableMode === true ? {} : o.tableMode;
  }

  function scanRows(tm: TableModeOptions): FormRow[] {
    const opts = buildScannerOptions();
    return opts ? scanFormRows({ ...opts, rowSelector: tm.rowSelector }) : [];
  }

  function scanPairs(): FormField[] {
    const opts = buildScannerOptions();
    return opts ? scanFormFields(opts) : [];
  }

  function captureTargets(fields: FormField[], rows?: FormRow[]): void {
    const targets = new Map<HTMLElement, () => boolean>();
    const permission = permissionRevision;
    const { target } = resolveOptions();
    const scope = buildScannerOptions();
    const rowSelector = rows ? tableModeEnabled()?.rowSelector : undefined;
    const bind = (field: FormField, row?: FormRow) => {
      const allowed = () => {
        const current = resolveOptions();
        if (!enabled() || permission !== permissionRevision || !scope || current.target !== target)
          return false;
        if (scope.root && target && document.querySelector(target) !== scope.root) return false;
        if (row && (!current.tableMode || tableModeEnabled()?.rowSelector !== rowSelector))
          return false;
        try {
          return field.els.every(
            (el) =>
              inFillableScope(el, scope.root) &&
              (!row || (row.el.contains(el) && inFillableScope(el, row.el))) &&
              (!rowSelector || el.closest(rowSelector) === row?.el) &&
              !el.closest('.ai-assistant-wrapper, [data-ai-assistant-auto-mount]') &&
              !current.excludeSelectors?.some((selector) => !!selector && el.closest(selector)),
          );
        } catch {
          return false;
        }
      };
      targets.set(field.el, captureFieldTarget(field, allowed));
    };
    if (rows) for (const row of rows) for (const field of row.fields) bind(field, row);
    else for (const field of fields) bind(field);
    previewTargets = targets;
  }

  function rescanPreview(rows: FormRow[] | null): FormField[] {
    if (!rows) return scanPairs();
    const tm = tableModeEnabled();
    if (!tm) return [];
    return scanRows(tm).flatMap((row, i) => {
      const preview = rows[i];
      if (preview?.el !== row.el || preview.rowId !== row.rowId) return [];
      const members = new Set(preview.fields.map((field) => field.el));
      return row.fields.filter((field) => members.has(field.el));
    });
  }

  function tryOpenAsTable(text: string): boolean {
    const tm = tableModeEnabled();
    if (!tm) return false;
    const table = parseFormDataAsTable(text, { minDataRows: tm.minDataRows });
    if (!table) return false;
    const rows = scanRows(tm);
    if (rows.length === 0 && !tm.onAddRow) return false;
    cancelRows();
    renderTable(table, rows);
    if (rows.length < table.rows.length) requestRows(table, tm);
    return true;
  }

  function inspectPasteText(text: string): boolean {
    if (!enabled()) return false;
    const o = resolveOptions();
    if (o.autoDetectPaste === false) return false;
    if (!text || typeof text !== 'string') return false;

    // 先试表格，命中就走表格模式
    if (tryOpenAsTable(text)) return true;

    const minPairs = Math.max(1, o.autoDetectMinPairs ?? 2);
    const parsed = parseFormData(text);
    if (parsed.length < minPairs) return false;
    openWithPairs(parsed);
    return true;
  }

  async function triggerFromText(text: string): Promise<boolean> {
    if (!enabled()) return false;
    const startedRevision = revision;
    lastTriggerFailure.value = null;
    let source = text?.trim() ?? '';
    let clipboardDenied = false;
    if (!source && typeof navigator !== 'undefined') {
      if (typeof navigator.clipboard?.readText === 'function') {
        try {
          const clip = await navigator.clipboard.readText();
          if (clip) source = clip.trim();
        } catch {
          clipboardDenied = true;
        }
      } else if (typeof window !== 'undefined' && window.isSecureContext === false) {
        clipboardDenied = true;
      }
    }
    if (startedRevision !== revision || !enabled()) return false;
    if (!source) {
      lastTriggerFailure.value = clipboardDenied ? 'clipboard-denied' : 'empty';
      return false;
    }
    if (tryOpenAsTable(source)) return true;
    const parsed = parseFormData(source);
    if (parsed.length === 0) {
      lastTriggerFailure.value = 'no-pairs';
      return false;
    }
    openWithPairs(parsed);
    return true;
  }

  function openWithPairs(pairs: ParsedPair[]): void {
    cancelRows();
    cancelLlm();
    snapshotAliases();
    previewRows = [];
    const fields = scanPairs();
    captureTargets(fields);
    availableFields.value = fields;
    const ms = matchFields(pairs, fields, buildMatcherOptions());
    matches.value = ms;
    selectedIndices.value = computeDefaultSelections(ms);
    llmFallbackHinted.value = computeLlmHint(ms);
    mode.value = 'pair';
    tableInfo.value = null;
    dialogOpen.value = true;
  }

  function requestRows(table: ParsedTable, tm: TableModeOptions): void {
    const { onRowsMissing, onAddRow, rowSelector } = tm;
    const scope = buildScannerOptions();
    if (!scope || !onRowsMissing || !onAddRow) return;
    const controller = new AbortController();
    rowRequest = controller;
    const { signal } = controller;
    const count = table.rows.length - previewRows.length;
    const current = () => {
      const options = buildScannerOptions();
      return (
        rowRequest === controller &&
        dialogOpen.value &&
        tableModeEnabled() === tm &&
        tm.onAddRow === onAddRow &&
        tm.onRowsMissing === onRowsMissing &&
        tm.rowSelector === rowSelector &&
        !!options &&
        options.root === scope.root
      );
    };

    const confirm = async (): Promise<void> => {
      if (addingRows || signal.aborted) return;
      if (!current()) return cancelRows();
      addingRows = true;
      cancelLlm();
      try {
        let rows = scanRows(tm);
        // 补行请求只绑定本次预览的容器和行序。失效或没有增长时不重试。
        if (rows.length !== previewRows.length || !samePrefix(previewRows, rows)) return;
        for (let i = 0; i < count && current(); i++) {
          try {
            await onAddRow.call(tm);
          } catch {
            break;
          }
          if (!current()) return;
          const next = scanRows(tm);
          if (next.length !== rows.length + 1 || !samePrefix(rows, next)) return;
          rows = next;
        }
        if (current() && samePrefix(rows, scanRows(tm))) renderTable(table, rows, true);
      } finally {
        if (rowRequest === controller) cancelRows();
      }
    };
    void nextTick()
      .then(() => {
        if (current()) return onRowsMissing({ count, signal, confirm });
        if (rowRequest === controller) cancelRows();
      })
      .catch(() => {
        if (rowRequest === controller) cancelRows();
      });
  }

  function samePrefix(before: FormRow[], after: FormRow[]): boolean {
    return before.every((row, i) => row.el === after[i]?.el && row.rowId === after[i].rowId);
  }

  function renderTable(table: ParsedTable, rows: FormRow[], refresh = false): void {
    cancelLlm();
    if (!refresh) snapshotAliases();
    const want = table.rows.length;
    const usableRows = rows.slice(0, Math.min(want, rows.length));

    const aggregated: MatchResult[] = [];
    const allFields: FormField[] = [];
    for (let i = 0; i < usableRows.length; i++) {
      const dataRow = table.rows[i]!;
      const formRow = usableRows[i]!;
      allFields.push(...formRow.fields);
      // 关键：用「纯 header（不带 #N 后缀）」做匹配，让 matcher 的同义词字典
      // 正常工作；事后再把 #N 行号附加到 pair.key 上做 UI 展示。
      const pairsForMatch: ParsedPair[] = table.headers.map((h, col) => ({
        key: h,
        value: dataRow[col] ?? '',
        raw: `${formRow.rowId}: ${h} = ${dataRow[col] ?? ''}`,
      }));
      const ms = matchFields(pairsForMatch, formRow.fields, buildMatcherOptions());
      const suffix = usableRows.length === 1 ? '' : ` #${i + 1}`;
      for (const m of ms) {
        m.candidateFieldIds = formRow.fields.map((f) => f.id);
        aggregated.push(suffix ? { ...m, pair: { ...m.pair, key: `${m.pair.key}${suffix}` } } : m);
      }
    }
    const selected = computeDefaultSelections(aggregated);
    if (refresh) {
      // 已有行保留手动纠错和拒选。控件被替换或值改变时，要求重新勾选。
      matches.value.forEach((old, idx) => {
        const row = Math.floor(idx / table.headers.length);
        const next = aggregated[idx];
        if (!next) return;
        selected.delete(idx);
        const field = usableRows[row].fields.find((f) => f.el === old.field?.el);
        if (!old.field || (field && matchesPreview(old.field, field))) {
          aggregated[idx] = {
            ...old,
            field: field ?? null,
            pair: { ...next.pair, value: old.pair.value },
            candidateFieldIds: next.candidateFieldIds,
          };
          if (field && selectedIndices.value.has(idx) && selectable(aggregated[idx]))
            selected.add(idx);
        }
      });
    }
    previewRows = usableRows;
    captureTargets(allFields, usableRows);
    availableFields.value = allFields;
    matches.value = aggregated;
    selectedIndices.value = selected;
    llmFallbackHinted.value = computeLlmHint(aggregated);
    mode.value = 'table';
    tableInfo.value = {
      headers: table.headers,
      dataRowCount: want,
      formRowCount: rows.length,
      truncatedRows: Math.max(0, want - rows.length),
    };
    dialogOpen.value = true;
  }

  function computeDefaultSelections(ms: MatchResult[]): Set<number> {
    const o = resolveOptions();
    const defaultPick = o.defaultPickConfidence ?? 50;
    const out = new Set<number>();
    ms.forEach((m, idx) => {
      if (!m.field || !selectable(m)) return;
      if (m.confidence < defaultPick) return;
      // 决策 4-C：仅当字段为空时默认勾选
      if (m.field.currentValue || m.field.type === 'password') return;
      out.add(idx);
    });
    return out;
  }

  function computeLlmHint(ms: MatchResult[]): boolean {
    const o = resolveOptions();
    if (!o.allowLlmFallback) return false;
    if (ms.length === 0) return false;
    const unmatchedCount = ms.filter(
      (m) => !m.manualOnly && (!m.field || m.confidence < (o.defaultPickConfidence ?? 50)),
    ).length;
    if (unmatchedCount === 0) return false;
    return true;
  }

  function closeDialog(): void {
    dialogOpen.value = false;
    previewAliases.value = {};
    cancelRows();
    cancelLlm();
    previewRows = [];
    availableFields.value = [];
    previewTargets = new Map();
    matches.value = [];
    selectedIndices.value = new Set();
    llmFallbackHinted.value = false;
    mode.value = 'pair';
    tableInfo.value = null;
  }

  function toggleSelection(idx: number): void {
    const set = new Set(selectedIndices.value);
    if (set.has(idx)) set.delete(idx);
    else if (selectable(matches.value[idx])) set.add(idx);
    selectedIndices.value = set;
  }

  function setAllSelections(checked: boolean): void {
    if (!checked) {
      selectedIndices.value = new Set();
      return;
    }
    const set = new Set<number>();
    matches.value.forEach((m, idx) => {
      if (m.field?.type === 'password' && !selectedIndices.value.has(idx)) return;
      if (selectable(m)) set.add(idx);
    });
    selectedIndices.value = set;
  }

  function editValue(pairIdx: number, value: string) {
    const match = matches.value[pairIdx];
    if (
      !dialogOpen.value ||
      !match ||
      llmLoading.value ||
      !prepareTypedValue(match.field, match.pair.value, previewAliases.value)
    )
      return;
    match.pair = { ...match.pair, value };
    selectedIndices.value.delete(pairIdx);
  }

  function overrideMatch(pairIdx: number, fieldId: string | null): void {
    cancelLlm();
    const next = [...matches.value];
    const cur = next[pairIdx];
    if (!cur) return;
    if (fieldId === null) {
      next[pairIdx] = { ...cur, field: null, confidence: 0, strategy: 'none', matchedLabel: null };
    } else {
      const field = availableFields.value.find((f) => f.id === fieldId);
      if (!field) return;
      if (cur.candidateFieldIds && !cur.candidateFieldIds.includes(fieldId)) return;
      next[pairIdx] = {
        ...cur,
        field,
        confidence: 100,
        strategy: 'exact',
        matchedLabel: field.labels[0] ?? null,
      };
      // 同一字段不允许两次指认；把别处用同一字段的清掉
      next.forEach((m, i) => {
        if (i !== pairIdx && m.field?.id === field.id) {
          next[i] = { ...m, field: null, confidence: 0, strategy: 'none', matchedLabel: null };
        }
      });
    }
    matches.value = next;
    selectedIndices.value = new Set(
      [...selectedIndices.value].filter((idx) => idx !== pairIdx && selectable(next[idx])),
    );
    llmFallbackHinted.value = computeLlmHint(next);
  }

  function checkMatchScope(): boolean {
    const rows = mode.value === 'table' ? previewRows : null;
    const live = new Map(rescanPreview(rows).map((field) => [field.el, field]));
    if (
      !resolveOptions().allowLlmFallback ||
      !availableFields.value.every(
        (field) => previewTargets.get(field.el)?.() && matchesPreview(field, live.get(field.el)),
      )
    ) {
      llmError.value = '表单或匹配权限已变更，请重新打开预览';
      llmFallbackHinted.value = false;
      return false;
    }
    return true;
  }

  async function matchWithLlm(): Promise<void> {
    if (addingRows || !dialogOpen.value || llmLoading.value || !resolveOptions().allowLlmFallback)
      return;
    llmError.value = '';
    if (!deps.requestLlm) {
      llmError.value = '未配置模型连接，请先在设置中配置';
      return;
    }
    const controller = new AbortController();
    llmController = controller;
    const startedRevision = revision;
    llmLoading.value = true;
    try {
      if (!checkMatchScope()) return;
      const request = buildLlmMatchPrompt(
        matches.value,
        availableFields.value,
        resolveOptions().defaultPickConfidence ?? 50,
      );
      if (!request.pairs.some((pair) => pair.fieldIds.length)) return;
      const raw = await deps.requestLlm(request.prompt, controller.signal);
      if (controller.signal.aborted || startedRevision !== revision || !dialogOpen.value) return;
      if (!checkMatchScope()) return;
      const next = applyLlmMatches(raw, matches.value, request);
      const selected = new Set(selectedIndices.value);
      next.forEach((m, index) => {
        const previous = matches.value[index];
        if (m.field?.el !== previous?.field?.el) {
          selected.delete(index);
          if (!previous?.field && m.strategy === 'llm' && !m.field?.currentValue && selectable(m))
            selected.add(index);
        }
        if (!selectable(m)) selected.delete(index);
      });
      matches.value = next;
      selectedIndices.value = selected;
      llmFallbackHinted.value = computeLlmHint(next);
    } catch (error) {
      if (controller.signal.aborted || startedRevision !== revision) return;
      llmError.value = error instanceof Error ? error.message : String(error);
    } finally {
      if (llmController === controller) {
        llmController = null;
        llmLoading.value = false;
      }
    }
  }

  function confirmFill(): { filled: number; failed: number } {
    if (!dialogOpen.value || llmLoading.value || addingRows) return { filled: 0, failed: 0 };
    const confirmation = ++latestConfirmation;
    const targets = previewTargets;
    const aliases = previewAliases.value;
    const selected = Array.from(selectedIndices.value, (idx) => matches.value[idx]);
    const rows = mode.value === 'table' ? previewRows : null;
    const root = buildScannerOptions()?.root;
    const current = new Map(rescanPreview(rows).map((field) => [field.el, field]));
    // 先消费本次确认，避免宿主在 input/change 回调中重入或替换待写入的预览。
    closeDialog();
    const confirmedRevision = revision;
    const records: FillRecord[] = [];
    let stale = 0;
    const fillOpts = { optionAliases: aliases };
    for (const m of selected) {
      if (!m?.field) continue;
      const target = targets.get(m.field.el);
      if (
        !target ||
        revision !== confirmedRevision ||
        !sameChoices(m.field, m.pair.value, aliases) ||
        !matchesPreview(m.field, current.get(m.field.el))
      ) {
        stale++;
        continue;
      }
      const record = fillGuardedField(m.field, m.pair.value, fillOpts, target);
      records.push(record);
    }
    const filled = records.filter((r) => r.success).length;
    const failed = records.length - filled + stale;
    if (confirmation !== latestConfirmation) return { filled, failed };
    const previous = undoScope;
    const previousRecords = lastFillRecords.value;
    const scope = { root, rows, expires: Date.now() + TOAST_AUTO_DISMISS_MS };
    undoScope = scope;
    lastFillRecords.value = records.filter((r) => r.success);
    if (toastTimer) clearTimeout(toastTimer);
    toastVisible.value = false;
    toastSummary.value = null;
    function report(completed: FillRecord[]) {
      // Never replace a newer confirmation or revive a toast after undo/unmount.
      if (undoScope !== scope || latestConfirmation !== confirmation) return;
      const keepPrevious =
        !completed.length &&
        previous &&
        previous.root === root &&
        previous.expires > Date.now() &&
        previousRecords.length > 0;
      undoScope = keepPrevious ? previous : completed.length ? scope : null;
      lastFillRecords.value = keepPrevious ? previousRecords : completed;
      if (!filled && !failed && !keepPrevious) return;
      toastSummary.value = { filled: completed.length, failed: failed + filled - completed.length };
      toastVisible.value = true;
      toastTimer = setTimeout(dismissToast, (undoScope ?? scope).expires - Date.now());
      for (const record of completed) highlightFilledField(record.field);
    }
    if (records.some((record) => record.settled)) {
      void Promise.all(records.map((record) => record.success && (record.settled ?? true))).then(
        (results) => report(records.filter((_, index) => results[index])),
      );
    } else report(records.filter((record) => record.success));
    return { filled, failed };
  }

  function undoLastFill(): void {
    const scope = undoScope;
    if (!scope || scope.expires <= Date.now()) return;
    const records = lastFillRecords.value;
    const undoRevision = revision;
    // 先消费旧的撤销记录。宿主可能在 input/change 回调里开启并确认下一批。
    undoScope = null;
    lastFillRecords.value = [];
    clearFillHighlights();
    dismissToast();
    const { root } = scope;
    if (buildScannerOptions()?.root !== root) return;
    const current = new Map(rescanPreview(scope.rows).map((field) => [field.el, field]));
    for (const record of records) {
      if (revision !== undoRevision) break;
      const { field } = record;
      if (root && !field.els.every((el) => root.contains(el))) continue;
      // undoFills 依据本次记录验证最终值或尚在逐项执行的复选框组。
      if (matchesPreview(field, current.get(field.el), false)) undoFills([record]);
    }
  }

  function dismissToast(): void {
    undoScope = null;
    lastFillRecords.value = [];
    toastVisible.value = false;
    toastSummary.value = null;
    if (toastTimer) {
      clearTimeout(toastTimer);
      toastTimer = null;
    }
  }

  return {
    dialogOpen,
    previewAliases,
    mode,
    tableInfo,
    matches,
    unmatched,
    availableFields,
    selectedIndices,
    lastFillRecords,
    toastVisible,
    toastSummary,
    llmFallbackHinted,
    llmLoading,
    llmError,
    matchWithLlm,
    lastTriggerFailure,
    inspectPasteText,
    triggerFromText,
    closeDialog,
    toggleSelection,
    setAllSelections,
    overrideMatch,
    editValue,
    confirmFill,
    undoLastFill,
    dismissToast,
  };
}
