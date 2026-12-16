/**
 * Form Auto-Fill / Filler
 * -----------------------
 * 把匹配结果真正写到页面表单字段里。难点全在「让框架（Vue/React/...）能感知
 * 到这次写入」。直接 `el.value = x` 在 Vue 的 v-model 上会失效，因为 v-model
 * 是双向绑定到 reactive state 的；同样 React 会忽略不经它的状态变更。
 *
 * 解决：通过原型链上的 `value` setter （HTMLInputElement / HTMLTextAreaElement /
 * HTMLSelectElement 各自的原型 setter）直接调用 native setter，再手动派发
 * `input` 和 `change` 事件冒泡。Vue v-model 监听 `input`、React 通过
 * `valueTracker` hack 监听这个 setter，都能跟上。
 *
 * radio / checkbox 使用原生 click，复选组逐个等待宿主更新后再核对。
 *
 * 所有 fill 都先快照 oldValue，方便整批 undo。
 */

import { canStillFill, captureFieldMeaning, readSelection, type FormField } from './scanner';
import { isChoice, prepareChoices, type ChoicePlan } from './choiceValue';
import { prepareTypedValue } from './typedValue';

export interface FillOptions {
  /**
   * 用户自定义 option alias 字典：`{ 标准值: ['别名1', '别名2'] }`。
   * 与内置字典合并；当 host 想让 `<option value="gz">广州</option>` 也接受
   * `'guang-zhou'`、`'canton'`、本地土名等时使用。
   */
  optionAliases?: Record<string, string[]>;
}

export interface FillRecord {
  /** Final result after the host has processed native events. */
  settled?: Promise<boolean>;
  field: FormField;
  oldValue: string;
  newValue: string;
  /** false 时表示尝试过但未能写入（如 select 找不到匹配 option） */
  success: boolean;
  /** 命中的 option（select / radio / checkbox）用于 UI 提示 */
  matchedOption?: { value: string; label: string };
}

const nativeInputValueSetter = getNativeSetter('HTMLInputElement');
const nativeTextareaValueSetter = getNativeSetter('HTMLTextAreaElement');

function getNativeSetter(ctorName: string): ((this: HTMLElement, v: string) => void) | null {
  if (typeof window === 'undefined') return null;
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  const ctor = (window as any)[ctorName];
  if (!ctor) return null;
  const desc = Object.getOwnPropertyDescriptor(ctor.prototype, 'value');
  return (desc?.set as ((this: HTMLElement, v: string) => void) | undefined) ?? null;
}

// Capture the path to each member once. A wrapper can migrate between rows without
// changing the input's direct parent. No full-table scan is needed before a click.
type TargetCheck = (restoring?: HTMLInputElement) => boolean;
export function captureFieldTarget(field: FormField, allowed = () => true): TargetCheck {
  const primary = field.el;
  const members = [...field.els];
  const groupMatches = captureCheckboxGroup(field);
  const bindings = members.map((el, index) => {
    const input = el as HTMLInputElement;
    const { parentElement, name, id, type, form } = input;
    const sameMeaning = captureFieldMeaning(el);
    const row = el.closest('[data-ai-fillable-row]');
    const key = row?.getAttribute('data-ai-fillable-row');
    const scope = el.closest('[data-ai-fillable]');
    const value = type === 'radio' || type === 'checkbox' ? input.value : undefined;
    return (restoring?: HTMLInputElement) =>
      field.els[index] === el &&
      el.isConnected &&
      el.parentElement === parentElement &&
      input.form === form &&
      input.name === name &&
      input.id === id &&
      input.type === type &&
      (value === undefined || input.value === value) &&
      (!el.matches(':disabled') || (!!restoring && restoring !== el)) &&
      !el.matches('[readonly]') &&
      !el.closest('[data-ai-fill-ignore]') &&
      el.closest('[data-ai-fillable-row]') === row &&
      row?.getAttribute('data-ai-fillable-row') === key &&
      el.closest('[data-ai-fillable]') === scope &&
      sameMeaning();
  });
  return (restoring) =>
    field.el === primary &&
    field.els.length === members.length &&
    allowed() &&
    groupMatches() &&
    bindings.every((matches) => matches(restoring)) &&
    radioGroupIsScoped(field);
}

function captureCheckboxGroup(field: FormField) {
  const input = field.el as HTMLInputElement;
  if (field.type !== 'checkbox' || !input.name) return () => true;
  const row = input.closest('[data-ai-fillable-row]');
  const scope = input.closest('[data-ai-fillable]');
  const peers = () =>
    Array.from(input.ownerDocument.getElementsByName(input.name)).filter(
      (el) =>
        el instanceof HTMLInputElement &&
        el.type === 'checkbox' &&
        el.form === input.form &&
        el.closest('[data-ai-fillable-row]') === row &&
        el.closest('[data-ai-fillable]') === scope,
    );
  const original = peers();
  return () => {
    const now = peers();
    return now.length === original.length && now.every((member, i) => member === original[i]);
  };
}

// Setting a radio clears every same-name option under the same form owner, even
// when another option belongs to an excluded row. Refuse that implicit write.
function radioGroupIsScoped(field: FormField): boolean {
  if (field.type !== 'radio') return true;
  const input = field.el as HTMLInputElement;
  if (!input.name) return true;
  for (const el of input.ownerDocument.getElementsByName(input.name)) {
    if (
      el instanceof HTMLInputElement &&
      el.type === 'radio' &&
      el.form === input.form &&
      !field.els.includes(el)
    )
      return false;
  }
  return true;
}

// DOM values can repeat (A, B, A). Only a record from the latest write may undo it.
const latest = new WeakMap<HTMLElement, symbol>();
const owner = Symbol('fill owner');
function beginWrite(field: FormField, target: TargetCheck, expected?: number[]) {
  const token = Symbol();
  const members = [...field.els];
  const before = expected ? readSelection(field.el, members) : undefined;
  for (const el of members) latest.set(el, token);
  const current: TargetCheck = (restoring) =>
    members.every((el) => latest.get(el) === token) && target(restoring);
  return Object.freeze({ current, target, before, expected });
}
type OwnedRecord = FillRecord & { [owner]?: ReturnType<typeof beginWrite> };

/**
 * 真正写一个字段。返回的 FillRecord 既是 undo 记录，也是 UI 反馈来源。
 *
 * `newValue` 的语义：
 *   - text/textarea/number/date/...：字符串直接写
 *   - select：只接受唯一匹配的值、标签或别名。多选时所有项都须命中。
 *   - radio：同 select
 *   - checkbox：value 用 `,` `;` 分割成多值；命中则勾上，其余取消
 */
export function fillField(field: FormField, newValue: string, opts: FillOptions = {}): FillRecord {
  return fillGuardedField(field, newValue, opts, captureFieldTarget(field));
}

export function fillGuardedField(
  field: FormField,
  newValue: string,
  opts: FillOptions,
  target: TargetCheck,
): FillRecord {
  const oldValue = field.currentValue;
  if (!target()) return { field, newValue, oldValue, success: false };
  const choice = isChoice(field) ? prepareChoices(field, newValue, opts.optionAliases) : null;
  if (
    choice?.issue ||
    (field.selectedIndices && !pendingCheckboxes.has(field.el) && !canStillFill(field))
  )
    return { field, newValue, oldValue, success: false };
  const previous = field.els.map((el) => latest.get(el));
  const write = beginWrite(field, target, choice?.selectedIndices);
  let record: FillRecord;
  if (choice) record = applyChoices(field, choice, oldValue, write.current);
  else record = fillTextLike(field, newValue, oldValue);
  function releaseIfUnchanged() {
    if (
      !write.current() ||
      !canStillFill({ ...field, currentValue: oldValue, selectedIndices: write.before })
    )
      return;
    // A blocked or compensated attempt must not consume the previous undo.
    field.currentValue = oldValue;
    if (write.before) field.selectedIndices = [...write.before];
    field.els.forEach((el, i) => {
      const prior = previous[i];
      if (prior) latest.set(el, prior);
      else latest.delete(el);
    });
  }
  if (record.settled) {
    record.settled = record.settled.then((ok) => {
      if (!ok) releaseIfUnchanged();
      return ok;
    });
  } else if (!record.success) releaseIfUnchanged();
  Object.defineProperty(record, owner, { value: write });
  return record;
}

function fillTextLike(field: FormField, newValue: string, oldValue: string): FillRecord {
  const el = field.el as HTMLInputElement | HTMLTextAreaElement;
  const prepared = prepareTypedValue(field, newValue);
  if (prepared?.issue) return { field, oldValue, newValue, success: false };
  const coerced =
    prepared?.value ?? (field.type === 'tel' ? newValue.replace(/[^\d+\-()\s]/g, '') : newValue);
  const setter =
    el instanceof HTMLTextAreaElement ? nativeTextareaValueSetter : nativeInputValueSetter;
  try {
    if (setter) setter.call(el, coerced);
    else el.value = coerced;
    field.currentValue = coerced;
    dispatch(el, 'input');
    dispatch(el, 'change');
    return { field, oldValue, newValue: coerced, success: true };
  } catch {
    return { field, oldValue, newValue: coerced, success: false };
  }
}

function setSelected(el: HTMLSelectElement, indices: number[]) {
  if (!el.multiple) {
    el.selectedIndex = indices[0] ?? -1;
  } else {
    const selected = new Set(indices);
    Array.from(el.options).forEach((option, index) => {
      if (option.selected !== selected.has(index)) option.selected = selected.has(index);
    });
  }
}

function applyChoices(
  field: FormField,
  plan: ChoicePlan,
  oldValue: string,
  current: TargetCheck,
): FillRecord {
  const indices = plan.selectedIndices;
  const newValue = plan.choices.map((choice) => choice.value).join(',');
  field.selectedIndices = [...indices];
  field.currentValue = newValue;
  let settled: Promise<boolean> | undefined;
  if (field.type === 'checkbox') {
    settled = setChecks(field, indices, newValue, current);
  } else if (field.type === 'radio') {
    const input = field.els[indices[0]] as HTMLInputElement;
    // Selecting this member clears its peers atomically. Never click a second
    // member after a host change handler has edited the group.
    if (!input.checked) {
      try {
        input.click();
      } catch {
        return { field, oldValue, newValue, success: false };
      }
    }
  } else {
    const select = field.el as HTMLSelectElement;
    setSelected(select, indices);
    dispatch(select, 'input');
    if (current() && canStillFill(field)) dispatch(select, 'change');
  }
  const success =
    current() &&
    ((field.type === 'checkbox' && pendingCheckboxes.has(field.el)) || canStillFill(field));
  return {
    field,
    oldValue,
    newValue,
    success,
    settled:
      settled ??
      (success ? Promise.resolve().then(() => current() && canStillFill(field)) : undefined),
    matchedOption: plan.choices.length === 1 ? plan.choices[0] : undefined,
  };
}

function setChecks(field: FormField, indices: number[], value: string, current: TargetCheck) {
  const selected = new Set(indices);
  const toToggle = (field.els as HTMLInputElement[]).filter(
    (input, index) => input.checked !== selected.has(index),
  );
  return scheduleCheckboxClicks(field, toToggle, value, current);
}

// 同一组可能在最后一次 click 的微任务之前就被撤销或重新填入。
const pendingCheckboxes = new WeakMap<
  HTMLElement,
  { value: string; untouched: () => boolean; firstClick: boolean }
>();

function scheduleCheckboxClicks(
  field: FormField,
  inputs: HTMLInputElement[],
  value: string,
  current: TargetCheck,
): Promise<boolean> | undefined {
  const key = field.el;
  pendingCheckboxes.delete(key);
  if (inputs.length === 0) return;
  const members = field.els as HTMLInputElement[];
  const state = new Map(members.map((el) => [el, el.checked]));
  const untouched = () => members.every((el) => el.checked === state.get(el));
  const pending = {
    value,
    firstClick: true,
    untouched,
    unchanged: () => current() && untouched(),
  };
  pendingCheckboxes.set(key, pending);
  const active = () => pendingCheckboxes.get(key) === pending;
  const changed: HTMLInputElement[] = [];
  function toggle(input: HTMLInputElement) {
    const desired = !input.checked;
    state.set(input, desired);
    try {
      input.click();
    } catch {
      /* A host may explicitly block a click. */
    }
    if (input.checked === desired) return true;
    state.set(input, !desired);
    return false;
  }
  async function run() {
    try {
      for (const input of inputs) {
        if (!active() || !pending.unchanged() || !toggle(input)) break;
        changed.push(input);
        // Vue refreshes its array model between native change events. Check
        // the last update too, before reporting the group as filled.
        await Promise.resolve();
        pending.firstClick = false;
      }
      if (changed.length === inputs.length && active() && pending.unchanged()) return true;
      // Compensate only our own toggles. A later input may now be disabled,
      // but no edit, owner change or newly restricted scope may be overwritten.
      for (const input of changed.reverse()) {
        if (!active() || !untouched() || !current(input) || !toggle(input)) break;
        await Promise.resolve();
      }
      return false;
    } finally {
      if (active()) pendingCheckboxes.delete(key);
    }
  }
  return run();
}

function dispatch(el: HTMLElement, type: string): void {
  try {
    el.dispatchEvent(new Event(type, { bubbles: true }));
  } catch {
    // older runtimes may not support Event() ctor
    const e = document.createEvent('Event');
    e.initEvent(type, true, false);
    el.dispatchEvent(e);
  }
}

/**
 * 批量撤销：只还原仍可写且仍与本次填入值相同的字段。后续填入可能复用 field。
 * 注意 `field.currentValue` 也会同步还原，方便重新 fill。
 */
export function undoFills(records: FillRecord[]): void {
  for (const r of records) {
    if (!r.success) continue;
    const write = (r as OwnedRecord)[owner];
    if (!write?.current()) continue;
    const pending = pendingCheckboxes.get(r.field.el);
    if (pending) {
      if (pending.value !== r.newValue) continue;
      pendingCheckboxes.delete(r.field.el);
      if (!pending.untouched()) continue;
    } else if (
      !canStillFill({ ...r.field, currentValue: r.newValue, selectedIndices: write.expected })
    )
      continue;
    const undo = beginWrite(r.field, write.target);
    if (write.before) {
      const indices = write.before;
      if (pending?.firstClick) {
        // The first click may have updated Vue's model but not its DOM binding.
        void Promise.resolve().then(() => {
          if (undo.current() && pending.untouched()) restoreChoices(r, indices, undo.current);
        });
      } else restoreChoices(r, indices, undo.current);
      continue;
    }
    const el = r.field.el as HTMLInputElement | HTMLTextAreaElement;
    const setter =
      el instanceof HTMLTextAreaElement ? nativeTextareaValueSetter : nativeInputValueSetter;
    try {
      if (setter) setter.call(el, r.oldValue);
      else (el as HTMLInputElement).value = r.oldValue;
      r.field.currentValue = r.oldValue;
      dispatch(el, 'input');
      dispatch(el, 'change');
    } catch {
      // best-effort; if restoration fails we still keep the dialog open for retry
    }
  }
}

function restoreChoices(r: FillRecord, indices: number[], current: TargetCheck) {
  const field = r.field;
  field.currentValue = r.oldValue;
  field.selectedIndices = [...indices];
  if (field.type === 'checkbox') {
    setChecks(field, indices, r.oldValue, current);
  } else if (field.type === 'radio') {
    const previous = indices.length ? (field.els[indices[0]] as HTMLInputElement) : null;
    if (previous) {
      if (!previous.checked) {
        try {
          previous.click();
        } catch {
          /* Respect a blocked host interaction. */
        }
      }
      return;
    }
    // Native radios cannot be clicked back to the unselected state.
    const selected = (field.els as HTMLInputElement[]).find((el) => el.checked);
    if (selected) {
      selected.checked = false;
      dispatch(selected, 'input');
      if (current()) dispatch(selected, 'change');
    }
  } else {
    setSelected(field.el as HTMLSelectElement, indices);
    dispatch(field.el, 'input');
    if (current()) dispatch(field.el, 'change');
  }
}

/**
 * 给已经填好的字段加临时高亮，方便用户视觉确认到底改到了哪。复用 domHighlight
 * 的样式但不依赖那边的 selector 解析（这里直接拿到 HTMLElement）。
 */
const FILL_HIGHLIGHT_CLASS = 'ai-form-fill-highlight';
const FILL_HIGHLIGHT_DURATION = 2500;
let activeFillHighlights: Array<{ el: HTMLElement; timer: ReturnType<typeof setTimeout> }> = [];

export function highlightFilledField(field: FormField, duration = FILL_HIGHLIGHT_DURATION): void {
  injectFillHighlightStyles();
  const els = field.els.length > 0 ? field.els : [field.el];
  for (const el of els) {
    el.classList.add(FILL_HIGHLIGHT_CLASS);
    const timer = setTimeout(() => {
      el.classList.remove(FILL_HIGHLIGHT_CLASS);
      activeFillHighlights = activeFillHighlights.filter((h) => h.el !== el);
    }, duration);
    activeFillHighlights.push({ el, timer });
  }
  const first = els[0];
  if (first && typeof first.scrollIntoView === 'function') {
    first.scrollIntoView({ behavior: 'smooth', block: 'center' });
  }
}

export function clearFillHighlights(): void {
  for (const h of activeFillHighlights) {
    h.el.classList.remove(FILL_HIGHLIGHT_CLASS);
    clearTimeout(h.timer);
  }
  activeFillHighlights = [];
}

function injectFillHighlightStyles(): void {
  if (typeof document === 'undefined') return;
  if (document.querySelector('[data-ai-form-fill-styles]')) return;
  const style = document.createElement('style');
  style.setAttribute('data-ai-form-fill-styles', '');
  style.textContent = `
    .${FILL_HIGHLIGHT_CLASS} {
      outline: 2px solid #22c55e !important;
      outline-offset: 2px !important;
      box-shadow: 0 0 0 4px rgba(34, 197, 94, 0.18) !important;
      transition: outline-color 0.3s ease, box-shadow 0.3s ease !important;
      animation: ai-form-fill-pulse 1.2s ease-in-out 1 !important;
    }
    @keyframes ai-form-fill-pulse {
      0% { box-shadow: 0 0 0 0 rgba(34, 197, 94, 0.45); }
      100% { box-shadow: 0 0 0 12px rgba(34, 197, 94, 0); }
    }
  `;
  document.head.appendChild(style);
}
