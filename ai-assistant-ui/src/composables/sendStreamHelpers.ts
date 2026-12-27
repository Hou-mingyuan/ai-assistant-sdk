/**
 * Pure, side-effect-free helpers for the streaming send pipeline.
 *
 * Extracted from {@link useSendStream} (R3, 2026-06) so the model-capability
 * heuristics and the assistant-content sanitisation pipeline live in a small,
 * independently testable module with no Vue/DOM coupling. `useSendStream`
 * re-exports every symbol here, so existing imports from `./useSendStream`
 * (including the spec) keep working unchanged.
 */
import type { I18nMessages } from '../utils/i18n';
import { AiAssistantApiError, API_REDIRECT_BLOCKED } from '../utils/apiErrors';
import { API_REDIRECT_MESSAGE } from '../utils/backendFetch';
import {
  extractThinking,
  extractToolCalls,
  extractAgentSteps,
  extractArtifacts,
} from '../types/message';
import { isAbortCancellationMessage } from './useChatHistoryPersistence';

const DEFAULT_VISION_MODEL_PATTERNS: RegExp[] = [
  /(?:^|[-_:])gpt-4o(?:[-_:]|$)/i,
  /(?:^|[-_:])gpt-4\.1(?:[-_:]|$)/i,
  /(?:^|[-_:])gpt-5(?:[-_:]|$)/i,
  /claude-(?:3|4|opus|sonnet)/i,
  /gemini-(?:1\.5|2|2\.5|pro|flash)/i,
  /qwen.*-?vl/i,
  /minimax-m2\.\d+/i,
  /llava/i,
  /pixtral/i,
  /vision/i,
];

export function isVisionCapableModel(model: string, extraPatterns: RegExp[] = []): boolean {
  const normalized = model.trim();
  if (!normalized) return false;
  return [...extraPatterns, ...DEFAULT_VISION_MODEL_PATTERNS].some((pattern) =>
    pattern.test(normalized),
  );
}

export function shouldWarnForVisionModel(
  model: string,
  hasImageAttachment: boolean,
  extraPatterns: RegExp[] = [],
): boolean {
  if (!hasImageAttachment) return false;
  if (!model.trim()) return false;
  return !isVisionCapableModel(model, extraPatterns);
}

export function isScreenshotAnalysisRequest(text: string): boolean {
  const normalized = text.trim();
  if (!normalized) return false;
  const asksForVisualInput =
    /截图|截屏|屏幕|画面|视觉|图片|图像|照片|screenshot|screen|visual|image|picture/i.test(
      normalized,
    );
  const asksForAnalysis =
    /分析|识别|看看|看一下|看下|有什么|内容|描述|理解|analy[sz]e|describe|understand|what/i.test(
      normalized,
    );
  return asksForVisualInput && asksForAnalysis;
}

/** Brace / bracket balance counter shared by {@link stripInternalToolTrace}. */
export function countBraceBalance(text: string): number {
  let balance = 0;
  for (const ch of text) {
    if (ch === '{' || ch === '[') balance += 1;
    else if (ch === '}' || ch === ']') balance -= 1;
  }
  return balance;
}

/**
 * Remove `cap_*` tool-call traces ( `> 🔧 **cap_foo** {...}` /
 * ` ```cap_foo {...}``` `) that some upstream LLMs leak into the assistant
 * stream. Balanced-brace aware so multi-line JSON payloads are fully dropped.
 */
export function stripInternalToolTrace(message: string): string {
  const lines = message.split(/\r?\n/);
  const kept: string[] = [];
  let droppingToolJson = false;
  let braceBalance = 0;

  for (const line of lines) {
    const trimmed = line.trim();
    const compact = trimmed
      .replace(/^>\s*/, '')
      .replace(/^`+/, '')
      .replace(/^[^\w]+/u, '')
      .replace(/^`+/, '')
      .trim();
    const isToolTrace =
      /^>\s*(?:🔧|🛠|⚙️)?\s*\*\*?cap_[\w-]+\*\*?/i.test(trimmed) ||
      /^>\s*(?:✅|✓)\s*[*`]*cap_[\w-]+/i.test(trimmed) ||
      /^```?\s*cap_[\w-]+/i.test(trimmed) ||
      /^cap_[\w-]+\s*(?:\(|\{|\[|$)/i.test(trimmed) ||
      /^`?cap_[\w-]+`?\s*(?:\(|\{|\[|$)/i.test(trimmed) ||
      /^`?cap_[\w-]+`?\s*(?:\(|\{|\[|$)/i.test(compact);

    if (isToolTrace) {
      droppingToolJson = /[{[]/.test(trimmed) && !/[}\]]\s*`?$/.test(trimmed);
      braceBalance = countBraceBalance(trimmed);
      continue;
    }

    if (droppingToolJson) {
      braceBalance += countBraceBalance(trimmed);
      if (braceBalance <= 0 || /^```$/.test(trimmed)) {
        droppingToolJson = false;
        braceBalance = 0;
      }
      continue;
    }

    kept.push(line);
  }

  return kept
    .join('\n')
    .replace(/\n{3,}/g, '\n\n')
    .trim();
}

/**
 * Map raw upstream service errors into translated, user-friendly messages.
 * Abort messages collapse to empty so the bubble can be dropped.
 */
export function normalizeAssistantServiceError(message: string, t: I18nMessages): string {
  const raw = message.trim();
  if (!raw) return message;
  if (isAbortCancellationMessage(raw)) {
    return '';
  }
  if (/\b429\b|too many requests|rate limit|concurrent session/i.test(raw)) {
    return t.serviceBusyError;
  }
  if (/\b503\b|no_available_providers|format_type_mismatch|model channel/i.test(raw)) {
    return t.serviceUnavailableError;
  }
  if (/AI service error\.?\s*Check server logs/i.test(raw)) {
    return t.serviceGenericError;
  }
  // Design v2: connection-level failures (WebSocket/SSE) read as human advice,
  // not protocol jargon. Matches wsChat.ts messages ('WebSocket connection
  // failed', 'WebSocket connection error', 'WebSocket heartbeat timeout') and
  // generic SSE 'Failed to fetch'.
  if (/websocket|failed to fetch|connection (error|failed|closed)|heartbeat timeout/i.test(raw)) {
    return t.connectionLostError;
  }
  return message;
}

/** HTTP status and protocol codes take precedence over the text of a diagnostic. */
export function assistantFailureMessage(error: unknown, t: I18nMessages): string {
  if (!(error instanceof AiAssistantApiError)) {
    const raw = error instanceof Error ? error.message : String(error);
    const friendly = normalizeAssistantServiceError(raw, t);
    return friendly && friendly !== raw ? friendly : t.serviceGenericError;
  }
  if (error.status === 429) return t.serviceBusyError;
  if (error.status === 503) return t.serviceUnavailableError;
  if (error.status === 401 || error.status === 403)
    return t.chatAccessDenied ?? t.serviceGenericError;
  if (error.status >= 500) return t.serviceGenericError;
  switch (error.errorCode) {
    case API_REDIRECT_BLOCKED:
      return API_REDIRECT_MESSAGE;
    case 'DATABASE_PERMISSION_ERROR':
      return t.chatAccessDenied ?? t.serviceGenericError;
    case 'DATABASE_INCOMPLETE':
      return t.database?.incomplete ?? t.serviceGenericError;
    case 'DATABASE_TOO_LARGE':
      return t.database?.oversized ?? t.serviceGenericError;
    case 'RATE_LIMITED':
      return t.serviceBusyError;
    case 'EMPTY_RESPONSE':
      return t.noResponse;
    case 'STREAM_INCOMPLETE':
    case 'TIMEOUT':
      return t.connectionLostError;
    case 'LLM_ERROR': {
      const status = /^Upstream \S+ request failed \((\d{3})\)/.exec(error.message)?.[1];
      if (status === '429') return t.serviceBusyError;
      if (status === '503') return t.serviceUnavailableError;
      return t.serviceGenericError;
    }
    default:
      return t.serviceGenericError;
  }
}

/** A protocol error remains a failure even when its diagnostic mentions an abort. */
export function isAssistantAbortError(error: unknown, streamStoppedByUser: boolean): boolean {
  if (streamStoppedByUser) return true;
  if (error instanceof AiAssistantApiError) return false;
  if ((error instanceof DOMException || error instanceof Error) && error.name === 'AbortError')
    return true;
  const raw = error instanceof Error ? error.message : String(error);
  return (
    isAbortCancellationMessage(raw) || /^(?:request )?aborted(?: by user)?[.!]?$/i.test(raw.trim())
  );
}

/** The transport has already separated errors from successful response text. */
export function sanitizeAssistantContent(message: string): string {
  return stripInternalToolTrace(message);
}

/** Reasoning, tool metadata and whitespace alone are not an answer. */
export function hasVisibleAssistantContent(message: string, streaming = false): boolean {
  const sanitized = sanitizeAssistantContent(message || '');
  const { content: afterThink } = extractThinking(sanitized);
  const { content: afterTools } = extractToolCalls(afterThink);
  const { content: afterSteps } = extractAgentSteps(afterTools);
  const { content, artifacts } = extractArtifacts(afterSteps);
  if (streaming && content && !artifacts.length) {
    const prefix = content.trim().toLowerCase();
    if (
      [
        '<think>',
        '<tool_call>',
        '<tool_result>',
        '<agent_step',
        '<artifact',
        '> 🔧 **cap_',
        '> ✅',
      ].some((tag) => tag.startsWith(prefix))
    )
      return false;
    if (/^<(?:agent_step|artifact|tool_result)\s+[^>]*$/.test(prefix)) return false;
  }
  return content.trim().length > 0 || artifacts.some((artifact) => !!artifact.content.trim());
}
