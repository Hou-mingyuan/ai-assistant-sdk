// @vitest-environment jsdom
import { describe, it, expect, beforeEach, vi } from 'vitest';
import { fillField, undoFills, highlightFilledField, clearFillHighlights } from './filler';
import type { FormField } from './scanner';

function makeField(partial: Partial<FormField> & { el: HTMLElement }): FormField {
  return {
    el: partial.el,
    els: partial.els ?? [partial.el],
    type: partial.type ?? 'text',
    labels: partial.labels ?? ['x'],
    currentValue: partial.currentValue ?? '',
    options: partial.options ?? [],
    id: partial.id ?? 'id',
    visible: partial.visible ?? true,
  };
}

describe('fillField - text input', () => {
  it.each(['11', '-3', '3'])('rejects an out-of-range or off-step number %s', (raw) => {
    const el = document.createElement('input');
    el.type = 'number';
    el.max = '10';
    el.min = '0';
    el.step = '2';
    el.value = '4';
    document.body.appendChild(el);
    const record = fillField(makeField({ el, type: 'number', currentValue: '4' }), raw);
    expect(record.success).toBe(false);
    expect(el.value).toBe('4');
  });
  it.each([
    ['date', '2025-06-01', '2025-02-30'],
    ['date', '2025-06-01', '2024-04-31'],
    ['date', '2025-06-01', '2025年2月29日'],
    ['date', '2025-06-01', '2025-07-01 至 2025-07-04'],
    ['date', '2025-06-01', '昨天到今天'],
    ['datetime-local', '2025-06-01T12:00', '2025-07-01T24:10'],
    ['datetime-local', '2025-06-01T12:00', '2025-07-01T08:00Z'],
    ['time', '12:30', '25:70'],
    ['number', '8', '2人3晚'],
    ['number', '8', '12,34'],
    ['number', '8', '1.5万'],
    ['number', '8', '12%'],
    ['number', '8', '400 到 600 元'],
    ['number', '8', '1e999'],
    ['number', '8', '未确定'],
  ] as const)(
    'rejects unsafe %s conversion of %s to %s without touching the host',
    (type, oldValue, raw) => {
      const el = document.createElement('input');
      el.type = type;
      el.value = oldValue;
      document.body.appendChild(el);
      const fire = vi.fn();
      el.addEventListener('input', fire);
      el.addEventListener('change', fire);
      const field = makeField({ type, el, currentValue: oldValue });
      const result = fillField(field, raw);
      expect([result.success, el.value, field.currentValue, fire.mock.calls.length]).toEqual([
        false,
        oldValue,
        oldValue,
        0,
      ]);
    },
  );
  it.each([
    ['date', '2024年2月29日', '2024-02-29'],
    ['date', '0099/2/3', '0099-02-03'],
    ['time', '9:08', '09:08'],
    ['datetime-local', '2025-07-01 09:52:36', '2025-07-01T09:52:36'],
    ['datetime-local', '2025年7月1日 9:52', '2025-07-01T09:52'],
    ['number', '￥1,234.50', '1234.50'],
    ['number', '-12.50 元', '-12.50'],
    ['number', '2人', '2'],
  ] as const)('prepares and undoes exact %s value from %s', (type, raw, expected) => {
    const el = document.createElement('input');
    el.type = type;
    document.body.appendChild(el);
    const result = fillField(makeField({ type, el }), raw);
    // jsdom appends .000 to datetime-local seconds. Compare the actual native representation.
    const browser = document.createElement('input');
    browser.type = type;
    browser.value = expected;
    expect(browser.value).not.toBe('');
    expect([result.success, result.newValue, el.value]).toEqual([
      true,
      browser.value,
      browser.value,
    ]);
    undoFills([result]);
    expect(el.value).toBe('');
  });
  beforeEach(() => {
    document.body.innerHTML = '';
  });

  it('writes value via native setter and dispatches events', () => {
    const input = document.createElement('input');
    input.type = 'text';
    document.body.appendChild(input);
    const inputEvt = vi.fn();
    const changeEvt = vi.fn();
    input.addEventListener('input', inputEvt);
    input.addEventListener('change', changeEvt);

    const field = makeField({ el: input });
    const r = fillField(field, 'hello');

    expect(input.value).toBe('hello');
    expect(r.success).toBe(true);
    expect(r.oldValue).toBe('');
    expect(r.newValue).toBe('hello');
    expect(inputEvt).toHaveBeenCalled();
    expect(changeEvt).toHaveBeenCalled();
    expect(field.currentValue).toBe('hello');
  });

  it('snapshots old value before write', () => {
    const input = document.createElement('input');
    input.value = 'old';
    document.body.appendChild(input);
    const field = makeField({ el: input, currentValue: 'old' });
    const r = fillField(field, 'new');
    expect(r.oldValue).toBe('old');
    expect(input.value).toBe('new');
  });

  it('strips non-numeric chars for type=number', () => {
    const input = document.createElement('input');
    input.type = 'number';
    document.body.appendChild(input);
    const field = makeField({ el: input, type: 'number' });
    const r = fillField(field, '$1,234.56');
    expect(input.value).toBe('1234.56');
    expect(r.success).toBe(true);
  });

  it('writes textarea via native setter', () => {
    const ta = document.createElement('textarea');
    document.body.appendChild(ta);
    const field = makeField({ el: ta, type: 'textarea' });
    fillField(field, 'multi\nline');
    expect(ta.value).toBe('multi\nline');
  });

  it('coerces date input to YYYY-MM-DD', () => {
    const input = document.createElement('input');
    input.type = 'date';
    document.body.appendChild(input);
    const field = makeField({ el: input, type: 'date' });
    const r = fillField(field, '2024年5月16日');
    expect(r.newValue).toBe('2024-05-16');
    expect(input.value).toBe('2024-05-16');
  });
});

describe('fillField - select', () => {
  beforeEach(() => {
    document.body.innerHTML = '';
  });

  it('matches by option value exactly', () => {
    const sel = document.createElement('select');
    sel.innerHTML = `<option value="bj">Beijing</option><option value="sh">Shanghai</option>`;
    document.body.appendChild(sel);
    const field = makeField({
      el: sel,
      type: 'select',
      options: [
        { value: 'bj', label: 'Beijing' },
        { value: 'sh', label: 'Shanghai' },
      ],
    });
    const r = fillField(field, 'sh');
    expect(sel.value).toBe('sh');
    expect(r.success).toBe(true);
    expect(r.matchedOption?.value).toBe('sh');
  });

  it('matches by visible label text', () => {
    const sel = document.createElement('select');
    sel.innerHTML = `<option value="bj">北京</option><option value="sh">上海</option>`;
    document.body.appendChild(sel);
    const field = makeField({
      el: sel,
      type: 'select',
      options: [
        { value: 'bj', label: '北京' },
        { value: 'sh', label: '上海' },
      ],
    });
    fillField(field, '上海');
    expect(sel.value).toBe('sh');
  });

  it('returns success=false when no option matches', () => {
    const sel = document.createElement('select');
    sel.innerHTML = `<option value="a">A</option>`;
    document.body.appendChild(sel);
    const field = makeField({
      el: sel,
      type: 'select',
      options: [{ value: 'a', label: 'A' }],
    });
    const r = fillField(field, 'zzzz');
    expect(r.success).toBe(false);
  });

  it('does NOT match a placeholder option with empty value', () => {
    // Regression: `'guangzhou'.includes('')` is true; the empty-value
    // placeholder option used to be picked as a containsValue fallback.
    const sel = document.createElement('select');
    sel.innerHTML = `
      <option value="">-- choose --</option>
      <option value="gz">广州</option>
    `;
    document.body.appendChild(sel);
    const field = makeField({
      el: sel,
      type: 'select',
      options: [
        { value: '', label: '-- choose --' },
        { value: 'gz', label: '广州' },
      ],
    });
    const r = fillField(field, 'guangzhou');
    expect(sel.value).toBe('gz');
    expect(r.matchedOption?.value).toBe('gz');
  });

  it('matches by built-in alias (pinyin → 中文 label)', () => {
    const sel = document.createElement('select');
    sel.innerHTML = `<option value="gz">广州</option><option value="sh">上海</option>`;
    document.body.appendChild(sel);
    const field = makeField({
      el: sel,
      type: 'select',
      options: [
        { value: 'gz', label: '广州' },
        { value: 'sh', label: '上海' },
      ],
    });
    const r = fillField(field, 'guangzhou');
    expect(sel.value).toBe('gz');
    expect(r.success).toBe(true);
    expect(r.matchedOption?.value).toBe('gz');
  });

  it('matches by built-in alias (Canton → 广州)', () => {
    const sel = document.createElement('select');
    sel.innerHTML = `<option value="gz">广州</option><option value="bj">北京</option>`;
    document.body.appendChild(sel);
    const field = makeField({
      el: sel,
      type: 'select',
      options: [
        { value: 'gz', label: '广州' },
        { value: 'bj', label: '北京' },
      ],
    });
    fillField(field, 'Canton');
    expect(sel.value).toBe('gz');
  });

  it('honors host-provided optionAliases', () => {
    const sel = document.createElement('select');
    sel.innerHTML = `<option value="admin">管理员</option><option value="user">普通用户</option>`;
    document.body.appendChild(sel);
    const field = makeField({
      el: sel,
      type: 'select',
      options: [
        { value: 'admin', label: '管理员' },
        { value: 'user', label: '普通用户' },
      ],
    });
    fillField(field, 'root', {
      optionAliases: { admin: ['root', 'superuser'] },
    });
    expect(sel.value).toBe('admin');
  });
});

describe('fillField - radio', () => {
  beforeEach(() => {
    document.body.innerHTML = '';
  });

  it('checks the matching radio and unchecks others', () => {
    const wrap = document.createElement('div');
    wrap.innerHTML = `
      <input type="radio" name="g" value="m" />
      <input type="radio" name="g" value="f" />
    `;
    document.body.appendChild(wrap);
    const radios = Array.from(wrap.querySelectorAll<HTMLInputElement>('input'));
    const field = makeField({
      el: radios[0]!,
      els: radios,
      type: 'radio',
      options: [
        { value: 'm', label: 'Male' },
        { value: 'f', label: 'Female' },
      ],
    });
    const r = fillField(field, 'f');
    expect(radios[0]!.checked).toBe(false);
    expect(radios[1]!.checked).toBe(true);
    expect(r.success).toBe(true);
  });

  it('falls back to label match', () => {
    const wrap = document.createElement('div');
    wrap.innerHTML = `
      <input type="radio" name="g" value="m" />
      <input type="radio" name="g" value="f" />
    `;
    document.body.appendChild(wrap);
    const radios = Array.from(wrap.querySelectorAll<HTMLInputElement>('input'));
    const field = makeField({
      el: radios[0]!,
      els: radios,
      type: 'radio',
      options: [
        { value: 'm', label: 'Male' },
        { value: 'f', label: 'Female' },
      ],
    });
    fillField(field, 'Female');
    expect(radios[1]!.checked).toBe(true);
  });
});

describe('fillField - checkbox', () => {
  beforeEach(() => {
    document.body.innerHTML = '';
  });

  it('checks the listed tokens, unchecks others', async () => {
    const wrap = document.createElement('div');
    wrap.innerHTML = `
      <input type="checkbox" name="h" value="a" checked />
      <input type="checkbox" name="h" value="b" />
      <input type="checkbox" name="h" value="c" />
    `;
    document.body.appendChild(wrap);
    const boxes = Array.from(wrap.querySelectorAll<HTMLInputElement>('input'));
    const field = makeField({
      el: boxes[0]!,
      els: boxes,
      type: 'checkbox',
      options: [
        { value: 'a', label: 'A' },
        { value: 'b', label: 'B' },
        { value: 'c', label: 'C' },
      ],
    });
    const r = fillField(field, 'b, c');
    // fillCheckbox 内部把 click() 串成微任务序列以解决 Vue v-model 数组的
    // stale `_modelValue` bug；测试需要 flush 几个微任务后再断言。
    await flushMicrotasks(boxes.length);
    expect(boxes[0]!.checked).toBe(false);
    expect(boxes[1]!.checked).toBe(true);
    expect(boxes[2]!.checked).toBe(true);
    expect(r.success).toBe(true);
  });

  async function flushMicrotasks(n: number): Promise<void> {
    for (let i = 0; i < n + 1; i++) {
      await Promise.resolve();
    }
  }

  it('returns success=false when no token matches', () => {
    const wrap = document.createElement('div');
    wrap.innerHTML = `<input type="checkbox" name="h" value="a" />`;
    document.body.appendChild(wrap);
    const cb = wrap.querySelector<HTMLInputElement>('input')!;
    const field = makeField({
      el: cb,
      els: [cb],
      type: 'checkbox',
      options: [{ value: 'a', label: 'A' }],
    });
    const r = fillField(field, 'zzz');
    expect(r.success).toBe(false);
  });
});

describe('undoFills', () => {
  beforeEach(() => {
    document.body.innerHTML = '';
  });

  it('restores text input old value and re-dispatches events', () => {
    const input = document.createElement('input');
    input.value = 'original';
    document.body.appendChild(input);
    const field = makeField({ el: input, currentValue: 'original' });
    const r = fillField(field, 'new');
    expect(input.value).toBe('new');
    undoFills([r]);
    expect(input.value).toBe('original');
    expect(field.currentValue).toBe('original');
  });

  it('cancels pending checkbox clicks when immediately undoing a group', async () => {
    document.body.innerHTML =
      '<input name="g" type="checkbox" value="a"><input name="g" type="checkbox" value="b">';
    const els = Array.from(document.querySelectorAll('input'));
    const field = makeField({
      el: els[0],
      els,
      type: 'checkbox',
      options: [
        { value: 'a', label: 'A' },
        { value: 'b', label: 'B' },
      ],
    });
    const record = fillField(field, 'a,b');
    undoFills([record]);
    await Promise.resolve();
    expect(els.map((el) => el.checked)).toEqual([false, false]);
  });

  it.each(['edited', 'moved', 'ignored'])(
    'stops queued checkbox undo after a later box is %s',
    async (reason) => {
      document.body.innerHTML =
        '<div><input name="g" type="checkbox" value="a"><input name="g" type="checkbox" value="b"></div>';
      const els = Array.from(document.querySelectorAll('input'));
      const field = makeField({
        el: els[0],
        els,
        type: 'checkbox',
        options: [
          { value: 'a', label: 'A' },
          { value: 'b', label: 'B' },
        ],
      });
      const record = fillField(field, 'a,b');
      await Promise.resolve();
      undoFills([record]);
      if (reason === 'edited') els[1].checked = false;
      if (reason === 'moved') document.body.appendChild(els[1]);
      if (reason === 'ignored') els[1].setAttribute('data-ai-fill-ignore', '');
      await Promise.resolve();
      expect(els.map((el) => el.checked)).toEqual([false, reason !== 'edited']);
    },
  );

  it('does not let a stale record roll back a newer fill of the same field', () => {
    const el = document.createElement('input');
    document.body.appendChild(el);
    const field = makeField({ el });
    const old = fillField(field, 'first');
    const latest = fillField(field, 'second');
    undoFills([old]);
    expect(el.value).toBe('second');
    undoFills([latest]);
    expect(el.value).toBe('first');
  });

  it('treats equal values written by different fills as different revisions', () => {
    const el = document.createElement('input');
    document.body.appendChild(el);
    const field = makeField({ el });
    const old = fillField(field, 'A');
    fillField(field, 'B');
    const latest = fillField(field, 'A');
    undoFills([old]);
    expect(el.value).toBe('A');
    undoFills([latest]);
    expect(el.value).toBe('B');
  });

  it('does not invalidate a successful record when a later selection cannot be matched', () => {
    document.body.innerHTML =
      '<select><option value="old">Old</option><option value="new">New</option></select>';
    const el = document.querySelector('select')!;
    const field = makeField({
      el,
      type: 'select',
      currentValue: 'old',
      options: [{ value: 'new', label: 'New' }],
    });
    const record = fillField(field, 'new');
    expect(fillField(field, 'missing').success).toBe(false);
    undoFills([record]);
    expect(el.value).toBe('old');
  });

  it('does not clear a same-name radio in another row outside the approved field', () => {
    document.body.innerHTML =
      '<div data-ai-fillable-row="a"><input name="g" type="radio" value="a" checked></div><div data-ai-fillable-row="b"><input name="g" type="radio" value="b"></div>';
    const [other, el] = document.querySelectorAll('input');
    const field = makeField({ el, type: 'radio', options: [{ value: 'b', label: 'B' }] });
    expect(fillField(field, 'b').success).toBe(false);
    expect([other.checked, el.checked]).toEqual([true, false]);
  });

  it('preserves the true previous value when the same field is filled inside its input listener', () => {
    const el = document.createElement('input');
    document.body.appendChild(el);
    const field = makeField({ el });
    const records: ReturnType<typeof fillField>[] = [];
    el.addEventListener('input', () => records.push(fillField(field, 'second')), { once: true });
    const stale = fillField(field, 'first');
    undoFills([stale]);
    expect([el.value, field.currentValue]).toEqual(['second', 'second']);
    undoFills(records);
    expect(el.value).toBe('first');
  });

  it.each(['fill', 'undo'])(
    'cancels queued checkbox %s after an ancestor moved across rows',
    async (stage) => {
      document.body.innerHTML =
        '<div data-ai-fillable-row="a"><label><input name="g" type="checkbox" value="a"></label><label><input name="g" type="checkbox" value="b"></label></div><div data-ai-fillable-row="b"></div>';
      const els = Array.from(document.querySelectorAll('input'));
      const field = makeField({
        el: els[0],
        els,
        type: 'checkbox',
        options: [
          { value: 'a', label: 'A' },
          { value: 'b', label: 'B' },
        ],
      });
      const record = fillField(field, 'a,b');
      if (stage === 'undo') {
        await Promise.resolve();
        undoFills([record]);
      }
      document.querySelector('[data-ai-fillable-row="b"]')!.appendChild(els[1].parentElement!);
      await Promise.resolve();
      expect(els.map((el) => el.checked)).toEqual(stage === 'fill' ? [true, false] : [false, true]);
    },
  );

  it('abandons queued group changes if an earlier member was edited', async () => {
    document.body.innerHTML =
      '<input name="g" type="checkbox" value="a"><input name="g" type="checkbox" value="b">';
    const els = Array.from(document.querySelectorAll('input'));
    const field = makeField({
      el: els[0],
      els,
      type: 'checkbox',
      options: [
        { value: 'a', label: 'A' },
        { value: 'b', label: 'B' },
      ],
    });
    fillField(field, 'a,b');
    els[0].checked = false;
    await Promise.resolve();
    expect(els.map((el) => el.checked)).toEqual([false, false]);
  });

  it('skips a selection changed after filling', () => {
    const el = document.createElement('select');
    el.innerHTML =
      '<option value="">-</option><option value="a">A</option><option value="b">B</option>';
    document.body.appendChild(el);
    const field = makeField({ el, type: 'select', options: [{ value: 'a', label: 'A' }] });
    const record = fillField(field, 'a');
    el.value = 'b';
    undoFills([record]);
    expect(el.value).toBe('b');
  });

  it('skips a radio group manually cleared after filling', () => {
    document.body.innerHTML =
      '<input name="r" type="radio" value="a" checked><input name="r" type="radio" value="b">';
    const els = Array.from(document.querySelectorAll('input'));
    const field = makeField({
      el: els[0],
      els,
      type: 'radio',
      currentValue: 'a',
      options: [{ value: 'b', label: 'B' }],
    });
    const record = fillField(field, 'b');
    els[1].checked = false;
    undoFills([record]);
    expect(els.map((el) => el.checked)).toEqual([false, false]);
  });

  it.each([true, false])(
    'checks the whole checkbox group even in reverse order, edited=%s',
    async (edit) => {
      document.body.innerHTML =
        '<input name="r" type="checkbox" value="a"><input name="r" type="checkbox" value="b">';
      const els = Array.from(document.querySelectorAll('input'));
      const field = makeField({
        el: els[0],
        els,
        type: 'checkbox',
        options: [
          { value: 'a', label: 'A' },
          { value: 'b', label: 'B' },
        ],
      });
      const record = fillField(field, 'b,a');
      await Promise.resolve();
      expect(els.map((el) => el.checked)).toEqual([true, true]);
      if (edit) els[1].checked = false;
      undoFills([record]);
      await Promise.resolve();
      expect(els.map((el) => el.checked)).toEqual([edit, false]);
    },
  );

  it('restores radio selection', () => {
    const wrap = document.createElement('div');
    wrap.innerHTML = `
      <input type="radio" name="g" value="m" checked />
      <input type="radio" name="g" value="f" />
    `;
    document.body.appendChild(wrap);
    const radios = Array.from(wrap.querySelectorAll<HTMLInputElement>('input'));
    const field = makeField({
      el: radios[0]!,
      els: radios,
      type: 'radio',
      currentValue: 'm',
      options: [
        { value: 'm', label: 'M' },
        { value: 'f', label: 'F' },
      ],
    });
    const r = fillField(field, 'f');
    expect(radios[1]!.checked).toBe(true);
    undoFills([r]);
    expect(radios[0]!.checked).toBe(true);
    expect(radios[1]!.checked).toBe(false);
  });

  it('skips failed records', () => {
    const input = document.createElement('input');
    document.body.appendChild(input);
    const field = makeField({ el: input });
    const failed = {
      field,
      oldValue: '',
      newValue: 'x',
      success: false,
    };
    undoFills([failed]);
    expect(input.value).toBe('');
  });
});

describe('highlightFilledField', () => {
  beforeEach(() => {
    document.body.innerHTML = '';
    clearFillHighlights();
  });

  it('adds highlight class to the field elements', () => {
    const input = document.createElement('input');
    document.body.appendChild(input);
    const field = makeField({ el: input });
    highlightFilledField(field, 1000);
    expect(input.classList.contains('ai-form-fill-highlight')).toBe(true);
  });

  it('clears highlight when clearFillHighlights() called', () => {
    const input = document.createElement('input');
    document.body.appendChild(input);
    const field = makeField({ el: input });
    highlightFilledField(field, 5000);
    clearFillHighlights();
    expect(input.classList.contains('ai-form-fill-highlight')).toBe(false);
  });
});
