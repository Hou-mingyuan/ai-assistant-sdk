import { mount } from '@vue/test-utils';
import { afterEach, describe, expect, it } from 'vitest';
import { ref, nextTick } from 'vue';
import FormAutoFillDialog from './FormAutoFillDialog.vue';
import { useFormAutoFill } from '../composables/useFormAutoFill';
import { zh, ja, ko, en } from '../utils/i18n';
import { scanFormFields } from '../utils/formAutoFill/scanner';

const section = (who: string) =>
  '<section data-ai-fillable aria-label="' +
  who +
  '"><label><input type="checkbox" name="餐食" value="bread">面包</label></section>';
afterEach(() => {
  document.body.replaceChildren();
});
describe('visible choice destinations', () => {
  it('opens the first invalid choice for filtering and keeps the host untouched', async () => {
    const items = Array.from(
      { length: 80 },
      (_, i) => '<option value="code-' + i + '">门店 ' + i + '</option>',
    );
    document.body.innerHTML =
      '<form><label>门店<select name="store">' + items.join('') + '</select></label></form>';
    const f = useFormAutoFill({ options: ref({}) });
    await f.triggerFromText('门店: 不存在');
    const wrapper = mount(FormAutoFillDialog, {
      props: {
        open: true,
        isDark: false,
        t: zh,
        matches: f.matches.value,
        selectedIndices: f.selectedIndices.value,
        availableFields: f.availableFields.value,
        llmFallbackHinted: false,
        tableInfo: null,
      },
      attachTo: document.body,
    });
    try {
      const modal = document.querySelector('.ai-form-fill-dialog')!;
      modal.querySelector<HTMLButtonElement>('.ai-form-fill-problems')!.click();
      await nextTick();
      await nextTick();
      const search = modal.querySelector<HTMLInputElement>('input[type=search]')!;
      expect(search).toBe(document.activeElement);
      expect(modal.querySelectorAll('.ai-choice-options button').length).toBeLessThan(80);
      search.value = '门店 78';
      search.dispatchEvent(new Event('input'));
      await nextTick();
      const options = modal.querySelectorAll<HTMLButtonElement>('.ai-choice-options button');
      expect(options).toHaveLength(1);
      options[0].click();
      expect(wrapper.emitted('edit-value')?.[0]).toEqual([0, 'code-78']);
      expect(
        document.querySelector('form select')?.querySelector('option:checked')?.textContent,
      ).toBe('门店 0');
    } finally {
      wrapper.unmount();
    }
  });
  it.each([zh, en, ko, ja])(
    'distinguishes each destination and requires manual confirmation ($formFillReview.choose)',
    async (locale) => {
      document.body.innerHTML =
        '<form id="expense">' + section('员工') + section('访客') + '</form>';
      const f = useFormAutoFill({ options: ref({}) });
      await f.triggerFromText('餐食: 面包');
      const wrapper = mount(FormAutoFillDialog, {
        props: {
          open: true,
          isDark: false,
          t: locale,
          matches: f.matches.value,
          availableFields: f.availableFields.value,
          selectedIndices: f.selectedIndices.value,
          llmFallbackHinted: false,
          tableInfo: null,
          onOverride: (payload: { pairIdx: number; fieldId: string | null }) =>
            f.overrideMatch(payload.pairIdx, payload.fieldId),
        },
        attachTo: document.body,
      });
      try {
        const modal = document.querySelector('.ai-form-fill-dialog')!;
        expect(modal.textContent).toContain(locale.formFillReview?.chooseTarget);
        const picker = modal.querySelector('select')!;
        const items = [...picker.options].slice(1);
        expect(items.map((o) => o.text)).toEqual([
          expect.stringContaining('员工'),
          expect.stringContaining('访客'),
        ]);
        const chosen = items.find((o) => o.text.includes('访客'))!;
        picker.value = chosen.value;
        picker.dispatchEvent(new Event('change', { bubbles: true }));
        await nextTick();
        expect(f.selectedIndices.value.size).toBe(0);
        f.toggleSelection(0);
        f.confirmFill();
        expect(
          Array.from(document.querySelectorAll<HTMLInputElement>('form input'), (el) => el.checked),
        ).toEqual([false, true]);
      } finally {
        wrapper.unmount();
      }
    },
  );
  it('uses stable ordinals for otherwise identical form choices', async () => {
    document.body.innerHTML = '<form>' + section('申请人') + section('申请人') + '</form>';
    const f = useFormAutoFill({ options: ref({}) });
    await f.triggerFromText('餐食: 面包');
    const w = mount(FormAutoFillDialog, {
      props: {
        open: true,
        isDark: false,
        t: zh,
        matches: f.matches.value,
        selectedIndices: new Set<number>(),
        availableFields: scanFormFields(),
        llmFallbackHinted: false,
        tableInfo: null,
      },
    });
    try {
      const labels = [
        ...document.querySelectorAll<HTMLOptionElement>('.ai-form-fill-field-picker option'),
      ]
        .slice(1)
        .map((o) => o.text);
      expect(new Set(labels).size).toBe(2);
    } finally {
      w.unmount();
    }
  });
  it('does not write after the selected destination has been repurposed', async () => {
    document.body.innerHTML = '<form>' + section('员工') + section('访客') + '</form>';
    const f = useFormAutoFill({ options: ref({}) });
    await f.triggerFromText('餐食: 面包');
    f.overrideMatch(0, f.availableFields.value[1].id);
    f.toggleSelection(0);
    document.querySelectorAll('section')[1].setAttribute('aria-label', '管理员');
    expect(f.confirmFill()).toEqual({ filled: 0, failed: 1 });
    expect(document.querySelector('input:checked')).toBeNull();
  });
});
