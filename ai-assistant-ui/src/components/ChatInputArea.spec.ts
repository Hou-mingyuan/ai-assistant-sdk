import { describe, expect, it } from 'vitest';
import { mount } from '@vue/test-utils';
import { nextTick } from 'vue';
import ChatInputArea from './ChatInputArea.vue';
import { getMessages, type I18nMessages } from '../utils/i18n';

const stubI18n = getMessages('en') as I18nMessages;

function mountInput(props: Record<string, unknown> = {}) {
  return mount(ChatInputArea, {
    props: {
      modelValue: '',
      loading: false,
      ctrlEnterToSend: false,
      color: '#2457d6',
      placeholder: 'Ask something',
      charCountLabel: '',
      charCountNearLimit: false,
      charLimitWarningText: '',
      pendingFile: null,
      pendingImageThumbs: [],
      acceptTypes: '.txt,.pdf,.docx',
      uid: 'ai-test',
      showModelPicker: false,
      selectedModel: 'gpt-4o-mini',
      modelChoices: ['gpt-4o-mini'],
      formAutoFillEnabled: true,
      t: stubI18n,
      slashVisible: false,
      slashCommands: [],
      slashSelectedIndex: 0,
      historyEnabled: true,
      ...props,
    },
  });
}

async function triggerKeydown(
  wrapper: ReturnType<typeof mountInput>,
  init: KeyboardEventInit,
): Promise<void> {
  await wrapper.find('textarea.ai-footer-textarea').trigger('keydown', init);
}

describe('ChatInputArea', () => {
  it('lets the IME confirm a candidate before sending or selecting a command', async () => {
    const w = mountInput({ modelValue: '输入' });
    await triggerKeydown(w, { key: 'Enter', isComposing: true });
    await triggerKeydown(w, { key: 'Enter', keyCode: 229 });
    expect(w.emitted('send')).toBeUndefined();
    await triggerKeydown(w, { key: 'Enter' });
    expect(w.emitted('send')).toHaveLength(1);
    w.unmount();
  });

  it('emits send on Enter without Shift when ctrlEnterToSend=false', async () => {
    const w = mountInput({ modelValue: 'hello' });
    await w
      .find('textarea.ai-footer-textarea')
      .trigger('keydown', { key: 'Enter', shiftKey: false });
    expect(w.emitted('send')).toHaveLength(1);
    w.unmount();
  });

  it('does not emit send on Shift+Enter', async () => {
    const w = mountInput({ modelValue: 'hello' });
    await w
      .find('textarea.ai-footer-textarea')
      .trigger('keydown', { key: 'Enter', shiftKey: true });
    expect(w.emitted('send')).toBeFalsy();
    w.unmount();
  });

  it('renders pending file pill for File Upload Q&A and allows sending without typed text', async () => {
    const file = new File(['hello'], 'report.pdf', { type: 'application/pdf' });
    const w = mountInput({ modelValue: '', pendingFile: file });

    expect(w.find('.ai-pending-file').text()).toContain('report.pdf');
    expect(w.find('.ai-send').attributes('disabled')).toBeUndefined();

    await w.find('.ai-pending-file-remove').trigger('click');
    expect(w.emitted('clearPendingFile')).toHaveLength(1);
    w.unmount();
  });

  it('routes documents and images from a single attachment picker', async () => {
    const w = mountInput();
    const pdf = new File(['doc'], 'notes.txt', { type: 'text/plain' });
    const inputs = w.findAll('input[type="file"]');
    expect(inputs).toHaveLength(1);
    expect(inputs[0]!.attributes('accept')).toBe('.txt,.pdf,.docx,image/*');
    expect(w.find('.ai-attach-image').exists()).toBe(false);
    Object.defineProperty(inputs[0]!.element, 'files', { value: [pdf], configurable: true });
    await inputs[0]!.trigger('change');
    expect(w.emitted('fileSelect')?.[0]).toEqual([pdf]);
    expect(w.emitted('chatImage')).toBeUndefined();

    const img = new File(['png'], 'shot.png', { type: 'image/png' });
    Object.defineProperty(inputs[0]!.element, 'files', { value: [img], configurable: true });
    await inputs[0]!.trigger('change');
    expect(w.emitted('chatImage')?.[0]).toEqual([img]);
    expect(w.emitted('fileSelect')).toHaveLength(1);
    expect((inputs[0]!.element as HTMLInputElement).value).toBe('');
    w.unmount();
  });

  it('rejects mixed batches and extra documents while allowing several images', async () => {
    const w = mountInput();
    const picker = w.get('input[type="file"]');
    const doc = new File(['text'], 'note.txt', { type: 'text/plain' });
    const image = new File(['image'], 'a.png', { type: 'image/png' });
    const other = new File(['more'], 'b.png', { type: 'image/png' });
    const select = async (files: File[]) => {
      Object.defineProperty(picker.element, 'files', { value: files, configurable: true });
      await picker.trigger('change');
    };
    await select([image, doc]);
    await select([doc, image]);
    await select([doc, doc]);
    expect(w.emitted('attachmentConflict')).toHaveLength(3);
    expect(w.emitted('fileSelect')).toBeUndefined();
    expect(w.emitted('chatImage')).toBeUndefined();
    await select([image, other]);
    expect(w.emitted('chatImage')).toEqual([[image], [other]]);
    w.unmount();
  });

  it('keeps pending attachments when an incompatible file is picked', async () => {
    const doc = new File(['text'], 'note.txt', { type: 'text/plain' });
    const image = new File(['image'], 'a.png', { type: 'image/png' });
    for (const [props, file] of [
      [{ pendingFile: doc }, image],
      [{ pendingImageThumbs: ['thumb'] }, doc],
      [{ imagePreparing: true }, doc],
    ] as const) {
      const w = mountInput(props);
      const picker = w.get('input[type="file"]');
      Object.defineProperty(picker.element, 'files', { value: [file], configurable: true });
      await picker.trigger('change');
      expect(w.emitted('attachmentConflict')).toHaveLength(1);
      expect(w.emitted('fileSelect')).toBeUndefined();
      expect(w.emitted('chatImage')).toBeUndefined();
      w.unmount();
    }
  });

  it('does not accept attachments while a reply is loading', async () => {
    const w = mountInput({ loading: true });
    expect(w.find('.ai-tools-trigger').attributes('disabled')).toBeDefined();
    const input = w.find('input[type="file"]');
    Object.defineProperty(input.element, 'files', {
      value: [new File(['png'], 'shot.png', { type: 'image/png' })],
      configurable: true,
    });
    await input.trigger('change');
    expect(w.emitted('chatImage')).toBeUndefined();
    expect(w.emitted('fileSelect')).toBeUndefined();
    w.unmount();
  });

  it('emits triggerFormFill when form-fill toolbar button is clicked', async () => {
    const w = mountInput({ formAutoFillEnabled: true });
    expect(w.find('.ai-form-fill-trigger').exists()).toBe(false);
    await w.find('.ai-tools-trigger').trigger('click');
    await w.find('.ai-form-fill-trigger').trigger('click');
    expect(w.emitted('triggerFormFill')).toHaveLength(1);
    w.unmount();
  });

  it('shows the active model inside the composer', () => {
    const wrapper = mountInput({ showModelPicker: true, selectedModel: 'qwen-max' });
    expect(wrapper.find('.ai-composer-model-name').text()).toBe('qwen-max');
    expect(wrapper.find('.ai-composer-model-trigger').attributes('aria-label')).toBe(
      'Model: qwen-max',
    );
    wrapper.unmount();
  });

  it('renders a hairline divider between mode pill and model picker only when both are visible', async () => {
    const wrapper = mountInput({
      showModelPicker: true,
      connectionModeLabel: 'Direct',
      selectedModel: 'gpt-4o-mini',
    });
    const divider = wrapper.find('.ai-composer-divider');
    expect(divider.exists()).toBe(true);
    expect(divider.attributes('aria-hidden')).toBe('true');

    await wrapper.setProps({ connectionModeLabel: '' });
    expect(wrapper.find('.ai-composer-divider').exists()).toBe(false);

    await wrapper.setProps({ connectionModeLabel: 'Direct', selectedModel: '' });
    expect(wrapper.find('.ai-composer-divider').exists()).toBe(false);
    wrapper.unmount();
  });

  it('switches the model from the composer menu', async () => {
    const wrapper = mountInput({
      showModelPicker: true,
      modelChoices: ['gpt-4o-mini', 'qwen-max'],
    });
    const picker = wrapper.find('.ai-composer-model-trigger');
    await picker.trigger('pointerdown');
    await picker.trigger('dblclick');
    await picker.trigger('click');
    expect(picker.attributes('aria-expanded')).toBe('true');
    const options = wrapper.findAll('[role="menuitemradio"]');
    expect(options).toHaveLength(2);
    await options[1]!.trigger('click');

    expect(wrapper.emitted('update:selectedModel')).toEqual([['qwen-max']]);
    expect(wrapper.find('[role="menu"]').exists()).toBe(false);
    wrapper.unmount();
  });

  it('disables model changes while generating and honors the picker option', async () => {
    const wrapper = mountInput({ showModelPicker: true, loading: true });
    expect(wrapper.find('.ai-composer-model-trigger').attributes('disabled')).toBeDefined();
    await wrapper.setProps({ showModelPicker: false });
    expect(wrapper.find('.ai-composer-model-trigger').exists()).toBe(false);
    expect(wrapper.find('.ai-composer-model-chevron').exists()).toBe(false);
    expect(wrapper.find('.ai-composer-model-name').text()).toBe('gpt-4o-mini');
    wrapper.unmount();
  });

  it('emits pasteText on plain-text paste for clipboard form auto-fill detection', async () => {
    const w = mountInput();
    const ta = w.find('textarea.ai-footer-textarea').element as HTMLTextAreaElement;
    const pasteEv = new Event('paste', { bubbles: true, cancelable: true });
    Object.defineProperty(pasteEv, 'clipboardData', {
      value: {
        items: [],
        getData: (type: string) => (type === 'text/plain' ? '姓名: 张三\n电话: 13800000000' : ''),
      },
    });
    ta.dispatchEvent(pasteEv);
    await nextTick();
    const emitted = w.emitted('pasteText')?.[0]?.[0] as { text: string } | undefined;
    expect(emitted?.text).toContain('张三');
    w.unmount();
  });

  it('handles prompt history recall with ArrowUp/ArrowDown/Escape', async () => {
    const w = mountInput({ modelValue: '' });
    await triggerKeydown(w, { key: 'ArrowUp' });
    expect(w.emitted('historyOlder')).toHaveLength(1);
    await triggerKeydown(w, { key: 'ArrowDown' });
    expect(w.emitted('historyNewer')).toHaveLength(1);
    await triggerKeydown(w, { key: 'Escape' });
    expect(w.emitted('historyReset')).toHaveLength(1);
    w.unmount();
  });

  it('gives slash command popup keyboard priority over prompt history', async () => {
    const w = mountInput({
      modelValue: '/f',
      slashVisible: true,
      slashCommands: [{ name: '/fill', description: 'fill', icon: 'M0 0', run: () => {} }],
      slashSelectedIndex: 0,
    });
    await w.find('textarea.ai-footer-textarea').trigger('keydown', { key: 'ArrowUp' });
    expect(w.emitted('slashKeydown')).toHaveLength(1);
    expect(w.emitted('historyOlder')).toBeFalsy();
    w.unmount();
  });

  it('resets textarea height when modelValue is cleared', async () => {
    const w = mountInput({ modelValue: 'draft' });
    const ta = w.find('textarea.ai-footer-textarea').element as HTMLTextAreaElement;
    ta.style.height = '140px';
    await w.setProps({ modelValue: '' });
    await nextTick();
    expect(ta.style.height).toBe('34px');
    w.unmount();
  });
});
