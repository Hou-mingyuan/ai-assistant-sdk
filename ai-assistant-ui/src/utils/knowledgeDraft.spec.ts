import { describe, expect, it } from 'vitest';
import { findParty, followUpDraft, partyValue, replaceParty } from './knowledgeDraft';

const original = '正式员工上海出差，2人3晚的住宿标准 ROOM-210';
const context = { query: original, basis: 'TEXT' as const, asOf: '2025-07-01' };

describe('party size editing in a knowledge draft', () => {
  it.each([
    '2人出差',
    '２ 人同行',
    '两个人同行',
    '3名员工',
    '12位同事',
    '一人入住',
    '2名正式员工',
    '3人3晚',
    '5000人参会',
    '九十九人同行',
  ])('identifies a single concrete count in %s', (text) => {
    const party = findParty(text);
    expect(party).toBeTruthy();
    expect(replaceParty(text, party!, 4)).toBe('4' + text.slice(party!.end));
  });
  it.each([
    '1000名额',
    '三人行出版社',
    '申请编号A2人',
    '第2人签字',
    '按人均标准',
    '2人以上',
    '2人及以下',
    '最多2人',
    '2人或3人',
    '2至3人',
    '2 - 3 人',
    '1.5人',
    '1,200人',
    '-2人',
    '0人',
    '002人',
    '2025年7月1日',
    '上限680元',
    '2025-07-01 3晚',
    '2人次',
    '第二人',
    '不超过3人',
    '3人以内',
    '1000余人',
    '２～３人',
    '2人和一位同事',
    '3人间',
    '人事制度',
    '《2人住宿标准》',
    '出差2人.txt',
    '10001人',
    '每满10人减免',
    '取小数点后2位',
    '3位数的区号',
    '验证码末四位',
    '四位小数',
    '成绩排在前3名',
    '按2人一组分配',
    '申请人不得少于2人',
    '3、4人都能报销吗',
    '第 3 名',
    '二十人上下',
    '5人以下或等于5',
    '统一人员管理',
    '唯一人员编号',
    '每间可住2人',
    '2人/间的标准',
    '3人/晚怎么分摊',
    '每两人一间',
    '1名到2名员工',
    '新制度要求至少有3人',
    '排行榜第1名',
    '3人上限',
    '人数不低于5人',
    '人员约有3人参加',
    '请按每组2人分配',
    '预订最多可容纳3人的房间',
    '3人及以上报销规则',
    '门店人均费用在300元至500元之间',
    '每人每天2人次限额',
    '2位验证码',
    '2人份工作餐',
    '第2名乘客',
    '1人或多人',
    '一个人名',
    '不含2人',
    '2人或以上',
  ])('declines ambiguous counts or non-people uses in %s', (text) => {
    expect(findParty(text)).toBeNull();
  });
  it.each(['', '01', '０', '0', '1e3', '-5', '1.5', '99999', '３人', ' 3 ', '十多'])(
    'never rounds, clamps or strips %s',
    (value) => {
      expect(partyValue(value)).toBeNull();
    },
  );
  it.each([0, 1.2, 10000, -1, Number.NaN])('rejects an invalid replacement %s', (n) => {
    expect(replaceParty(original, findParty(original)!, n)).toBeNull();
  });
  it('refuses a stale offset and a length overflow', () => {
    const position = findParty(original)!;
    expect(replaceParty('新' + original, position, 4)).toBeNull();
    const long = '2人出差' + '甲'.repeat(508);
    expect(replaceParty(long, findParty(long)!, 33)).toBeNull();
  });
  it('does not change the original spelling if the count is left alone', () => {
    for (const question of ['两人同行', '２人出差', '三个人一起出差']) {
      const position = findParty(question)!;
      expect(replaceParty(question, position, position.size)).toBe(question);
    }
  });
  it('recognizes a party after a business code without changing that code', () => {
    expect(findParty('上海 ROOM-210，2人同行')?.size).toBe(2);
  });
});
describe('standalone, editable follow-up suggestions', () => {
  it.each([
    '那3人呢？',
    '改成3个人',
    '换成 ３ 位',
    '三人呢',
    '改为3名同事',
    '那三位呢？',
    '3人',
    '3人同行呢',
  ])('changes only the count for %s', (short) => {
    expect(followUpDraft(short, '', context)).toEqual({
      question: original.replace('2人', '3人'),
      asOf: '2025-07-01',
      changes: [{ start: original.indexOf('2人'), end: original.indexOf('2人') + 1 }],
    });
  });
  it('uses the calendar chosen for this turn and does not fix a default date', () => {
    expect(followUpDraft('3人呢', '2026-05-01', context)?.asOf).toBe('2026-05-01');
    expect(followUpDraft('3人呢', '', { ...context, basis: 'DEFAULT' })?.asOf).toBe('');
  });
  it('corrects an appended condition, not an arbitrary edited question', () => {
    expect(followUpDraft(original + '\n那3人呢？', '', context)?.question).toBe(
      original.replace('2人', '3人'),
    );
    expect(followUpDraft('另外的条款\n3人呢？', '', context)).toBeNull();
  });
  it.each([
    '改成3人或4人',
    '2-3人',
    '3人以上',
    '3人3晚呢',
    '翻译一下这三人',
    '去年呢',
    '从昨天到今天',
    '2025-02-29',
    '2026-01-01至2026-01-05',
    '换个问题',
    '三位员工的薪酬政策',
    '换成2025年2月30日',
    '三人和孩子',
    '0人',
    '实际3人',
    '1.5人',
    '2人',
  ])('leaves ambiguous text and topic switches alone (%s)', (short) => {
    expect(followUpDraft(short, '', context)).toBeNull();
  });
  it('won’t infer for unresolved dates, cohorts, absent metadata or competing date choices', () => {
    expect(
      followUpDraft('3人呢', '', { ...context, basis: 'CLARIFY', asOf: undefined }),
    ).toBeNull();
    expect(
      followUpDraft('3人呢', '', { ...context, basis: 'COHORT', effectiveYear: 2025 }),
    ).toBeNull();
    expect(followUpDraft('3人呢', '')).toBeNull();
    expect(followUpDraft('2025-12-31呢', '2025-06-01', context)).toBeNull();
  });
  it('preserves reference numbers and leap day in a date-only correction', () => {
    expect(followUpDraft('那2024年2月29日呢？', '', context)).toEqual({
      question: original,
      asOf: '2024-02-29',
    });
    expect(followUpDraft('2024-02-29', '', context)).toEqual({
      question: original,
      asOf: '2024-02-29',
    });
  });
});
