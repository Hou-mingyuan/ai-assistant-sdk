import type { ChatPayload } from './api';
import { AiAssistantApiError } from './apiErrors';

// Only the two error shapes used by the WS endpoint are control messages.
// JSON with other fields (e.g. tabular results) is ordinary answer text.
function serviceError(data: string) {
  if (!data.startsWith('{')) return;
  try {
    const frame = JSON.parse(data);
    if (typeof frame?.error !== 'string') return;
    const size = Object.keys(frame).length;
    if (size === 1 || (size === 2 && frame.code === 'INVALID_REQUEST')) {
      return new AiAssistantApiError(frame.error || 'WebSocket error', 0, frame.code ?? 'WS_ERROR');
    }
  } catch {
    // A delta may contain an unfinished JSON fragment.
  }
}

/**
 * WebSocket-based streaming chat (alternative to SSE).
 * Connect to `ws(s)://<host>/<contextPath>/ws`, send ChatPayload as JSON,
 * receive delta text frames, then `[DONE]` or a clean normal close.
 */
export async function* wsStreamChat(
  wsUrl: string,
  payload: ChatPayload,
  token?: string,
  signal?: AbortSignal,
): AsyncGenerator<string> {
  if (signal?.aborted) return;
  const finalUrl = token
    ? wsUrl + (wsUrl.includes('?') ? '&' : '?') + 'token=' + encodeURIComponent(token)
    : wsUrl;
  const ws = new WebSocket(finalUrl);
  const queue: string[] = [];
  let opened = false;
  let done = false;
  let error: Error | undefined;
  let resolver: (() => void) | undefined;
  let timer: ReturnType<typeof setTimeout>;

  function wake() {
    resolver?.();
    resolver = undefined;
  }

  // One terminal state for handshake, streaming and early iterator return.
  // Release resources immediately even when the caller is paused at a yield.
  function finish(reason?: Error) {
    if (done) return;
    done = true;
    error = reason;
    clearTimeout(timer);
    signal?.removeEventListener('abort', cancel);
    ws.onopen = ws.onerror = ws.onmessage = ws.onclose = null;
    wake();
    if (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING) ws.close();
  }

  function cancel() {
    queue.length = 0;
    finish();
  }

  function resetTimeout() {
    clearTimeout(timer);
    timer = setTimeout(() => {
      finish(new Error(opened ? 'WebSocket heartbeat timeout' : 'WebSocket connection timeout'));
    }, 45_000);
  }

  ws.onopen = () => {
    opened = true;
    resetTimeout();
    try {
      ws.send(JSON.stringify(payload));
    } catch (cause) {
      finish(cause instanceof Error ? cause : new Error('WebSocket send failed'));
    }
  };
  ws.onmessage = ({ data }) => {
    if (typeof data !== 'string') return finish(new Error('Expected a WebSocket text frame'));
    if (data === '[DONE]') return finish();
    const failure = serviceError(data);
    if (failure) return finish(failure);
    resetTimeout();
    queue.push(data);
    wake();
  };
  ws.onerror = () => {
    finish(new Error(opened ? 'WebSocket connection error' : 'WebSocket connection failed'));
  };
  ws.onclose = ({ code, wasClean }) => {
    if (opened && wasClean && code === 1000) return finish();
    if (code === 1008 || code >= 3000) {
      return finish(new AiAssistantApiError('WebSocket request rejected', 0, 'WS_REJECTED'));
    }
    finish(new Error('WebSocket connection closed before completion'));
  };
  signal?.addEventListener('abort', cancel, { once: true });
  resetTimeout();
  try {
    while (true) {
      while (queue.length > 0 && !signal?.aborted) yield queue.shift()!;
      if (done) break;
      await new Promise<void>((resolve) => {
        resolver = resolve;
      });
    }
    if (error) throw error;
  } finally {
    finish();
  }
}
