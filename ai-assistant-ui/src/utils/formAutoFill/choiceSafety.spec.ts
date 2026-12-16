import { describe, it, expect, vi, afterEach } from 'vitest';
import { computed, effectScope } from 'vue';
import { choiceToken } from './choiceValue';
import { useFormAutoFill } from '../../composables/useFormAutoFill';
import { fillField, undoFills } from './filler';
import { scanFormFields } from './scanner';

function fixture(html: string) {
  document.body.innerHTML = html;
  const events = vi.fn();
  document.body.oninput = events;
  document.body.onchange = events;
  return { field: scanFormFields()[0], events };
}
const boxes = () => [...document.querySelectorAll<HTMLInputElement>('input[type="checkbox"]')];
const checked = () =>
  boxes()
    .filter((el) => el.checked)
    .map((el) => el.value);
const selected = () =>
  [...document.querySelectorAll<HTMLOptionElement>('option:checked')].map((el) => el.value);
const fruits =
  '<label><input name="snack" type="checkbox" value="a" checked>苹果</label><label><input name="snack" type="checkbox" value="b">梨</label>';
const tags =
  '<select name="tags" multiple><option value="a" selected>苹果</option><option value="b">梨</option><option value="c" selected>桃</option></select>';
afterEach(() => {
  document.body.oninput = null;
  document.body.onchange = null;
  document.body.innerHTML = '';
});
describe('choice writes match the whole request', () => {
  it('restores the actual prior checkbox even if its value contains a separator', async () => {
    const { field } = fixture(
      '<label><input type="checkbox" name="colors" value="red,blue" checked>组合色</label><label><input type="checkbox" name="colors" value="red">红色</label><label><input type="checkbox" name="colors" value="blue">蓝色</label>',
    );
    expect(choiceToken(field, field.options[0])).toBe('组合色');
    const record = fillField(field, '蓝色');
    expect(await record.settled).toBe(true);
    expect(checked()).toEqual(['blue']);
    undoFills([record]);
    await Promise.resolve();
    expect(checked()).toEqual(['red,blue']);
  });
  it('stops queued writes when the host is disposed', async () => {
    fixture(fruits);
    const scope = effectScope();
    const fill = scope.run(() => useFormAutoFill({ options: computed(() => ({})) }))!;
    await fill.triggerFromText('snack: 梨');
    fill.setAllSelections(true);
    fill.confirmFill();
    scope.stop();
    await Promise.resolve();
    expect(boxes()[1].checked).toBe(false);
    expect(fill.lastFillRecords.value).toHaveLength(0);
  });
  it('requires an explicit destination when two forms have equal matches', async () => {
    fixture('<form id="client">' + fruits + '</form><form id="vendor">' + fruits + '</form>');
    const fill = useFormAutoFill({ options: computed(() => ({ allowLlmFallback: true })) });
    await fill.triggerFromText('snack: 梨');
    expect(fill.matches.value[0].field).toBeNull();
    expect(fill.llmFallbackHinted.value).toBe(false);
    fill.setAllSelections(true);
    expect(fill.selectedIndices.value.size).toBe(0);
    fill.overrideMatch(0, fill.availableFields.value[1].id);
    fill.toggleSelection(0);
    expect(fill.confirmFill().filled).toBe(1);
    await Promise.resolve();
    expect(checked()).toEqual(['a', 'b']);
    fill.undoLastFill();
    await Promise.resolve();
    expect(checked()).toEqual(['a', 'a']);
  });
  it('reports interrupted checkbox clicks without invalidating another field undo', async () => {
    fixture('<input name="city">' + fruits);
    const fill = useFormAutoFill({ options: computed(() => ({})) });
    await fill.triggerFromText('city: 上海\nsnack: 梨');
    fill.setAllSelections(true);
    boxes()[0].addEventListener('change', () =>
      queueMicrotask(() => {
        boxes()[1].disabled = true;
      }),
    );
    fill.confirmFill();
    for (let i = 0; i < 6; i++) await Promise.resolve();
    expect(boxes()[1].checked).toBe(false);
    expect(fill.toastSummary.value).toEqual({ filled: 1, failed: 1 });
    expect(fill.lastFillRecords.value.map((r) => r.field.el.getAttribute('name'))).toEqual([
      'city',
    ]);
    fill.undoLastFill();
    expect(document.querySelector('input')!.value).toBe('');
  });
  it('will not apply a host alias remapped after preview', async () => {
    fixture(tags);
    const mapping = { optionAliases: { b: ['favorite'] } };
    const fill = useFormAutoFill({ options: computed(() => mapping) });
    await fill.triggerFromText('tags: favorite');
    fill.setAllSelections(true);
    expect(fill.selectedIndices.value.size).toBe(1);
    mapping.optionAliases = { b: [] };
    expect(fill.confirmFill()).toEqual({ filled: 0, failed: 1 });
    expect(selected()).toEqual(['a', 'c']);
  });
  it('does not restore a stale set after swapping native options', () => {
    const { field, events } = fixture(tags);
    const record = fillField(field, '梨');
    const option = document.querySelector('option')!;
    const replacement = option.cloneNode(true) as HTMLOptionElement;
    replacement.selected = option.selected;
    option.replaceWith(replacement);
    expect(selected()).toEqual(['b']);
    events.mockClear();
    undoFills([record]);
    expect(selected()).toEqual(['b']);
    expect(events).not.toHaveBeenCalled();
  });
  it.each(['梨,不存在', '苹果;不选择梨', 'b,other', '梨、缺失'])(
    'does not partially apply %s',
    async (raw) => {
      const { field, events } = fixture(fruits);
      const record = fillField(field, raw);
      await Promise.resolve();
      expect([record.success, checked(), events.mock.calls.length]).toEqual([false, ['a'], 0]);
    },
  );
  it.each([
    ['<option value="a">财务</option><option value="b">财务</option>', '财务'],
    ['<option value="a">已同意</option>', '未同意'],
    ['<option value="a">同意</option>', '不同意'],
    ['<option value="a">出差</option><option value="b">出差报销</option>', '差'],
    ['<option value="1">是</option>', '10'],
    ['<option value="1">A</option><option value="1">B</option>', 'B'],
    ['<option value="1" disabled>付款</option>', '付款'],
    ['<optgroup disabled><option value="1">付款</option></optgroup>', '1'],
    ['<option value="">请选择</option>', '请选择'],
    ['<option value="a">甲</option><option value="b">乙</option>', 'shared'],
  ])('refuses uncertain, placeholder or disabled choices %s / %s', (options, raw) => {
    const { field, events } = fixture(
      '<select name="scope"><option value="old">原值</option>' + options + '</select>',
    );
    const record = fillField(field, raw, { optionAliases: { a: ['shared'], b: ['shared'] } });
    expect([record.success, selected(), events.mock.calls.length]).toEqual([false, ['old'], 0]);
  });
  it('applies multiple choices once in DOM order and restores all prior selections', () => {
    const { field, events } = fixture(tags);
    const record = fillField(field, '桃、梨');
    expect([record.success, selected(), events.mock.calls.length]).toEqual([true, ['b', 'c'], 2]);
    undoFills([record]);
    expect([selected(), events.mock.calls.length]).toEqual([['a', 'c'], 4]);
  });
  it('refuses a multi-select containing an unavailable item without removing old options', () => {
    const { field, events } = fixture(tags);
    expect(fillField(field, '梨,未知').success).toBe(false);
    expect(selected()).toEqual(['a', 'c']);
    expect(events).not.toHaveBeenCalled();
  });
  it('does not move selection across form owners', async () => {
    fixture('<form>' + fruits + '</form><form>' + fruits + '</form>');
    const groups = scanFormFields();
    expect(groups).toHaveLength(2);
    fillField(groups[0], '梨');
    await Promise.resolve();
    expect(checked()).toEqual(['b', 'a']);
  });
  it('keeps a multi-select edit that happens after confirmation', () => {
    const { field } = fixture(tags);
    const record = fillField(field, '梨');
    document.querySelector('option')!.selected = true;
    undoFills([record]);
    expect(selected()).toEqual(['a', 'b']);
  });
  it('does not undo a checkbox group edited into another set with the same joined value', async () => {
    const { field } = fixture(
      '<input type="checkbox" name="colors" value="red,blue"><input type="checkbox" name="colors" value="red"><input type="checkbox" name="colors" value="blue">',
    );
    const record = fillField(field, 'red;blue');
    await Promise.resolve();
    expect(checked()).toEqual(['red', 'blue']);
    boxes().forEach((el, i) => {
      el.checked = i === 0;
    });
    undoFills([record]);
    await Promise.resolve();
    expect(checked()).toEqual(['red,blue']);
  });
  it('revalidates option identity and disabled state on confirm', async () => {
    const { events } = fixture(tags);
    const fill = useFormAutoFill({ options: computed(() => ({})) });
    await fill.triggerFromText('tags: 梨');
    fill.setAllSelections(true);
    const option = document.querySelectorAll('option')[1];
    option.replaceWith(option.cloneNode(true));
    expect(fill.confirmFill()).toEqual({ filled: 0, failed: 1 });
    expect(events).not.toHaveBeenCalled();
    expect(selected()).toEqual(['a', 'c']);
  });
  it('stops when a prior field disables an option synchronously', async () => {
    fixture('<input name="city">' + tags);
    const fill = useFormAutoFill({ options: computed(() => ({})) });
    await fill.triggerFromText('city: 上海\ntags: 梨');
    fill.setAllSelections(true);
    document.querySelector('input')!.addEventListener('input', () => {
      document.querySelectorAll('option')[1].disabled = true;
    });
    expect(fill.confirmFill()).toEqual({ filled: 1, failed: 1 });
    expect(selected()).toEqual(['a', 'c']);
  });
  it('keeps a prior multi-select undo intact when later input is ambiguous', () => {
    const { field } = fixture(tags);
    const record = fillField(field, '梨');
    expect(fillField(field, '桃,多余').success).toBe(false);
    undoFills([record]);
    expect(selected()).toEqual(['a', 'c']);
  });
});
