import { withDeadline } from './requestDeadline';
import { validKnowledgeCollection } from './draftValidation';
import { API_REDIRECT_BLOCKED, AiAssistantApiError, readJsonError } from './apiErrors';
import { readChatEvents } from './chatStreamReader';
import { API_REDIRECT_MESSAGE, blockedRedirectResult, fetchBackend } from './backendFetch';
import { isDatabaseQuestion } from '../composables/privateDatabaseHistory';
export { AiAssistantApiError } from './apiErrors';
import {
  isCapabilities,
  isDocument,
  isJob,
  isKnowledgeAnswerResult,
  isKnowledgePolicy,
  isKnowledgeSearchResult,
} from './knowledgeWire';
import type { components, paths } from '../types/api-generated';

import type { ReasoningEffort } from './reasoningEffort';

type ApiSchemas = components['schemas'];
type ApiPaths = paths;

type JsonResponse<Path extends keyof ApiPaths, Method extends keyof ApiPaths[Path]> =
  NonNullable<ApiPaths[Path][Method]> extends {
    responses: { 200: { content: { 'application/json': infer Response } } };
  }
    ? Response
    : never;

export type HistoryMessage = ApiSchemas['MessageItem'];

export type ChatPayload = ApiSchemas['ChatRequest'];

export type ModelsListResult = ApiSchemas['ModelsListResponse'];

export type ModelDetail = ApiSchemas['ModelDetail'];

export interface FetchModelsOptions {
  probe?: boolean;
  tenantId?: string;
  /** Do not share results or pending requests across cookie-based logins. */
  cache?: boolean;
}

export type ChatResult = ApiSchemas['ChatResponse'] & { requestId?: string };
export type ChatRuntimeMeta = ApiSchemas['RuntimeMeta'] & {
  requestId?: string;
  webSearchFailureReason?: string;
  webSearchDurationMs?: number;
  webSearchStableDurationMs?: number;
  webSearchFallbackDurationMs?: number;
  webSearchSourcePreviews?: WebSearchSourcePreview[];
  serverDispatchEpochMs?: number;
  serverQueueMs?: number;
  requestAction?: string;
};

export interface WebSearchSourcePreview {
  title?: string;
  url?: string;
  snippet?: string;
  qualityScore?: number;
  qualityLabel?: string;
}

export type UrlPreviewResult = ApiSchemas['UrlPreviewResponse'];

export interface HealthResult {
  success?: boolean;
  provider?: string;
  model?: string;
  mode?: 'demo' | 'live';
  mock?: boolean;
  webSearchProvider?: string;
  webSearchStableProviderConfigured?: boolean;
  webSearchMaxResults?: number;
  webSearchStats?: {
    attempts?: number;
    successes?: number;
    fallbacks?: number;
    noResults?: number;
    providerFailures?: number;
    averageDurationMs?: number;
  };
  webSearchProbe?:
    string | { status?: string; provider?: string; resultCount?: number; durationMs?: number };
}

export interface UpstreamRequestConfig {
  protocol: 'openai' | 'openai-responses' | 'anthropic' | 'gemini';
  baseUrl: string;
  apiKey?: string;
  model?: string;
  reasoningEffort?: ReasoningEffort;
}

export type FileUploadResponse = JsonResponse<'/file/summarize', 'post'>;

function applyUpstreamHeaders(
  headers: Record<string, string>,
  upstream?: UpstreamRequestConfig,
): void {
  if (!upstream || !upstream.baseUrl?.trim()) return;
  headers['X-AI-Upstream-Protocol'] = upstream.protocol;
  headers['X-AI-Upstream-Base-Url'] = upstream.baseUrl.trim();
  const key = upstream.apiKey?.trim();
  if (key) headers['X-AI-Upstream-Key'] = key;
  const model = upstream.model?.trim();
  if (upstream.reasoningEffort)
    headers['X-AI-Upstream-Reasoning-Effort'] = upstream.reasoningEffort;
  if (model) headers['X-AI-Upstream-Model'] = model;
}

function buildHeaders(
  token?: string,
  tenantId?: string,
  upstream?: UpstreamRequestConfig,
): Record<string, string> {
  const headers: Record<string, string> = { 'Content-Type': 'application/json' };
  const normalizedToken = normalizeToken(token);
  if (normalizedToken) headers['X-AI-Token'] = normalizedToken;
  const normalizedTenantId = normalizeTenantId(tenantId);
  if (normalizedTenantId) headers['X-Tenant-Id'] = normalizedTenantId;
  applyUpstreamHeaders(headers, upstream);
  return headers;
}

function normalizeToken(token?: string): string | undefined {
  const trimmed = token?.trim();
  return trimmed ? trimmed : undefined;
}

function normalizeTenantId(tenantId?: string): string | undefined {
  const trimmed = tenantId?.trim();
  if (!trimmed) return undefined;
  if (!/^[a-zA-Z0-9_.:-]{1,64}$/.test(trimmed)) {
    throw new Error('tenantId must be 1-64 characters using letters, digits, _, ., :, or -');
  }
  return trimmed;
}

function apiUrl(baseUrl: string, path: string): string {
  return `${baseUrl.replace(/\/+$/, '')}${path}`;
}

function streamMetaFromHeaders(headers?: Headers): ChatRuntimeMeta | undefined {
  if (!headers) return undefined;
  const visionInputCountRaw = headers.get('X-AI-Vision-Input-Count');
  const webSearchResultCountRaw = headers.get('X-AI-Web-Search-Result-Count');
  const webSearchSourceUrlsRaw = headers.get('X-AI-Web-Search-Source-Urls');
  const webSearchDurationMsRaw = headers.get('X-AI-Web-Search-Duration-Ms');
  const webSearchStableDurationMsRaw = headers.get('X-AI-Web-Search-Stable-Duration-Ms');
  const webSearchFallbackDurationMsRaw = headers.get('X-AI-Web-Search-Fallback-Duration-Ms');
  const webSearchSourcePreviewsRaw = headers.get('X-AI-Web-Search-Source-Previews');
  const serverDispatchEpochMsRaw = headers.get('X-AI-Server-Dispatch-Epoch-Ms');
  const serverQueueMsRaw = headers.get('X-AI-Server-Queue-Ms');
  const meta: ChatRuntimeMeta = {
    requestId: headers.get('X-Request-Id') || undefined,
    requestedModel: headers.get('X-AI-Requested-Model') || undefined,
    effectiveModel: headers.get('X-AI-Effective-Model') || undefined,
    provider: headers.get('X-AI-Provider') || undefined,
    fallback: headers.get('X-AI-Fallback') === 'true' ? true : undefined,
    visionInputCount: visionInputCountRaw ? Number(visionInputCountRaw) : undefined,
    visionRoute: headers.get('X-AI-Vision-Route') || undefined,
    webSearchEnabled: headers.get('X-AI-Web-Search') === 'true' ? true : undefined,
    webSearchProvider: headers.get('X-AI-Web-Search-Provider') || undefined,
    webSearchFallback:
      headers.get('X-AI-Web-Search-Fallback') === 'true'
        ? true
        : headers.get('X-AI-Web-Search-Fallback') === 'false'
          ? false
          : undefined,
    webSearchResultCount: webSearchResultCountRaw ? Number(webSearchResultCountRaw) : undefined,
    webSearchSourceUrls: parseEncodedHeaderList(webSearchSourceUrlsRaw),
    webSearchFailureReason: headers.get('X-AI-Web-Search-Failure') || undefined,
    webSearchDurationMs: parseOptionalNumber(webSearchDurationMsRaw),
    webSearchStableDurationMs: parseOptionalNumber(webSearchStableDurationMsRaw),
    webSearchFallbackDurationMs: parseOptionalNumber(webSearchFallbackDurationMsRaw),
    webSearchSourcePreviews: parseWebSearchSourcePreviews(webSearchSourcePreviewsRaw),
    serverDispatchEpochMs: parseOptionalNumber(serverDispatchEpochMsRaw),
    serverQueueMs: parseOptionalNumber(serverQueueMsRaw),
    requestAction: headers.get('X-AI-Request-Action') || undefined,
  };
  return Object.values(meta).some((value) => value !== undefined) ? meta : undefined;
}

function parseOptionalNumber(raw?: string | null): number | undefined {
  if (!raw) return undefined;
  const value = Number(raw);
  return Number.isFinite(value) ? value : undefined;
}

function parseWebSearchSourcePreviews(raw?: string | null): WebSearchSourcePreview[] | undefined {
  if (!raw) return undefined;
  try {
    const decoded = decodeURIComponent(raw);
    const parsed = JSON.parse(decoded);
    if (!Array.isArray(parsed)) return undefined;
    const previews = parsed
      .filter((item): item is Record<string, unknown> => item != null && typeof item === 'object')
      .map((item) => ({
        title: typeof item.title === 'string' ? item.title : undefined,
        url: typeof item.url === 'string' ? item.url : undefined,
        snippet: typeof item.snippet === 'string' ? item.snippet : undefined,
        qualityScore: typeof item.qualityScore === 'number' ? item.qualityScore : undefined,
        qualityLabel: typeof item.qualityLabel === 'string' ? item.qualityLabel : undefined,
      }))
      .filter((item) => item.title || item.url || item.snippet);
    return previews.length ? previews : undefined;
  } catch {
    return undefined;
  }
}

function parseEncodedHeaderList(raw?: string | null): string[] | undefined {
  if (!raw) return undefined;
  const values = raw
    .split(',')
    .map((part) => part.trim())
    .filter(Boolean)
    .map((part) => {
      try {
        return decodeURIComponent(part);
      } catch {
        return part;
      }
    })
    .filter(Boolean);
  return values.length ? values : undefined;
}

const DEFAULT_TIMEOUT_MS = 60_000;
const FILE_UPLOAD_TIMEOUT_MS = 300_000;
const MODEL_LIST_CACHE_TTL_MS = 30_000;

type CachedModelsResult = {
  expiresAt: number;
  result: ModelsListResult;
};

const modelsCache = new Map<string, CachedModelsResult>();
const modelsInFlight = new Map<string, Promise<ModelsListResult>>();

export function __clearApiCachesForTests(): void {
  modelsCache.clear();
  modelsInFlight.clear();
}

/** Fetch the list of available models from the server. */
export async function fetchModels(
  baseUrl: string,
  token?: string,
  options: FetchModelsOptions = {},
): Promise<ModelsListResult> {
  const normalizedToken = normalizeToken(token);
  const probe = options.probe === true;
  const tenant = normalizeTenantId(options.tenantId);
  const cacheKey = JSON.stringify([baseUrl.replace(/\/+$/, ''), normalizedToken, tenant, probe]);
  const shared = options.cache !== false;
  const now = Date.now();
  const cached = shared && modelsCache.get(cacheKey);
  if (cached && cached.expiresAt > now) {
    return cached.result;
  }
  const pending = shared && modelsInFlight.get(cacheKey);
  if (pending) return pending;

  const headers: Record<string, string> = {};
  if (normalizedToken) headers['X-AI-Token'] = normalizedToken;
  if (tenant) headers['X-Tenant-Id'] = tenant;
  const request = (async () => {
    const res = await fetchBackend(apiUrl(baseUrl, probe ? '/models?probe=true' : '/models'), {
      headers,
      signal: AbortSignal.timeout(DEFAULT_TIMEOUT_MS),
    });
    if (!res) return { success: false, error: API_REDIRECT_MESSAGE };
    if (!res.ok) {
      return { success: false, error: `HTTP ${res.status}: ${res.statusText}` };
    }
    const result = (await res.json()) as ModelsListResult;
    if (shared && result.success) {
      modelsCache.set(cacheKey, {
        expiresAt: Date.now() + MODEL_LIST_CACHE_TTL_MS,
        result,
      });
    }
    return result;
  })();
  if (!shared) return request;
  modelsInFlight.set(cacheKey, request);
  try {
    return await request;
  } finally {
    modelsInFlight.delete(cacheKey);
  }
}

export async function fetchHealth(
  baseUrl: string,
  token?: string,
  deep = false,
): Promise<HealthResult> {
  const res = await fetchBackend(apiUrl(baseUrl, deep ? '/health?deep=true' : '/health'), {
    method: 'GET',
    headers: buildHeaders(token),
  });
  if (!res || !res.ok) {
    return { success: false };
  }
  return res.json();
}

/** Fetch URL preview (title, summary, images) from the server. */
export async function fetchUrlPreview(
  baseUrl: string,
  url: string,
  token?: string,
  tenantId?: string,
): Promise<UrlPreviewResult> {
  const q = encodeURIComponent(url);
  const headers: Record<string, string> = {};
  const normalizedToken = normalizeToken(token);
  if (normalizedToken) headers['X-AI-Token'] = normalizedToken;
  const tenant = normalizeTenantId(tenantId);
  if (tenant) headers['X-Tenant-Id'] = tenant;
  const res = await fetchBackend(apiUrl(baseUrl, `/url-preview?url=${q}`), {
    headers,
    signal: AbortSignal.timeout(DEFAULT_TIMEOUT_MS),
  });
  if (!res) return { success: false, error: API_REDIRECT_MESSAGE };
  if (!res.ok) {
    return { success: false, error: `HTTP ${res.status}: ${res.statusText}` };
  }
  return res.json();
}

/** Send a synchronous chat/translate/summarize request. */
export async function postChat(
  baseUrl: string,
  payload: ChatPayload,
  token?: string,
  tenantId?: string,
  signal?: AbortSignal,
): Promise<ChatResult> {
  const res = await fetchBackend(apiUrl(baseUrl, '/chat'), {
    method: 'POST',
    headers: buildHeaders(token, tenantId),
    body: JSON.stringify(payload),
    signal: withDeadline(DEFAULT_TIMEOUT_MS, signal),
  });
  if (!res) return blockedRedirectResult();
  const requestId = res.headers?.get?.('X-Request-Id') || undefined;
  if (!res.ok) {
    const body = await readJsonError(res);
    return {
      success: false,
      error:
        (typeof body?.error === 'string' && body.error) || `HTTP ${res.status}: ${res.statusText}`,
      errorCode: typeof body?.errorCode === 'string' ? body.errorCode : undefined,
      requestId,
    };
  }
  return { ...(await res.json()), requestId };
}

/** Upload a file for summarization, translation, or question answering. */
export async function uploadFile(
  baseUrl: string,
  file: File,
  action: 'summarize' | 'translate' = 'summarize',
  targetLang = 'zh',
  token?: string,
  tenantId?: string,
  question?: string,
  model?: string,
  upstream?: UpstreamRequestConfig,
  signal?: AbortSignal,
): Promise<FileUploadResponse> {
  const formData = new FormData();
  formData.append('file', file);
  if (action === 'translate') {
    formData.append('targetLang', targetLang);
  }
  const trimmedQuestion = question?.trim();
  if (trimmedQuestion && action !== 'translate') {
    formData.append('question', trimmedQuestion);
  }
  const resolvedModel = model?.trim() || upstream?.model?.trim();
  if (resolvedModel) {
    formData.append('model', resolvedModel);
  }

  const headers: Record<string, string> = {};
  const normalizedToken = normalizeToken(token);
  if (normalizedToken) headers['X-AI-Token'] = normalizedToken;
  const normalizedTenantId = normalizeTenantId(tenantId);
  if (normalizedTenantId) headers['X-Tenant-Id'] = normalizedTenantId;
  applyUpstreamHeaders(headers, upstream);

  const endpoint = action === 'translate' ? '/file/translate' : '/file/summarize';
  const res = await fetchBackend(apiUrl(baseUrl, endpoint), {
    method: 'POST',
    headers,
    body: formData,
    signal: withDeadline(FILE_UPLOAD_TIMEOUT_MS, signal),
  });
  if (!res) return blockedRedirectResult();
  if (!res.ok) {
    const body = await readJsonError(res);
    return {
      success: false,
      error:
        (typeof body?.error === 'string' && body.error) || `HTTP ${res.status}: ${res.statusText}`,
      errorCode: typeof body?.errorCode === 'string' ? body.errorCode : undefined,
    };
  }
  return res.json();
}

export interface DiscoverModelsResult {
  success: boolean;
  protocol?: string;
  models: string[];
  error?: string;
  errorCode?: string;
}

/** 通过 Spring Boot 后端代查前端配置供应商的可用模型列表（无浏览器 CORS 限制）。 */
export async function discoverUpstreamModels(
  baseUrl: string,
  upstream: UpstreamRequestConfig,
  token?: string,
  tenantId?: string,
  signal?: AbortSignal,
): Promise<DiscoverModelsResult> {
  const res = await fetchBackend(apiUrl(baseUrl, '/models/discover'), {
    method: 'POST',
    headers: buildHeaders(token, tenantId, upstream),
    body: JSON.stringify({
      protocol: upstream.protocol,
      baseUrl: upstream.baseUrl,
    }),
    signal: withDeadline(DEFAULT_TIMEOUT_MS, signal),
  });
  if (!res) return { ...blockedRedirectResult(), models: [] };
  const body = await readJsonError(res);
  if (!res.ok) {
    return {
      success: false,
      models: [],
      error:
        (typeof body?.error === 'string' && body.error) || `HTTP ${res.status}: ${res.statusText}`,
      errorCode: typeof body?.errorCode === 'string' ? body.errorCode : undefined,
    };
  }
  const models = Array.isArray(body?.models)
    ? body.models.filter((m): m is string => typeof m === 'string' && m.trim().length > 0)
    : [];
  return {
    success: body?.success !== false,
    protocol: typeof body?.protocol === 'string' ? body.protocol : upstream.protocol,
    models,
    error: typeof body?.error === 'string' ? body.error : undefined,
  };
}

/**
 * Streaming chat/translate/summarize via SSE. Yields content deltas.
 * Pass an {@link AbortSignal} to cancel the stream mid-flight.
 */
export async function* streamChat(
  baseUrl: string,
  payload: ChatPayload,
  token?: string,
  signal?: AbortSignal,
  onMeta?: (meta: ChatRuntimeMeta) => void,
  tenantId?: string,
  upstream?: UpstreamRequestConfig,
): AsyncGenerator<string> {
  const res = await fetchBackend(apiUrl(baseUrl, '/stream'), {
    method: 'POST',
    headers: buildHeaders(token, tenantId, upstream),
    body: JSON.stringify(payload),
    signal,
  });
  if (!res) throw new AiAssistantApiError(API_REDIRECT_MESSAGE, 0, API_REDIRECT_BLOCKED);
  if (!res.ok) {
    let errorMsg = `HTTP ${res.status}: ${res.statusText}`;
    let errorCode: string | undefined;
    const contentType = res.headers?.get?.('Content-Type') || '';
    if (contentType.toLowerCase().includes('text/event-stream') && typeof res.text === 'function') {
      // The HTTP failure is known. A broken error body must not turn it into
      // a connection failure and cause the request to be sent again.
      const body = await res.text().catch(() => '');
      const detail = body.replace(/^data:[ \t]?/gm, '').trim();
      const frame = detail.match(/^\[([A-Z_]+)]\s*(.*)$/s);
      errorCode = frame?.[1];
      errorMsg = frame ? frame[2] || frame[1] : detail || errorMsg;
    } else {
      const body = await readJsonError(res);
      if (typeof body?.error === 'string' && body.error) {
        errorMsg = body.error;
      }
      if (typeof body?.errorCode === 'string') {
        errorCode = body.errorCode;
      }
    }
    signal?.throwIfAborted();
    throw new AiAssistantApiError(
      errorMsg,
      res.status,
      errorCode,
      res.headers?.get?.('X-Request-Id') || undefined,
    );
  }

  const meta = streamMetaFromHeaders(res.headers);
  if (meta) onMeta?.(meta);

  const reader = res.body?.getReader();
  if (!reader) throw new Error('Stream not available');

  const databaseTurn =
    (payload.action ?? 'chat') === 'chat' && isDatabaseQuestion(payload.text ?? '');
  yield* readChatEvents(reader, databaseTurn, meta?.requestId, signal);
}

export type KnowledgeCapabilities = JsonResponse<'/knowledge/capabilities', 'get'>;
export type KnowledgeDocument = ApiSchemas['KnowledgeDocumentSummary'];
export type KnowledgeEvidence = ApiSchemas['KnowledgeEvidence'];
export type KnowledgePolicy = ApiSchemas['KnowledgePolicy'];
export type KnowledgeSearchPayload = Omit<ApiSchemas['KnowledgeSearchRequest'], 'collection'> & {
  collection?: string;
};
export type KnowledgeSearchResult = JsonResponse<'/knowledge/search', 'post'>;
export type KnowledgeAnswerPayload = Omit<ApiSchemas['KnowledgeAnswerRequest'], 'collection'> & {
  collection?: string;
};
export type KnowledgeAnswerResult = JsonResponse<'/knowledge/answer', 'post'>;
export type KnowledgeDocumentRef = Readonly<Pick<KnowledgeDocument, 'id' | 'version'>>;
export interface KnowledgeAnswerOptions extends KnowledgeRequestOptions {
  upstream?: UpstreamRequestConfig;
  /** Pin to the version chosen from this collection. Never retry against other documents. */
  document?: KnowledgeDocumentRef;
}
export type KnowledgeIngestionJob = ApiSchemas['KnowledgeIngestionJob'];
export interface KnowledgeIngestionOptions extends KnowledgeUploadOptions {
  idempotencyKey?: string;
}

/** Host authentication comes from same-origin session credentials; no client user/tenant ids. */
export interface KnowledgeRequestOptions {
  token?: string;
  signal?: AbortSignal;
}

export interface KnowledgeUploadOptions extends KnowledgeRequestOptions {
  collection?: string;
  replaceId?: string;
  policy?: KnowledgePolicy;
}

function appendKnowledgePolicy(form: FormData, policy?: KnowledgePolicy): void {
  if (policy == null) return;
  if (!isKnowledgePolicy(policy))
    throw new AiAssistantApiError('Invalid knowledge policy metadata', 400);
  form.append('policyKey', policy.key);
  form.append('effectiveFrom', policy.effectiveFrom);
  if (policy.effectiveUntil != null) form.append('effectiveUntil', policy.effectiveUntil);
  if (policy.audience != null) form.append('policyAudience', policy.audience);
}

/** Private knowledge APIs preserve HTTP failures instead of returning fabricated success data. */
async function knowledgeResponse<T>(
  response: Response,
  validate: (value: unknown) => value is T,
  expectedStatus = 200,
): Promise<T> {
  if (!response.ok) {
    const body = await readJsonError(response);
    const message = [body?.detail, body?.reason, body?.message, body?.error].find(
      (value): value is string => typeof value === 'string' && value.trim().length > 0,
    );
    throw new AiAssistantApiError(
      message || `HTTP ${response.status}: ${response.statusText}`,
      response.status,
      typeof body?.errorCode === 'string' ? body.errorCode : undefined,
      response.headers?.get?.('X-Request-Id') || undefined,
    );
  }
  const invalid = () =>
    new AiAssistantApiError(
      'Knowledge service returned an invalid response',
      response.status,
      'INVALID_KNOWLEDGE_RESPONSE',
      response.headers?.get?.('X-Request-Id') || undefined,
    );
  if (response.status !== expectedStatus) throw invalid();
  let body: unknown;
  if (expectedStatus !== 204) {
    try {
      body = await response.json();
    } catch (error) {
      if (error instanceof SyntaxError || (error instanceof Error && error.name === 'SyntaxError'))
        throw invalid();
      throw error;
    }
  }
  if (!validate(body)) throw invalid();
  return body;
}

function knowledgeId(id: string): string {
  if (!id.trim() || id === '.' || id === '..') throw new Error('Invalid knowledge id');
  return encodeURIComponent(id);
}

function knowledgeCollection(value?: string): string {
  const collection = value?.trim() || 'default';
  if (!validKnowledgeCollection(collection)) {
    throw new Error('Knowledge collection must contain 1-64 letters, digits, _ or -');
  }
  return collection;
}

/** Returns configured retrieval/storage capabilities; a service token alone is insufficient identity. */
export async function fetchKnowledgeCapabilities(
  baseUrl: string,
  options: KnowledgeRequestOptions = {},
): Promise<KnowledgeCapabilities> {
  return knowledgeResponse(
    await fetch(apiUrl(baseUrl, '/knowledge/capabilities'), {
      method: 'GET',
      headers: buildHeaders(options.token),
      credentials: 'same-origin',
      redirect: 'error',
      signal: options.signal ?? AbortSignal.timeout(DEFAULT_TIMEOUT_MS),
    }),
    isCapabilities,
  );
}

export async function listKnowledgeDocuments(
  baseUrl: string,
  collection = 'default',
  options: KnowledgeRequestOptions = {},
): Promise<KnowledgeDocument[]> {
  const query = encodeURIComponent(knowledgeCollection(collection));
  return knowledgeResponse(
    await fetch(apiUrl(baseUrl, `/knowledge/documents?collection=${query}`), {
      method: 'GET',
      headers: buildHeaders(options.token),
      credentials: 'same-origin',
      redirect: 'error',
      signal: withDeadline(DEFAULT_TIMEOUT_MS, options.signal),
    }),
    (value): value is KnowledgeDocument[] =>
      Array.isArray(value) && value.every((item) => isDocument(item, query)),
  );
}

export async function uploadKnowledgeDocument(
  baseUrl: string,
  file: File,
  options: KnowledgeUploadOptions = {},
): Promise<KnowledgeDocument> {
  const form = new FormData();
  form.append('file', file);
  const collection = knowledgeCollection(options.collection);
  const replacement = options.replaceId?.trim();
  form.append('collection', collection);
  if (replacement) form.append('replaceId', replacement);
  appendKnowledgePolicy(form, options.policy);
  const headers = buildHeaders(options.token);
  // The browser sets the multipart boundary; a JSON Content-Type would break the upload.
  delete headers['Content-Type'];
  return knowledgeResponse(
    await fetch(apiUrl(baseUrl, '/knowledge/documents'), {
      method: 'POST',
      headers,
      credentials: 'same-origin',
      redirect: 'error',
      body: form,
      signal: options.signal ?? AbortSignal.timeout(FILE_UPLOAD_TIMEOUT_MS),
    }),
    (value): value is KnowledgeDocument => isDocument(value, collection, replacement),
    replacement ? 200 : 201,
  );
}

export async function deleteKnowledgeDocument(
  baseUrl: string,
  documentId: string,
  collection = 'default',
  options: KnowledgeRequestOptions = {},
): Promise<void> {
  const query = encodeURIComponent(knowledgeCollection(collection));
  return knowledgeResponse(
    await fetch(
      apiUrl(baseUrl, `/knowledge/documents/${knowledgeId(documentId)}?collection=${query}`),
      {
        method: 'DELETE',
        headers: buildHeaders(options.token),
        credentials: 'same-origin',
        redirect: 'error',
        signal: options.signal ?? AbortSignal.timeout(DEFAULT_TIMEOUT_MS),
      },
    ),
    (value): value is undefined => value === undefined,
    204,
  );
}

export async function searchKnowledge(
  baseUrl: string,
  payload: KnowledgeSearchPayload,
  options: KnowledgeRequestOptions = {},
): Promise<KnowledgeSearchResult> {
  // A reactive form can change while the request is in flight.
  const query = payload.query;
  return knowledgeResponse(
    await fetch(apiUrl(baseUrl, '/knowledge/search'), {
      method: 'POST',
      headers: buildHeaders(options.token),
      credentials: 'same-origin',
      redirect: 'error',
      body: JSON.stringify({
        collection: knowledgeCollection(payload.collection),
        query,
        limit: payload.limit,
        retrievalMode: payload.retrievalMode,
        asOf: payload.asOf,
      }),
      signal: options.signal ?? AbortSignal.timeout(DEFAULT_TIMEOUT_MS),
    }),
    (value): value is KnowledgeSearchResult =>
      isKnowledgeSearchResult(value) && value.query === query,
  );
}

/** Only the host grants access. An explicit document version can narrow that access. */
export async function answerKnowledge(
  baseUrl: string,
  payload: KnowledgeAnswerPayload,
  options: KnowledgeAnswerOptions = {},
): Promise<KnowledgeAnswerResult> {
  // Snapshot the caller's selection so that a later reactive update cannot redirect validation.
  const ref = options.document;
  const document = ref === undefined ? undefined : { id: ref?.id, version: ref?.version };
  if (
    document &&
    (typeof document.id !== 'string' ||
      !/^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$/.test(document.id) ||
      !Number.isInteger(document.version) ||
      document.version < 1 ||
      document.version > 2147483647)
  ) {
    throw new TypeError('Invalid knowledge document reference');
  }
  const route = document
    ? `/knowledge/documents/${knowledgeId(document.id)}/versions/${document.version}/answer`
    : '/knowledge/answer';
  return knowledgeResponse(
    await fetch(apiUrl(baseUrl, route), {
      method: 'POST',
      headers: buildHeaders(options.token, undefined, options.upstream),
      credentials: 'same-origin',
      redirect: 'error',
      body: JSON.stringify({
        collection: knowledgeCollection(payload.collection),
        question: payload.question,
        limit: payload.limit,
        model: payload.model,
        asOf: payload.asOf,
      }),
      signal: withDeadline(FILE_UPLOAD_TIMEOUT_MS, options.signal),
    }),
    (value): value is KnowledgeAnswerResult =>
      isKnowledgeAnswerResult(value) &&
      (!document ||
        value.evidence.every(
          (source) => source.documentId === document.id && source.version === document.version,
        )),
  );
}

/** A 202 response describes a job, not a ready-to-query document. */
export async function submitKnowledgeIngestion(
  baseUrl: string,
  file: File,
  options: KnowledgeIngestionOptions = {},
): Promise<KnowledgeIngestionJob> {
  const form = new FormData();
  form.append('file', file);
  const collection = knowledgeCollection(options.collection);
  const replacement = options.replaceId?.trim() || null;
  form.append('collection', collection);
  if (replacement) form.append('replaceId', replacement);
  appendKnowledgePolicy(form, options.policy);
  const headers = buildHeaders(options.token);
  delete headers['Content-Type'];
  if (options.idempotencyKey !== undefined) {
    if (!/^[A-Za-z0-9._:-]{1,128}$/.test(options.idempotencyKey)) {
      throw new Error('Invalid ingestion idempotency key');
    }
    headers['Idempotency-Key'] = options.idempotencyKey;
  }
  return knowledgeResponse(
    await fetch(apiUrl(baseUrl, '/knowledge/ingestions'), {
      method: 'POST',
      headers,
      credentials: 'same-origin',
      redirect: 'error',
      body: form,
      signal: options.signal ?? AbortSignal.timeout(FILE_UPLOAD_TIMEOUT_MS),
    }),
    (value): value is KnowledgeIngestionJob =>
      isJob(value, undefined, collection) && value.replaceId === replacement,
    202,
  );
}

export async function listKnowledgeIngestions(
  baseUrl: string,
  collection = 'default',
  options: KnowledgeRequestOptions = {},
): Promise<KnowledgeIngestionJob[]> {
  const selected = knowledgeCollection(collection);
  return knowledgeResponse(
    await fetch(
      apiUrl(baseUrl, `/knowledge/ingestions?collection=${encodeURIComponent(selected)}`),
      {
        method: 'GET',
        headers: buildHeaders(options.token),
        credentials: 'same-origin',
        redirect: 'error',
        signal: options.signal ?? AbortSignal.timeout(DEFAULT_TIMEOUT_MS),
      },
    ),
    (value): value is KnowledgeIngestionJob[] =>
      Array.isArray(value) && value.every((item) => isJob(item, undefined, selected)),
  );
}

export async function getKnowledgeIngestion(
  baseUrl: string,
  id: string,
  options: KnowledgeRequestOptions = {},
): Promise<KnowledgeIngestionJob> {
  return knowledgeResponse(
    await fetch(apiUrl(baseUrl, `/knowledge/ingestions/${knowledgeId(id)}`), {
      method: 'GET',
      headers: buildHeaders(options.token),
      credentials: 'same-origin',
      redirect: 'error',
      signal: options.signal ?? AbortSignal.timeout(DEFAULT_TIMEOUT_MS),
    }),
    (value): value is KnowledgeIngestionJob => isJob(value, id),
  );
}

export async function cancelKnowledgeIngestion(
  baseUrl: string,
  id: string,
  options: KnowledgeRequestOptions = {},
): Promise<KnowledgeIngestionJob> {
  return knowledgeResponse(
    await fetch(apiUrl(baseUrl, `/knowledge/ingestions/${knowledgeId(id)}`), {
      method: 'DELETE',
      headers: buildHeaders(options.token),
      credentials: 'same-origin',
      redirect: 'error',
      signal: options.signal ?? AbortSignal.timeout(DEFAULT_TIMEOUT_MS),
    }),
    (value): value is KnowledgeIngestionJob => isJob(value, id),
  );
}
