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

describe('FormAutoFillDialog Propose-Then-Apply review UX and keyboard flow', () => {
  it('submits selected fields with Ctrl+Enter / Cmd+Enter and guards blocked contexts', async () => {
    const dateEl = document.createElement('input');
    dateEl.type = 'date';
    const dateField = {
      ...field,
      id: 'start-date',
      el: dateEl,
      els: [dateEl],
      type: 'date' as const,
      labels: ['Start date'],
    };
    const selectEl = document.createElement('select');
    selectEl.innerHTML = '<option value="a">Alpha</option><option value="b">Beta</option>';
    const choiceField = {
      ...field,
      id: 'plan',
      el: selectEl,
      els: [selectEl],
      type: 'select' as const,
      labels: ['Plan'],
      options: [
        { value: 'a', label: 'Alpha', disabled: false },
        { value: 'b', label: 'Beta', disabled: false },
      ],
    };
    const wrapper = mountDialog({
      formFillDialogTitle: '核对后填入表单',
      formFillCancel: '取消',
    });
    try {
      await wrapper.setProps({
        matches: [
          {
            pair: { key: 'Start date', value: '2026-05-01', raw: 'Start date: 2026-05-01' },
            field: dateField,
            confidence: 95,
            strategy: 'exact',
            matchedLabel: 'Start date',
          },
          {
            pair: { key: 'Plan', value: 'Alpha', raw: 'Plan: Alpha' },
            field: choiceField,
            confidence: 92,
            strategy: 'exact',
            matchedLabel: 'Plan',
          },
        ],
        availableFields: [dateField, choiceField],
        selectedIndices: new Set([0, 1]),
      });

      const dialog = document.body.querySelector<HTMLElement>('.ai-form-fill-dialog')!;
      const editor = document.body.querySelector<HTMLInputElement>('.ai-form-fill-editor')!;
      const picker = document.body.querySelector<HTMLSelectElement>('.ai-form-fill-field-picker')!;
      const details = document.body.querySelector<HTMLDetailsElement>('details.ai-choice-options')!;

      // Ctrl+Enter on draft input submits
      editor.dispatchEvent(
        new KeyboardEvent('keydown', { key: 'Enter', ctrlKey: true, bubbles: true }),
      );
      expect(wrapper.emitted('confirm')).toHaveLength(1);

      // Cmd+Enter on dialog submits
      dialog.dispatchEvent(
        new KeyboardEvent('keydown', { key: 'Enter', metaKey: true, bubbles: true }),
      );
      expect(wrapper.emitted('confirm')).toHaveLength(2);

      // Guarded while focused on <select> field picker
      picker.dispatchEvent(
        new KeyboardEvent('keydown', { key: 'Enter', ctrlKey: true, bubbles: true }),
      );
      expect(wrapper.emitted('confirm')).toHaveLength(2);

      // Guarded inside an open choice picker dropdown
      details.open = true;
      details.dispatchEvent(
        new KeyboardEvent('keydown', { key: 'Enter', ctrlKey: true, bubbles: true }),
      );
      expect(wrapper.emitted('confirm')).toHaveLength(2);
      details.open = false;

      // Guarded during IME composition
      const imeEvent = new KeyboardEvent('keydown', {
        key: 'Enter',
        ctrlKey: true,
        bubbles: true,
      });
      Object.defineProperty(imeEvent, 'isComposing', { value: true });
      editor.dispatchEvent(imeEvent);
      expect(wrapper.emitted('confirm')).toHaveLength(2);

      // Guarded when llmLoading is true
      await wrapper.setProps({ llmLoading: true });
      editor.dispatchEvent(
        new KeyboardEvent('keydown', { key: 'Enter', ctrlKey: true, bubbles: true }),
      );
      expect(wrapper.emitted('confirm')).toHaveLength(2);

      // Guarded when nothing is selected
      await wrapper.setProps({ llmLoading: false, selectedIndices: new Set<number>() });
      editor.dispatchEvent(
        new KeyboardEvent('keydown', { key: 'Enter', ctrlKey: true, bubbles: true }),
      );
      expect(wrapper.emitted('confirm')).toHaveLength(2);

      // Esc closes cleanly
      dialog.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }));
      expect(wrapper.emitted('close')).toHaveLength(1);
    } finally {
      wrapper.unmount();
    }
  });

  it('renders semantic confidence labels, selected count readout, overwrite cue, and keyboard hints', async () => {
    const existingField = {
      ...field,
      id: 'city',
      labels: ['City'],
      currentValue: 'Beijing',
    } satisfies FormField;
    const lowField = {
      ...field,
      id: 'note',
      labels: ['Note'],
      currentValue: '',
    } satisfies FormField;
    const wrapper = mountDialog({
      formFillDialogTitle: '核对后填入表单',
      formFillCancel: '取消',
    });
    try {
      await wrapper.setProps({
        matches: [
          {
            pair: { key: 'Name', value: 'Ada', raw: 'Name: Ada' },
            field,
            confidence: 96,
            strategy: 'exact',
            matchedLabel: 'Name',
          },
          {
            pair: { key: 'City', value: 'Shanghai', raw: 'City: Shanghai' },
            field: existingField,
            confidence: 65,
            strategy: 'fuzzy',
            matchedLabel: 'City',
          },
          {
            pair: { key: 'Note', value: 'Urgent', raw: 'Note: Urgent' },
            field: lowField,
            confidence: 35,
            strategy: 'fuzzy',
            matchedLabel: 'Note',
          },
        ],
        availableFields: [field, existingField, lowField],
        selectedIndices: new Set([0, 1]),
      });

      const badges = Array.from(document.body.querySelectorAll('.ai-form-fill-conf-badge'));
      expect(badges).toHaveLength(3);
      expect(badges[0].textContent).toContain('96%');
      expect(badges[0].textContent).toContain('高');
      expect(badges[1].textContent).toContain('65%');
      expect(badges[1].textContent).toContain('中');
      expect(badges[2].textContent).toContain('35%');
      expect(badges[2].textContent).toContain('低');

      expect(document.body.querySelector('.ai-form-fill-footer-count')?.textContent).toContain(
        '已选 2 / 3 项',
      );
      const kbds = Array.from(document.body.querySelectorAll('.ai-form-fill-footer kbd')).map(
        (el) => el.textContent,
      );
      expect(kbds).toEqual(['Ctrl+Enter', 'Esc']);
      expect(document.body.querySelector('.ai-form-fill-current-value.is-overwriting')).not.toBe(
        null,
      );
      expect(document.body.querySelector('.ai-form-fill-overwrite-tag')?.textContent).toContain(
        '将覆盖',
      );
    } finally {
      wrapper.unmount();
    }
  });
});
