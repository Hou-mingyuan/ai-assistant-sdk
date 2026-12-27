import { flushPromises, mount } from '@vue/test-utils';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import AiAssistant from './AiAssistant.vue';
import { __clearApiCachesForTests, type ChatPayload } from '../utils/api';

const sessions = 'ai-assistant-sessions';
const history = 'ai-assistant-history';
const prompts = 'ai-assistant.prompt-history.v1';
const requests: ChatPayload[] = [];
const cleanup = new Set<() => void>();

beforeEach(() => {
  localStorage.clear();
  __clearApiCachesForTests();
  requests.length = 0;
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
  vi.stubGlobal('matchMedia', () => ({
    matches: false,
    addEventListener: vi.fn(),
    removeEventListener: vi.fn(),
  }));
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
    if (!String(url).endsWith('/stream'))
      return Response.json({ success: true, models: ['local'], defaultModel: 'local' });
    const payload: ChatPayload = JSON.parse(String(init.body));
    requests.push(payload);
    return new Response('data: 答复 ' + payload.text + '\n\n', {
      headers: { 'Content-Type': 'text/event-stream' },
    });
  });
});

afterEach(() => {
  for (const dispose of cleanup) dispose();
  vi.clearAllTimers();
  vi.useRealTimers();
  vi.unstubAllGlobals();
  localStorage.clear();
});

async function open(extra: Record<string, unknown> = { persistHistory: true }) {
  const options = { locale: 'zh', baseUrl: '/ai-assistant', persistPanelState: false, ...extra };
  const wrapper = mount(AiAssistant, {
    attachTo: document.body,
    global: { provide: { 'ai-assistant-options': options } },
  });
  const close = () => {
    wrapper.unmount();
    cleanup.delete(close);
  };
  cleanup.add(close);
  await wrapper.get('.ai-fab').trigger('click', { detail: 0 });
  await flushPromises();
  const input = wrapper.get('.ai-footer-textarea');
  async function send(text: string, separate = false) {
    await input.setValue(text);
    if (separate) await wrapper.get('.ai-context-switch').trigger('click');
    await input.trigger('keydown', { key: 'Enter' });
    await flushPromises();
    return requests[requests.length - 1];
  }
  async function create() {
    wrapper.getComponent({ name: 'AssistantHeader' }).vm.$emit('start-new-session');
    await flushPromises();
  }
  const transcript = () => wrapper.vm.messages.map((entry) => entry.content);
  const switchBack = () => wrapper.findAll('.ai-session-tab')[1].trigger('click');
  return { wrapper, input, close, send, create, transcript, switchBack };
}

it.each([{}, { persistHistory: false }])(
  'keeps sessions and prompt recall in memory by default %#',
  async (opts) => {
    const app = await open(opts);
    await app.send('新问题');
    await app.input.trigger('keydown', { key: 'ArrowUp' });
    expect((app.input.element as HTMLTextAreaElement).value).toBe('新问题');
    await app.create();
    await app.switchBack();
    expect(app.transcript()).toEqual(['新问题', '答复 新问题']);
    app.close();
    for (const key of [sessions, history, prompts]) expect(localStorage.getItem(key)).toBeNull();
  },
);

it('does not import or replace old shared keys while persistence is off', async () => {
  const rows = [{ role: 'user', content: '旧问题' }];
  const stored = {
    [sessions]: JSON.stringify([{ id: 'old-id', title: '旧标题', messages: rows }]),
    [history]: JSON.stringify(rows),
    [prompts]: JSON.stringify(['旧问题']),
  };
  for (const [key, value] of Object.entries(stored)) localStorage.setItem(key, value);
  const app = await open({ persistHistory: false });
  await app.input.trigger('keydown', { key: 'ArrowUp' });
  expect((app.input.element as HTMLTextAreaElement).value).toBe('');
  expect(app.transcript()).toEqual([]);
  expect((await app.send('新问题')).sessionId).not.toBe('old-id');
  app.close();
  for (const [key, value] of Object.entries(stored)) expect(localStorage.getItem(key)).toBe(value);
});

it('restores a selected tab with matching history after an equal-length switch and respects deletion', async () => {
  const app = await open();
  const first = await app.send('杭州 2 人');
  await app.create();
  const second = await app.send('青岛 5 人');
  vi.advanceTimersByTime(301);
  await app.switchBack();
  expect(app.transcript()).toEqual(['杭州 2 人', '答复 杭州 2 人']);
  app.close();
  const restored = await open();
  expect(restored.transcript()).toEqual(['杭州 2 人', '答复 杭州 2 人']);
  expect(restored.wrapper.get('.ai-session-tab.active').text()).toContain('杭州');
  const follow = await restored.send('那餐补呢？');
  expect(follow.sessionId).toBe(first.sessionId);
  expect(follow.history?.map((row) => row.content)).toEqual(['杭州 2 人', '答复 杭州 2 人']);
  await restored.wrapper.get('.ai-session-tab.active button').trigger('click');
  restored.close();
  const remaining = await open();
  expect(remaining.transcript()).toEqual(['青岛 5 人', '答复 青岛 5 人']);
  expect((await remaining.send('继续')).sessionId).toBe(second.sessionId);
});

it.each(['pagehide', 'unmount'])(
  'keeps completed text and excludes private results before %s',
  async (event) => {
    const app = await open();
    await app.send('上海 2 人');
    await app.send('另问一轮', true);
    await app.send('/db 私有明细');
    await app.send('补充 3 晚');
    if (event === 'pagehide') window.dispatchEvent(new Event('pagehide'));
    else app.close();
    expect(localStorage.getItem(sessions)).toContain('答复 补充 3 晚');
    expect(JSON.stringify(localStorage)).not.toContain('私有明细');
    const restored = await open();
    expect(restored.transcript()).toEqual([
      '上海 2 人',
      '答复 上海 2 人',
      '另问一轮',
      '答复 另问一轮',
      '补充 3 晚',
      '答复 补充 3 晚',
    ]);
    const follow = await restored.send('下一问');
    expect(follow.history?.map((row) => row.content)).toEqual([
      '上海 2 人',
      '答复 上海 2 人',
      '补充 3 晚',
      '答复 补充 3 晚',
    ]);
  },
);

it('saves a second clear immediately and never reattaches the old title or memory', async () => {
  const app = await open();
  await app.send('旧标题');
  app.wrapper.vm.clearMessages();
  await app.send('临时标题');
  vi.advanceTimersByTime(301);
  app.wrapper.vm.clearMessages();
  expect(localStorage.getItem(sessions)).not.toMatch(/旧标题|临时标题/);
  app.close();
  const restored = await open();
  expect(restored.transcript()).toEqual([]);
  const follow = await restored.send('重新开始');
  expect(follow).not.toHaveProperty('sessionId');
  expect(follow).not.toHaveProperty('history');
});

it('focuses the selected inline editor with its caret at the end', async () => {
  const app = await open();
  await app.send('问题甲');
  await app.send('核对乙的金额 503.01 元');
  await app.wrapper.findAll('.ai-msg-edit')[1].trigger('click');
  await flushPromises();
  const editor = app.wrapper.get<HTMLTextAreaElement>('.ai-edit-textarea').element;
  expect(document.activeElement).toBe(editor);
  expect(editor.value).toBe('核对乙的金额 503.01 元');
  expect(editor.selectionStart).toBe(editor.value.length);
  expect(editor.selectionEnd).toBe(editor.value.length);
});

it.each(['eviction', 'clear', 'regeneration'])(
  'cancels an edit on %s before another file can reuse its row',
  async (reason) => {
    const app = await open(reason === 'eviction' ? { maxMessagesInMemory: 2 } : {});
    const { wrapper } = app;
    if (reason === 'regeneration') await app.send('保留的上一轮');
    await app.send('问题甲');
    const edits = wrapper.findAll('.ai-msg-edit');
    await edits[edits.length - 1].trigger('click');
    await wrapper.get('.ai-edit-textarea').setValue('甲的修订');
    if (reason === 'clear') wrapper.vm.clearMessages();
    if (reason === 'regeneration') await wrapper.findAll('.ai-msg-regenerate')[0].trigger('click');
    await flushPromises();

    const uploads: FormData[] = [];
    const normal = fetch;
    vi.stubGlobal('fetch', (url: string, init: RequestInit) => {
      if (!(init.body instanceof FormData)) return normal(url, init);
      uploads.push(init.body);
      return Promise.resolve(Response.json({ success: true, result: '乙的回答' }));
    });
    const picker = wrapper.get('.ai-footer input[type="file"]');
    Object.defineProperty(picker.element, 'files', {
      value: [new File(['B'], 'B.txt', { type: 'text/plain' })],
      configurable: true,
    });
    await picker.trigger('change');
    await app.send('附件乙的问题');
    const oldIndex = reason === 'regeneration' ? 2 : 0;
    expect(app.transcript()[oldIndex + 1]).toBe('乙的回答');
    expect(wrapper.vm.messages[oldIndex]?.request?.kind).toBe('file');
    expect.soft(wrapper.find('.ai-edit-textarea').exists()).toBe(false);
    // Ignore a late confirmation for the old row even if its index now matches the file.
    wrapper.getComponent({ name: 'MessageList' }).vm.$emit('confirm-edit', oldIndex);
    await flushPromises();
    expect(uploads).toHaveLength(1);
    expect((uploads[0].get('file') as File).name).toBe('B.txt');
    expect(uploads[0].get('question')).toBe('附件乙的问题');
    expect(requests.map((request) => request.text)).not.toContain('甲的修订');
  },
);

it('does not send the old session ID once a pair was evicted by the memory cap', async () => {
  const app = await open({ persistHistory: true, maxMessagesInMemory: 2 });
  expect((await app.send('早期条件')).sessionId).toBeTruthy();
  await app.send('最终条件');
  expect(app.transcript()).toEqual(['最终条件', '答复 最终条件']);
  const follow = await app.send('核对');
  expect(follow.history?.map((row) => row.content)).toEqual(['最终条件', '答复 最终条件']);
  expect(follow).not.toHaveProperty('sessionId');
});

it.each([true, false])(
  'prevents using a clipped amount in a form, restored %s',
  async (afterReload) => {
    const opts = { persistHistory: true, formAutoFill: true, maxTotalCharsInMemory: 10 };
    const first = await open(afterReload ? { persistHistory: true } : opts);
    await first.send('金额 503.01 元');
    expect(first.wrapper.emitted('response')).toEqual([['答复 金额 503.01 元']]);
    if (afterReload) first.close();
    const current = afterReload ? await open(opts) : first;
    expect(current.wrapper.find('.ai-msg-form-fill').exists()).toBe(false);
    expect(current.transcript()).toEqual(['答复 金额 503…']);
    expect(current.wrapper.find('.ai-msg-regenerate').exists()).toBe(false);
    expect(current.wrapper.get('.ai-answer-interrupted').text()).toContain('截短');
    current.close();
    const reopened = await open({ persistHistory: true, formAutoFill: true });
    expect(reopened.wrapper.find('.ai-msg-form-fill').exists()).toBe(false);
    expect(reopened.wrapper.get('.ai-answer-interrupted').text()).toContain('截短');
    const follow = await reopened.send('继续');
    expect(follow).not.toHaveProperty('history');
    expect(follow).not.toHaveProperty('sessionId');
  },
);

it('restores only the retained pairs if the memory cap shrinks between visits', async () => {
  const opened = await open();
  await opened.send('早期条件');
  await opened.send('最新条件');
  opened.close();
  const app = await open({ persistHistory: true, maxTotalCharsInMemory: 11 });
  expect(app.transcript()).toEqual(['最新条件', '答复 最新条件']);
  const follow = await app.send('继续');
  expect(follow.history?.map((row) => row.content)).toEqual(['最新条件', '答复 最新条件']);
  expect(follow).not.toHaveProperty('sessionId');
});

it('does not write a pending response into the destination tab when switching mid-request', async () => {
  const app = await open();
  const original = await app.send('先前主题');
  await app.create();
  const normal = fetch;
  let respond!: (value: Response) => void;
  const pending = new Promise<Response>((resolve) => {
    respond = resolve;
  });
  vi.stubGlobal('fetch', () => pending);
  await app.input.setValue('半途切换');
  await app.input.trigger('keydown', { key: 'Enter' });
  await flushPromises();
  expect(app.wrapper.find('.ai-msg-stop').exists()).toBe(true);
  await app.switchBack();
  vi.stubGlobal('fetch', normal);
  respond(
    new Response('data: 迟到的回答\n\n', { headers: { 'Content-Type': 'text/event-stream' } }),
  );
  await flushPromises();
  expect(app.transcript()).toEqual(['先前主题', '答复 先前主题']);
  app.close();
  const restored = await open();
  expect(restored.transcript()).toEqual(['先前主题', '答复 先前主题']);
  expect((await restored.send('继续')).sessionId).toBe(original.sessionId);
  await restored.wrapper.findAll('.ai-session-tab')[0].trigger('click');
  expect(restored.transcript()).toEqual(['半途切换']);
  const next = await restored.send('新问题');
  expect(next).not.toHaveProperty('history');
  expect(next).not.toHaveProperty('sessionId');
  expect(localStorage.getItem(sessions)).not.toContain('迟到的回答');
});

it('opens unassigned legacy text in its own detached session without aliasing an existing ID', async () => {
  const rows = [
    { role: 'user', content: '独立旧题' },
    { role: 'assistant', content: '独立答复' },
  ];
  localStorage.setItem(history, JSON.stringify(rows));
  localStorage.setItem(
    sessions,
    JSON.stringify([
      { id: 'another', title: '另一个会话', messages: [{ role: 'user', content: '另一个问题' }] },
    ]),
  );
  const app = await open();
  expect(app.transcript()).toEqual(['独立旧题', '独立答复']);
  const sent = await app.send('继续');
  expect(sent.history).toEqual(rows);
  expect(sent).not.toHaveProperty('sessionId');
  expect(app.wrapper.findAll('.ai-session-tab')).toHaveLength(2);
  app.wrapper.vm.clearMessages();
  app.close();
  const restored = await open();
  expect(restored.transcript()).toEqual([]);
  await restored.switchBack();
  expect(restored.transcript()).toEqual(['另一个问题']);
  expect(localStorage.getItem(history)).toBe(JSON.stringify(rows));
});
