import { describe, expect, it } from 'vitest';
import { createReplyText } from './replyText';

describe('visible streaming text', () => {
  it.each([
    '<think>waiting</think>',
    '<think type="internal">not an answer</think>',
    '<tool_call id="lookup">{"name":"query"}</tool_call>',
    '<THINK>one</Think><think>two</think>',
    '<tool_call>{"name":"lookup"}</tool_call>',
    '<tool_result name="lookup">result</tool_result>',
    '<agent_step status="running">progress</agent_step>',
  ])('preserves text on both sides at every possible split of %s', (block) => {
    const input = '人数 4' + block + '29 人';
    for (let i = 0; i <= input.length; i++) {
      const stream = createReplyText();
      const output = stream.push(input.slice(0, i)) + stream.push(input.slice(i)) + stream.finish();
      expect(output).toBe('人数 429 人');
      expect(stream.incomplete()).toBe(false);
    }
  });

  it.each([
    'x < y && y > 429',
    'a<b',
    '<thinking>503.01</thinking>',
    'HTML <article>金额</article>',
    '<artifact type="code">let x = 503</artifact>',
    'a <',
    'a <th',
  ])('preserves ordinary text: %s', (body) => {
    const stream = createReplyText();
    expect(Array.from(body, stream.push).join('') + stream.finish()).toBe(body);
    expect(stream.incomplete()).toBe(false);
  });

  it('never releases an unfinished result including a split closing tag', () => {
    const stream = createReplyText();
    expect(stream.push('保留的内容<tool_result name="lookup">内部')).toBe('保留的内容');
    expect(stream.push('字段</tool_res')).toBe('');
    expect(stream.finish()).toBe('');
    expect(stream.incomplete()).toBe(true);
  });
});
