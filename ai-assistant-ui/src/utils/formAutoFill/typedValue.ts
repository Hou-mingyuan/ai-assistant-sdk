import type { FormField } from './scanner';
import { isChoice, prepareChoices, type ChoicePlan } from './choiceValue';

export type ValueIssue = 'date' | 'datetime-local' | 'time' | 'number' | 'bounds';
export interface TypedValue {
  value: string;
  issue?: ValueIssue;
}

function decimal(raw: string): string | null {
  // Never delete arbitrary characters: "2人3晚", "1.5万" and "12%" are not plain numbers.
  const parts =
    /^([+-]?)([$¥￥€£]?)\s*((?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d+)?|\.\d+)([eE][+-]?\d+)?\s*(元|人|名|位|晚|天|次|个|件)?$/.exec(
      raw,
    );
  if (!parts || (parts[2] && parts[5] && parts[5] !== '元')) return null;
  const literal = (parts[1] === '-' ? '-' : '') + parts[3].replace(/,/g, '') + (parts[4] ?? '');
  const numeric = Number(literal);
  if (
    !Number.isFinite(numeric) ||
    (numeric === 0 && /[1-9]/.test(parts[3])) ||
    (Number.isInteger(numeric) && !Number.isSafeInteger(numeric))
  )
    return null;
  return literal;
}

function localDate(raw: string): string | null {
  const match =
    /^(\d{4})([-/.])(\d{1,2})\2(\d{1,2})$/.exec(raw) ??
    /^(\d{4})(年)(\d{1,2})月(\d{1,2})日$/.exec(raw);
  if (!match) return null;
  const [, year, , month, day] = match;
  const y = Number(year),
    m = Number(month),
    d = Number(day);
  const leap = y % 4 === 0 && (y % 100 !== 0 || y % 400 === 0);
  const lastDay = [31, leap ? 29 : 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31][m - 1];
  if (!y || !lastDay || d < 1 || d > lastDay) return null;
  return year + '-' + month.padStart(2, '0') + '-' + day.padStart(2, '0');
}

function localTime(raw: string): string | null {
  const match = /^([01]?\d|2[0-3]):([0-5]\d)(?::([0-5]\d)(\.\d{1,3})?)?$/.exec(raw);
  if (!match) return null;
  return match[1].padStart(2, '0') + raw.slice(match[1].length);
}

function localDateTime(raw: string): string | null {
  const parts = raw.split(/[T ]/);
  if (parts.length !== 2) return null;
  const day = localDate(parts[0]),
    time = localTime(parts[1]);
  return day && time ? day + 'T' + time : null;
}

const parsers = {
  'datetime-local': localDateTime,
  date: localDate,
  time: localTime,
  number: decimal,
};

/** Preview and commit use the same conversion. Never test a candidate on the user's element. */
export function prepareTypedValue(
  field: FormField | null,
  raw: string,
  aliases?: Record<string, string[]>,
): TypedValue | ChoicePlan | null {
  if (isChoice(field)) return prepareChoices(field, raw, aliases);
  if (!field || !Object.prototype.hasOwnProperty.call(parsers, field.type)) return null;
  const type = field.type as keyof typeof parsers;
  const value = parsers[type](raw.trim());
  if (!value) return { value: raw, issue: type };
  const input = field.el as HTMLInputElement;
  const probe = input.ownerDocument.createElement('input');
  probe.type = type;
  for (const attr of ['min', 'max', 'step', 'value']) {
    const setting = input.getAttribute(attr);
    if (setting != null) probe.setAttribute(attr, setting);
  }
  probe.value = value;
  if (!probe.value || probe.validity.badInput) return { value: raw, issue: type };
  if (
    probe.validity.rangeUnderflow ||
    probe.validity.rangeOverflow ||
    (probe.hasAttribute('step') && probe.validity.stepMismatch)
  )
    return { value: raw, issue: 'bounds' };
  return { value: probe.value };
}
