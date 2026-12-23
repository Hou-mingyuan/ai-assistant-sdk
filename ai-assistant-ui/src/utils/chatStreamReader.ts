import { AiAssistantApiError, throwForStreamErrorFrame } from './apiErrors';

function parseSseDataEvent(event: string): string | undefined {
  /* 服务端按 SSE 规范发 `data: <token>`，冒号后补**一个**分隔空格。按规范，消费端需剥掉 `data:`
   * 之后的**第一个**前导空格（且仅一个）；token 自带的前导空格（如 ` id=`、` import`）此时会多一个
   * 分隔空格（变成 `data:  id=`），剥一个后恰好原样还原。故用 `/^data:\s?/`（`\s?` 只吃这一个分隔
   * 空格），既兼容原生 EventSource，又避免相邻 token 粘连（`<artifactid=`、`importReact`）。 */
  const data = event
    .split('\n')
    .filter((line) => line.startsWith('data:'))
    .map((line) => line.replace(/^data:\s?/, ''))
    .join('\n');
  if (!data) return undefined;
  if (data === '[DONE]') return undefined;
  return data;
}

/** The compatibility endpoint closes after its last complete event. A [DONE] marker is optional. */
export async function* readChatEvents(
  reader: ReadableStreamDefaultReader<Uint8Array>,
  databaseTurn: boolean,
  requestId?: string,
  signal?: AbortSignal,
): AsyncGenerator<string> {
  const decoder = new TextDecoder();
  let buffer = '';
  let previousCR = false;
  let result = '';
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (signal?.aborted) throw new DOMException('Aborted', 'AbortError');
      let chunk = decoder.decode(value, { stream: !done });
      if (chunk) {
        // A network read can split CRLF. Process a leading LF just once.
        if (previousCR && chunk.startsWith('\n')) chunk = chunk.slice(1);
        previousCR = chunk.endsWith('\r');
        buffer += chunk.replace(/\r\n?/g, '\n');
      }
      let boundary;
      while ((boundary = buffer.indexOf('\n\n')) >= 0) {
        const data = parseSseDataEvent(buffer.slice(0, boundary));
        buffer = buffer.slice(boundary + 2);
        if (!data) continue;
        throwForStreamErrorFrame(data, requestId);
        if (databaseTurn) result += data;
        else yield data;
      }
      if (databaseTurn && result.length + buffer.length > MAX_QUERY_FRAME) {
        throw new AiAssistantApiError(
          'Query result too large.',
          200,
          'DATABASE_TOO_LARGE',
          requestId,
        );
      }
      if (!done) continue;
      const tail = parseSseDataEvent(buffer);
      if (tail) {
        // Preserve the original permission denial even for a truncated error event.
        throwForStreamErrorFrame(tail, requestId);
        if (databaseTurn)
          throw new AiAssistantApiError(
            'Incomplete query result.',
            200,
            'DATABASE_INCOMPLETE',
            requestId,
          );
        yield tail;
      }
      // SQL is a single result. Publish nothing if a later event revokes access.
      if (databaseTurn && result) yield result;
      return;
    }
  } finally {
    reader.cancel().catch(() => {});
  }
}

// 100 rows × 20 values of 240 escaped characters plus column labels and separators.
export const MAX_QUERY_FRAME = 3_000_000;
