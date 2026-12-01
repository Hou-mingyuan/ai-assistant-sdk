import { describe, expect, it } from 'vitest';
import { buildLlmMatchPrompt, applyLlmMatches } from './llm';
import type { FormField } from './scanner';
import type { MatchResult } from './matcher';

const field = (id: string, type: FormField['type'] = 'text'): FormField => ({
  id,
  type,
  labels: [id],
  currentValue: 'PRIVATE_OLD_VALUE',
  options: [],
  el: document.createElement('input'),
  els: [],
  visible: true,
});
const pair = (key: string, ids?: string[]): MatchResult => ({
  pair: { key, value: 'PRIVATE_NEW_VALUE', raw: '' },
  field: null,
  confidence: 0,
  strategy: 'none',
  matchedLabel: null,
  candidateFieldIds: ids,
});

describe('LLM field matching boundary', () => {
  it('sends names and row candidates, excluding values and password fields', () => {
    const request = buildLlmMatchPrompt(
      [pair('收件渠道', ['email'])],
      [field('email'), field('password', 'password')],
      50,
    );
    expect(request.prompt).not.toContain('PRIVATE_');
    expect(request.prompt).not.toContain('password');
    const result = applyLlmMatches('[{"index":0,"fieldId":"email"}]', [pair('收件渠道')], request);
    expect(result[0].pair.value).toBe('PRIVATE_NEW_VALUE');
    expect(result[0].strategy).toBe('llm');
  });
  it.each([
    '[{"index":0,"fieldId":"unknown"}]',
    '[{"index":0,"fieldId":"row2"}]',
    '[{"index":99,"fieldId":"row1"}]',
    '[{"index":0,"fieldId":"row1"},{"index":0,"fieldId":"row1"}]',
    '{}',
    'invalid json',
  ])('rejects malformed, duplicate and out-of-row mappings: %s', (raw) => {
    const matches = [pair('客户', ['row1'])];
    const request = buildLlmMatchPrompt(matches, [field('row1'), field('row2')], 50);
    expect(() => applyLlmMatches(raw, matches, request)).toThrow();
    expect(matches[0].field).toBeNull();
  });
});
