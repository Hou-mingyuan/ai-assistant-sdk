import type { Message } from '../types/message';
import { isDatabaseQuestion } from '../composables/privateDatabaseHistory';
import { MAX_QUERY_FRAME } from './chatStreamReader';

export interface QueryResult {
  columns: string[];
  rows: string[][];
}

// DatabaseQuestions.cell emits decimal entities for these characters only.
// Decode one layer into text nodes. Never pass a database field to an HTML renderer.
const escaped = new Set(
  Array.from('&<>|\\' + String.fromCharCode(96) + '*_[]~', (c) => c.charCodeAt(0)),
);
function fields(line: string): string[] | undefined {
  if (!line.startsWith('| ') || !line.endsWith(' |')) return;
  const values = line.slice(2, -2).split(' | ');
  if (values.length > 20 || values.some((v) => v.includes('|'))) return;
  return values.map((value) =>
    value.replace(/&#(\d{2,3});/g, (entity, digits: string) =>
      escaped.has(Number(digits)) ? String.fromCharCode(Number(digits)) : entity,
    ),
  );
}

/** Recognize only a whole server result, never a table embedded in prose. */
export function parseDatabaseTable(content: string): QueryResult | undefined {
  if (content.length > MAX_QUERY_FRAME) return;
  const lines = content.trim().replace(/\r\n/g, '\n').split('\n');
  if (lines.length < 3 || lines.length > 102) return;
  const columns = fields(lines[0]);
  if (
    !columns ||
    columns.some((c) => !c.trim()) ||
    lines[1] !== '| --- '.repeat(columns.length) + '|'
  )
    return;
  const rows: string[][] = [];
  for (const line of lines.slice(2)) {
    const row = fields(line);
    if (!row || row.length !== columns.length) return;
    rows.push(row);
  }
  return { columns, rows };
}

export function databaseQuestion(user?: Message): string {
  if (
    user?.role !== 'user' ||
    user.meta?.historyScope !== 'database' ||
    user.request?.kind === 'file'
  )
    return '';
  const text = (user.request?.payload.text ?? user.contentArchive ?? user.content).trim();
  return isDatabaseQuestion(text) ? text : '';
}

export function questionBody(text: string): string {
  return text.trim().replace(/^(?:\/db(?=\s|$)|查(?:测试库|数据库|库))[：:\s]*/i, '');
}

export function revisedQuestion(original: string, body: string): string {
  const value = body
    .trim()
    .replace(/^(?:\/db(?=\s|$)|查(?:测试库|数据库|库)(?=[：:\s]|$))[：:\s]*/i, '');
  if (!value || !isDatabaseQuestion(original)) return '';
  return (/^\/db(?=\s|$)/i.test(original.trim()) ? '/db ' : '查库：') + value;
}

export function numericCell(value: string): boolean {
  // Never parse the displayed value as a JS number: cents, scale and leading zeros matter.
  return /^[-+]?\d+(?:\.\d+)?$/.test(value);
}
