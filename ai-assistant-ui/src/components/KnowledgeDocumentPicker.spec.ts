import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { nextTick } from 'vue';
import KnowledgeChat from './KnowledgeChat.vue';
import { knowledgeLabels } from '../utils/knowledgeLabels';

const request = vi.fn<typeof fetch>();
const first = {
  id: '65b9c4f6-d0a2-42b8-b60e-db91b67aef03',
  collection: 'finance',
  sourceName: '季度简报 2025.pdf',
  version: 3,
  createdAt: '2025-08-01T00:00:00Z',
  updatedAt: '2025-08-10T00:00:00Z',
  extractedChars: 1498,
  chunkCount: 3,
};
const second = {
  ...first,
  id: '6582c751-9d07-47e3-9648-3bfcd1569929',
  sourceName: '另一份收入明细.md',
};
const question = '营业收入多少？';
const text = '营业收入为 123 万元。';
const source = {
  documentId: first.id,
  sourceName: first.sourceName,
  version: first.version,
  chunkId: 'a',
  heading: '摘要',
  score: 1,
  charStart: 0,
  charEnd: text.length,
  text,
};
const result = {
  answer: '收入为 123 万元。[来源1]',
  retrievalMode: 'lexical',
  groundingStatus: 'evidence_provided_unverified',
  evidence: [source],
  modelCalled: true,
  limitations: [],
  refinement: { basis: 'DEFAULT', query: question, asOf: '2025-08-10' },
};
const copy = knowledgeLabels.zh;
const props = {
  baseUrl: '/svc',
  token: 'test-file',
  collection: 'finance',
  copy,
  sendLabel: '发送',
  stopLabel: '停止',
};
const wrappers: { unmount: () => void }[] = [];
function view() {
  const w = mount(KnowledgeChat, { attachTo: document.body, props });
  wrappers.push(w);
  return w;
}
type View = ReturnType<typeof view>;
const toggle = (w: View) => w.get('.ai-kb-pick-toggle').trigger('click');
const search = (w: View) => w.get<HTMLInputElement>('.ai-kb-pick-search input');
const draft = (w: View) => w.get<HTMLTextAreaElement>('.ai-kb-footer textarea');
async function select(w: View) {
  request.mockResolvedValueOnce(Response.json([first, second]));
  await toggle(w);
  await flushPromises();
  await w.get('.ai-kb-pick-files button').trigger('click');
  await nextTick();
}
function citationMismatch(status = 502) {
  return Response.json(
    {
      errorCode: 'KNOWLEDGE_CITATION_MISMATCH',
      detail: 'private-detail',
      answer: 'private-answer',
      citations: [{ quote: 'private-quote' }],
    },
    { status },
  );
}
beforeEach(() => {
  localStorage.clear();
  request.mockReset();
  vi.stubGlobal('fetch', request);
});
afterEach(() => {
  wrappers.splice(0).forEach((w) => w.unmount());
  vi.unstubAllGlobals();
  document.body.replaceChildren();
});
describe('choosing one source for knowledge answers', () => {
  it('lists on demand, filters locally, selects with the keyboard and leaves a typed draft intact', async () => {
    const w = view();
    await draft(w).setValue(question);
    expect(request).not.toHaveBeenCalled();
    request.mockResolvedValueOnce(Response.json([first, second]));
    await toggle(w);
    await flushPromises();
    expect(request.mock.calls[0]?.[0]).toBe('/svc/knowledge/documents?collection=finance');
    expect(document.activeElement).toBe(search(w).element);
    expect(w.get('.ai-kb-footer').attributes('inert')).toBeDefined();
    await search(w).setValue('２０２５');
    expect(w.findAll('.ai-kb-pick-files button')).toHaveLength(1);
    await search(w).trigger('keydown', { key: 'Enter', isComposing: true });
    expect(w.find('.ai-kb-pick-files').exists()).toBe(true);
    await search(w).trigger('keydown', { key: 'ArrowDown' });
    const match = w.get('.ai-kb-pick-files button');
    expect(document.activeElement).toBe(match.element);
    await match.trigger('click');
    await nextTick();
    expect(draft(w).element.value).toBe(question);
    expect(document.activeElement).toBe(draft(w).element);
    expect(w.get('.ai-kb-pick-toggle').text()).toContain(first.sourceName);
    expect(request).toHaveBeenCalledTimes(1);
    request.mockResolvedValueOnce(Response.json(result));
    await w.get('.ai-send').trigger('click');
    await flushPromises();
    expect(request.mock.calls[1]?.[0]).toBe(
      '/svc/knowledge/documents/' + first.id + '/versions/3/answer',
    );
    expect(JSON.parse(String(request.mock.calls[1]?.[1]?.body))).toEqual({
      question,
      collection: 'finance',
    });
    expect(w.get('.ai-kb-answer').text()).toContain('123');
    expect(w.get('.ai-kb-turn-doc').text()).toContain('v3');
    await w.get('.ai-kb-pick-clear').trigger('click');
    expect(w.get('.ai-kb-pick-toggle').text()).toContain(copy.allFiles);
    await w.get('.ai-kb-ask-file').trigger('click');
    expect(w.get('.ai-kb-pick-toggle').text()).toContain(first.sourceName);
    expect(request).toHaveBeenCalledTimes(2);
    expect(JSON.stringify(localStorage)).not.toContain(first.id);
  });
  it.each([404, 409])(
    'keeps the existing scope on %d until a new version is explicitly chosen',
    async (status) => {
      const w = view();
      await select(w);
      request.mockResolvedValueOnce(Response.json({ detail: 'not for the screen' }, { status }));
      await draft(w).setValue(question);
      await w.get('.ai-send').trigger('click');
      await flushPromises();
      expect(w.text()).toContain(status === 409 ? copy.fileChanged : copy.fileMissing);
      expect(w.text()).not.toContain('not for the screen');
      expect(w.get<HTMLButtonElement>('.ai-send').element.disabled).toBe(true);
      await draft(w).setValue(question + ' 只看今年');
      await draft(w).trigger('keydown', { key: 'Enter' });
      expect(request).toHaveBeenCalledTimes(2);
      request.mockResolvedValueOnce(Response.json([{ ...first, version: 4 }]));
      await toggle(w);
      await flushPromises();
      await w.get('.ai-kb-pick-files button').trigger('click');
      expect(w.get('.ai-kb-pick-toggle').text()).toContain('v4');
      expect(draft(w).element.value).toBe(question + ' 只看今年');
      expect(w.get<HTMLButtonElement>('.ai-send').element.disabled).toBe(false);
      expect(request).toHaveBeenCalledTimes(3);
    },
  );
  it('keeps the question, date and document until an explicit retry after a length stop', async () => {
    const w = view();
    await select(w);
    const date = w.get<HTMLInputElement>('input[type=date]');
    await date.setValue('2025-08-10');
    await draft(w).setValue(question);
    request.mockResolvedValueOnce(
      Response.json(
        { errorCode: 'KNOWLEDGE_OUTPUT_LIMIT', message: 'private-partial' },
        { status: 502 },
      ),
    );
    await w.get('.ai-send').trigger('click');
    await flushPromises();
    expect(request).toHaveBeenCalledTimes(2);
    expect(w.get('.ai-kb-hint').text()).toContain(copy.outputLimit);
    expect(w.text()).not.toContain('private-partial');
    expect(w.findAll('.ai-kb-turn')).toHaveLength(0);
    expect(draft(w).element.value).toBe(question);
    expect(date.element.value).toBe('2025-08-10');
    expect(w.get('.ai-kb-pick-toggle').text()).toContain('v3');
    request.mockResolvedValueOnce(Response.json(result));
    await w.get('.ai-kb-hint button').trigger('click');
    await flushPromises();
    expect(request).toHaveBeenCalledTimes(3);
    expect(request.mock.calls[2]?.[0]).toBe(
      '/svc/knowledge/documents/' + first.id + '/versions/3/answer',
    );
    expect(JSON.parse(String(request.mock.calls[2]?.[1]?.body))).toEqual({
      question,
      collection: 'finance',
      asOf: '2025-08-10',
    });
    expect(w.get('.ai-kb-answer').text()).toContain('123');
    expect(w.text()).not.toContain(copy.outputLimit);
  });

  it.each([
    ['zh', '引文和原文对不上', '问题已保留'],
    ['en', 'quote did not match the source', 'question is still here'],
    ['ja', '引用が原文と一致しない', '質問は入力欄に残っています'],
    ['ko', '인용문이 원문과 일치하지 않아', '질문은 입력란에 남아 있습니다'],
  ] as const)(
    'explains a mismatched quote in %s and retries only the chosen version',
    async (locale, reason, retained) => {
      const w = view();
      const labels = knowledgeLabels[locale];
      await w.setProps({ copy: labels });
      await select(w);
      const date = w.get<HTMLInputElement>('input[type=date]');
      await date.setValue('2025-08-10');
      const original = '2人团队的营业收入多少？';
      await draft(w).setValue(original);
      request.mockResolvedValueOnce(citationMismatch());
      await w.get('.ai-send').trigger('click');
      await flushPromises();

      expect(request).toHaveBeenCalledTimes(2);
      const hint = w.get('.ai-kb-hint[role=status]');
      expect(hint.text()).toContain(reason);
      expect(hint.text()).toContain(retained);
      expect(hint.get('button').text()).toBe(labels.again);
      expect(w.html()).not.toMatch(/private-|KNOWLEDGE_CITATION_MISMATCH/);
      expect(w.find('.ai-kb-turn').exists()).toBe(false);
      expect(w.get('.ai-kb-pick-toggle').text()).toContain('v3');
      expect(w.get('.ai-kb-party-toggle b').text()).toBe('2');
      expect(draft(w).element.value).toBe(original);
      expect(date.element.value).toBe('2025-08-10');

      request.mockResolvedValueOnce(
        Response.json({ ...result, refinement: { ...result.refinement, query: original } }),
      );
      await hint.get('button').trigger('click');
      await flushPromises();
      expect(request).toHaveBeenCalledTimes(3);
      for (const [url, init] of request.mock.calls.slice(1)) {
        expect(url).toBe('/svc/knowledge/documents/' + first.id + '/versions/3/answer');
        expect(init).toMatchObject({
          method: 'POST',
          credentials: 'same-origin',
          redirect: 'error',
          headers: { 'X-AI-Token': props.token },
        });
        expect(JSON.parse(String(init?.body))).toEqual({
          question: original,
          collection: 'finance',
          asOf: '2025-08-10',
        });
      }
      expect(request.mock.calls[2]?.[1]?.signal).not.toBe(request.mock.calls[1]?.[1]?.signal);
      expect(w.find('.ai-kb-hint').exists()).toBe(false);
      expect(w.findAll('.ai-kb-turn')).toHaveLength(1);
      expect(w.get('.ai-kb-answer').text()).toContain('123');
      expect(JSON.stringify(localStorage)).not.toMatch(/private-|营业收入/);
    },
  );

  it('keeps the generic retry when the mismatch code arrives with another service status', async () => {
    const w = view();
    await select(w);
    request.mockResolvedValueOnce(citationMismatch(503));
    await draft(w).setValue(question);
    await w.get('.ai-send').trigger('click');
    await flushPromises();
    expect(w.get('.ai-kb-hint').text()).toContain(copy.failure);
    expect(w.get('.ai-kb-hint button').text()).toBe(copy.again);
    expect(w.html()).not.toMatch(/private-|KNOWLEDGE_CITATION_MISMATCH/);
    expect(request).toHaveBeenCalledTimes(2);
  });

  it('drops the mismatch notice on edit and clears private work if access changes on resubmit', async () => {
    const w = view();
    await select(w);
    request.mockResolvedValueOnce(citationMismatch()).mockResolvedValueOnce(citationMismatch(403));
    await draft(w).setValue('2人同行的住宿标准');
    await w.get('.ai-send').trigger('click');
    await flushPromises();
    expect(w.get('.ai-kb-hint').text()).toContain(copy.citationMismatch);
    await w.get('.ai-kb-party-toggle').trigger('click');
    await w.get('.ai-kb-party-plus').trigger('click');
    await w.get('.ai-kb-party-apply').trigger('click');
    expect(w.find('.ai-kb-hint').exists()).toBe(false);
    expect(draft(w).element.value).toBe('3人同行的住宿标准');
    expect(request).toHaveBeenCalledTimes(2);
    await draft(w).trigger('keydown', { key: 'Enter' });
    await flushPromises();
    expect(request).toHaveBeenCalledTimes(3);
    expect(request.mock.calls[2]?.[0]).toBe(
      '/svc/knowledge/documents/' + first.id + '/versions/3/answer',
    );
    expect(JSON.parse(String(request.mock.calls[2]?.[1]?.body)).question).toBe('3人同行的住宿标准');
    expect(w.get('.ai-kb-hint').text()).toBe(copy.denied);
    expect(w.find('.ai-kb-hint button').exists()).toBe(false);
    expect(draft(w).element.value).toBe('');
    expect(w.html()).not.toMatch(/private-|季度简报/);
  });

  it('ignores a late citation mismatch after cancellation and a successful retry', async () => {
    const w = view();
    await select(w);
    let finish!: (response: Response) => void;
    request.mockReturnValueOnce(
      new Promise<Response>((resolve) => {
        finish = resolve;
      }),
    );
    await draft(w).setValue(question);
    await w.get('.ai-send').trigger('click');
    await w.get('.ai-kb-stop').trigger('click');
    request.mockResolvedValueOnce(Response.json(result));
    await w.get('.ai-kb-hint button').trigger('click');
    await flushPromises();
    finish(citationMismatch());
    await flushPromises();
    expect(w.find('.ai-kb-hint').exists()).toBe(false);
    expect(w.get('.ai-kb-answer').text()).toContain('123');
    expect(request).toHaveBeenCalledTimes(3);
  });

  it('keeps invalid versions disabled when reselected from an earlier answer', async () => {
    const w = view();
    await select(w);
    request.mockResolvedValueOnce(Response.json(result));
    await draft(w).setValue(question);
    await w.get('.ai-send').trigger('click');
    await flushPromises();
    request.mockResolvedValueOnce(Response.json({}, { status: 409 }));
    await draft(w).setValue('净收入多少？');
    await w.get('.ai-send').trigger('click');
    await flushPromises();
    expect(w.text()).toContain(copy.fileChanged);
    await w.get('.ai-kb-pick-clear').trigger('click');
    await w.get('.ai-kb-ask-file').trigger('click');
    expect(w.text()).toContain(copy.fileChanged);
    expect(w.get<HTMLButtonElement>('.ai-send').element.disabled).toBe(true);
    await draft(w).trigger('keydown', { key: 'Enter' });
    expect(request).toHaveBeenCalledTimes(3);
    expect(draft(w).element.value).toBe('净收入多少？');
  });
  it('protects visible citations while expiring older off-screen failures', async () => {
    const w = view();
    await select(w);
    request.mockResolvedValueOnce(Response.json(result));
    await draft(w).setValue(question);
    await w.get('.ai-send').trigger('click');
    await flushPromises();
    for (let offset = 0; offset <= 9; offset++) {
      const file = { ...first, version: first.version + offset };
      expect(w.vm.offer(question, file)).toBe(true);
      await nextTick();
      request.mockResolvedValueOnce(Response.json({}, { status: 409 }));
      await w.get('.ai-send').trigger('click');
      await flushPromises();
      expect(w.text()).toContain(copy.fileChanged);
      await draft(w).setValue('');
    }
    await w.get('.ai-kb-ask-file').trigger('click');
    expect(w.text()).toContain(copy.fileChanged);
    expect(w.vm.offer(question, { ...first, version: first.version + 1 })).toBe(true);
    await nextTick();
    // Only the server can authorize a version once its local warning has expired.
    expect(w.text()).not.toContain(copy.fileChanged);
    request.mockResolvedValueOnce(Response.json({}, { status: 404 }));
    await w.get('.ai-send').trigger('click');
    await flushPromises();
    expect(request.mock.calls.at(-1)?.[0]).toContain('/versions/4/answer');
    expect(w.text()).toContain(copy.fileMissing);
    expect(w.get<HTMLButtonElement>('.ai-send').element.disabled).toBe(true);
  });
  it('hides the history and cancels the listing on Escape without losing the current scope', async () => {
    const w = view();
    await select(w);
    let release!: (r: Response) => void;
    request.mockImplementationOnce(
      () =>
        new Promise<Response>((resolve) => {
          release = resolve;
        }),
    );
    await toggle(w);
    await nextTick();
    const signal = request.mock.calls.at(-1)![1]!.signal!;
    await search(w).trigger('keydown', { key: 'Escape', isComposing: true });
    expect(signal.aborted).toBe(false);
    await search(w).trigger('keydown', { key: 'Escape' });
    await nextTick();
    expect(signal.aborted).toBe(true);
    release(Response.json([second]));
    await flushPromises();
    expect(w.text()).not.toContain(second.sourceName);
    expect(w.get('.ai-kb-pick-toggle').text()).toContain(first.sourceName);
    expect(document.activeElement).toBe(w.get('.ai-kb-pick-toggle').element);
  });
  it('offers a retry for an unavailable listing but never restores a stale result after account change', async () => {
    const w = view();
    await select(w);
    request.mockRejectedValueOnce(new Error('not-for-display'));
    await toggle(w);
    await flushPromises();
    expect(w.text()).toContain(copy.fileLoadError);
    expect(w.text()).not.toContain('not-for-display');
    let release!: (r: Response) => void;
    request.mockImplementationOnce(
      () =>
        new Promise<Response>((resolve) => {
          release = resolve;
        }),
    );
    await w.get('.ai-kb-picker [role=alert] button').trigger('click');
    const signal = request.mock.calls.at(-1)![1]!.signal!;
    await w.setProps({ token: 'next-account' });
    await flushPromises();
    expect(signal.aborted).toBe(true);
    release(Response.json([first]));
    await flushPromises();
    expect(w.text()).not.toContain(first.sourceName);
    expect(w.get('.ai-kb-pick-toggle').text()).toContain(copy.allFiles);
  });
  it('clears documents, history and the draft on access loss, even on list requests', async () => {
    const w = view();
    await select(w);
    request.mockResolvedValueOnce(Response.json(result));
    await draft(w).setValue(question);
    await w.get('.ai-send').trigger('click');
    await flushPromises();
    await draft(w).setValue('private draft');
    request.mockResolvedValueOnce(Response.json({}, { status: 403 }));
    await toggle(w);
    await flushPromises();
    expect(w.text()).toContain(copy.denied);
    expect(draft(w).element.value).toBe('');
    expect(w.text()).not.toContain('123');
    expect(w.text()).not.toContain(first.sourceName);
    expect(w.find('.ai-kb-turn').exists()).toBe(false);
  });
  it('distinguishes same-name versions, handles empty results and rejects repeated identifiers', async () => {
    const w = view();
    request.mockResolvedValueOnce(
      Response.json([{ ...second, sourceName: first.sourceName }, first]),
    );
    await toggle(w);
    await flushPromises();
    expect(w.text()).toContain(second.id.slice(-8));
    await search(w).setValue('999');
    expect(w.text()).toContain(copy.noMatches);
    await search(w).trigger('keydown', { key: 'Escape' });
    request.mockResolvedValueOnce(Response.json([first, first]));
    await toggle(w);
    await flushPromises();
    expect(w.find('.ai-kb-pick-files').exists()).toBe(false);
    expect(w.text()).toContain(copy.fileLoadError);
    request.mockResolvedValueOnce(Response.json([]));
    await w.get('[role=alert] button').trigger('click');
    await flushPromises();
    expect(w.text()).toContain(copy.noFiles);
  });
});
