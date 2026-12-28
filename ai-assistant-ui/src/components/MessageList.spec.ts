import { describe, expect, it } from 'vitest';
import { mount } from '@vue/test-utils';
import MessageList from './MessageList.vue';
import type { Message } from '../types/message';
import { getMessages } from '../utils/i18n';

function mountList(messages: Message[], overrides: Partial<Record<string, unknown>> = {}) {
  return mount(MessageList, {
    props: {
      messages,
      displayOffset: 0,
      hiddenOlderCount: 0,
      renderAllMessages: true,
      loading: false,
      editingIdx: null,
      editingText: '',
      copiedIndex: null,
      showEarlierLabel: 'Show earlier',
      t: getMessages('en'),
      isTransientAbort: () => false,
      isActiveStreaming: () => false,
      hasVisibleContent: (content: string) => content.trim().length > 0,
      formatRelativeTime: () => 'now',
      renderBubble: (content: string) => content,
      isErrorMessage: () => false,
      formAutoFillEnabled: false,
      ...overrides,
    },
  });
}

describe('MessageList', () => {
  it('keeps stopped answers readable with a status and no form action', () => {
    const wrapper = mountList(
      [{ role: 'assistant', content: '金额 503.01 元', meta: { replyStatus: 'stopped' } }],
      { formAutoFillEnabled: true },
    );
    expect(wrapper.get('.ai-bubble').text()).toBe('金额 503.01 元');
    expect(wrapper.get('.ai-answer-interrupted[role="status"]').text()).toBe(
      getMessages('en').answerStopped,
    );
    expect(wrapper.find('.ai-msg-form-fill').exists()).toBe(false);
    expect(wrapper.find('.ai-msg-regenerate').exists()).toBe(true);
  });
  it('labels partial output and keeps the retry control separate from its original text', async () => {
    const wrapper = mountList(
      [{ role: 'assistant', content: '第 429 条', meta: { replyStatus: 'interrupted' } }],
      { isErrorMessage: () => true, formAutoFillEnabled: true },
    );
    expect(wrapper.get('.ai-bubble').text()).toBe('第 429 条');
    expect(wrapper.get('.ai-answer-interrupted[role="status"]').text()).toContain('incomplete');
    expect(wrapper.find('.ai-msg-form-fill').exists()).toBe(false);
    await wrapper.get('.ai-retry-btn').trigger('click');
    expect(wrapper.emitted('retry-last-error')).toEqual([[0]]);
  });

  it('renders user and assistant bubbles with streamlined metadata', () => {
    const wrapper = mountList([
      { role: 'user', content: 'hi', timestamp: Date.now() },
      {
        role: 'assistant',
        content: 'hello',
        timestamp: Date.now(),
        meta: { elapsedMs: 1234 },
      },
    ]);

    expect(wrapper.findAll('.ai-bubble')).toHaveLength(2);
    expect(wrapper.find('.ai-msg-meta-pill').text()).toBe('1.2s');
  });

  it('shows thinking state before first streamed token arrives and stop button during stream', async () => {
    const wrapper = mountList([{ role: 'assistant', content: '' }], {
      loading: true,
      isActiveStreaming: () => true,
      streamStartedAt: 1000,
      streamingNowMs: 1500,
    });

    expect(wrapper.get('.is-waiting [role="status"]').text()).toBe(getMessages('en').replying);
    await wrapper.setProps({ messages: [{ role: 'assistant', content: 'Hello' }] });
    expect(wrapper.find('.is-waiting').exists()).toBe(false);
    expect(wrapper.get('.ai-bubble').text()).toBe('Hello');
    await wrapper.find('.ai-msg-stop').trigger('click');
    expect(wrapper.emitted('stop-generate')).toHaveLength(1);
  });

  it('emits copy-message, form-fill, and regenerate-at actions on assistant messages', async () => {
    const wrapper = mountList([{ role: 'assistant', content: '姓名: 张三\n电话: 13800000000' }], {
      formAutoFillEnabled: true,
    });

    await wrapper.find('.ai-msg-copy').trigger('click');
    await wrapper.find('.ai-msg-form-fill').trigger('click');
    await wrapper.find('.ai-msg-regenerate').trigger('click');

    expect(wrapper.emitted('copy-message')?.[0]).toEqual(['姓名: 张三\n电话: 13800000000', 0]);
    expect(wrapper.emitted('form-fill')?.[0]).toEqual([0]);
    expect(wrapper.emitted('regenerate-at')?.[0]).toEqual([0]);
  });

  it('adds copied state class and morphs icon to check when copiedIndex matches', () => {
    const wrapper = mountList([{ role: 'assistant', content: 'Hello world' }], {
      copiedIndex: 0,
    });

    const copyBtn = wrapper.get('.ai-msg-copy');
    expect(copyBtn.classes()).toContain('copied');
    expect(copyBtn.find('[data-assistant-icon="check"]').exists()).toBe(true);
    expect(copyBtn.find('[data-assistant-icon="copy"]').exists()).toBe(false);
    expect(copyBtn.text()).toContain(getMessages('en').codeCopied);
  });

  it('supports inline user message edit and resend', async () => {
    const wrapper = mountList([{ role: 'user', content: 'old question' }], {
      editingIdx: 0,
      editingText: 'new question',
    });

    await wrapper.find('.ai-edit-confirm').trigger('click');
    expect(wrapper.emitted('confirm-edit')?.[0]).toEqual([0]);

    await wrapper.find('.ai-edit-cancel').trigger('click');
    expect(wrapper.emitted('cancel-edit')).toHaveLength(1);
  });

  it('integrates retry button and copy button inside error assistant card footer', async () => {
    const wrapper = mountList(
      [
        {
          role: 'assistant',
          content: 'Error: HTTP 500',
          timestamp: Date.now(),
          meta: { elapsedMs: 120 },
        },
      ],
      {
        isErrorMessage: () => true,
        formAutoFillEnabled: true,
      },
    );

    expect(wrapper.find('.ai-assistant-card.is-error').exists()).toBe(true);
    expect(wrapper.find('.ai-msg-form-fill').exists()).toBe(false);
    expect(wrapper.find('.ai-msg-regenerate').exists()).toBe(false);
    await wrapper.find('.ai-msg-footer .ai-retry-btn').trigger('click');
    expect(wrapper.emitted('retry-last-error')?.[0]).toEqual([0]);
  });
});
