import { describe, expect, it, vi } from 'vitest';
import { readChatEvents } from './chatStreamReader';

const encoder = new TextEncoder();

function stream(input: string | Uint8Array[], database = false, signal?: AbortSignal) {
  const chunks = typeof input === 'string' ? [encoder.encode(input)] : input;
  const reader = new ReadableStream<Uint8Array>({
    start(controller) {
      for (const chunk of chunks) controller.enqueue(chunk);
      controller.close();
    },
  }).getReader();
  const cancel = vi.spyOn(reader, 'cancel');
  return { reader, cancel, events: readChatEvents(reader, database, 'req-integrity', signal) };
}

async function collect(events: AsyncGenerator<string>) {
  const values: string[] = [];
  for await (const event of events) values.push(event);
  return values;
}

describe('readChatEvents', () => {
  it.each([true, false])(
    'wakes a stalled read and releases the stream lock, database %s',
    async (database) => {
      const cancel = vi.fn();
      const body = new ReadableStream<Uint8Array>({ cancel });
      const controller = new AbortController();
      const events = readChatEvents(body.getReader(), database, undefined, controller.signal);
      const pending = events.next();
      controller.abort('stopped');
      expect(cancel).toHaveBeenCalledOnce();
      await expect(pending).rejects.toBe('stopped');
      expect(body.locked).toBe(false);
    },
  );

  it.each(['\n', '\r', '\r\n'])(
    'accepts complete %j events at natural EOF across every byte boundary',
    async (eol) => {
      const bytes = encoder.encode(
        [': ping', '', 'data: 第一段', 'data:  第二行', '', 'data: 429 人，503.01 元', '', ''].join(
          eol,
        ),
      );
      for (let split = 0; split <= bytes.length; split++) {
        const { events } = stream([bytes.slice(0, split), new Uint8Array(), bytes.slice(split)]);
        await expect(collect(events)).resolves.toEqual(['第一段\n 第二行', '429 人，503.01 元']);
      }
    },
  );

  it('preserves blank lines, empty payloads and tabs while ignoring comments and metadata', async () => {
    const { events } = stream(
      ': comment\r\nid: x\r\n\r\ndata\r\rdata:\n\ndata\ndata:\tA\n: ignored\ndata: \ndata:  B\ndata:\n\nevent: ping\n: heartbeat',
    );
    await expect(collect(events)).resolves.toEqual(['', '', '\n\tA\n\n B\n']);
  });

  it.each(['', '\n', '\r', '\r\n', '\n\n', '\n\ndata: ignore\n\n'])(
    'recognizes only an exact [DONE] marker with suffix %j',
    async (suffix) => {
      const { events, cancel } = stream('data: [DONE]x\n\ndata: [DONE]' + suffix);
      await expect(collect(events)).resolves.toEqual(['[DONE]x']);
      expect(cancel).toHaveBeenCalledOnce();
    },
  );

  it.each([
    'data: 半段',
    'data: 半段\n',
    'data: 半段\r\n',
    'data:',
    'data: \r',
    'd',
    'da',
    'dat',
    'data',
    'data: [DONE] ',
    'data: [DONE]\nd',
    'data: [DONE]\ndata: x',
  ])('rejects unfinished data %j', async (tail) => {
    const { events, cancel } = stream('data: 第一段\r\r' + tail);
    await expect(events.next()).resolves.toEqual({ done: false, value: '第一段' });
    await expect(events.next()).rejects.toMatchObject({
      name: 'AiAssistantApiError',
      status: 200,
      errorCode: 'STREAM_INCOMPLETE',
      requestId: 'req-integrity',
    });
    expect(cancel).toHaveBeenCalledOnce();
  });

  it.each([
    ['d', 'DATABASE_INCOMPLETE'],
    ['data:', 'DATABASE_INCOMPLETE'],
    ['data: [DATABASE_PERMISSION_ERROR] 权限变化', 'DATABASE_PERMISSION_ERROR'],
    ['data: [RATE_LIMITED] 429 人\r\r', 'RATE_LIMITED'],
  ])('withholds database rows after [DONE] if followed by %j', async (tail, errorCode) => {
    const { events } = stream('data: 503.01 元\r\rdata: [DONE]\r\r' + tail, true);
    await expect(events.next()).rejects.toMatchObject({ errorCode, requestId: 'req-integrity' });
  });

  it.each(['RATE_LIMITED', 'DATABASE_PERMISSION_ERROR'])(
    'retains %s when the reader fails halfway through a diagnostic',
    async (errorCode) => {
      const { events, reader } = stream('data: [' + errorCode + '] 错误');
      const read = reader.read.bind(reader);
      vi.spyOn(reader, 'read')
        .mockImplementationOnce(read)
        .mockRejectedValueOnce(new TypeError('network error'));
      await expect(events.next()).rejects.toMatchObject({
        errorCode,
        message: '错误',
        requestId: 'req-integrity',
      });
    },
  );

  it('keeps connection errors eligible for fallback before any data arrives', async () => {
    const { events, reader } = stream(': ping\n');
    const error = new TypeError('connection failed');
    const read = reader.read.bind(reader);
    vi.spyOn(reader, 'read').mockImplementationOnce(read).mockRejectedValueOnce(error);
    await expect(events.next()).rejects.toBe(error);
  });

  it('honours cancellation between two events in the same read', async () => {
    const controller = new AbortController();
    const { events, cancel } = stream('data: one\n\ndata: two\n\n', false, controller.signal);
    await expect(events.next()).resolves.toEqual({ done: false, value: 'one' });
    const reason = new DOMException('User stopped', 'AbortError');
    controller.abort(reason);
    await expect(events.next()).rejects.toBe(reason);
    expect(cancel).toHaveBeenCalledOnce();
  });

  it('keeps the cancellation reason when a partial data event races a failed read', async () => {
    const controller = new AbortController();
    const { events, reader } = stream('data: partial', false, controller.signal);
    const read = reader.read.bind(reader);
    vi.spyOn(reader, 'read')
      .mockImplementationOnce(read)
      .mockImplementationOnce(async () => {
        controller.abort('user-stop');
        throw new TypeError('connection lost');
      });
    await expect(events.next()).rejects.toBe('user-stop');
  });

  it('keeps a reader abort while data is pending', async () => {
    const { events, reader } = stream('data: partial');
    const read = reader.read.bind(reader);
    const error = new DOMException('Cancelled', 'AbortError');
    vi.spyOn(reader, 'read').mockImplementationOnce(read).mockRejectedValueOnce(error);
    await expect(events.next()).rejects.toBe(error);
  });
});
