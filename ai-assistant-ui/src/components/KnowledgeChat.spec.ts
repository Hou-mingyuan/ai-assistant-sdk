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
  it('reviews a travel expense, an audience and the current policy year before each new request', async () => {
    const trip = '试用期员工去上海出差，2人同行3晚，住宿费能报多少？';
    const food = trip.replace('住宿费', '餐补');
    const staff = food.replace('试用期员工', '正式员工').replace('2人', '14人');
    const { wrapper, input, date, send } = open();
    for (const query of [trip, food, staff]) {
      fetchMock.mockResolvedValueOnce(
        Response.json({ ...checked, refinement: { ...checked.refinement, query } }),
      );
    }
    fetchMock.mockResolvedValueOnce(
      Response.json({
        ...checked,
        refinement: { ...checked.refinement, query: staff, basis: 'COHORT', effectiveYear: 2025 },
      }),
    );
    await input.setValue(trip);
    await date.setValue('2025-07-01');
    await send();
    await flushPromises();
    const steps = [
      { short: '那餐补呢？', question: food, marks: ['餐补'], day: '2025-07-01' },
      {
        short: '换成正式员工，14位同行',
        question: staff,
        marks: ['正式员工', '14'],
        day: '2025-07-01',
      },
      {
        short: '按今年的新制度',
        question: '按今年的新制度，' + staff,
        marks: ['按今年的新制度'],
        day: '',
      },
    ];
    for (const [index, { short, question, marks, day }] of steps.entries()) {
      await input.setValue(short);
      const suggestion = wrapper.get('.ai-kb-suggestion');
      expect(suggestion.get('p').text()).toBe(question);
      expect(suggestion.findAll('mark').map((node) => node.text())).toEqual(marks);
      expect(suggestion.text()).toContain(day || props.copy.newThisYear);
      expect(suggestion.text()).not.toContain('680');
      expect(wrapper.get('.ai-send').attributes('disabled')).toBeDefined();
      await input.trigger('keydown', { key: 'Enter', isComposing: true });
      expect(document.activeElement).not.toBe(suggestion.get('.ai-kb-use').element);
      await input.trigger('keydown', { key: 'Enter' });
      expect(document.activeElement).toBe(suggestion.get('.ai-kb-use').element);
      await suggestion.get('.ai-kb-use').trigger('click');
      expect(input.element.value).toBe(question);
      expect(date.element.value).toBe(day);
      expect(fetchMock).toHaveBeenCalledTimes(1 + index);
      await send();
      await flushPromises();
      expect(JSON.parse(fetchMock.mock.calls[index + 1][1].body)).toEqual({
        collection: 'travel',
        question,
        ...(day ? { asOf: day } : {}),
      });
    }
    await input.setValue('那住宿费呢？');
    expect(wrapper.find('.ai-kb-suggestion').exists()).toBe(false);
    expect(fetchMock).toHaveBeenCalledTimes(4);
    expect(JSON.stringify(localStorage)).not.toMatch(/同行|正式员工|餐补/);
  });

  it('can reject a topic suggestion and never reuses a successful answer after no evidence', async () => {
    const { wrapper, input, send, date } = open();
    fetchMock.mockResolvedValueOnce(Response.json(checked)).mockResolvedValueOnce(
      Response.json({
        ...clarification,
        groundingStatus: 'no_evidence',
        answer: '没有依据',
        refinement: { query: '那餐补呢？', basis: 'DEFAULT', asOf: '2025-08-01' },
      }),
    );
    await input.setValue(rule);
    await send();
    await flushPromises();
    await input.setValue('那餐补呢？');
    await input.trigger('keydown', { key: 'Escape' });
    expect(input.element.value).toBe('那餐补呢？');
    expect(date.element.value).toBe('');
    await send();
    await flushPromises();
    expect(JSON.parse(fetchMock.mock.calls[1][1].body)).toEqual({
      collection: 'travel',
      question: '那餐补呢？',
    });
    await input.setValue('那餐补呢？');
    expect(wrapper.find('.ai-kb-suggestion').exists()).toBe(false);
  });

  it('preserves the chosen calendar and highlights only values that changed', async () => {
    const { wrapper, input, send, date } = open();
    fetchMock.mockResolvedValueOnce(Response.json(checked));
    await input.setValue(rule);
    await send();
    await flushPromises();
    await input.setValue('2人，餐补');
    await date.setValue('2025-08-02');
    const preview = wrapper.get('.ai-kb-suggestion');
    expect(preview.findAll('mark').map((node) => node.text())).toEqual(['餐补']);
    expect(preview.text()).toContain('2025-08-02');
    await input.setValue('按今年的新制度');
    expect(wrapper.find('.ai-kb-suggestion').exists()).toBe(false);
    expect(date.element.value).toBe('2025-08-02');
    expect(fetchMock).toHaveBeenCalledOnce();
  });
  it('keeps only the last confirmed topic when a range-only reply needs a new day', async () => {
    const { wrapper, input, date, send } = open();
    fetchMock
      .mockResolvedValueOnce(Response.json(checked))
      .mockResolvedValueOnce(
        Response.json({ ...clarification, refinement: { query: '', basis: 'CLARIFY' } }),
      )
      .mockResolvedValueOnce(Response.json(checked));
    await input.setValue(rule);
    await send();
    await flushPromises();
    await input.setValue('那上个月呢？');
    await date.setValue('2025-07-01');
    await send();
    await flushPromises();
    expect(input.element.value).toBe(rule);
    expect(date.element.value).toBe('');
    expect(wrapper.get('.ai-kb-hint').text()).toContain('上一问');
    expect(wrapper.get('.ai-send').attributes('disabled')).toBeDefined();
    await input.trigger('keydown', { key: 'Enter' });
    expect(fetchMock).toHaveBeenCalledTimes(2);
    await date.setValue('2025-07-02');
    expect(fetchMock).toHaveBeenCalledTimes(2);
    await send();
    await flushPromises();
    expect(JSON.parse(fetchMock.mock.calls[2][1].body)).toEqual({
      collection: 'travel',
      question: rule,
      asOf: '2025-07-02',
    });
  });
  it('does not replace a new topic or revive a year-bound question on clarification', async () => {
    const { input, date, send } = open();
    const cohort = {
      ...checked,
      refinement: { ...checked.refinement, basis: 'COHORT', effectiveYear: 2025 },
    };
    fetchMock
      .mockResolvedValueOnce(Response.json(cohort))
      .mockResolvedValueOnce(
        Response.json({ ...clarification, refinement: { query: '', basis: 'CLARIFY' } }),
      )
      .mockResolvedValueOnce(
        Response.json({ ...clarification, refinement: { query: '新条件', basis: 'CLARIFY' } }),
      );
    await input.setValue('按今年的新制度，' + rule);
    await send();
    await flushPromises();
    expect(input.element.value).toBe('');
    await input.setValue('那周一到周五呢？');
    await send();
    await flushPromises();
    expect(input.element.value).toBe('');
    await input.setValue('周一到周三，新条件');
    await date.setValue('2025-07-03');
    await send();
    await flushPromises();
    expect(input.element.value).toBe('新条件');
  });
  it('dismisses a suggestion with Escape and preserves the original short draft', async () => {
    fetchMock.mockResolvedValueOnce(Response.json(checked));
    const { wrapper, input, send } = open();
    await input.setValue(rule);
    await send();
    await flushPromises();
    await input.setValue('那3人呢？');
    expect(wrapper.find('.ai-kb-suggestion').exists()).toBe(true);
    await input.trigger('keydown', { key: 'Escape' });
    await nextTick();
    expect(input.element.value).toBe('那3人呢？');
    expect(wrapper.find('.ai-kb-suggestion').exists()).toBe(false);
    expect(document.activeElement).toBe(input.element);
    expect(fetchMock).toHaveBeenCalledOnce();
  });
  it('keeps IME composition from committing a suggestion or cancelling a count', async () => {
    fetchMock.mockResolvedValueOnce(Response.json(checked));
    const { wrapper, input, send } = open();
    await input.setValue(rule);
    await send();
    await flushPromises();
    await input.setValue('那3人呢？');
    await input.trigger('keydown', { key: 'Enter', isComposing: true });
    expect(wrapper.find('.ai-kb-suggestion').exists()).toBe(true);
    await wrapper.get('.ai-kb-use').trigger('click');
    await wrapper.get('.ai-kb-party-toggle').trigger('click');
    await wrapper
      .get('.ai-kb-stepper input')
      .trigger('keydown', { key: 'Escape', isComposing: true });
    expect(wrapper.find('.ai-kb-party-editor').exists()).toBe(true);
    expect(fetchMock).toHaveBeenCalledOnce();
  });
  it('shows the changed number, without reintroducing a manually cleared day', async () => {
    fetchMock
      .mockResolvedValueOnce(Response.json(checked))
      .mockResolvedValueOnce(Response.json(checked));
    const { wrapper, input, send, date } = open();
    await input.setValue(rule);
    await send();
    await flushPromises();
    await wrapper.findAll('.ai-kb-actions button').at(-1)!.trigger('click');
    await wrapper.get('button[aria-label="清除日期"]').trigger('click');
    await input.setValue(rule + '\n那3人呢');
    const review = wrapper.get('.ai-kb-suggestion');
    expect(review.get('mark').text()).toBe('3');
    expect(review.text()).toContain(knowledgeLabels.zh.today);
    await review.get('.ai-kb-use').trigger('click');
    expect((date.element as HTMLInputElement).value).toBe('');
    await send();
    expect(JSON.parse(fetchMock.mock.calls[1]![1]!.body as string)).toEqual({
      collection: 'travel',
      question: '3人同行的住宿标准',
    });
  });
  it('keeps a confirmed correction through a failure and retries only the reviewed request', async () => {
    fetchMock
      .mockResolvedValueOnce(Response.json(checked))
      .mockRejectedValueOnce(new Error('private detail'))
      .mockResolvedValueOnce(Response.json(checked));
    const { wrapper, input, send, date } = open();
    await input.setValue(rule);
    await send();
    await flushPromises();
    await input.setValue('那3人呢？');
    await wrapper.get('.ai-kb-use').trigger('click');
    await send();
    await flushPromises();
    expect(input.element.value).toBe('3人同行的住宿标准');
    expect((date.element as HTMLInputElement).value).toBe('2025-07-01');
    expect(wrapper.text()).not.toContain('private detail');
    await wrapper.get('.ai-kb-hint button').trigger('click');
    await flushPromises();
    expect(fetchMock.mock.calls[2]![1]!.body).toBe(fetchMock.mock.calls[1]![1]!.body);
    expect(fetchMock).toHaveBeenCalledTimes(3);
  });
  it('never sends an unfinished count and ignores Enter during composition', async () => {
    const { wrapper, input, send } = open();
    await input.setValue(rule);
    await wrapper.get('.ai-kb-party-toggle').trigger('click');
    const editor = wrapper.get('.ai-kb-party-editor input');
    await editor.setValue('2.5');
    await editor.trigger('keydown', { key: 'Enter' });
    await send();
    expect(input.element.value).toBe(rule);
    expect(wrapper.get('.ai-kb-party-apply').attributes('disabled')).toBeDefined();
    await editor.setValue('3');
    await editor.trigger('keydown', { key: 'Enter', isComposing: true });
    expect(input.element.value).toBe(rule);
    await editor.trigger('keydown', { key: 'Enter' });
    expect(input.element.value).toBe('3人同行的住宿标准');
    expect(fetchMock).not.toHaveBeenCalled();
  });
  it.each([
    ['那3个人呢？', '3人同行的住宿标准', '2025-07-01'],
    ['改为 ４ 人', '4人同行的住宿标准', '2025-07-01'],
    ['那2025-08-03呢？', rule, '2025-08-03'],
    ['换成2025年8月3日', rule, '2025-08-03'],
  ])(
    'offers a local, editable correction for %s without automatically sending',
    async (short, expected, day) => {
      fetchMock
        .mockResolvedValueOnce(Response.json(checked))
        .mockResolvedValueOnce(Response.json(checked));
      const { wrapper, input, date, send } = open();
      await input.setValue(rule);
      await send();
      await flushPromises();
      await input.setValue(short);
      const review = wrapper.get('.ai-kb-suggestion');
      expect(review.text()).toContain(expected);
      expect(wrapper.find('.ai-kb-actions').exists()).toBe(false);
      expect(review.text()).toContain(day);
      expect(review.text()).not.toContain('680');
      await input.trigger('keydown', { key: 'Enter' });
      expect(fetchMock).toHaveBeenCalledOnce();
      await review.get('.ai-kb-use').trigger('click');
      expect(wrapper.find('.ai-kb-actions').exists()).toBe(true);
      expect(input.element.value).toBe(expected);
      expect((date.element as HTMLInputElement).value).toBe(day);
      expect(fetchMock).toHaveBeenCalledOnce();
      await send();
      await flushPromises();
      expect(JSON.parse(fetchMock.mock.calls[1]![1]!.body as string)).toEqual({
        question: expected,
        asOf: day,
        collection: 'travel',
      });
      expect(JSON.stringify(localStorage)).not.toMatch(/680|住宿|出差/);
    },
  );
  it('allows the short draft to be sent on its own, without inheriting a date', async () => {
    fetchMock
      .mockResolvedValueOnce(Response.json(checked))
      .mockResolvedValueOnce(Response.json(checked));
    const { wrapper, input, send } = open();
    await input.setValue(rule);
    await send();
    await flushPromises();
    await input.setValue('3人呢');
    await wrapper.get('.ai-kb-suggestion .ai-kb-keep').trigger('click');
    expect(fetchMock).toHaveBeenCalledOnce();
    expect(input.element.value).toBe('3人呢');
    await send();
    expect(JSON.parse(fetchMock.mock.calls[1]![1]!.body as string)).toEqual({
      question: '3人呢',
      collection: 'travel',
    });
  });
  it('replaces a single count in the prefilled follow-up, with an explicit day change and no overwritten draft', async () => {
    fetchMock.mockResolvedValueOnce(Response.json(checked));
    const { wrapper, input, date, send } = open();
    await input.setValue(rule);
    await send();
    await flushPromises();
    await wrapper.findAll('.ai-kb-actions button').at(-1)!.trigger('click');
    await input.setValue(rule + '\n改成3位');
    await date.setValue('2025-09-11');
    await wrapper.get('.ai-kb-suggestion .ai-kb-use').trigger('click');
    expect(input.element.value).toBe('3人同行的住宿标准');
    expect((date.element as HTMLInputElement).value).toBe('2025-09-11');
    expect(fetchMock).toHaveBeenCalledOnce();
  });
  it('updates the number locally, keeps the date requirement and restores focus when cancelled', async () => {
    fetchMock.mockResolvedValueOnce(Response.json(clarification));
    const { wrapper, input, send, date } = open();
    await input.setValue('昨天到今天，' + rule);
    await send();
    await flushPromises();
    const toggle = wrapper.get('.ai-kb-party-toggle');
    await toggle.trigger('click');
    await wrapper.get('.ai-kb-party-plus').trigger('click');
    expect(input.element.value).toBe(rule);
    await wrapper.get('.ai-kb-party-editor input').trigger('keydown', { key: 'Escape' });
    expect(input.element.value).toBe(rule);
    expect(document.activeElement).toBe(toggle.element);
    await toggle.trigger('click');
    await wrapper.get('.ai-kb-party-plus').trigger('click');
    await wrapper.get('.ai-kb-party-apply').trigger('click');
    expect(input.element.value).toBe('3人同行的住宿标准');
    expect(wrapper.get('.ai-send').attributes('disabled')).toBeDefined();
    expect((date.element as HTMLInputElement).value).toBe('');
    expect(fetchMock).toHaveBeenCalledOnce();
  });
  it('never treats a new topic as a short correction, or uses an earlier answer after denial', async () => {
    fetchMock
      .mockResolvedValueOnce(Response.json(checked))
      .mockResolvedValueOnce(Response.json({}, { status: 403 }));
    const { wrapper, input, send } = open();
    await input.setValue(rule);
    await send();
    await flushPromises();
    await input.setValue('新话题，3人的会议室');
    expect(wrapper.find('.ai-kb-suggestion').exists()).toBe(false);
    await send();
    await flushPromises();
    await input.setValue('3人呢？');
    expect(wrapper.find('.ai-kb-suggestion').exists()).toBe(false);
    expect(wrapper.text()).not.toContain('住宿');
    expect(document.body.querySelector('.ai-kb-suggestion')).toBeNull();
    expect(JSON.stringify(localStorage)).not.toContain('680');
  });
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
  it.each([true, false])(
    'waits for the draft choice before offering retry (keep=%s)',
    async (keep) => {
      fetchMock
        .mockResolvedValueOnce(Response.json(checked))
        .mockResolvedValueOnce(
          Response.json({ errorCode: 'KNOWLEDGE_OUTPUT_LIMIT' }, { status: 502 }),
        )
        .mockResolvedValueOnce(Response.json(checked));
      const { wrapper, input, send } = open();
      await input.setValue(rule);
      await send();
      await flushPromises();
      const next = '只问餐费限额';
      await input.setValue(next);
      await send();
      await flushPromises();
      expect(wrapper.get('.ai-kb-hint button').text()).toBe(props.copy.again);
      await wrapper.get('.ai-kb-actions button').trigger('click');
      expect(wrapper.find('.ai-kb-hint button').exists()).toBe(false);
      await wrapper.findAll('.ai-kb-replace button')[keep ? 0 : 1]!.trigger('click');
      expect(fetchMock).toHaveBeenCalledTimes(2);
      expect(input.element.value).toBe(keep ? next : rule);
      if (keep) {
        await wrapper.get('.ai-kb-hint button').trigger('click');
        await flushPromises();
        expect(fetchMock).toHaveBeenCalledTimes(3);
        expect(fetchMock.mock.calls[2]![1]!.body).toBe(fetchMock.mock.calls[1]![1]!.body);
      } else {
        expect(wrapper.text()).not.toContain(props.copy.outputLimit);
        expect(wrapper.find('.ai-kb-hint button').exists()).toBe(false);
      }
    },
  );
  it('lets the user narrow a long question without repeating an earlier request', async () => {
    const { wrapper, input, send } = open();
    fetchMock.mockResolvedValueOnce(
      Response.json({ errorCode: 'KNOWLEDGE_OUTPUT_LIMIT' }, { status: 502 }),
    );
    await input.setValue(rule);
    await send();
    await flushPromises();
    expect(input.element.value).toBe(rule);
    expect(wrapper.text()).toContain(props.copy.outputLimit);
    await input.setValue('只问住宿');
    expect(wrapper.text()).not.toContain(props.copy.outputLimit);
    expect(wrapper.find('.ai-kb-hint button').exists()).toBe(false);
    expect(fetchMock).toHaveBeenCalledOnce();
    fetchMock.mockResolvedValueOnce(Response.json({ message: 'private detail' }, { status: 502 }));
    await send();
    await flushPromises();
    expect(wrapper.text()).toContain(props.copy.failure);
    expect(wrapper.text()).not.toContain('private detail');
    expect(input.element.value).toBe('只问住宿');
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
    await wrapper.get('.ai-knowledge-toggle').trigger('click');
    expect(wrapper.get('textarea').element.value).toBe('普通草稿');
    await wrapper.get('.ai-knowledge-toggle').trigger('click');
    await flushPromises();
    await wrapper.get('.ai-kb-footer textarea').setValue('切换前的草稿');
    config.knowledge.scopeKey = 'two';
    await nextTick();
    await flushPromises();
    expect(wrapper.text()).not.toContain('680');
    expect(wrapper.get('textarea').element.value).toBe('');
    await wrapper.get('.ai-knowledge-toggle').trigger('click');
    await flushPromises();
    expect(wrapper.findAll('.ai-kb-turn')).toHaveLength(0);
    expect(wrapper.get('textarea').element.value).toBe('');
    expect(fetchMock.mock.calls.filter(([url]) => String(url).endsWith('/answer'))).toHaveLength(1);
  });
});
