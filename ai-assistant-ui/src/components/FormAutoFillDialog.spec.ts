import { mount } from '@vue/test-utils';
import { describe, expect, it } from 'vitest';

import FormAutoFillDialog from './FormAutoFillDialog.vue';
import type { I18nMessages } from '../utils/i18n';
import type { MatchResult } from '../utils/formAutoFill/matcher';
import type { FormField } from '../utils/formAutoFill/scanner';

const field = {
  el: document.createElement('input'),
  els: [],
  type: 'text',
  labels: ['Name'],
  currentValue: '',
  options: [],
  id: 'name',
  visible: true,
} satisfies FormField;

const matches = [
  {
    pair: { key: 'Name', value: 'Ada', raw: 'Name: Ada' },
    field,
    confidence: 100,
    strategy: 'exact',
    matchedLabel: 'Name',
  },
] satisfies MatchResult[];

function mountDialog(t: Partial<I18nMessages> = {}) {
  return mount(FormAutoFillDialog, {
    props: {
      open: true,
      isDark: false,
      t: {
        closePanel: 'Close',
        formFillSelectRowTemplate: '选择第 {n} 行',
        ...t,
      } as I18nMessages,
      matches,
      selectedIndices: new Set([0]),
      availableFields: [field],
      llmFallbackHinted: false,
      tableInfo: null,
    },
    attachTo: document.body,
  });
}

describe('FormAutoFillDialog accessibility labels', () => {
  it('never repeats a mapped password in the visible preview or a title attribute', async () => {
    const wrapper = mountDialog();
    try {
      const el = document.createElement('input');
      el.type = 'password';
      const protectedField = {
        ...field,
        el,
        els: [el],
        type: 'password' as const,
        currentValue: 'synthetic-old-fixture',
      };
      const row = {
        ...matches[0],
        field: protectedField,
        pair: { key: '密码', raw: '密码: synthetic-new-fixture', value: 'synthetic-new-fixture' },
      };
      await wrapper.setProps({ matches: [row], availableFields: [protectedField] });
      const modal = document.body.querySelector('.ai-form-fill-dialog')!;
      expect(modal.innerHTML).not.toContain('synthetic-old-fixture');
      expect(modal.innerHTML).not.toContain('synthetic-new-fixture');
      expect(modal.querySelector('.ai-form-fill-cell-current')?.textContent).toContain('••••');
      expect(modal.querySelector('.ai-form-fill-cell-new')?.textContent).toContain('••••');
    } finally {
      wrapper.unmount();
    }
  });
  it('shows the actual date to be written and prevents confirming invalid typed values', async () => {
    const wrapper = mountDialog();
    try {
      const el = document.createElement('input');
      el.type = 'date';
      const dateField = { ...field, el, els: [el], type: 'date' as const };
      const row = {
        ...matches[0],
        field: dateField,
        pair: { ...matches[0].pair, value: '2025-02-30' },
      };
      await wrapper.setProps({ matches: [row], availableFields: [dateField] });
      const input = document.body.querySelector<HTMLInputElement>('.ai-form-fill-editor')!;
      const send = document.body.querySelector<HTMLButtonElement>('.ai-form-fill-btn-primary')!;
      expect(input.getAttribute('aria-invalid')).toBe('true');
      expect(send.disabled).toBe(true);
      input.value = '2024年2月29日';
      input.dispatchEvent(new Event('input', { bubbles: true }));
      expect(wrapper.emitted('edit-value')?.[0]).toEqual([0, '2024年2月29日']);
      await wrapper.setProps({
        matches: [{ ...row, pair: { ...row.pair, value: input.value } }],
        selectedIndices: new Set<number>(),
      });
      expect(document.body.querySelector('.ai-form-fill-note')?.textContent).toContain(
        '2024-02-29',
      );
      expect(send.disabled).toBe(true);
      await wrapper.setProps({ selectedIndices: new Set([0]) });
      expect(send.disabled).toBe(false);
      send.click();
      expect(wrapper.emitted('confirm')).toHaveLength(1);
      expect(el.value).toBe('');
    } finally {
      wrapper.unmount();
    }
  });
  it('localizes each row checkbox label', () => {
    const wrapper = mountDialog();
    const rowCheckbox = document.body.querySelector<HTMLInputElement>(
      'tbody input[type="checkbox"]',
    );

    expect(rowCheckbox?.getAttribute('aria-label')).toBe('选择第 1 行');

    wrapper.unmount();
  });
});
