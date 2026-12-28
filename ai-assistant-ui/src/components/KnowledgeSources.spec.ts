import { mount, flushPromises } from '@vue/test-utils';
import { afterEach, describe, it, expect, vi } from 'vitest';
import { nextTick } from 'vue';
import KnowledgeSources from './KnowledgeSources.vue';
import { knowledgeLabels } from '../utils/knowledgeLabels';
import type { KnowledgeAnswerResult } from '../utils/api';

const tenantDoc = '65b9c4f6-d0a2-42b8-b60e-db91b67aef03';
const clips = ['合成制度 🐾 上海住宿每晚680元。另需发票。餐费每日80元。', '发票原件。次月提交。'];
const evidence = clips.map((text, i) => ({
  documentId: tenantDoc.slice(0, -1) + i,
  version: i + 2,
  chunkId: 'part-' + i,
  text,
  sourceName: i ? '材料.xlsx' : '差旅.pdf',
  heading: '报销',
  score: 1,
  charStart: 100,
  charEnd: 100 + text.length,
  location: {
    truncated: false,
    spans: [
      i
        ? {
            kind: 'SHEET_ROW',
            sheetName: '明细',
            rowStart: 2,
            rowEnd: 4,
            charStart: 100,
            charEnd: 100 + text.length,
          }
        : { kind: 'PDF_PAGE', physicalPage: 3, charStart: 100, charEnd: 100 + text.length },
    ],
  },
}));
function cite(index: number, quote: string) {
  const offset = clips[index].indexOf(quote);
  if (offset === -1) throw new Error('fixture mismatch');
  return {
    source: '来源' + (index + 1),
    quote,
    quoteCharStart: 100 + offset,
    quoteCharEnd: 100 + offset + quote.length,
  };
}
const checked = {
  answer:
    '住宿费上限为680元。 [来源1]\n\n请附发票，次月提交。 [来源2] [来源1]\n\n餐费80元。 [来源1]',
  modelCalled: true,
  retrievalMode: 'lexical',
  groundingStatus: 'claims_model_checked',
  evidence,
  limitations: [],
  refinement: { query: '上海住宿标准', basis: 'EXPLICIT', asOf: '2025-07-01' },
  claims: [
    {
      id: tenantDoc + '-c1',
      text: '住宿费上限为680元。',
      citations: [cite(0, '上海住宿每晚680元。')],
    },
    {
      id: tenantDoc + '-c2',
      text: '请附发票，次月提交。',
      citations: [cite(1, '次月提交。'), cite(1, '发票原件。'), cite(0, '另需发票。')],
    },
    { id: tenantDoc + '-c3', text: '餐费80元。', citations: [cite(0, '餐费每日80元。')] },
  ],
} as KnowledgeAnswerResult;
const wrappers: { unmount: () => void }[] = [];
function view(result = checked, locale: keyof typeof knowledgeLabels = 'zh') {
  const wrapper = mount(KnowledgeSources, {
    props: { result, copy: knowledgeLabels[locale] },
    attachTo: document.body,
  });
  wrappers.push(wrapper);
  return wrapper;
}
afterEach(() => {
  wrappers.splice(0).forEach((w) => w.unmount());
  document.body.replaceChildren();
  vi.restoreAllMocks();
});

describe('unverified source inspection', () => {
  it.each(['zh', 'en', 'ja', 'ko'] as const)(
    'shows the action on each source without linking model labels in %s',
    async (locale) => {
      const answer = '住宿费上限为680元。[来源1] [来源9]';
      const result = {
        ...checked,
        answer,
        groundingStatus: 'evidence_provided_unverified' as const,
      };
      delete result.claims;
      const wrapper = view(result, locale);
      const sources = wrapper.findAll('.ai-kb-source');
      expect(sources).toHaveLength(evidence.length);
      for (const [index, source] of sources.entries()) {
        const summary = source.get('summary');
        const action = summary.get('.ai-kb-inspect');
        expect(action.text()).toBe(knowledgeLabels[locale].inspect);
        expect(summary.attributes('aria-label')).toBe(
          [action.text(), index + 1, evidence[index].sourceName].join(' '),
        );
        expect(summary.find('button, a').exists()).toBe(false);
        await action.trigger('click');
        expect((source.element as HTMLDetailsElement).open).toBe(true);
        expect(source.get('.ai-kb-excerpt p').text()).toBe(clips[index]);
        await action.trigger('click');
        expect((source.element as HTMLDetailsElement).open).toBe(false);
      }
      expect(wrapper.get('.ai-kb-answer').text()).toBe(answer);
      expect(wrapper.find('.ai-kb-cite, mark').exists()).toBe(false);
      await wrapper.setProps({ result: checked });
      expect(wrapper.find('.ai-kb-inspect').exists()).toBe(false);
      expect(wrapper.findAll('.ai-kb-cite')).toHaveLength(4);
    },
  );
});

describe('verified claim to source navigation', () => {
  it.each(['zh', 'en', 'ja', 'ko'] as const)(
    'keeps the current location and a return button visible in %s',
    async (locale) => {
      const result = structuredClone(checked);
      const split = 100 + clips[1].indexOf('次月提交');
      result.evidence[1].location!.spans = [
        {
          kind: 'SHEET_ROW',
          sheetName: '明细',
          rowStart: 2,
          rowEnd: 2,
          charStart: 100,
          charEnd: split,
        },
        {
          kind: 'SHEET_ROW',
          sheetName: '明细',
          rowStart: 4,
          rowEnd: 4,
          charStart: split,
          charEnd: 100 + clips[1].length,
        },
      ];
      const wrapper = view(result, locale);
      await wrapper.findAll('.ai-kb-cite')[1].trigger('click');
      const toolbar = wrapper.get('.ai-kb-quote-tools');
      expect(toolbar.get('.ai-kb-return').text()).toBe(knowledgeLabels[locale].returnToAnswer);
      expect(toolbar.get('.ai-kb-active-source').text()).toContain('材料.xlsx');
      expect(toolbar.get('.ai-kb-active-source').text()).toContain(
        knowledgeLabels[locale].rows + ' 2',
      );
      await wrapper.get('mark[data-current]').trigger('keydown', { key: 'ArrowDown' });
      expect(toolbar.get('.ai-kb-active-source').text()).toContain(
        knowledgeLabels[locale].rows + ' 4',
      );
      await wrapper.get('mark[data-current]').trigger('keydown', { key: 'ArrowUp' });
      expect(toolbar.get('.ai-kb-active-source').text()).toContain(
        knowledgeLabels[locale].rows + ' 2',
      );
    },
  );
  it('uses the actual page of each claim, not the first page in the whole snippet', async () => {
    const result = structuredClone(checked);
    const split = 100 + clips[0].indexOf('餐费');
    result.evidence[0].location!.spans = [
      { kind: 'PDF_PAGE', physicalPage: 5, charStart: 100, charEnd: split },
      { kind: 'PDF_PAGE', physicalPage: 6, charStart: split, charEnd: 100 + clips[0].length },
    ];
    const wrapper = view(result);
    expect(wrapper.get('.ai-kb-cite').attributes('title')).toContain('第 5 页');
    const last = wrapper.findAll('.ai-kb-cite')[3];
    expect(last.attributes('title')).not.toContain('第 5 页');
    expect(last.attributes('title')).toContain('第 6 页');
    await last.trigger('click');
    expect(wrapper.get('.ai-kb-active-source').text()).toContain('第 6 页');
  });
  it('removes the previous target when a new result replaces it in the same instance', async () => {
    const wrapper = view();
    await wrapper.get('.ai-kb-cite').trigger('click');
    const other = {
      ...checked,
      groundingStatus: 'evidence_provided_unverified' as const,
      claims: [],
      answer: '[来源1] 未验证',
    };
    await wrapper.setProps({ result: other });
    await flushPromises();
    expect(wrapper.find('.ai-kb-cite').exists()).toBe(false);
    expect(wrapper.find('.ai-kb-return').exists()).toBe(false);
    expect(wrapper.find('details[open]').exists()).toBe(false);
    expect(wrapper.find('mark').exists()).toBe(false);
  });
  it('groups overlapping and repeated quotes without duplicating text or splitting emoji', async () => {
    const result = structuredClone(checked);
    result.claims![0].citations = [
      cite(0, '🐾 上海住宿'),
      cite(0, '上海住宿每晚680元。'),
      cite(0, '上海住宿每晚680元。'),
    ];
    const wrapper = view(result);
    await wrapper.get('.ai-kb-cite').trigger('click');
    expect(wrapper.get('mark[data-current]').text()).toBe('🐾 上海住宿每晚680元。');
    expect(wrapper.get('.ai-kb-excerpt p').text()).toBe(clips[0]);
    expect(wrapper.find('.ai-kb-quote-next').exists()).toBe(false);
  });
  it('links the exact reviewed statement rather than every quote from its source', async () => {
    const wrapper = view();
    const buttons = wrapper.findAll('.ai-kb-cite');
    expect(buttons.map((b) => b.text())).toEqual(['1', '2', '1', '1']);
    expect(buttons[0].attributes('aria-label')).toContain('差旅.pdf');
    expect(buttons[0].attributes('title')).toContain('第 3 页');
    expect(buttons[1].attributes('title')).toContain('明细');
    await buttons[3].trigger('click');
    await nextTick();
    const [first, second] = wrapper.findAll('details');
    expect((first.element as HTMLDetailsElement).open).toBe(true);
    expect((second.element as HTMLDetailsElement).open).toBe(false);
    expect(first.findAll('mark').map((m) => m.text())).toEqual(['餐费每日80元。']);
    expect(first.get('.ai-kb-excerpt p').text()).toBe(clips[0]);
    expect(buttons[3].attributes('aria-expanded')).toBe('true');
    expect(buttons[0].attributes('aria-expanded')).toBe('false');
    await first.get('.ai-kb-return').trigger('click');
    await nextTick();
    expect(document.activeElement).toBe(buttons[3].element);
    expect((first.element as HTMLDetailsElement).open).toBe(false);
    expect(first.findAll('mark')).toHaveLength(3);
  });
  it('shows one source badge per statement and navigates the matching quotes in document order', async () => {
    const wrapper = view();
    const badge = wrapper.findAll('.ai-kb-cite')[1];
    await badge.trigger('click');
    await flushPromises();
    const active = wrapper.get('.ai-kb-source[data-inspecting]');
    expect(active.get('.ai-kb-name').text()).toBe('材料.xlsx');
    expect(active.findAll('mark').map((m) => m.text())).toEqual(['发票原件。', '次月提交。']);
    expect(active.get('mark[data-current]').text()).toBe('发票原件。');
    await active.get('.ai-kb-quote-next').trigger('click');
    expect(active.get('mark[data-current]').text()).toBe('次月提交。');
    await active.get('.ai-kb-quote-prev').trigger('click');
    expect(active.get('mark[data-current]').text()).toBe('发票原件。');
    await active.get('.ai-kb-return').trigger('keydown', { key: 'Escape' });
    await nextTick();
    expect(document.activeElement).toBe(badge.element);
  });
  it('retains the reader’s open sources and restores focus only in the selected turn', async () => {
    const prior = view();
    const current = view();
    const first = current.get('.ai-kb-source').element as HTMLDetailsElement;
    first.open = true;
    const badge = current.get('.ai-kb-cite');
    await badge.trigger('click');
    await nextTick();
    expect(prior.find('details[open]').exists()).toBe(false);
    expect(current.get('mark[data-current]').element as HTMLElement).toBe(document.activeElement);
    await current.get('mark[data-current]').trigger('keydown', { key: 'Escape' });
    await flushPromises();
    expect(first.open).toBe(true);
    expect(document.activeElement).toBe(badge.element);
    expect(current.find('.ai-kb-return').exists()).toBe(false);
  });
  it('keeps genuine date or audience text while stripping only the server-marked source appendix', () => {
    const tail = '\n\n适用日期：2025-07-01。\n\n部分来源尚未声明适用人群。';
    const answer = checked.answer + tail;
    const w = view({
      ...checked,
      answer: answer + '\n\n[来源]\n- [来源1] 差旅.pdf',
      refinement: { ...checked.refinement!, sourceListStart: answer.length },
    });
    expect(w.get('.ai-kb-answer').text()).toContain('适用日期：2025-07-01。');
    expect(w.get('.ai-kb-answer').text()).toContain('部分来源尚未声明适用人群。');
    expect(w.get('.ai-kb-answer').text()).not.toContain('差旅.pdf');
    expect(w.findAll('.ai-kb-cite')).toHaveLength(4);
  });
  it('matches escaped text from the Java renderer and presents it as plain text', () => {
    const text = '住宿 <680 & 餐补> [A] 1.5元 <img src=x>';
    const result = {
      ...checked,
      answer: '住宿 &lt;680 &amp; 餐补&gt; \\[A\\] 1\\.5元 &lt;img src\\=x&gt; [来源1]',
      claims: [{ ...checked.claims![0], text }],
    };
    const w = view(result);
    expect(w.findAll('.ai-kb-cite')).toHaveLength(1);
    expect(w.get('.ai-kb-answer').text()).toContain(text);
    expect(w.find('img').exists()).toBe(false);
  });
  it.each([
    'unverified',
    'incorrect text',
    'different label order',
    'fake label',
    'absent',
    'invalid quote',
    'out of range',
    'unrecognized marker',
  ])('does not link %s', (reason) => {
    const result = structuredClone(checked);
    switch (reason) {
      case 'unverified':
        result.groundingStatus = 'evidence_provided_unverified';
        result.claims = [];
        break;
      case 'incorrect text':
        result.answer = '另一个回答。 [来源1]';
        break;
      case 'different label order':
        result.answer = result.answer.replace('[来源2] [来源1]', '[来源1] [来源2]');
        break;
      case 'fake label':
        result.answer = '[来源5] ' + result.answer;
        break;
      case 'absent':
        delete result.claims;
        break;
      case 'invalid quote':
        result.claims![0].citations[0].quoteCharStart--;
        break;
      case 'out of range':
        result.claims![0].citations[0].source = '来源6';
        break;
      case 'unrecognized marker':
        result.answer = result.answer + ' [来源9]';
        break;
    }
    const w = view(result);
    expect(w.find('.ai-kb-cite').exists()).toBe(false);
    expect(w.get('.ai-kb-answer').text()).toBe(result.answer);
    if (['invalid quote', 'out of range', 'unverified', 'absent'].includes(reason))
      expect(w.find('mark').exists()).toBe(false);
  });
});

describe('inline citation hover/focus preview card', () => {
  it('shows source metadata and matched quote on focus, dismisses on Escape, and never mutates answer text', async () => {
    const wrapper = view();
    const badges = wrapper.findAll('.ai-kb-cite');
    const answerBefore = wrapper.get('.ai-kb-answer').text();

    await badges[0].trigger('focus');
    const card = wrapper.get('.ai-kb-cite-preview');
    expect(card.attributes('role')).toBe('tooltip');
    expect(badges[0].attributes('aria-describedby')).toBe(card.attributes('id'));
    expect(card.get('.ai-kb-cite-preview-title').text()).toBe('差旅.pdf');
    expect(card.get('.ai-kb-cite-preview-loc').text()).toContain('第 3 页');
    expect(card.get('.ai-kb-cite-preview-quote').text()).toBe('上海住宿每晚680元。');
    expect(card.find('mark').exists()).toBe(false);
    expect(wrapper.get('.ai-kb-answer').text()).toBe(answerBefore);

    const esc = new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true });
    document.dispatchEvent(esc);
    await nextTick();
    expect(esc.defaultPrevented).toBe(true);
    expect(wrapper.find('.ai-kb-cite-preview').exists()).toBe(false);
    expect(badges[0].attributes('aria-describedby')).toBeUndefined();
  });

  it('uses intentional initial hover delay then opens immediately on consecutive citation hover and closes on click', async () => {
    vi.useFakeTimers();
    try {
      const wrapper = view();
      const badges = wrapper.findAll('.ai-kb-cite');

      await badges[0].trigger('pointerenter', { pointerType: 'mouse' });
      expect(wrapper.find('.ai-kb-cite-preview').exists()).toBe(false);

      vi.advanceTimersByTime(160);
      await nextTick();
      expect(wrapper.get('.ai-kb-cite-preview-title').text()).toBe('差旅.pdf');

      // Moving directly to a second citation switches immediately (0ms).
      await badges[1].trigger('pointerenter', { pointerType: 'mouse' });
      await nextTick();
      expect(wrapper.get('.ai-kb-cite-preview-title').text()).toBe('材料.xlsx');
      expect(wrapper.get('.ai-kb-cite-preview-count').text()).toContain('2');

      // Clicking opens the full source disclosure and clears the hover preview card.
      await badges[1].trigger('click');
      await nextTick();
      expect(wrapper.find('.ai-kb-cite-preview').exists()).toBe(false);
      expect(wrapper.find('.ai-kb-source[data-inspecting]').exists()).toBe(true);
    } finally {
      vi.useRealTimers();
    }
  });
});
