import { flushPromises, mount } from '@vue/test-utils';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { nextTick, reactive } from 'vue';
import KnowledgeChat from './KnowledgeChat.vue';
import AiAssistant from './AiAssistant.vue';
import { knowledgeLabels } from '../utils/knowledgeLabels';

const fetchMock = vi.fn<typeof fetch>();
const id = '65b9c4f6-d0a2-42b8-b60e-db91b67aef03';
const rule = '2人同行的住宿标准';
const quote = '上限680元。';
const text = '🐾' + quote + '<img src="invalid" onerror="1">';
const source = {
  documentId: id,
  version: 3,
  heading: '住宿',
  chunkId: 'abc',
  score: 1,
  sourceName: '出差.pdf',
  charStart: 10,
  charEnd: 10 + text.length,
  text,
};
const citation = { source: '来源1', quote, quoteCharStart: 12, quoteCharEnd: 12 + quote.length };
const answer = '住宿上限680元。[来源1]';
const checked = {
  answer: answer + '\n\n[来源]\n- [来源1] 出差.pdf',
  modelCalled: true,
  retrievalMode: 'lexical',
  groundingStatus: 'claims_model_checked',
  evidence: [source],
  claims: [{ id: id + '-c1', text: quote, citations: [citation] }],
  limitations: [],
  refinement: { query: rule, basis: 'TEXT', asOf: '2025-07-01', sourceListStart: answer.length },
};
const clarification = {
  answer: '请选择适用日期',
  modelCalled: false,
  retrievalMode: 'lexical',
  groundingStatus: 'date_clarification',
  evidence: [],
  limitations: [],
  refinement: { query: rule, basis: 'CLARIFY' },
};
const props = {
  baseUrl: '/trusted',
  token: 'service-test',
  collection: 'travel',
  copy: knowledgeLabels.zh,
  sendLabel: '发送',
  stopLabel: '停止',
};
const wrappers: { unmount: () => void }[] = [];
function open() {
  const wrapper = mount(KnowledgeChat, { attachTo: document.body, props });
  wrappers.push(wrapper);
  return {
    wrapper,
    input: wrapper.get('textarea'),
    date: wrapper.get('input[type=date]'),
    send: () => wrapper.get('.ai-send').trigger('click'),
  };
}
beforeEach(() => {
  localStorage.clear();
  fetchMock.mockReset();
  vi.stubGlobal('fetch', fetchMock);
  vi.stubGlobal('matchMedia', () => ({
    matches: false,
    addListener: vi.fn(),
    removeListener: vi.fn(),
    addEventListener: vi.fn(),
    removeEventListener: vi.fn(),
  }));
});
afterEach(() => {
  wrappers.splice(0).forEach((w) => w.unmount());
  vi.unstubAllGlobals();
  localStorage.clear();
});
describe('knowledge chat', () => {
  it('aborts private requests on unmount without retrying or showing late responses', async () => {
    let reply!: (value: Response) => void;
    fetchMock.mockReturnValueOnce(
      new Promise((resolve) => {
        reply = resolve;
      }),
    );
    const { wrapper, input, send } = open();
    await input.setValue('问题');
    await send();
    const signal = fetchMock.mock.calls[0]![1]!.signal!;
    wrappers.pop();
    wrapper.unmount();
    expect(signal.aborted).toBe(true);
    reply(Response.json(checked));
    await flushPromises();
    expect(document.body.textContent).not.toContain('680');
    expect(fetchMock).toHaveBeenCalledOnce();
  });
  it('retains headcount, clears the stale day, and waits for an explicit date and send', async () => {
    fetchMock
      .mockResolvedValueOnce(Response.json(clarification))
      .mockResolvedValueOnce(Response.json(checked));
    const { wrapper, input, date, send } = open();
    await input.setValue('昨天到今天的住宿标准，2人同行');
    await date.setValue('2024-01-01');
    await send();
    await flushPromises();
    expect(input.element.value).toBe(rule);
    expect((date.element as HTMLInputElement).value).toBe('');
    expect(wrapper.get('.ai-send').attributes('disabled')).toBeDefined();
    await input.trigger('keydown', { key: 'Enter' });
    await date.setValue('2025-07-01');
    await input.trigger('keydown', { key: 'Enter', isComposing: true });
    expect(fetchMock).toHaveBeenCalledTimes(1);
    await send();
    await flushPromises();
    const [url, init] = fetchMock.mock.calls[1]!;
    expect(url).toBe('/trusted/knowledge/answer');
    expect(init).toMatchObject({ credentials: 'same-origin', redirect: 'error' });
    expect(init!.headers).toEqual({
      'X-AI-Token': 'service-test',
      'Content-Type': 'application/json',
    });
    expect(JSON.parse(init!.body as string)).toEqual({
      collection: 'travel',
      question: rule,
      asOf: '2025-07-01',
    });
    expect(wrapper.findAll('.ai-kb-answer').at(-1)?.text()).toBe(answer);
    expect(wrapper.get('.ai-kb-excerpt mark').text()).toBe(quote);
    expect(wrapper.get('.ai-kb-excerpt p').text()).toBe(text);
    expect(wrapper.find('img').exists()).toBe(false);
    expect(wrapper.get('.ai-kb-locator').text()).toContain('v3');
    await wrapper.findAll('.ai-kb-actions button').at(-1)!.trigger('click');
    expect(input.element.value).toBe(rule + '\n');
    expect((date.element as HTMLInputElement).value).toBe('2025-07-01');
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });
  it('keeps a draft until replacement is explicitly selected and never silently replays it', async () => {
    fetchMock.mockResolvedValueOnce(Response.json(checked));
    const { wrapper, input, send } = open();
    await input.setValue(rule);
    await send();
    await flushPromises();
    await input.setValue('未发出的新问题');
    await wrapper.get('.ai-kb-actions button').trigger('click');
    expect(input.element.value).toBe('未发出的新问题');
    await wrapper.get('.ai-kb-replace button').trigger('click');
    expect(input.element.value).toBe('未发出的新问题');
    await wrapper.get('.ai-kb-actions button').trigger('click');
    await wrapper.findAll('.ai-kb-replace button')[1]!.trigger('click');
    expect(input.element.value).toBe(rule);
    expect(fetchMock).toHaveBeenCalledOnce();
  });
  it('ignores a late cancelled answer while retrying, preserving the original draft on error', async () => {
    let resolve!: (r: Response) => void;
    fetchMock
      .mockReturnValueOnce(
        new Promise((r) => {
          resolve = r;
        }),
      )
      .mockRejectedValueOnce(new Error('private detail'))
      .mockResolvedValueOnce(Response.json(clarification));
    const { wrapper, input, send } = open();
    await input.setValue(rule);
    await send();
    await wrapper.get('.ai-kb-stop').trigger('click');
    expect(fetchMock.mock.calls[0]![1]!.signal!.aborted).toBe(true);
    await wrapper.get('.ai-kb-hint button').trigger('click');
    await flushPromises();
    expect(input.element.value).toBe(rule);
    expect(wrapper.text()).not.toContain('private detail');
    await send();
    await flushPromises();
    resolve(Response.json(checked));
    await flushPromises();
    expect(wrapper.findAll('.ai-kb-turn')).toHaveLength(1);
    expect(wrapper.text()).not.toContain('680');
    expect(wrapper.text()).toContain('请选择适用日期');
  });
  it.each([401, 403])(
    'clears previously opened evidence after losing permission (%i)',
    async (status) => {
      fetchMock
        .mockResolvedValueOnce(Response.json(checked))
        .mockResolvedValueOnce(Response.json({ message: 'private detail' }, { status }));
      const { wrapper, input, send } = open();
      await input.setValue(rule);
      await send();
      await flushPromises();
      expect(wrapper.text()).toContain('680');
      await input.setValue('再次核对');
      await send();
      await flushPromises();
      expect(wrapper.text()).not.toContain('680');
      expect(wrapper.text()).not.toContain('private detail');
      expect(input.element.value).toBe('');
      expect(wrapper.find('.ai-kb-source').exists()).toBe(false);
    },
  );
  it('does not put evidence into ordinary history, and exits on a live identity change', async () => {
    const config = reactive({
      baseUrl: '/trusted',
      knowledge: { collection: 'travel', scopeKey: 'one' },
      persistHistory: true,
      locale: 'zh',
    });
    let inFlight: AbortSignal | null | undefined;
    fetchMock.mockImplementation(async (url, init) => {
      if (String(url).endsWith('/models')) return Response.json({ models: ['local'] });
      if (String(url).endsWith('/answer')) {
        inFlight = init?.signal;
        return Response.json(checked);
      }
      throw new Error('unexpected request ' + url);
    });
    const wrapper = mount(AiAssistant, {
      attachTo: document.body,
      global: { provide: { 'ai-assistant-options': config } },
    });
    wrappers.push(wrapper);
    await wrapper.get('.ai-fab').trigger('click');
    await flushPromises();
    await wrapper.get('textarea').setValue('普通草稿');
    await wrapper.get('.ai-knowledge-toggle').trigger('click');
    await vi.waitFor(() => expect(wrapper.find('.ai-kb-body').exists()).toBe(true));
    await wrapper.get('.ai-kb-footer textarea').setValue('私有笔记');
    await wrapper.get('.ai-kb-footer .ai-send').trigger('click');
    await flushPromises();
    expect(wrapper.text()).toContain('680');
    expect(inFlight).toBeTruthy();
    expect(wrapper.vm.messages).toHaveLength(0);
    expect(JSON.stringify(localStorage)).not.toMatch(/私有笔记|680元|出差\.pdf/);
    config.knowledge.scopeKey = 'two';
    await nextTick();
    await flushPromises();
    expect(wrapper.text()).not.toContain('680');
    expect(wrapper.get('textarea').element.value).toBe('普通草稿');
    await wrapper.get('.ai-knowledge-toggle').trigger('click');
    await flushPromises();
    expect(wrapper.findAll('.ai-kb-turn')).toHaveLength(0);
    expect(wrapper.get('textarea').element.value).toBe('');
    expect(fetchMock.mock.calls.filter(([url]) => String(url).endsWith('/answer'))).toHaveLength(1);
  });
});
