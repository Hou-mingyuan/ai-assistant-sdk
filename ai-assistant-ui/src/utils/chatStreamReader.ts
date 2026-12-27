import { AiAssistantApiError, throwForStreamErrorFrame } from './apiErrors';

function parseSseDataEvent(event: string): string | undefined {
  const lines: string[] = [];
  for (const line of event.split('\n')) {
    // SseFormatter adds one ASCII space. Tabs and any further spaces belong to the token.
    if (line === 'data') lines.push('');
    else if (line.startsWith('data:')) lines.push(line.slice(line[5] === ' ' ? 6 : 5));
  }
  return lines.length ? lines.join('\n') : undefined;
}

function checkUnfinishedEvent(buffer: string, database: boolean, requestId?: string, eof = true) {
  if (!buffer) return;
  const data = parseSseDataEvent(buffer);
  // Retain typed denials and rate limits even when the terminating blank line is lost.
  if (data !== undefined) throwForStreamErrorFrame(data, requestId);
  const partialField = /(?:^|\n)(?:d|da|dat)(?:\n|$)/.test(buffer);
  if (!partialField && (data === undefined || (eof && data === '[DONE]'))) return;
  throw new AiAssistantApiError(
    database ? 'Incomplete query result.' : 'Incomplete response.',
    200,
    database ? 'DATABASE_INCOMPLETE' : 'STREAM_INCOMPLETE',
    requestId,
  );
}

interface SseParser {
  /** null stops reading, undefined skips an event. An empty string is still data. */
  parse(event: string): string | null | undefined;
  checkTail(buffer: string, eof: boolean): void;
  checkSize?(bufferLength: number): void;
}

export async function* readSseEvents(
  reader: ReadableStreamDefaultReader<Uint8Array>,
  signal: AbortSignal | undefined,
  parser: SseParser,
): AsyncGenerator<string> {
  const decoder = new TextDecoder();
  let buffer = '';
  let previousCR = false;
  let cancelled = false;
  const cancel = () => {
    if (cancelled) return;
    cancelled = true;
    reader.cancel().catch(() => {});
  };
  signal?.addEventListener('abort', cancel, { once: true });
  try {
    signal?.throwIfAborted();
    while (true) {
      let frame: ReadableStreamReadResult<Uint8Array>;
      try {
        frame = await reader.read();
      } catch (error) {
        signal?.throwIfAborted();
        if (
          error != null &&
          typeof error === 'object' &&
          'name' in error &&
          error.name === 'AbortError'
        )
          throw error;
        // An interrupted first token is already a response. Do not replay the request over WS.
        if (buffer) parser.checkTail(buffer, false);
        throw error;
      }
      const { done, value } = frame;
      signal?.throwIfAborted();
      let chunk = decoder.decode(value, { stream: !done });
      let scanFrom = Math.max(0, buffer.length - 1);
      if (chunk) {
        // A network read can split CRLF. Process a leading LF just once.
        if (previousCR && chunk.startsWith('\n')) chunk = chunk.slice(1);
        previousCR = chunk.endsWith('\r');
        buffer += chunk.replace(/\r\n?/g, '\n');
      }
      let boundary;
      while ((boundary = buffer.indexOf('\n\n', scanFrom)) >= 0) {
        const data = parser.parse(buffer.slice(0, boundary));
        buffer = buffer.slice(boundary + 2);
        scanFrom = 0;
        if (data === null) return;
        if (data === undefined) continue;
        yield data;
        signal?.throwIfAborted();
      }
      parser.checkSize?.(buffer.length);
      if (done) {
        if (buffer) parser.checkTail(buffer, true);
        return;
      }
    }
  } finally {
    signal?.removeEventListener('abort', cancel);
    cancel();
    reader.releaseLock?.();
  }
}

/** The compatibility endpoint closes after its last complete event. A [DONE] marker is optional. */
export async function* readChatEvents(
  reader: ReadableStreamDefaultReader<Uint8Array>,
  databaseTurn: boolean,
  requestId?: string,
  signal?: AbortSignal,
): AsyncGenerator<string> {
  let result = '';
  yield* readSseEvents(reader, signal, {
    parse(event) {
      const data = parseSseDataEvent(event);
      if (data === undefined) return;
      if (data === '[DONE]') return databaseTurn ? undefined : null;
      throwForStreamErrorFrame(data, requestId);
      if (!databaseTurn) return data;
      result += data;
    },
    checkTail(buffer, eof) {
      checkUnfinishedEvent(buffer, databaseTurn, requestId, eof);
    },
    checkSize(bufferLength) {
      if (databaseTurn && result.length + bufferLength > MAX_QUERY_FRAME) {
        throw new AiAssistantApiError(
          'Query result too large.',
          200,
          'DATABASE_TOO_LARGE',
          requestId,
        );
      }
    },
  });
  // SQL is a single result. Publish nothing if a later event revokes access.
  signal?.throwIfAborted();
  if (databaseTurn && result) yield result;
}

// 100 rows × 20 values of 240 escaped characters plus column labels and separators.
export const MAX_QUERY_FRAME = 3_000_000;
