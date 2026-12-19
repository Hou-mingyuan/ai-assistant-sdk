import type { KnowledgeAnswerResult } from './api';
import { isKnowledgeAnswerResult } from './knowledgeWire';

export type QuoteRange = { start: number; end: number };
export type CitationTarget = { source: number; ranges: QuoteRange[] };
type Line = { body: string; ending: string; targets: CitationTarget[] };

// Mirror KnowledgeGroundingContract.appendVisible exactly. An unsupported
// spelling or a changed renderer must fall back to the original plain text.
function renderedClaim(text: string): string {
  return text.replace(/[!-/:-@[-`{-~]/g, (unit) => {
    if (unit === '&') return '&amp;';
    if (unit === '<') return '&lt;';
    if (unit === '>') return '&gt;';
    return '\\' + unit;
  });
}

function union(ranges: QuoteRange[]): QuoteRange[] {
  const result: QuoteRange[] = [];
  for (const range of [...ranges].sort((a, b) => a.start - b.start || b.end - a.end)) {
    const last = result[result.length - 1];
    if (last && range.start < last.end) last.end = Math.max(last.end, range.end);
    else result.push({ ...range });
  }
  return result;
}

/** Never infer a link from brackets in unstructured model output. */
export function answerLinks(result: KnowledgeAnswerResult) {
  const text = result.answer.slice(0, result.refinement?.sourceListStart ?? undefined);
  const all = result.evidence.map(() => [] as QuoteRange[]);
  const plain = () => ({ lines: [] as Line[], tail: text, all });
  if (
    result.groundingStatus !== 'claims_model_checked' ||
    !isKnowledgeAnswerResult(result) ||
    !result.claims?.length
  )
    return plain();
  const lines: Line[] = [];
  const expected: string[] = [];
  for (const claim of result.claims) {
    if (/\[\s*(?:来源|数据表)/.test(claim.text)) return plain();
    const targets = new Map<number, QuoteRange[]>();
    for (const citation of claim.citations) {
      const index = Number(citation.source.slice(2)) - 1;
      const source = result.evidence[index];
      const range = {
        start: citation.quoteCharStart - source.charStart,
        end: citation.quoteCharEnd - source.charStart,
      };
      if (!targets.has(index)) targets.set(index, []);
      targets.get(index)!.push(range);
      all[index].push(range);
    }
    const text = claim.text.trim();
    // Keep a short CJK ending with its badges, without breaking a surrogate pair.
    const ending = /[\u3400-\u9fff]{1,3}[。？！；]?$/.exec(text)?.[0] ?? '';
    const line = {
      body: text.slice(0, text.length - ending.length),
      ending,
      targets: Array.from(targets, ([source, ranges]) => ({ source, ranges: union(ranges) })),
    };
    lines.push(line);
    expected.push(
      renderedClaim(text) +
        line.targets.map((target) => ' [来源' + (target.source + 1) + ']').join(''),
    );
  }
  const prefix = expected.join('\n\n');
  if (text !== prefix && !text.startsWith(prefix + '\n\n')) return plain();
  // Server-supplied effective dates and audience notes stay visible, without links.
  return { lines, tail: text.slice(prefix.length), all: all.map(union) };
}

export function excerptParts(text: string, ranges: QuoteRange[]) {
  const parts: { text: string; quote?: number }[] = [];
  let at = 0;
  for (const [quote, range] of union(ranges).entries()) {
    if (range.start > at) parts.push({ text: text.slice(at, range.start) });
    parts.push({ text: text.slice(range.start, range.end), quote });
    at = range.end;
  }
  if (at < text.length) parts.push({ text: text.slice(at) });
  return parts;
}
