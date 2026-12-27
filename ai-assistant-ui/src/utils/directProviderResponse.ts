import type { ProviderProtocol } from '../composables/useConnectionConfig';
import { AiAssistantApiError } from './apiErrors';

type Json = Record<string, unknown>;

function object(value: unknown): Json | undefined {
  return value && typeof value === 'object' && !Array.isArray(value) ? (value as Json) : undefined;
}

function items(value: unknown): Json[] {
  return Array.isArray(value) ? value : [];
}

export function incompleteResponse(requestId?: string) {
  return new AiAssistantApiError('Incomplete response.', 200, 'STREAM_INCOMPLETE', requestId);
}

export function invalidResponse(requestId?: string) {
  return new AiAssistantApiError('Invalid upstream response.', 200, 'INVALID_RESPONSE', requestId);
}

function providerError(details: unknown, requestId?: string) {
  const error = object(details);
  const message = typeof details === 'string' ? details : error?.message;
  const code = error?.code ?? error?.type;
  const limited = code === 429 || code === 'rate_limit_error' || code === 'rate_limit_exceeded';
  return new AiAssistantApiError(
    typeof message === 'string' && message ? message : 'Upstream model error',
    typeof code === 'number' && Number.isInteger(code) && code >= 400 && code < 600 ? code : 200,
    limited ? 'RATE_LIMITED' : 'LLM_ERROR',
    requestId,
  );
}

function filteredResponse(requestId?: string) {
  return new AiAssistantApiError('Upstream content filtered.', 200, 'CONTENT_FILTERED', requestId);
}

// Some compatible endpoints omit finish metadata. Never infer completion from a token's text.
function checkFinish(reason: unknown, allowed: string[], requestId?: string) {
  if (reason == null || reason === '') return;
  if (typeof reason === 'string' && allowed.includes(reason)) return;
  if (
    [
      'content_filter',
      'SAFETY',
      'RECITATION',
      'BLOCKLIST',
      'PROHIBITED_CONTENT',
      'SPII',
      'IMAGE_SAFETY',
    ].includes(String(reason))
  ) {
    throw filteredResponse(requestId);
  }
  throw incompleteResponse(requestId);
}

function checkResponse(response: Json, final: boolean, requestId?: string) {
  if (response.error != null) throw providerError(response.error, requestId);
  if (response.status === 'failed') throw providerError(response, requestId);
  if (object(response.incomplete_details)?.reason === 'content_filter')
    throw filteredResponse(requestId);
  if (response.incomplete_details != null) throw incompleteResponse(requestId);
  checkFinish(
    response.status,
    final ? ['completed'] : ['queued', 'in_progress', 'completed'],
    requestId,
  );
  if (final) {
    for (const item of items(response.output)) checkFinish(item?.status, ['completed'], requestId);
  }
}

function responseText(
  json: Json,
  event: string | undefined,
  requestId?: string,
): string | undefined {
  if (event === undefined) {
    checkResponse(json, true, requestId);
    return items(json.output)
      .filter((item) => !item?.type || item.type === 'message')
      .flatMap((item) => items(item?.content))
      .map((part) =>
        part?.type === 'output_text' ? part.text : part?.type === 'refusal' ? part.refusal : '',
      )
      .filter((text) => typeof text === 'string')
      .join('');
  }
  const response = object(json.response);
  if (response) checkResponse(response, event === 'response.completed', requestId);
  if (event === 'response.failed') throw providerError(json, requestId);
  if (event === 'response.incomplete' || event === 'response.cancelled')
    throw incompleteResponse(requestId);
  if (event === 'response.output_item.done')
    checkFinish(object(json.item)?.status, ['completed'], requestId);
  if (event === 'response.output_text.delta' || event === 'response.refusal.delta') {
    if (typeof json.delta !== 'string') throw invalidResponse(requestId);
    return json.delta;
  }
}

/** Only extract text after checking the error and finish state in this same event. */
export function directProviderText(
  protocol: ProviderProtocol,
  value: unknown,
  requestId?: string,
  eventName?: string,
): string | undefined {
  const json = object(value);
  if (!json) throw invalidResponse(requestId);
  if (json.error != null) throw providerError(json.error, requestId);
  if (eventName === 'error' || json.type === 'error') throw providerError(json, requestId);
  const type = typeof json.type === 'string' ? json.type : eventName;
  if (protocol === 'openai-responses')
    return responseText(json, eventName === undefined ? undefined : type, requestId);
  if (protocol === 'openai') {
    const choice = items(json.choices)[0];
    checkFinish(choice?.finish_reason, ['stop'], requestId);
    const delta = object(choice?.delta);
    if (typeof delta?.content === 'string') return delta.content;
    const message = object(choice?.message);
    return typeof message?.content === 'string' ? message.content : undefined;
  }
  if (protocol === 'anthropic') {
    const delta = object(json.delta);
    checkFinish(json.stop_reason, ['end_turn', 'stop_sequence'], requestId);
    checkFinish(delta?.stop_reason, ['end_turn', 'stop_sequence'], requestId);
    if (eventName === undefined) {
      return items(json.content)
        .filter((part) => (!part?.type || part.type === 'text') && typeof part?.text === 'string')
        .map((part) => part.text)
        .join('');
    }
    if (
      type === 'content_block_delta' &&
      (!delta?.type || delta.type === 'text_delta') &&
      typeof delta?.text === 'string'
    )
      return delta.text;
    return undefined;
  }
  if (object(json.promptFeedback)?.blockReason) throw filteredResponse(requestId);
  const candidate = items(json.candidates)[0];
  checkFinish(candidate?.finishReason, ['STOP'], requestId);
  return items(object(candidate?.content)?.parts)
    .filter(
      (part) =>
        (part?.thought === undefined || part.thought === false) && typeof part?.text === 'string',
    )
    .map((part) => part.text)
    .join('');
}

/** null means the exact terminal marker, undefined a comment or metadata event. */
export function directProviderEvent(
  protocol: ProviderProtocol,
  event: string,
  requestId?: string,
  complete = true,
): string | null | undefined {
  const data: string[] = [];
  let name = '';
  for (const line of event.split('\n')) {
    if (line === 'data') data.push('');
    else if (line.startsWith('data:')) data.push(line.slice(5));
    else if (line.startsWith('event:')) name = line.slice(6).trim();
  }
  if (!complete && /(?:^|\n)(?:d|da|dat)(?:\n|$)/.test(event)) throw incompleteResponse(requestId);
  const raw = data.join('\n').trim();
  if (!raw) {
    if (name === 'error' || name === 'response.failed') throw providerError(undefined, requestId);
    if (!complete && (data.length || name)) throw incompleteResponse(requestId);
    return undefined;
  }
  if (raw === '[DONE]') return null;
  let json: unknown;
  try {
    json = JSON.parse(raw);
  } catch {
    throw complete ? invalidResponse(requestId) : incompleteResponse(requestId);
  }
  // A complete error object still matters if its final blank line was lost.
  const text = directProviderText(protocol, json, requestId, name);
  if (!complete) throw incompleteResponse(requestId);
  return text;
}
