import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { reactive } from 'vue';
import { __clearApiCachesForTests } from '../utils/api';
import AiAssistant from './AiAssistant.vue';

const header = '| 客户 | 订单金额 | 净收款 | 笔数 |\n| --- | --- | --- | --- |';
const row = '| 清和书社 | 429.00 | 503.01 | 01 |';
const table = header + '\n' + row;
const question = '查库：只看上个月华东 2 人的订单和净收款';
function event(data: string) {
  return (
    data
      .split('\n')
      .map((line) => 'data: ' + line)
      .join('\n') + '\n\n'
  );
}
const sse = (data: string) =>
  new Response(event(data), { headers: { 'Content-Type': 'text/event-stream' } });
const calls: Record<string, unknown>[] = [];
let stream: () => Response;
const remove: Array<() => void> = [];
beforeEach(() => {
  localStorage.clear();
  __clearApiCachesForTests();
  calls.length = 0;
  stream = () => sse(table);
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
        calls.push(JSON.parse(String(init.body)));
        return stream();
      }
      return Response.json({ success: true, models: ['local'], defaultModel: 'local' });
    }),
  );
});
afterEach(() => {
  for (const dispose of remove.splice(0)) dispose();
  vi.unstubAllGlobals();
  localStorage.clear();
});
async function open(text = question, extra: Record<string, unknown> = {}, onSend?: () => void) {
  const options = reactive({
    locale: 'zh',
    baseUrl: '/ai-assistant',
    tenantId: 'red',
    accessToken: 'test-only',
    persistHistory: true,
    ...extra,
  });
  const wrapper = mount(AiAssistant, {
    props: { onSend },
    attachTo: document.body,
    global: { provide: { 'ai-assistant-options': options } },
  });
  remove.push(() => wrapper.unmount());
  await wrapper.get('.ai-fab').trigger('click', { detail: 0 });
  await flushPromises();
  const input = wrapper.get('.ai-footer-textarea');
  if (text) {
    await input.setValue(text);
    await input.trigger('keydown', { key: 'Enter' });
  }
  await flushPromises();
  return { wrapper, input, options };
}

describe('explicit private database replies', () => {
  it('sorts exact cents on this page and opens the selected record without changing headers', async () => {
    const values = ['9007199254740992.02', '9007199254740992.01', '-0.01', '+000.00', '—', '-99'];
    stream = () =>
      sse([header, ...values.map((v, i) => '| 客户' + i + ' | ' + v + ' | 0 | 1 |')].join('\n'));
    const { wrapper } = await open();
    const card = wrapper.get('.ai-db-result');
    await card.get('.ai-db-modes button:last-child').trigger('click');
    const sort = card.get('th:nth-child(2) button');
    const amounts = () => card.findAll('tbody td:nth-child(2)').map((cell) => cell.text());
    await sort.trigger('click');
    expect(amounts()).toEqual([
      '-0.01',
      '+000.00',
      '9007199254740992.01',
      '9007199254740992.02',
      '—',
    ]);
    expect(sort.text()).toBe('订单金额');
    expect(card.get('th:nth-child(2)').attributes('aria-sort')).toBe('ascending');
    await sort.trigger('click');
    expect(amounts()).toEqual([
      '9007199254740992.02',
      '9007199254740992.01',
      '+000.00',
      '-0.01',
      '—',
    ]);
    expect(card.get('th:nth-child(2)').attributes('aria-sort')).toBe('descending');
    await sort.trigger('click');
    expect(amounts()).toEqual(values.slice(0, 5));
    await sort.trigger('click');
    await card.get('tbody tr:first-child .ai-db-drill').trigger('click');
    expect(card.get('dd').text()).toBe('客户2');
    expect(calls).toHaveLength(1);
  });
  it('preserves equal values and sorts signed decimals of different lengths', async () => {
    const values = ['-0', '0.000', '-010.01', '-10.1', '+2.003'];
    stream = () =>
      sse([header, ...values.map((v, i) => '| 客户' + i + ' | ' + v + ' | 0 | 1 |')].join('\n'));
    const { wrapper } = await open();
    const card = wrapper.get('.ai-db-result');
    await card.get('.ai-db-modes button:last-child').trigger('click');
    await card.get('th:nth-child(2) button').trigger('click');
    expect(card.findAll('tbody td:nth-child(2)').map((cell) => cell.text())).toEqual([
      '-10.1',
      '-010.01',
      '-0',
      '0.000',
      '+2.003',
    ]);
  });
  it('keeps the full unsent draft instead of losing the last date and headcount', async () => {
    const { input, wrapper } = await open('', { maxUserMessageChars: 15 });
    const prompt = '上海出差的住宿标准，截至2025-07-01，2人同行';
    await input.setValue(prompt);
    expect(wrapper.get('.ai-send').attributes('disabled')).toBeDefined();
    await input.trigger('keydown', { key: 'Enter' });
    await flushPromises();
    expect(calls).toHaveLength(0);
    expect((input.element as HTMLTextAreaElement).value).toBe(prompt);
    await input.setValue('上海住宿2人同行');
    await input.trigger('keydown', { key: 'Enter' });
    await flushPromises();
    expect(calls[0].text).toBe('上海住宿2人同行');
  });
  it('omits history and session memory if the host disables conversation context', async () => {
    stream = () => sse('上海2人');
    const { input, wrapper } = await open('上海住宿', { maxHistoryChars: 0 });
    await input.setValue('那餐补呢？');
    expect(wrapper.find('.ai-context').exists()).toBe(false);
    await input.trigger('keydown', { key: 'Enter' });
    await flushPromises();
    for (const request of calls) {
      expect(request).not.toHaveProperty('history');
      expect(request).not.toHaveProperty('sessionId');
    }
    expect(wrapper.find('.ai-suggestion').exists()).toBe(false);
  });
  it('never offers the wrong answer as the target of a shortcut after asking separately', async () => {
    stream = () => sse('先前的回答');
    const { input, wrapper } = await open('上海住宿');
    await input.setValue('另一份资料');
    await wrapper.get('.ai-context-switch').trigger('click');
    await input.trigger('keydown', { key: 'Enter' });
    await flushPromises();
    expect(wrapper.find('.ai-suggestion').exists()).toBe(false);
  });
  it('starts a fresh conversation without prior prompts, draft or file after a change of tenant', async () => {
    stream = () => sse('北区账单');
    const { wrapper, input, options } = await open('北区账单问题');
    const firstSession = calls[0].sessionId;
    expect(firstSession).toBeTruthy();
    await input.setValue('北区草稿');
    wrapper
      .getComponent({ name: 'ChatInputArea' })
      .vm.$emit('file-select', new File(['x'], 'north.txt'));
    options.tenantId = 'blue';
    await flushPromises();
    expect(wrapper.vm.messages).toHaveLength(0);
    expect(wrapper.text()).not.toMatch(/北区|north.txt/);
    const fresh = wrapper.get('.ai-footer-textarea');
    expect((fresh.element as HTMLTextAreaElement).value).toBe('');
    await fresh.trigger('keydown', { key: 'ArrowUp' });
    expect((fresh.element as HTMLTextAreaElement).value).toBe('');
    await fresh.setValue('南区问题');
    await fresh.trigger('keydown', { key: 'Enter' });
    await flushPromises();
    expect(calls[1].sessionId).not.toBe(firstSession);
    expect(JSON.stringify(calls[1])).not.toContain('北区');
    expect(JSON.stringify(localStorage)).not.toMatch(/北区|南区|north.txt/);
  });
  it('does not restore or overwrite unpartitioned history in an account-bound widget', async () => {
    const existing = {
      'ai-assistant-sessions': JSON.stringify([
        { id: 'other-session', title: '其他用户', messages: [] },
      ]),
      'ai-assistant-history': JSON.stringify([{ role: 'user', content: '保留旧记录' }]),
      'ai-assistant.prompt-history.v1': JSON.stringify(['以前的问题']),
    };
    for (const [name, value] of Object.entries(existing)) localStorage.setItem(name, value);
    const { wrapper, input } = await open('');
    expect(wrapper.text()).not.toMatch(/保留旧记录|其他用户/);
    await input.trigger('keydown', { key: 'ArrowUp' });
    expect((input.element as HTMLTextAreaElement).value).toBe('');
    await input.setValue('本轮的问题');
    await input.trigger('keydown', { key: 'Enter' });
    await flushPromises();
    expect(calls[0].sessionId).not.toBe('other-session');
    expect(JSON.stringify(calls[0])).not.toContain('保留旧记录');
    remove.pop()?.();
    for (const [name, value] of Object.entries(existing))
      expect(localStorage.getItem(name)).toBe(value);
  });
  it('invalidates a pending response immediately and keeps the replacement request active', async () => {
    const { wrapper, input, options } = await open('');
    const responses: Array<(response: Response) => void> = [];
    vi.mocked(fetch).mockImplementation(async (url) => {
      if (String(url).endsWith('/stream'))
        return new Promise<Response>((resolve) => responses.push(resolve));
      return Response.json({ success: true, models: ['local'] });
    });
    await input.setValue('old');
    await input.trigger('keydown', { key: 'Enter' });
    await flushPromises();
    options.accessToken = 'second';
    await flushPromises();
    expect(wrapper.find('.ai-msg-stop').exists()).toBe(false);
    const fresh = wrapper.get('.ai-footer-textarea');
    await fresh.setValue('new');
    await fresh.trigger('keydown', { key: 'Enter' });
    await flushPromises();
    expect(responses).toHaveLength(2);
    responses[0](sse('old answer'));
    await flushPromises();
    expect(wrapper.find('.ai-msg-stop').exists()).toBe(true);
    expect(wrapper.text()).not.toContain('old answer');
    responses[1](sse('new answer'));
    await flushPromises();
    expect(wrapper.vm.messages.map((m) => m.content)).toEqual(['new', 'new answer']);
  });
  it('detaches a pending upload before the next login starts a stream', async () => {
    const { wrapper, input, options } = await open('');
    let completeUpload!: (response: Response) => void;
    let completeStream!: (response: Response) => void;
    let signal: AbortSignal | undefined | null;
    vi.mocked(fetch).mockImplementation(async (url, init) => {
      if (String(url).endsWith('/file/summarize'))
        return new Promise<Response>((resolve) => {
          completeUpload = resolve;
        });
      if (String(url).endsWith('/stream')) {
        signal = init?.signal;
        return new Promise<Response>((resolve) => {
          completeStream = resolve;
        });
      }
      return Response.json({ success: true, models: ['local'] });
    });
    wrapper
      .getComponent({ name: 'ChatInputArea' })
      .vm.$emit('file-select', new File(['synthetic'], 'old.txt'));
    await input.setValue('总结附件');
    await input.trigger('keydown', { key: 'Enter' });
    await flushPromises();
    options.tenantId = 'blue';
    await flushPromises();
    const next = wrapper.get('.ai-footer-textarea');
    await next.setValue('new');
    await next.trigger('keydown', { key: 'Enter' });
    await flushPromises();
    expect(completeStream).toBeTypeOf('function');
    completeUpload(Response.json({ success: true, result: '旧文件内容' }));
    await flushPromises();
    expect(wrapper.text()).not.toMatch(/旧文件内容|old.txt/);
    expect(wrapper.find('.ai-msg-stop').exists()).toBe(true);
    expect(signal?.aborted).toBe(false);
    completeStream(sse('fresh'));
    await flushPromises();
    expect(wrapper.vm.messages.map((m) => m.content)).toEqual(['new', 'fresh']);
  });
  it('permits a new query immediately on stop even if the old stream adapter stays open', async () => {
    const { wrapper, input } = await open('');
    const replies: Array<(response: Response) => void> = [];
    vi.mocked(fetch).mockImplementation(
      () => new Promise<Response>((resolve) => replies.push(resolve)),
    );
    await input.setValue(question);
    await input.trigger('keydown', { key: 'Enter' });
    await flushPromises();
    await wrapper.get('.ai-msg-stop').trigger('click');
    expect(wrapper.text()).toContain('查询已停止');
    await input.setValue('重新提问');
    await input.trigger('keydown', { key: 'Enter' });
    await flushPromises();
    expect(replies).toHaveLength(2);
    replies[0](sse(table));
    await flushPromises();
    expect(wrapper.text()).not.toContain('清和书社');
    expect(wrapper.find('.ai-msg-stop').exists()).toBe(true);
    replies[1](sse('新的回答'));
    await flushPromises();
    expect(wrapper.emitted('response')).toEqual([['新的回答']]);
  });
  it('does not send credentials or queries to the previous browser connection', async () => {
    const key = 'ai-assistant-connection-config-v1';
    const legacy = JSON.stringify({
      mode: 'backend',
      backendBaseUrl: '/old',
      backendToken: 'old-login',
    });
    localStorage.setItem(key, legacy);
    const { wrapper, options } = await open();
    expect(wrapper.get('.ai-db-result').exists()).toBe(true);
    expect(vi.mocked(fetch).mock.calls.map(([url]) => url)).toEqual([
      '/ai-assistant/models',
      '/ai-assistant/stream',
    ]);
    for (const [, init] of vi.mocked(fetch).mock.calls) {
      expect(init?.headers).toMatchObject({ 'X-Tenant-Id': 'red', 'X-AI-Token': 'test-only' });
    }
    options.tenantId = 'green';
    options.accessToken = 'next-login';
    await flushPromises();
    expect(vi.mocked(fetch).mock.calls.at(-1)?.[1]?.headers).toMatchObject({
      'X-Tenant-Id': 'green',
      'X-AI-Token': 'next-login',
    });
    expect(localStorage.getItem(key)).toBe(legacy);
  });
  it('leaves database entities inert and retains cents, literal markup and leading zeros', async () => {
    stream = () =>
      sse(
        header + '\n| &#60;img src=x&#62; &#124; &#38;#60; | 9007199254740992.01 | -0.05 | 001 |',
      );
    const { wrapper } = await open();
    const card = wrapper.get('.ai-db-result');
    expect(card.find('img').exists()).toBe(false);
    expect(card.findAll('dd').map((d) => d.text())).toEqual([
      '<img src=x> | &#60;',
      '9007199254740992.01',
      '-0.05',
      '001',
    ]);
  });
  it('does not offer a prompt that could convert a query draft into ordinary chat', async () => {
    const { wrapper, input } = await open('');
    await input.setValue(question);
    expect(wrapper.find('.ai-suggestion').exists()).toBe(false);
    expect(calls).toHaveLength(0);
    await input.setValue('公开问题');
    expect(wrapper.find('.ai-suggestion').exists()).toBe(true);
  });
  it.each([
    header,
    header + '\n| 清和书社 | 10 |',
    header + '\n' + Array(101).fill(row).join('\n'),
  ])('rejects incomplete or out-of-contract tables %#', async (reply) => {
    stream = () => sse(reply);
    const { wrapper } = await open();
    expect(wrapper.find('.ai-db-result').exists()).toBe(false);
    expect(wrapper.text()).toContain('查询结果不完整');
    expect(wrapper.text()).not.toContain('清和书社');
    expect(wrapper.emitted('response')).toBeUndefined();
  });
  it('distinguishes the returned row limit from local search matches', async () => {
    stream = () =>
      sse(
        header +
          '\n' +
          Array.from({ length: 100 }, (_, i) =>
            row.replace('清和书社', '客户' + String(i).padStart(3, '0')),
          ).join('\n'),
      );
    const { wrapper } = await open();
    const card = wrapper.get('.ai-db-result');
    expect(card.get('.ai-db-limit').text()).toContain('可能还有更多');
    await card.get('input').setValue('客户099');
    expect(card.get('.ai-db-size').text()).toContain('100');
    expect(card.get('.ai-db-search').text()).toContain('1 行');
    expect(card.text()).toContain('客户099');
    expect(calls).toHaveLength(1);
  });
  it.each([question, '稍后回复这条普通问题'])(
    'drops a late stream for %s after identity changes',
    async (text) => {
      const { input, wrapper, options } = await open();
      const cancel = vi.fn();
      let controller!: ReadableStreamDefaultController<Uint8Array>;
      stream = () =>
        new Response(
          new ReadableStream<Uint8Array>({
            start(c) {
              controller = c;
            },
            cancel,
          }),
          { headers: { 'content-type': 'text/event-stream' } },
        );
      await input.setValue(text);
      await input.trigger('keydown', { key: 'Enter' });
      await flushPromises();
      const signal = vi
        .mocked(fetch)
        .mock.calls.findLast(([url]) => String(url).endsWith('/stream'))?.[1]?.signal;
      // Queue a read, then change identity before the reader can publish it.
      controller.enqueue(new TextEncoder().encode(event('旧身份的迟到结果')));
      options.tenantId = 'other';
      await flushPromises();
      expect(cancel).toHaveBeenCalledTimes(1);
      expect(signal?.aborted).toBe(true);
      expect(JSON.stringify(wrapper.emitted('response'))).not.toContain('旧身份的迟到结果');
      expect(
        wrapper.vm.messages.every(
          (m) => m && !m.content.includes('旧身份') && m.meta?.historyScope !== 'database',
        ),
      ).toBe(true);
      expect(Object.keys(wrapper.vm.messages)).toHaveLength(wrapper.vm.messages.length);
    },
  );
  it('suppresses the old file result after the host rotates its token', async () => {
    const { input, wrapper, options } = await open();
    let complete!: (response: Response) => void;
    const pending = new Promise<Response>((resolve) => {
      complete = resolve;
    });
    vi.mocked(fetch).mockImplementationOnce(() => pending);
    wrapper
      .getComponent({ name: 'ChatInputArea' })
      .vm.$emit('file-select', new File(['text'], 'report.txt'));
    await input.setValue('核对附件');
    await input.trigger('keydown', { key: 'Enter' });
    await flushPromises();
    const upload = vi.mocked(fetch).mock.calls.find(([url]) => String(url).includes('/file/'));
    expect(upload).toBeTruthy();
    options.accessToken = 'replaced';
    complete(Response.json({ success: true, result: '旧文件的迟到内容' }));
    await flushPromises();
    expect(upload?.[1]?.signal?.aborted).toBe(true);
    expect(JSON.stringify(wrapper.emitted('response'))).not.toContain('旧文件的迟到内容');
    expect(wrapper.text()).not.toContain('旧文件的迟到内容');
  });
  it('does not start a file transfer on a new identity after the send hook', async () => {
    let rotate = () => {};
    const { input, wrapper, options } = await open('', {}, () => rotate());
    rotate = () => {
      options.tenantId = 'other';
    };
    wrapper
      .getComponent({ name: 'ChatInputArea' })
      .vm.$emit('file-select', new File(['text'], 'private.txt'));
    await input.setValue('核对该附件');
    await input.trigger('keydown', { key: 'Enter' });
    await flushPromises();
    expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url).includes('/file/'))).toBe(false);
  });
  it('can cancel, edit and requery without losing an inventory verb or exposing partial rows', async () => {
    const cancel = vi.fn();
    stream = () =>
      new Response(
        new ReadableStream<Uint8Array>({
          start(c) {
            c.enqueue(new TextEncoder().encode(event(table)));
          },
          cancel,
        }),
        { headers: { 'content-type': 'text/event-stream' } },
      );
    const { wrapper } = await open('查库：查库存低于 20 件的商品');
    expect(wrapper.text()).not.toContain('清和书社');
    await wrapper.get('.ai-msg-stop').trigger('click');
    await flushPromises();
    expect(cancel).toHaveBeenCalledTimes(1);
    expect(wrapper.text()).toContain('查询已停止');
    expect(wrapper.emitted('response')).toBeUndefined();
    await wrapper.get('.ai-db-revise').trigger('click');
    stream = () => sse(table);
    await wrapper.get('.ai-db-submit').trigger('click');
    await flushPromises();
    expect(calls[1]?.text).toBe(calls[0]?.text);
    expect(wrapper.get('.ai-db-result').text()).toContain('429.00');
  });
  it('clears query results and a pending query on pagehide, keeping ordinary drafts intact', async () => {
    const { wrapper, input } = await open();
    await input.setValue('普通草稿');
    await wrapper.get('.ai-db-revise').trigger('click');
    window.dispatchEvent(new Event('pagehide'));
    await flushPromises();
    expect(wrapper.vm.messages).toHaveLength(0);
    expect(wrapper.find('.ai-db-edit').exists()).toBe(false);
    expect((wrapper.get('.ai-footer-textarea').element as HTMLTextAreaElement).value).toBe(
      '普通草稿',
    );
  });
  it.each([1, 4, 15])(
    'does not cut off filters at a %i-character host limit',
    async (maxUserMessageChars) => {
      const { wrapper, input } = await open(question, { maxUserMessageChars });
      expect(calls).toHaveLength(0);
      expect(wrapper.vm.messages).toHaveLength(0);
      expect((input.element as HTMLTextAreaElement).value).toBe(question);
    },
  );
  it('keeps a pending document separate from a query', async () => {
    const { wrapper, input } = await open('');
    wrapper
      .getComponent({ name: 'ChatInputArea' })
      .vm.$emit('file-select', new File(['text'], 'test.txt'));
    await input.setValue(question);
    await input.trigger('keydown', { key: 'Enter' });
    await flushPromises();
    expect(wrapper.find('.ai-pending-file').exists()).toBe(true);
    expect((input.element as HTMLTextAreaElement).value).toBe(question);
    expect(wrapper.vm.messages).toHaveLength(0);
    expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url).includes('/file/'))).toBe(false);
  });
  it('does not dispatch under a replacement identity in a synchronous send callback', async () => {
    let rotate = () => {};
    const { wrapper, input, options } = await open('', {}, () => rotate());
    rotate = () => {
      options.accessToken = 'rotated';
    };
    await input.setValue(question);
    await input.trigger('keydown', { key: 'Enter' });
    await flushPromises();
    expect(calls).toHaveLength(0);
    expect(wrapper.vm.messages).toHaveLength(0);
  });
  it('resolves the correct slot when older turns leave memory', async () => {
    stream = () => sse('第一轮');
    const { wrapper, input } = await open('普通问题', { maxMessagesInMemory: 2 });
    stream = () => sse(table);
    await input.setValue(question);
    await input.trigger('keydown', { key: 'Enter' });
    await flushPromises();
    expect(wrapper.vm.messages).toHaveLength(2);
    expect(wrapper.get('.ai-db-result').text()).toContain('429.00');
  });
  it('does not accept an unterminated SSE data frame as a full table', async () => {
    stream = () =>
      new Response(event(table).trimEnd(), { headers: { 'Content-Type': 'text/event-stream' } });
    const { wrapper } = await open();
    expect(wrapper.find('.ai-db-result').exists()).toBe(false);
    expect(wrapper.text()).not.toContain('清和书社');
    expect(wrapper.emitted('response')).toBeUndefined();
  });
  it('clears completed results if a shared login changes its scope key', async () => {
    const knowledge = reactive({ scopeKey: 'test-a' });
    const { wrapper } = await open(question, { knowledge });
    expect(wrapper.get('.ai-db-result').exists()).toBe(true);
    knowledge.scopeKey = 'test-b';
    await flushPromises();
    expect(wrapper.vm.messages).toHaveLength(0);
  });
  it('does not put assistant rows into a later local host snapshot', async () => {
    const { wrapper, input } = await open();
    await input.setValue('/page');
    await input.trigger('keydown', { key: 'Enter' });
    await flushPromises();
    expect(wrapper.vm.messages[3]?.content).not.toContain('清和书社');
    expect(JSON.stringify(localStorage)).not.toContain('清和书社');
  });
  it('keeps 429 and 503 as numbers through the stream, the host event and the UI', async () => {
    const { wrapper } = await open();
    expect(wrapper.vm.messages[1]?.content).toBe(table);
    expect(wrapper.emitted('response')?.[0]).toEqual([table]);
    const result = wrapper.get('.ai-db-result');
    expect(result.text()).toContain('429.00');
    expect(result.text()).toContain('503.01');
    expect(result.text()).toContain('01');
    expect(wrapper.find('.ai-suggestion').exists()).toBe(false);
    expect(calls).toHaveLength(1);
  });
  it('shows a plain question without parsing remote image markup or treating the number as an error', async () => {
    const { wrapper } = await open('查库：订单 429 ![说明](/docs/id.png)');
    expect(wrapper.get('.ai-msg.user').text()).toContain('订单 429');
    expect(wrapper.find('.ai-msg.user img').exists()).toBe(false);
  });
  it('never promotes an ordinary Markdown reply to a private result', async () => {
    stream = () => sse(table.replace('429.00', '128.40').replace('503.01', '-8.20'));
    const { wrapper } = await open('给我一个示例');
    expect(wrapper.find('.ai-db-result').exists()).toBe(false);
    expect(wrapper.find('.ai-suggestion').exists()).toBe(true);
  });
  it('keeps the draft and original result when a corrected question is submitted', async () => {
    const { wrapper, input } = await open();
    await input.setValue('普通草稿');
    await wrapper.get('.ai-db-revise').trigger('click');
    const edit = wrapper.get('.ai-db-edit textarea');
    expect(wrapper.find('.ai-footer-textarea').exists()).toBe(false);
    expect((edit.element as HTMLTextAreaElement).value).toContain('上个月华东 2 人');
    await edit.setValue('只看上个月华南 2 人的订单和净收款');
    await edit.trigger('keydown', { key: 'Enter', isComposing: true });
    expect(calls).toHaveLength(1);
    await wrapper.get('.ai-db-submit').trigger('click');
    await flushPromises();
    expect(calls).toHaveLength(2);
    expect(calls[1]?.text).toMatch(/^查库[：:]\s*只看上个月华南 2 人/);
    expect(calls[1]).not.toHaveProperty('sessionId');
    expect(calls[1]).not.toHaveProperty('pageContext');
    expect(calls[1]).not.toHaveProperty('history');
    expect(wrapper.findAll('.ai-db-result')).toHaveLength(2);
    expect((wrapper.get('.ai-footer-textarea').element as HTMLTextAreaElement).value).toBe(
      '普通草稿',
    );
    const stored = JSON.stringify(localStorage);
    for (const secret of ['清和书社', '华南', '净收款', '华东'])
      expect(stored).not.toContain(secret);
  });
  it('opens and cancels the local editor for a clarification without a second request', async () => {
    stream = () => sse('直接合并多条明细可能会重复计算。你想按哪种记录统计？');
    const { wrapper, input } = await open('/db 本月有多少笔？');
    await input.setValue('保留这份草稿');
    const trigger = wrapper.get('.ai-db-revise');
    await trigger.trigger('click');
    const edit = wrapper.get('.ai-db-edit textarea');
    expect(document.activeElement).toBe(edit.element);
    await edit.trigger('keydown', { key: 'Escape' });
    await flushPromises();
    expect(wrapper.find('.ai-db-edit').exists()).toBe(false);
    expect(wrapper.find('.ai-panel').exists()).toBe(true);
    expect(document.activeElement).toBe(trigger.element);
    expect((wrapper.get('.ai-footer-textarea').element as HTMLTextAreaElement).value).toBe(
      '保留这份草稿',
    );
    expect(calls).toHaveLength(1);
  });
  it('never converts an interrupted table into a completed answer', async () => {
    stream = () =>
      new Response(event(table) + event('[DATABASE_PERMISSION_ERROR] 已撤权 internal-detail'), {
        headers: { 'Content-Type': 'text/event-stream' },
      });
    const { wrapper } = await open();
    expect(wrapper.find('.ai-db-result').exists()).toBe(false);
    expect(wrapper.text()).not.toContain('清和书社');
    expect(wrapper.get('.ai-msg.assistant').text()).toContain('登录或权限已变化');
    expect(wrapper.text()).not.toContain('internal-detail');
    expect(wrapper.emitted('response')).toBeUndefined();
  });
  it.each(['accessToken', 'tenantId', 'baseUrl'] as const)(
    'forgets private rows and the correction on %s change',
    async (key) => {
      const { wrapper, options } = await open();
      await wrapper.get('.ai-db-revise').trigger('click');
      await wrapper.get('.ai-db-edit textarea').setValue('不应跨身份');
      options[key] = 'changed';
      await flushPromises();
      expect(wrapper.find('.ai-db-edit').exists()).toBe(false);
      expect(wrapper.vm.messages).toHaveLength(0);
      expect(wrapper.text()).not.toContain('清和书社');
      expect(calls).toHaveLength(1);
    },
  );
});
