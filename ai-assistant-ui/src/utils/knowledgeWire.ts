import type {
  KnowledgeCapabilities,
  KnowledgeAnswerResult,
  KnowledgeDocument,
  KnowledgeIngestionJob,
  KnowledgeEvidence,
  KnowledgeSearchResult,
} from './api';
function isRecord(value: unknown): value is Record<string, unknown> {
  return value != null && typeof value === 'object' && !Array.isArray(value);
}

function isNonnegativeInteger(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= 0;
}

function isKnowledgeCoordinateRange(start: unknown, end: unknown, maximum: number): boolean {
  if (start == null && end == null) return true;
  return (
    isNonnegativeInteger(start) &&
    start >= 1 &&
    isNonnegativeInteger(end) &&
    end >= start &&
    end <= maximum
  );
}

const KNOWLEDGE_SOURCE_KINDS = new Set(['TEXT', 'PDF_PAGE', 'SHEET', 'SHEET_ROW']);

function isUtf16Boundary(text: string, offset: number): boolean {
  if (offset === 0 || offset === text.length) return true;
  const previous = text.charCodeAt(offset - 1);
  const current = text.charCodeAt(offset);
  return !(previous >= 0xd800 && previous <= 0xdbff && current >= 0xdc00 && current <= 0xdfff);
}

function isKnowledgeSourceLocation(
  value: unknown,
  evidenceStart: number,
  evidenceEnd: number,
  text: string,
): boolean {
  if (value == null) return true;
  return (
    text.length === evidenceEnd - evidenceStart &&
    isRecord(value) &&
    typeof value.truncated === 'boolean' &&
    Array.isArray(value.spans) &&
    value.spans.length <= 64 &&
    value.spans.every(
      (span) =>
        isRecord(span) &&
        typeof span.kind === 'string' &&
        KNOWLEDGE_SOURCE_KINDS.has(span.kind) &&
        isNonnegativeInteger(span.charStart) &&
        isNonnegativeInteger(span.charEnd) &&
        span.charStart >= evidenceStart &&
        span.charEnd >= span.charStart &&
        span.charEnd <= evidenceEnd &&
        isUtf16Boundary(text, span.charStart - evidenceStart) &&
        isUtf16Boundary(text, span.charEnd - evidenceStart) &&
        (span.physicalPage == null ||
          (isNonnegativeInteger(span.physicalPage) && span.physicalPage >= 1)) &&
        (span.sheetIndex == null || isNonnegativeInteger(span.sheetIndex)) &&
        (span.sheetName == null ||
          (typeof span.sheetName === 'string' && span.sheetName.length <= 256)) &&
        isKnowledgeCoordinateRange(span.rowStart, span.rowEnd, 1_048_576) &&
        isKnowledgeCoordinateRange(span.columnStart, span.columnEnd, 16_384),
    )
  );
}

function isKnowledgeEvidence(value: unknown): value is KnowledgeEvidence {
  return (
    isRecord(value) &&
    typeof value.documentId === 'string' &&
    /^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/i.test(value.documentId) &&
    typeof value.sourceName === 'string' &&
    isNonnegativeInteger(value.version) &&
    value.version >= 1 &&
    typeof value.chunkId === 'string' &&
    typeof value.heading === 'string' &&
    isNonnegativeInteger(value.charStart) &&
    isNonnegativeInteger(value.charEnd) &&
    value.charEnd >= value.charStart &&
    typeof value.text === 'string' &&
    value.charEnd - value.charStart === value.text.length &&
    typeof value.score === 'number' &&
    Number.isFinite(value.score) &&
    isKnowledgeSourceLocation(value.location, value.charStart, value.charEnd, value.text) &&
    isKnowledgePolicy(value.policy)
  );
}

export function isKnowledgeDate(value: unknown): value is string {
  if (typeof value !== 'string' || !/^(?!0000)[0-9]{4}-[0-9]{2}-[0-9]{2}$/.test(value))
    return false;
  const date = new Date(`${value}T00:00:00.000Z`);
  return !Number.isNaN(date.getTime()) && date.toISOString().slice(0, 10) === value;
}

export function isKnowledgePolicy(value: unknown): boolean {
  return (
    value == null ||
    (isRecord(value) &&
      Object.keys(value).every((key) =>
        ['key', 'effectiveFrom', 'effectiveUntil', 'audience'].includes(key),
      ) &&
      typeof value.key === 'string' &&
      /^[A-Za-z0-9_.:-]{1,128}$/.test(value.key) &&
      isKnowledgeDate(value.effectiveFrom) &&
      (value.effectiveUntil == null ||
        (isKnowledgeDate(value.effectiveUntil) && value.effectiveUntil > value.effectiveFrom)) &&
      (value.audience == null ||
        (typeof value.audience === 'string' &&
          ['probation', 'permanent', 'all'].includes(value.audience))))
  );
}

function isKnowledgeRetrievalResult(value: unknown): value is Record<string, unknown> {
  return (
    isRecord(value) &&
    (value.retrievalMode === 'lexical' || value.retrievalMode === 'hybrid') &&
    Array.isArray(value.evidence) &&
    value.evidence.every(isKnowledgeEvidence) &&
    Array.isArray(value.limitations) &&
    value.limitations.every((limitation) => typeof limitation === 'string')
  );
}

/** Exact quote validation checks provenance, not whether a claim is true. */
function isCitation(value: unknown, evidence: KnowledgeEvidence[]): boolean {
  if (
    !isRecord(value) ||
    Object.keys(value).length !== 4 ||
    typeof value.source !== 'string' ||
    !/^来源[1-6]$/.test(value.source) ||
    typeof value.quote !== 'string' ||
    !value.quote.trim() ||
    value.quote.length > 8000 ||
    !isNonnegativeInteger(value.quoteCharStart) ||
    !isNonnegativeInteger(value.quoteCharEnd)
  )
    return false;
  const item = evidence[Number(value.source.slice(2)) - 1];
  if (!item) return false;
  const start = value.quoteCharStart - item.charStart;
  const end = value.quoteCharEnd - item.charStart;
  return (
    start >= 0 &&
    end > start &&
    end <= item.text.length &&
    isUtf16Boundary(item.text, start) &&
    isUtf16Boundary(item.text, end) &&
    item.text.slice(start, end) === value.quote
  );
}

function isReviewedClaims(value: unknown, evidence: KnowledgeEvidence[]): boolean {
  if (!Array.isArray(value) || value.length === 0 || value.length > 32) return false;
  const ids = new Set<string>();
  return value.every((claim) => {
    if (
      !isRecord(claim) ||
      Object.keys(claim).length !== 3 ||
      typeof claim.id !== 'string' ||
      claim.id.length > 64 ||
      !/^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}-c[1-9][0-9]*$/i.test(claim.id) ||
      ids.has(claim.id) ||
      typeof claim.text !== 'string' ||
      !claim.text.trim() ||
      claim.text.length > 8000 ||
      !Array.isArray(claim.citations) ||
      claim.citations.length === 0 ||
      claim.citations.length > 8 ||
      !claim.citations.every((citation) => isCitation(citation, evidence))
    )
      return false;
    ids.add(claim.id);
    return true;
  });
}

function isRefinement(value: unknown, answer: string, status: unknown, count: number): boolean {
  // Previously released services may return only the original answer and evidence.
  if (value == null) return true;
  if (!isRecord(value) || typeof value.query !== 'string' || value.query.length > 512) return false;
  if (value.basis === 'CLARIFY') {
    return (
      status === 'date_clarification' &&
      value.asOf == null &&
      value.effectiveYear == null &&
      value.sourceListStart == null
    );
  }
  if (
    typeof value.basis !== 'string' ||
    !['TEXT', 'EXPLICIT', 'COHORT', 'DEFAULT', 'INHERITED'].includes(value.basis) ||
    !isKnowledgeDate(value.asOf)
  )
    return false;
  if (
    value.effectiveYear != null &&
    (!isNonnegativeInteger(value.effectiveYear) ||
      value.effectiveYear < 1 ||
      value.effectiveYear > 9999)
  )
    return false;
  if (value.basis === 'COHORT' && value.effectiveYear == null) return false;
  const offset = value.sourceListStart;
  return (
    offset == null ||
    (count > 0 &&
      isNonnegativeInteger(offset) &&
      offset > 0 &&
      answer.startsWith('\n\n[来源]\n', offset) &&
      !!answer.slice(0, offset).trim())
  );
}

export function isKnowledgeAnswerResult(value: unknown): value is KnowledgeAnswerResult {
  if (
    !isKnowledgeRetrievalResult(value) ||
    typeof value.answer !== 'string' ||
    !value.answer.trim() ||
    typeof value.modelCalled !== 'boolean' ||
    !Array.isArray(value.evidence) ||
    value.evidence.length > 6 ||
    !isRefinement(value.refinement, value.answer, value.groundingStatus, value.evidence.length)
  )
    return false;
  const emptyClaims = value.claims == null || (Array.isArray(value.claims) && !value.claims.length);
  const hasSources = value.evidence.length > 0;
  switch (value.groundingStatus) {
    case 'no_evidence':
    case 'policy_conflict':
    case 'date_clarification':
    case 'audience_clarification':
      return !value.modelCalled && !hasSources && emptyClaims;
    case 'evidence_provided_unverified':
      return value.modelCalled && hasSources && emptyClaims;
    case 'insufficient_support':
      return value.modelCalled && hasSources && Array.isArray(value.claims) && emptyClaims;
    case 'claims_model_checked':
      return value.modelCalled && hasSources && isReviewedClaims(value.claims, value.evidence);
    default:
      return false;
  }
}

export function isKnowledgeSearchResult(value: unknown): value is KnowledgeSearchResult {
  return isKnowledgeRetrievalResult(value) && typeof value.query === 'string';
}

export function isCapabilities(value: unknown): value is KnowledgeCapabilities {
  return (
    isRecord(value) &&
    (value.retrievalMode === 'lexical' || value.retrievalMode === 'hybrid') &&
    typeof value.storageMode === 'string' &&
    typeof value.vectorSearch === 'boolean' &&
    typeof value.reranking === 'boolean' &&
    typeof value.persistent === 'boolean' &&
    value.privatePerUser === true &&
    isNonnegativeInteger(value.maxDocumentChars) &&
    isNonnegativeInteger(value.maxDocumentsPerScope) &&
    Array.isArray(value.limitations) &&
    value.limitations.every((item) => typeof item === 'string')
  );
}

function hasSource(
  value: unknown,
  collection?: string,
): value is Record<string, unknown> & { collection: string } {
  return (
    isRecord(value) &&
    typeof value.id === 'string' &&
    !!value.id.trim() &&
    typeof value.collection === 'string' &&
    /^[a-zA-Z0-9_-]{1,64}$/.test(value.collection) &&
    (collection === undefined || value.collection === collection) &&
    typeof value.sourceName === 'string' &&
    typeof value.createdAt === 'string' &&
    typeof value.updatedAt === 'string'
  );
}

export function isDocument(
  value: unknown,
  collection: string,
  id?: string,
): value is KnowledgeDocument {
  return (
    hasSource(value, collection) &&
    (!id || value.id === id) &&
    isNonnegativeInteger(value.version) &&
    value.version > 0 &&
    isNonnegativeInteger(value.extractedChars) &&
    isNonnegativeInteger(value.chunkCount) &&
    isKnowledgePolicy(value.policy)
  );
}

const states = new Set(['queued', 'parsing', 'indexing', 'succeeded', 'failed', 'cancelled']);
export function isJob(
  value: unknown,
  id?: string,
  collection?: string,
): value is KnowledgeIngestionJob {
  if (
    !hasSource(value, collection) ||
    (id !== undefined && value.id !== id) ||
    typeof value.state !== 'string' ||
    !states.has(value.state) ||
    (value.replaceId !== null && typeof value.replaceId !== 'string') ||
    (value.failureCode !== null && typeof value.failureCode !== 'string')
  )
    return false;
  if (value.state === 'succeeded') {
    return (
      value.failureCode === null &&
      isDocument(value.document, value.collection, value.replaceId ?? undefined)
    );
  }
  if (value.state === 'failed') {
    // The store may have committed before the job journal failed. Retain the receipt
    // so the host can reconcile it instead of retrying a potentially completed write.
    if (!value.failureCode) return false;
    return (
      value.document === null ||
      (value.failureCode === 'commit_uncertain' &&
        isDocument(value.document, value.collection, value.replaceId ?? undefined))
    );
  }
  return value.failureCode === null && value.document === null;
}
