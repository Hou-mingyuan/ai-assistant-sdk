import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { nextTick, reactive } from 'vue';
import { __clearApiCachesForTests } from '../utils/api';
import AiAssistant from './AiAssistant.vue';
import {
  loadPersistedMessages,
  persistableChatHistory,
} from '../composables/useChatHistoryPersistence';
import { useMultiSession } from '../composables/useMultiSession';

const sent: Record<string, unknown>[] = [];
const question = '请分析当前页面，核对金额和人数';
const answer = 'FIXTURE-PAGE-ANSWER';
let dispose = () => {};
beforeEach(() => {
  __clearApiCachesForTests();
  localStorage.clear();
  sent.length = 0;
  window.history.replaceState(null, '', '/team/view-PRIVATE?auth=PRIVATE-QUERY#PRIVATE-HASH');
  document.body.innerHTML =
    '<main><p id="record">出差3人，2晚，金额 145.23 元<span data-ai-private>PRIVATE-MARKED</span><span hidden>PRIVATE-HIDE</span></p><p>OTHER-REGION</p><textarea>PRIVATE-FORM</textarea></main>';
  vi.stubGlobal('matchMedia', () => ({
    matches: false,
    addEventListener: vi.fn(),
    removeEventListener: vi.fn(),
    addListener: vi.fn(),
    removeListener: vi.fn(),
  }));
  vi.stubGlobal(
    'fetch',
    vi.fn(async (url: string, init: RequestInit) => {
      if (String(url).endsWith('/stream')) {
        sent.push(JSON.parse(String(init.body)));
        return new Response('data: ' + answer + '\n\ndata: [DONE]\n\n', {
          headers: { 'Content-Type': 'text/event-stream' },
        });
      }
      if (String(url).endsWith('/models'))
        return Response.json({ success: true, models: ['local'], defaultModel: 'local' });
      throw new Error('Disallowed test request');
    }),
  );
});
afterEach(() => {
  dispose();
  vi.unstubAllGlobals();
  window.history.replaceState(null, '', '/');
  document.body.replaceChildren();
  localStorage.clear();
});

async function start(extra: Record<string, unknown> = {}) {
  const config = reactive({
    locale: 'zh',
    baseUrl: '/ai-assistant',
    pageContextBlocks: [{ selector: '#record', label: '出差单' }],
    smartPageContext: true,
    persistHistory: true,
    scopeKey: undefined as string | undefined,
    ...extra,
  });
  const vm = mount(AiAssistant, {
    attachTo: document.body,
    global: { provide: { 'ai-assistant-options': config } },
  });
  dispose = () => vm.unmount();
  await vm.get('.ai-fab').trigger('click', { detail: 0 });
  await flushPromises();
  const input = vm.get('.ai-footer-textarea');
  const enter = async () => {
    await input.trigger('keydown', { key: 'Enter' });
    await flushPromises();
  };
  const pick = async () => {
    await vm.get('.ai-page-review-toggle').trigger('click');
    await nextTick();
  };
  const approve = async () => {
    await vm.get('.ai-page-approve').trigger('click');
    await nextTick();
  };
  return {
    vm,
    config,
    input,
    enter,
    pick,
    approve,
    editor: () => vm.get('.ai-page-review-body textarea'),
  };
}
describe('one-turn page consent on the actual floating assistant', () => {
  it('requires review for page analysis, sends exactly the edited text once, and forgets both sides', async () => {
    const { vm, input, enter, editor, approve } = await start();
    await input.setValue(question);
    expect(vm.text()).toContain('未附上');
    await enter();
    expect(sent).toHaveLength(0);
    expect(document.activeElement).toBe(editor().element);
    expect(vm.get('.ai-send').attributes('disabled')).toBeDefined();
    const before = (editor().element as HTMLTextAreaElement).value;
    expect(before).toContain('145.23');
    expect(before).not.toMatch(/PRIVATE|OTHER-REGION/);
    const edited = '只分享 3人、2晚';
    await editor().setValue(edited);
    await approve();
    expect(sent).toHaveLength(0);
    expect((input.element as HTMLTextAreaElement).value).toBe(question);
    expect(document.activeElement).toBe(input.element);
    await enter();
    expect(sent).toHaveLength(1);
    expect(sent[0].pageContext).toBe(edited);
    expect(sent[0]).not.toHaveProperty('sessionId');
    expect(sent[0]).not.toHaveProperty('webSearch');
    expect(JSON.stringify(sent[0])).not.toMatch(/145\.23|PRIVATE|OTHER-REGION/);
    expect(persistableChatHistory(vm.vm.messages)).toEqual([]);
    expect(JSON.stringify(vm.vm.messages)).not.toContain(edited);
    await input.setValue('接着问一个普通问题');
    await enter();
    expect(sent).toHaveLength(2);
    expect(sent[1]).not.toHaveProperty('pageContext');
    expect(JSON.stringify(sent[1])).not.toContain(answer);
    expect(JSON.stringify(localStorage)).not.toContain(edited);
  });
  it('never sends configured page text with an unrelated long message', async () => {
    const { input, enter } = await start();
    await input.setValue('请详细分析这段单独提供的公开文字。'.repeat(3));
    await enter();
    expect(sent[0]).not.toHaveProperty('pageContext');
    expect(JSON.stringify(sent)).not.toMatch(/145.23|PRIVATE|OTHER-REGION/);
  });
  it('blocks stale selections until the new page has been reviewed', async () => {
    const { vm, input, pick, enter, approve, editor } = await start();
    await input.setValue(question);
    await pick();
    const source = document.querySelector('#record')!;
    source.textContent = '第二版，金额 345.67 元';
    await approve();
    expect(vm.get('.ai-page-changed').text()).toContain('页面内容已变化');
    expect((editor().element as HTMLTextAreaElement).value).toContain('第二版');
    await approve();
    source.textContent = '第三版，金额 888.01 元';
    await enter();
    expect(sent).toHaveLength(0);
    expect((editor().element as HTMLTextAreaElement).value).toContain('第三版');
    await approve();
    await enter();
    expect(sent[0].pageContext).toContain('888.01');
    expect(sent[0].pageContext).not.toMatch(/145.23|345.67/);
  });
  it.each(['#missing', '[bad', 'main [hidden]'])(
    'does not fall back to the body for %s',
    async (selector) => {
      const { vm, input, enter } = await start({
        pageContextBlocks: [{ selector, label: 'not here' }],
      });
      await input.setValue(question);
      await enter();
      expect(sent).toHaveLength(0);
      expect(vm.get('.ai-page-review-body').text()).toContain('没有找到');
      expect(vm.find('.ai-page-approve').exists()).toBe(false);
      await vm.get('.ai-page-skip').trigger('click');
      expect(sent).toHaveLength(0);
      await enter();
      expect(sent).toHaveLength(1);
      expect(sent[0]).not.toHaveProperty('pageContext');
    },
  );
  it('does not silently transfer approval to a replacement question', async () => {
    const { input, enter, vm, approve } = await start();
    await input.setValue(question);
    await enter();
    await approve();
    await input.setValue('改问另一张单据');
    expect(vm.find('.ai-page-remove').exists()).toBe(false);
    await enter();
    expect(sent).toHaveLength(1);
    expect(sent[0]).not.toHaveProperty('pageContext');
  });

  it('does not restore deleted text when escaping a reopened review', async () => {
    const { input, enter, vm, pick, editor, approve } = await start();
    await input.setValue(question);
    await pick();
    await approve();
    await pick();
    await editor().setValue('去掉金额');
    await editor().trigger('keydown', { key: 'Escape' });
    expect(vm.find('.ai-page-remove').exists()).toBe(false);
    await enter();
    expect(sent).toHaveLength(0);
    expect(vm.find('.ai-page-review-body').exists()).toBe(true);
  });

  it('does not persist local snapshots or send them as follow-up history', async () => {
    const { vm, input, enter } = await start();
    await input.setValue('/page');
    await enter();
    expect(sent).toHaveLength(0);
    expect(vm.vm.messages.at(-1)?.content).toContain('145.23');
    expect(persistableChatHistory(vm.vm.messages)).toEqual([]);
    await input.setValue('普通聊天');
    await enter();
    expect(JSON.stringify(sent)).not.toContain('145.23');
  });
  it('reopens a fresh review on regenerate and does not send again or replace a draft', async () => {
    const { vm, input, enter, approve } = await start();
    await input.setValue(question);
    await enter();
    await approve();
    await enter();
    await input.setValue('未发送的草稿');
    await vm.get('.ai-msg-regenerate').trigger('click');
    expect((input.element as HTMLTextAreaElement).value).toBe('未发送的草稿');
    expect(sent).toHaveLength(1);
    await input.setValue('');
    await vm.get('.ai-msg-regenerate').trigger('click');
    await flushPromises();
    expect((input.element as HTMLTextAreaElement).value).toBe(question);
    expect(vm.get('.ai-page-review-body').exists()).toBe(true);
    expect(sent).toHaveLength(1);
  });
  it('clears reviewed and unsent text on account switch', async () => {
    const { vm, input, config, enter, approve } = await start({ scopeKey: 'one' });
    await input.setValue(question);
    await enter();
    await approve();
    expect(vm.get('.ai-page-review').text()).toContain('已附');
    config.scopeKey = 'two';
    await flushPromises();
    expect(vm.find('.ai-page-review').exists()).toBe(false);
    expect(vm.get<HTMLTextAreaElement>('.ai-footer-textarea').element.value).toBe('');
    expect(sent).toHaveLength(0);
  });
  it('retains ordinary messages while purging private turns from a session with a malformed title', () => {
    const keep = { role: 'user', content: '普通提问' };
    const privateTurn = {
      role: 'user',
      content: 'old-page',
      request: { kind: 'chat', payload: { pageContext: 'secret-body' } },
    };
    localStorage.setItem(
      'legacy-test',
      JSON.stringify([
        { id: 'damaged', title: { old: true }, messages: [keep, privateTurn] },
        { id: 'other', title: 'other', messages: [keep] },
      ]),
    );
    const session = useMultiSession('legacy-test');
    expect(session.sessions.value).toMatchObject([
      { id: 'damaged', title: '', messages: [keep] },
      { id: 'other', title: 'other', messages: [keep] },
    ]);
    expect(localStorage.getItem('legacy-test')).not.toContain('secret-body');
  });
  it('excludes old request page data on storage load and when a question was evicted', () => {
    const stale = [
      {
        role: 'user',
        content: 'old',
        request: { kind: 'chat', payload: { pageContext: 'secret-page' } },
      },
      { role: 'assistant', content: 'derived-answer' },
    ];
    localStorage.setItem('test', JSON.stringify(stale));
    expect(loadPersistedMessages(true, 'test')).toEqual([]);
    expect(localStorage.getItem('test')).toBe('[]');
    localStorage.setItem(
      'sessions',
      JSON.stringify([{ id: 'legacy', title: 'old', messages: stale }]),
    );
    const session = useMultiSession('sessions');
    expect(session.sessions.value.find((s) => s.id === 'legacy')?.messages).toEqual([]);
    expect(JSON.stringify(localStorage)).not.toContain('secret-page');
    expect(
      persistableChatHistory([
        { role: 'assistant', content: 'reply', meta: { historyScope: 'page' } },
      ]),
    ).toEqual([]);
  });
});
