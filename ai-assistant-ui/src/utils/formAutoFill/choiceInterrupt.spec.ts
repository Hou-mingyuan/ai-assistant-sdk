import { afterEach, describe, expect, it, vi } from 'vitest';
import { createApp, h, nextTick, ref, vModelCheckbox, withDirectives } from 'vue';
import { useFormAutoFill } from '../../composables/useFormAutoFill';
import { fillField, undoFills } from './filler';
import { scanFormFields } from './scanner';

const boxes =
  '<label><input type="checkbox" name="meal" value="a" checked>苹果</label><label><input type="checkbox" name="meal" value="b">梨</label>';
const inputs = () => [...document.querySelectorAll('input')];
const state = () => inputs().map((input) => input.checked);
const flush = async () => {
  for (let i = 0; i < 12; i++) await Promise.resolve();
};
afterEach(() => {
  document.body.replaceChildren();
  vi.restoreAllMocks();
});

describe('host changes during a confirmed choice', () => {
  it.each(['preventDefault', 'throw', 'disable'])(
    'restores earlier toggles after %s without forcing a blocked click',
    async (reason) => {
      document.body.innerHTML = boxes;
      const [a, b] = inputs();
      if (reason === 'preventDefault') b.onclick = (ev) => ev.preventDefault();
      if (reason === 'throw')
        vi.spyOn(b, 'click').mockImplementation(() => {
          throw new Error('blocked');
        });
      if (reason === 'disable')
        a.onchange = () =>
          queueMicrotask(() => {
            b.disabled = true;
          });
      const changed = vi.fn();
      b.onchange = changed;
      const record = fillField(scanFormFields()[0], 'b');
      expect(await record.settled).toBe(false);
      expect(state()).toEqual([true, false]);
      expect(changed).not.toHaveBeenCalled();
    },
  );
  it('does not restore an altered group after the host reassigns a row', async () => {
    document.body.innerHTML = '<div data-ai-fillable-row="r">' + boxes + '</div>';
    const [a, b] = inputs();
    a.onchange = () =>
      queueMicrotask(() => {
        document.querySelector('div')!.dataset.aiFillableRow = 's';
      });
    const record = fillField(scanFormFields({ excludeRowContainerFields: false })[0], 'b');
    expect(await record.settled).toBe(false);
    expect([a.checked, b.checked]).toEqual([false, false]);
  });
  it('rejects the group if another input adds a same-value choice during confirmation', async () => {
    document.body.innerHTML = '<input name="city">' + boxes;
    const fill = useFormAutoFill({ options: ref({}) });
    await fill.triggerFromText('city: 广州\nmeal: 梨');
    fill.setAllSelections(true);
    inputs()[0].oninput = () => {
      document.body.insertAdjacentHTML(
        'beforeend',
        '<label><input type="checkbox" name="meal" value="b">香蕉</label>',
      );
    };
    expect(fill.confirmFill()).toEqual({ filled: 1, failed: 1 });
    await flush();
    expect(state().slice(1)).toEqual([true, false, false]);
  });
  it.each(['checkbox', 'radio', 'select'])(
    'checks the %s after the final host microtask',
    async (type) => {
      document.body.innerHTML =
        type === 'select'
          ? '<select name="meal"><option value="a">苹果</option><option value="b">梨</option></select>'
          : boxes.replaceAll('checkbox', type);
      const fill = useFormAutoFill({ options: ref({}) });
      await fill.triggerFromText('meal: 梨');
      fill.setAllSelections(true);
      const select = document.querySelector('select');
      if (select)
        select.onchange = () =>
          queueMicrotask(() => {
            select.value = 'a';
          });
      else
        inputs()[1].onchange = () =>
          queueMicrotask(() => {
            inputs()[1].checked = false;
          });
      fill.confirmFill();
      await flush();
      expect(fill.toastSummary.value).toEqual({ filled: 0, failed: 1 });
      expect(fill.lastFillRecords.value).toHaveLength(0);
    },
  );
  it('keeps the prior record and accepts a retry after a cancelled second selection', async () => {
    document.body.innerHTML = boxes;
    const field = scanFormFields()[0];
    const first = fillField(field, 'b');
    await first.settled;
    inputs()[0].addEventListener('click', (e) => e.preventDefault(), { once: true });
    const blocked = fillField(field, 'a');
    expect(await blocked.settled).toBe(false);
    expect(state()).toEqual([false, true]);
    undoFills([first]);
    await flush();
    expect(state()).toEqual([true, false]);
    expect(await fillField(field, 'b').settled).toBe(true);
  });
  it('allows undoing the previous successful batch when the new batch failed', async () => {
    document.body.innerHTML = '<input name="city">' + boxes;
    const fill = useFormAutoFill({ options: ref({}) });
    await fill.triggerFromText('city: 广州');
    fill.confirmFill();
    await fill.triggerFromText('meal: 梨');
    fill.setAllSelections(true);
    inputs()[2].onclick = (ev) => ev.preventDefault();
    fill.confirmFill();
    await flush();
    expect(fill.toastSummary.value).toEqual({ filled: 0, failed: 1 });
    expect(fill.lastFillRecords.value).toHaveLength(1);
    expect(document.querySelector('input[type=checkbox].ai-form-fill-highlight')).toBeNull();
    fill.undoLastFill();
    expect(inputs()[0].value).toBe('');
    expect(state().slice(1)).toEqual([true, false]);
  });
  it('treats a rejected native radio click as failure and continues the batch', async () => {
    document.body.innerHTML = boxes.replaceAll('checkbox', 'radio') + '<input name="city">';
    const fill = useFormAutoFill({ options: ref({}) });
    await fill.triggerFromText('meal: 梨\ncity: 广州');
    fill.setAllSelections(true);
    vi.spyOn(inputs()[1], 'click').mockImplementation(() => {
      throw new Error('blocked');
    });
    expect(fill.confirmFill()).toEqual({ filled: 1, failed: 1 });
    expect(inputs()[2].value).toBe('广州');
  });
  it.each([true, false])(
    'keeps Vue checkbox arrays in sync on undo (immediate=%s)',
    async (immediate) => {
      const model = ref(['a']);
      const root = document.createElement('div');
      document.body.append(root);
      const app = createApp({
        render: () =>
          h(
            'div',
            ['a', 'b', 'c'].map((value) =>
              withDirectives(
                h('input', {
                  name: 'meal',
                  type: 'checkbox',
                  value,
                  'onUpdate:modelValue': (next: string[]) => {
                    model.value = next;
                  },
                }),
                [[vModelCheckbox, model.value]],
              ),
            ),
          ),
      });
      app.mount(root);
      try {
        const record = fillField(scanFormFields()[0], 'b;c');
        if (!immediate) {
          expect(await record.settled).toBe(true);
          expect(model.value).toEqual(['b', 'c']);
        }
        undoFills([record]);
        await flush();
        await nextTick();
        expect(model.value).toEqual(['a']);
        expect(state()).toEqual([true, false, false]);
      } finally {
        app.unmount();
      }
    },
  );
});
