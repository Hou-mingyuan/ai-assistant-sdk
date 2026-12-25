import type { KnowledgeAnswerResult } from './api';
import { isKnowledgeDate } from './knowledgeWire';
import { newPolicySubject, travelEdits, type DraftEdit } from './knowledgeTravel';

type Refinement = KnowledgeAnswerResult['refinement'];
type Party = { start: number; end: number; raw: string; size: number };
export type KnowledgeDraft = {
  question: string;
  asOf: string;
  requireDate?: boolean;
  fromPrevious?: boolean;
  currentYear?: boolean;
  changes?: { start: number; end: number }[];
};

function digits(text: string) {
  return text.replace(/[０-９]/g, (c) => String.fromCharCode(c.charCodeAt(0) - 0xfee0));
}

export function partyValue(text: string): number | null {
  const plain = digits(text);
  if (/^[1-9][0-9]{0,3}$/.test(plain)) return Number(plain);
  if (plain === '两') return 2;
  const han = '一二三四五六七八九';
  const number = (s: string) => han.indexOf(s) + 1;
  const match = /^([一二三四五六七八九]?)十([一二三四五六七八九]?)$/.exec(plain);
  if (match) return (match[1] ? number(match[1]) : 1) * 10 + (match[2] ? number(match[2]) : 0);
  return plain.length === 1 && number(plain) > 0 ? number(plain) : null;
}

const quantity = /([0-9０-９]+|[零〇一二两三四五六七八九十百千万]+)\s*(?:个\s*人|人|位|名)/g;
const identifierOrRange =
  /(?:[A-Za-z0-9０-９._．+\-—–~～至到第前后末<>≤≥]|[0-9０-９一二三四五六七八九十][、,])$/;
const boundOrCapacity =
  /(?:不?[少多低高大小]于|至少|至多|最多|不?超过?|约|近|不足|不含|[上下]限|满|每[组间桌车房]?|可住|限住|容纳)(?:有|为|达)?$/;
const unitOrBound =
  /^(?:以上|以下|及以|以内|起|左右|上下|上限|下限|一组|一间|次|行|间|房|额|置|份|称|或|至|到|[~～—–/／-])/;

// Locate one editable count, never a range, a room type, a title or a numeric identifier.
// Offsets refer to the original draft including spaces, not to normalized text.
export function findParty(text: string): Party | null {
  if (
    !text ||
    text.length > 512 ||
    /[《》“”「」"'`]|https?:\/\/|\.(?:txt|md|pdf|docx?|xlsx?)\b/i.test(text)
  )
    return null;
  const matches = [...text.matchAll(quantity)];
  if (matches.length !== 1) return null;
  const match = matches[0];
  const start = match.index!;
  const raw = match[1];
  const size = partyValue(raw);
  const left = text.slice(0, start).trimEnd();
  const right = text.slice(start + match[0].length).trimStart();
  if (
    !size ||
    identifierOrRange.test(left) ||
    boundOrCapacity.test(left) ||
    unitOrBound.test(right) ||
    (/[0-9０-９]，$/.test(left) && raw.length === 3) ||
    (match[0].endsWith('位') && /^(?:数|小数|编码|密码|编号|验证码)/.test(right)) ||
    (match[0].endsWith('人') && /^[员名民事力生大]/.test(right))
  )
    return null;
  return { start, end: start + raw.length, raw, size };
}

export function replaceParty(text: string, party: Party, size: number): string | null {
  if (!Number.isInteger(size) || size < 1 || size > 9999) return null;
  const current = findParty(text);
  if (!current || current.start !== party.start || current.raw !== party.raw) return null;
  if (current.size === size) return text;
  const next = text.slice(0, current.start) + size + text.slice(current.end);
  return next.length <= 512 ? next : null;
}

const followPrefix = /^(?:改为|换成|改成|改问|换到|调整为|按)\s*/;
const followSuffix = /\s*(?:呢|如何|怎么样)?[？！?!。]*$/;
const partyReply =
  /^([0-9０-９]{1,4}|[一二两三四五六七八九十]{1,3})\s*(?:个人|人|位|名)(?:同行|员工|同事)?$/;
function readDay(text: string): string | null {
  const normalized = digits(text);
  const match = /^(\d{4})年(\d{1,2})月(\d{1,2})日$/.exec(normalized);
  const iso = match
    ? match[1] + '-' + match[2].padStart(2, '0') + '-' + match[3].padStart(2, '0')
    : normalized;
  return isKnowledgeDate(iso) ? iso : null;
}

/** A suggestion is always a new draft. No retrieval, answer or automatic submission here. */
export function followUpDraft(
  text: string,
  calendar: string,
  context?: Refinement,
): KnowledgeDraft | null {
  if (
    !context ||
    context.effectiveYear != null ||
    context.basis === 'COHORT' ||
    context.query.length > 512 ||
    context.basis === 'CLARIFY' ||
    !context.query.trim()
  )
    return null;
  const base = context.query;
  const appended = text.startsWith(base + '\n');
  const tail = (appended ? text.slice(base.length + 1) : text).trim();
  if (!tail || tail.length > 40 || /[\r\n]/.test(tail) || tail === base) return null;
  const prompt = tail
    .replace(/^那(?:么)?[，,]?\s*/, '')
    .replace(followSuffix, '')
    .trim();
  const fixed = calendar && !(appended && calendar === context.asOf);
  if (/^按今年的?新制度$/.test(prompt)) {
    if (fixed || !newPolicySubject(base) || prompt.length + 1 + base.length > 512) return null;
    return {
      question: prompt + '，' + base,
      asOf: '',
      currentYear: true,
      changes: [{ start: 0, end: prompt.length }],
    };
  }
  const parts = prompt.split(/[，,]/);
  if (parts.length > 2) return null;
  const edits: DraftEdit[] = [];
  let day: string | null = null;
  for (const part of parts) {
    const change = part.trim().replace(followPrefix, '');
    const date = readDay(change);
    if (date) {
      if (day || (fixed && calendar !== date)) return null;
      day = date;
      continue;
    }
    const size = partyValue(partyReply.exec(change)?.[1] ?? '');
    if (size) {
      const previous = findParty(base);
      if (!previous) return null;
      edits.push({
        start: previous.start,
        end: previous.end,
        value: previous.size === size ? previous.raw : String(size),
      });
      continue;
    }
    const travel = travelEdits(base, change);
    if (!travel) return null;
    edits.push(...travel);
  }
  // Every part must resolve. Duplicate targets are ambiguous even when one of
  // the instructions would leave the original value unchanged.
  let question = '';
  let cursor = 0;
  const changes: NonNullable<KnowledgeDraft['changes']> = [];
  for (const { start, end, value } of edits.sort((a, b) => a.start - b.start)) {
    if (start < cursor) return null;
    question += base.slice(cursor, start);
    if (value !== base.slice(start, end))
      changes.push({ start: question.length, end: question.length + value.length });
    question += value;
    cursor = end;
  }
  question += base.slice(cursor);
  if ((!changes.length && !day) || question.length > 512) return null;
  const asOf = day || calendar || (context.basis === 'DEFAULT' ? '' : context.asOf || '');
  return changes.length ? { question, asOf, changes } : { question, asOf };
}
