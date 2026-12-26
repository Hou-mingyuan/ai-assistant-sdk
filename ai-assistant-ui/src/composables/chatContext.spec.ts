import { describe, expect, it } from 'vitest';
import { historyPayload, recentChatContext } from './chatContext';
import type { Message } from '../types/message';

function pair(question = '2人上海出差3晚', answer = '住宿费 1,298.75 元'): [Message, Message] {
  return [
    {
      role: 'user',
      content: question,
      request: { kind: 'chat', payload: { text: question, action: 'chat' } },
    },
    { role: 'assistant', content: answer, meta: { answerChars: answer.length } },
  ];
}
describe('bounded text conversation context', () => {
  it.each(['查库：合成记录', '/db orders', '📄 payroll.txt', '/page', '🖼️ demo'])(
    'never replays a private text-only legacy pair for %s',
    (question) => {
      expect(
        recentChatContext([
          { role: 'user', content: question },
          { role: 'assistant', content: 'private' },
        ]).pairs,
      ).toEqual([]);
    },
  );
  it('keeps complete ordinary legacy pairs but skips error messages and richer records without completion evidence', () => {
    const prior: Message[] = [
      { role: 'user', content: '普通问题' },
      { role: 'assistant', content: '公开答复' },
      { role: 'user', content: 'retry' },
      { role: 'assistant', content: 'Error: timeout' },
      { role: 'user', content: 'other' },
      { role: 'assistant', content: 'unconfirmed', timestamp: 1 },
    ];
    expect(recentChatContext(prior).pairs).toEqual([{ question: '普通问题', answer: '公开答复' }]);
  });
  it('keeps six most recent complete exchanges in chronological order', () => {
    const turns = Array.from({ length: 8 }, (_, i) => pair('q' + i, 'a' + i)).flat();
    const ctx = recentChatContext(turns);
    expect(ctx.limited).toBe(true);
    expect(historyPayload(ctx).map((item) => item.content)).toEqual(
      turns.slice(4).map((item) => item.content),
    );
    expect(historyPayload(ctx).map((item) => item.role)).toEqual([
      'user',
      'assistant',
      'user',
      'assistant',
      'user',
      'assistant',
      'user',
      'assistant',
      'user',
      'assistant',
      'user',
      'assistant',
    ]);
  });
  it('keeps exact Unicode and decimal punctuation without truncating individual conditions', () => {
    const a = pair('截至2025-07-01，２人同行', '订单 #001，净收款 9007199254740992.01 元 🧾');
    const size = a[0].content.length + a[1].content.length;
    expect(recentChatContext(a, size - 1)).toEqual({ pairs: [], limited: true });
    expect(recentChatContext(a, size)).toEqual({
      pairs: [{ question: a[0].content, answer: a[1].content }],
      limited: false,
    });
  });
  it.each([0, -1])('allows the host to turn off history with limit %d', (n) => {
    expect(recentChatContext(pair(), n)).toEqual({ pairs: [], limited: false });
  });
  it('does not skip a recent oversized reply and silently pick older facts', () => {
    const all = [...pair('old', '1'), ...pair('corrected', '2'.repeat(48000))];
    expect(recentChatContext(all, 100000)).toEqual({ pairs: [], limited: true });
    expect(recentChatContext([...all, ...pair('a', 'b')], 4)).toEqual({
      pairs: [{ question: 'a', answer: 'b' }],
      limited: true,
    });
  });
  it('cannot supply a future or self-referential turn when regenerating a prior question', () => {
    const answers = [...pair('A', 'first'), ...pair('B', 'later'), ...pair('C', 'future')];
    expect(recentChatContext(answers, 48000, 2).pairs).toEqual([
      { question: 'A', answer: 'first' },
    ]);
    expect(recentChatContext(answers, 48000, 0).pairs).toEqual([]);
  });
  it('tolerates an orphan at either end after deletion or eviction', () => {
    const [user, reply] = pair('private', 'excluded');
    const ctx = recentChatContext([reply, ...pair('ok', 'yes'), user]);
    expect(ctx.pairs).toEqual([{ question: 'ok', answer: 'yes' }]);
  });
  it.each([
    [
      'database command',
      { request: { kind: 'chat', payload: { text: '查库：东区', action: 'chat' } } },
    ],
    [
      'alternate command',
      { request: { kind: 'chat', payload: { text: ' /DB secret', action: 'chat' } } },
    ],
    ['private mark', { meta: { historyScope: 'database' } }],
    ['separate question', { meta: { historyChoice: 'separate' } }],
    ['file transfer', { request: { kind: 'file', question: 'secret' } }],
    ['local page snapshot', { request: undefined }],
    ['translate', { request: { kind: 'chat', payload: { text: 'secret', action: 'translate' } } }],
    ['summary', { request: { kind: 'chat', payload: { text: 'secret', action: 'summarize' } } }],
    [
      'picture',
      {
        request: { kind: 'chat', payload: { text: 'secret', action: 'chat', imageData: 'secret' } },
      },
    ],
    [
      'photos',
      {
        request: {
          kind: 'chat',
          payload: { text: 'secret', action: 'chat', imageDataList: ['secret'] },
        },
      },
    ],
    ['legacy thumbnail', { imageThumb: 'private' }],
    ['malformed saved request', { request: { kind: 'chat' } }],
    ['invalid text', { request: { kind: 'chat', payload: { text: 37, action: 'chat' } } }],
  ] as const)('ignores %s', (_, change) => {
    const [user, reply] = pair();
    Object.assign(user, change);
    expect(recentChatContext([user, reply]).pairs).toEqual([]);
  });
  it.each([
    ['cancelled', { meta: undefined }],
    ['unverified partial', { meta: { elapsedMs: 4 } }],
    ['database result', { meta: { historyScope: 'database', answerChars: 6 } }],
    ['corrupt length', { meta: { answerChars: 2000 } }],
    ['empty content', { meta: { answerChars: 2 }, content: '  ' }],
    ['invalid archive', { contentArchive: 7 }],
  ] as const)('excludes %s replies', (_, change) => {
    const [user, reply] = pair();
    Object.assign(reply, change);
    expect(recentChatContext([user, reply]).pairs).toEqual([]);
  });
  it('projects only the exact prompt and visible answer before external previews', () => {
    const [user, reply] = pair('问题', '回答');
    user.content += '![](secret)';
    reply.content += '\n\n![](secret)';
    reply.thinking = 'secret';
    reply.meta!.model = 'secret';
    expect(historyPayload(recentChatContext([user, reply]))).toEqual([
      { role: 'user', content: '问题' },
      { role: 'assistant', content: '回答' },
    ]);
  });
  it('never projects a legacy page attachment or a reviewed page answer into another turn', () => {
    const [user, reply] = pair('问题', '回答');
    if (user.request?.kind === 'chat') user.request.payload.pageContext = 'secret';
    expect(recentChatContext([user, reply]).pairs).toEqual([]);
    if (user.request?.kind === 'chat') delete user.request.payload.pageContext;
    reply.meta!.historyScope = 'page';
    expect(recentChatContext([user, reply]).pairs).toEqual([]);
  });
});
