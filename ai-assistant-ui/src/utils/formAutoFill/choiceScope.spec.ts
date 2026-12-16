import { afterEach, describe, expect, it, vi } from 'vitest';
import { ref } from 'vue';
import { useFormAutoFill, type FormAutoFillOptions } from '../../composables/useFormAutoFill';
import { scanFormFields, scanFormRows } from './scanner';

const snack = '<input name="snack" type="checkbox" value="pear"><span>梨</span>';
const tableRow =
  '<div data-ai-fillable-row><select name="fruit"><option value="apple">苹果</option><option value="pear">梨</option></select><input name="city"></div>';
function preview(html: string, config: FormAutoFillOptions = {}) {
  document.body.innerHTML = html;
  const options = ref(config);
  const request = vi.fn(async () => '[{"index":0,"fieldId":"snack"}]');
  const fill = useFormAutoFill({ options, requestLlm: request });
  return { fill, options, request };
}
afterEach(() => {
  document.body.replaceChildren();
});

describe('choice form boundaries', () => {
  it('excludes rows outside a marked region before assigning the pasted row numbers', async () => {
    const { fill } = preview(tableRow + '<section data-ai-fillable>' + tableRow + '</section>', {
      tableMode: true,
    });
    await fill.triggerFromText('fruit\tcity\npear\t深圳\npear\t厦门');
    fill.setAllSelections(true);
    expect(fill.confirmFill()).toEqual({ filled: 2, failed: 0 });
    expect([...document.querySelectorAll('select')].map((s) => s.value)).toEqual(['apple', 'pear']);
    expect([...document.querySelectorAll('input')].map((s) => s.value)).toEqual(['', '深圳']);
  });
  it('allows a marked row inside an unmarked outer row but not its siblings', () => {
    preview(
      '<section data-ai-fillable-row><input name="hidden"><div data-ai-fillable>' +
        tableRow +
        '</div></section>',
    );
    expect(scanFormRows()[0].el).toBe(
      document.querySelector('[data-ai-fillable]>[data-ai-fillable-row]'),
    );
  });
  it.each(['input type="checkbox" value="pear"', 'select', 'textarea'])(
    'excludes %s with a different form owner',
    (control) => {
      preview(
        '<form id="a"><div data-ai-fillable-row><' +
          control +
          ' form="b" name="snack"></' +
          control.split(' ')[0] +
          '></div></form><form id="b"></form>',
      );
      expect(scanFormRows({ root: document.querySelector('form')! })).toEqual([]);
      expect(
        scanFormFields({ root: document.querySelector('form')!, excludeRowContainerFields: false }),
      ).toEqual([]);
    },
  );
  it('does not infer a text field when a choice in another form has the same name', async () => {
    const { fill, request } = preview(
      '<form>' + snack + '</form><form><input name="snack"></form>',
      { allowLlmFallback: true },
    );
    await fill.triggerFromText('snack: 梨');
    expect(fill.matches.value[0]).toMatchObject({ field: null, manualOnly: true });
    await fill.matchWithLlm();
    expect(request).not.toHaveBeenCalled();
    expect(fill.selectedIndices.value.size).toBe(0);
  });
  it('does not take another form or an adjacent fillable region as a label', () => {
    preview(
      '<form><span class="form-label">财务审批</span></form><form><section data-ai-fillable><span class="form-label">人事审批</span></section><section data-ai-fillable>' +
        snack +
        '</section></form>',
    );
    const labels = scanFormFields()[0].labels;
    expect(labels).not.toContain('财务审批');
    expect(labels).not.toContain('人事审批');
  });
  it('never treats another control’s value as a label in a matching request', async () => {
    const { fill, request } = preview(
      '<form><div class="form-label">餐食<textarea>private-notes</textarea><select><option>private-option</option></select></div>' +
        snack +
        '</form>',
      { allowLlmFallback: true },
    );
    await fill.triggerFromText('偏好选择: 梨');
    await fill.matchWithLlm();
    expect(request).toHaveBeenCalledOnce();
    expect(request.mock.calls[0]).not.toEqual(
      expect.arrayContaining([expect.stringContaining('private-')]),
    );
  });
  it.each(['checkbox', 'radio'])(
    'revalidates the adjacent %s label after an earlier input',
    async (type) => {
      const { fill } = preview('<input name="city">' + snack.replace('checkbox', type));
      await fill.triggerFromText('city: 上海\nsnack: 梨');
      fill.setAllSelections(true);
      document.querySelector('input')!.oninput = () => {
        document.querySelector('span')!.textContent = '牛奶';
      };
      expect(fill.confirmFill()).toEqual({ filled: 1, failed: 1 });
      expect(document.querySelectorAll('input')[1].checked).toBe(false);
    },
  );
  it('stops if a new explicit scope excludes a later field during confirmation', async () => {
    const { fill } = preview('<input name="city">' + snack);
    await fill.triggerFromText('city: 上海\nsnack: 梨');
    fill.setAllSelections(true);
    document.querySelector('input')!.oninput = () => {
      document.body.insertAdjacentHTML('beforeend', '<section data-ai-fillable></section>');
    };
    expect(fill.confirmFill()).toEqual({ filled: 1, failed: 1 });
    expect(document.querySelectorAll('input')[1].checked).toBe(false);
  });
  it('does not send old field metadata after the host switches forms', async () => {
    const { fill, request, options } = preview(
      '<form id="a"><select id="snack" aria-label="内部补贴"></select></form><form id="b"></form>',
      { target: '#a', allowLlmFallback: true },
    );
    await fill.triggerFromText('员工偏好: 梨');
    options.value.target = '#b';
    await fill.matchWithLlm();
    expect(request).not.toHaveBeenCalled();
    expect(fill.llmError.value).toBeTruthy();
  });
  it('discards pending model suggestions when the target changes or model matching is disabled', async () => {
    const { fill, options } = preview('<form><input id="snack"></form>', {
      allowLlmFallback: true,
    });
    await fill.triggerFromText('员工偏好: 梨');
    const applied = fill.matchWithLlm();
    options.value.allowLlmFallback = false;
    await applied;
    expect(fill.matches.value[0].field).toBeNull();
    expect(fill.selectedIndices.value.size).toBe(0);
  });
});
