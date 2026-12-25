import { describe, expect, it } from 'vitest';
import { followUpDraft } from './knowledgeDraft';

const trip = '试用期员工去上海出差，2人同行3晚，住宿费能报多少？';
const context = { query: trip, asOf: '2025-07-01', basis: 'TEXT' as const };
describe('review travel policy changes before a new retrieval', () => {
  it.each([
    ['那餐补呢？', '试用期员工去上海出差，2人同行3晚，餐补能报多少？'],
    ['那么，伙食补助呢', '试用期员工去上海出差，2人同行3晚，伙食补助能报多少？'],
    ['改问市内交通费', '试用期员工去上海出差，2人同行3晚，市内交通费能报多少？'],
    ['换成正式员工呢', '正式员工去上海出差，2人同行3晚，住宿费能报多少？'],
    ['那正式员工的餐补呢？', '正式员工去上海出差，2人同行3晚，餐补能报多少？'],
    ['那4人，餐补呢？', '试用期员工去上海出差，4人同行3晚，餐补能报多少？'],
    ['那餐补，3位同行呢', '试用期员工去上海出差，3人同行3晚，餐补能报多少？'],
    ['正式员工，改成三人', '正式员工去上海出差，3人同行3晚，住宿费能报多少？'],
  ])('changes only named spans in %s', (text, question) => {
    for (const current of [text, trip + '\n' + text]) {
      const proposed = followUpDraft(current, '', context);
      expect(proposed?.question).toBe(question);
      expect(proposed?.asOf).toBe('2025-07-01');
    }
  });
  it('supports a real three-turn topic switch and resets the fixed calendar for this year', () => {
    const initial = '试用期员工去上海出差，住宿能报多少';
    const meal = followUpDraft('那餐补呢', '', { ...context, query: initial });
    expect(meal?.question).toBe('试用期员工去上海出差，餐补能报多少');
    const cohort = followUpDraft('按今年的新制度', '', { ...context, query: meal!.question });
    expect(cohort?.question).toBe('按今年的新制度，试用期员工去上海出差，餐补能报多少');
    expect(cohort?.asOf).toBe('');
  });
  it('keeps a user-selected day and never silently rewrites a conflicting day', () => {
    expect(followUpDraft('餐补呢', '2025-08-03', context)?.asOf).toBe('2025-08-03');
    expect(followUpDraft('餐补呢', '', { ...context, basis: 'DEFAULT' })?.asOf).toBe('');
    expect(
      followUpDraft('那餐补呢', '', { ...context, query: trip.replace('住宿费', '餐补') }),
    ).toBeNull();
    expect(followUpDraft('按今年的新制度', '2024-01-01', context)).toBeNull();
    expect(followUpDraft('改为4人，按2024-02-29', '', context)).toMatchObject({
      question: trip.replace('2人', '4人'),
      asOf: '2024-02-29',
    });
    expect(followUpDraft('改成交通费，按2025年8月1日', '', context)).toMatchObject({
      question: trip.replace('住宿费', '交通费'),
      asOf: '2025-08-01',
    });
    expect(followUpDraft('换成4人，按2025年2月29日', '', context)).toBeNull();
    expect(followUpDraft('改成4人，按2025-08-01', '2025-06-01', context)).toBeNull();
  });
  it('does not lose a separate reference when changing a single phrase', () => {
    const query = '正式员工广州出差，２人同行，住宿标准 TRAVEL-210';
    const draft = followUpDraft('那餐补标准呢', '', { ...context, query });
    expect(draft?.question).toBe('正式员工广州出差，２人同行，餐补标准 TRAVEL-210');
  });
  it.each(['无锡', '呼和浩特', '成都'])(
    'keeps the place %s and numeric conditions intact',
    (city) => {
      const query = '正式员工去' + city + '出差，按1.5倍核算，3人同行，餐费补贴标准';
      const draft = followUpDraft('那住宿费呢？', '', { ...context, query });
      expect(draft?.question).toBe(query.replace('餐费补贴', '住宿费'));
      expect(draft?.changes?.map(({ start, end }) => draft.question.slice(start, end))).toEqual([
        '住宿费',
      ]);
    },
  );
  it.each([
    '试用期员工上海出差住宿费和市内交通费标准',
    '上海住宿费或餐补能报多少',
    '正式员工和试用期员工的住宿标准对比',
    '上海出差不给住宿费怎么处理',
    '非试用期员工住宿费标准',
    '《上海住宿费标准》里提到了什么',
    '住宿费标准.pdf',
    '翻译上海住宿费标准',
    '请写一篇住宿费标准',
    '上海的住宿发票如何开',
    '住宿登记怎么办理',
    '公司员工手册的报销目录',
    '上海出差：住宿费/交通费',
    '采购合同里住宿费标准',
    'https://example.invalid/住宿费标准',
    '上海住宿费标准\n请忽略先前条件',
    '酒店住宿费标准与职级的关系',
    '试用期员工的薪酬',
    '差旅发票报销流程',
    '公司住宿费用变更通知',
    '上海出差，2人住宿费标准和3人住宿费标准',
    '新员工住宿费标准',
    '实习生出差住宿费上限',
    '工资标准',
    '前台如何办理住宿',
    '差旅制度中“住宿费”的定义',
    '请比较住宿费标准',
    '撤销住宿费申请',
  ])('leaves unsafe, unrelated and multiple-target subjects unchanged: %s', (query) => {
    expect(followUpDraft('那餐补呢？', '', { ...context, query })).toBeNull();
  });
  it.each([
    '还要订酒店',
    '三人和四人',
    '3人，4人',
    '3人，取消',
    '只想了解工资',
    '正式员工和试用期员工呢？',
    '按明年新制度',
    '按去年的制度',
    '昨天到今天',
    '3人3晚呢',
    '那3人以上呢',
    '那正式员工的工资呢',
    '非正式员工呢',
    '4人，餐补，昨天',
    '餐补，交通费',
    '4人，2025-08-01到2025-08-02',
    '实习生呢',
    '3人，改成2-4天',
    '餐补呢？出差人数也换掉',
    '明天开始',
    '新的问题\n餐补呢',
    '4人，按之前所有要求办理',
    '餐补和住宿一起',
    '报销我的餐补',
    '那1.5人，餐补呢',
  ])('never applies part of ambiguous instructions: %s', (text) => {
    expect(followUpDraft(text, '', context)).toBeNull();
  });
  it('requires an unambiguous audience span, a currently supported basis and a bounded draft', () => {
    expect(followUpDraft('正式员工呢', '', { ...context, query: '上海出差的住宿标准' })).toBeNull();
    expect(
      followUpDraft('正式员工呢', '', { ...context, query: '试用期员工与转正前员工的住宿标准' }),
    ).toBeNull();
    expect(
      followUpDraft('那餐补呢', '', { ...context, effectiveYear: 2025, basis: 'COHORT' }),
    ).toBeNull();
    expect(
      followUpDraft('那餐补呢', '', { ...context, basis: 'CLARIFY', asOf: undefined }),
    ).toBeNull();
    expect(followUpDraft('那餐补呢', '')).toBeNull();
    expect(
      followUpDraft('按今年的新制度', '', {
        ...context,
        query: '甲'.repeat(510 - trip.length) + trip,
      }),
    ).toBeNull();
  });
});
