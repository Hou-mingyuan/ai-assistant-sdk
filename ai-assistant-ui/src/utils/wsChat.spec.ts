import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { wsStreamChat } from './wsChat';

const endpoint = 'wss://chat.invalid/custom?channel=1';
const payload = { text: '429 人的费用？' };
let socket: TestSocket;

class TestSocket {
  static readonly CONNECTING = 0;
  static readonly OPEN = 1;
  static readonly CLOSED = 3;
  readyState = TestSocket.CONNECTING;
  onopen: (() => void) | null = null;
  onmessage: ((event: { data: unknown }) => void) | null = null;
  onerror: (() => void) | null = null;
  onclose: ((event: { code: number; wasClean: boolean }) => void) | null = null;
  send = vi.fn();
  close = vi.fn(() => {
    this.readyState = TestSocket.CLOSED;
  });

  constructor(readonly url: string) {}

  open() {
    this.readyState = TestSocket.OPEN;
    this.onopen?.();
  }

  disconnect(code: number, wasClean: boolean) {
    this.readyState = TestSocket.CLOSED;
    this.onclose?.({ code, wasClean });
  }
}

describe('WebSocket response lifecycle', () => {
  beforeEach(() => {
    vi.useFakeTimers();
    function connect(url: string) {
      socket = new TestSocket(url);
      return socket;
    }
    vi.stubGlobal('WebSocket', Object.assign(connect, TestSocket));
  });
  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });

  it('keeps ordinary text and JSON intact, then stops at [DONE] and cleans up', async () => {
    const controller = new AbortController();
    const stream = wsStreamChat(endpoint, payload, 'test/key', controller.signal);
    const first = stream.next();
    expect(socket.url).toBe(endpoint + '&token=test%2Fkey');
    socket.open();
    expect(socket.send).toHaveBeenCalledExactlyOnceWith(JSON.stringify(payload));
    const chunks = ['HTTP 503', '费用为 503.01 元', '{"error":"network","amount":429}', '{'];
    for (const data of chunks) socket.onmessage?.({ data });
    socket.onmessage?.({ data: '[DONE]' });
    socket.onmessage?.({ data: 'late' });
    socket.onerror?.();
    for (const [i, value] of chunks.entries()) {
      await expect(i === 0 ? first : stream.next()).resolves.toEqual({ value, done: false });
    }
    await expect(stream.next()).resolves.toMatchObject({ done: true });
    controller.abort();
    expect(socket.close).toHaveBeenCalledOnce();
    expect(vi.getTimerCount()).toBe(0);
  });

  it('accepts a clean normal close from a custom server without [DONE]', async () => {
    const stream = wsStreamChat(endpoint, payload);
    const first = stream.next();
    socket.open();
    socket.onmessage?.({ data: 'ok' });
    socket.disconnect(1000, true);
    await expect(first).resolves.toEqual({ done: false, value: 'ok' });
    await expect(stream.next()).resolves.toMatchObject({ done: true });
    expect(vi.getTimerCount()).toBe(0);
  });

  it.each([
    [1006, false],
    [1000, false],
    [1011, true],
  ] as const)(
    'reports an unfinished close after partial text (code %d, clean %s)',
    async (code, clean) => {
      const stream = wsStreamChat(endpoint, payload);
      const first = stream.next();
      socket.open();
      socket.onmessage?.({ data: 'partial' });
      await expect(first).resolves.toEqual({ done: false, value: 'partial' });
      socket.disconnect(code, clean);
      await expect(stream.next()).rejects.toThrow('WebSocket');
      expect(vi.getTimerCount()).toBe(0);
    },
  );

  it.each([
    ['{"error":"connection limit"}', 'WS_ERROR'],
    ['{"code":"INVALID_REQUEST","error":"network denied"}', 'INVALID_REQUEST'],
  ])('marks the server rejection %s as terminal even on a later close', async (data, errorCode) => {
    const first = wsStreamChat(endpoint, payload).next();
    socket.open();
    socket.onmessage?.({ data });
    socket.disconnect(1006, false);
    await expect(first).rejects.toMatchObject({ name: 'AiAssistantApiError', errorCode });
    expect(vi.getTimerCount()).toBe(0);
  });

  it.each([1008, 4403])('treats a policy close (%d) as an application failure', async (code) => {
    const first = wsStreamChat(endpoint, payload).next();
    socket.open();
    socket.disconnect(code, true);
    await expect(first).rejects.toMatchObject({ name: 'AiAssistantApiError' });
    expect(vi.getTimerCount()).toBe(0);
  });

  it.each(['handshake', 'active'])(
    'cancels during %s without waiting for a socket event',
    async (stage) => {
      const controller = new AbortController();
      const first = wsStreamChat(endpoint, payload, undefined, controller.signal).next();
      if (stage === 'active') socket.open();
      controller.abort();
      await expect(first).resolves.toMatchObject({ done: true });
      expect(socket.close).toHaveBeenCalledOnce();
      expect(socket.onopen).toBeNull();
      expect(socket.onmessage).toBeNull();
      expect(vi.getTimerCount()).toBe(0);
    },
    1000,
  );

  it('does not open a socket for an already cancelled request', async () => {
    const connect = vi.fn();
    vi.stubGlobal('WebSocket', connect);
    const controller = new AbortController();
    controller.abort();
    await expect(
      wsStreamChat(endpoint, payload, undefined, controller.signal).next(),
    ).resolves.toMatchObject({ done: true });
    expect(connect).not.toHaveBeenCalled();
    expect(vi.getTimerCount()).toBe(0);
  });

  it('rejects a close before open and does not hang during the handshake', async () => {
    const first = wsStreamChat(endpoint, payload).next();
    socket.disconnect(1006, false);
    await expect(first).rejects.toThrow('connection');
    expect(vi.getTimerCount()).toBe(0);
  }, 1000);

  it('settles a silent handshake and releases the connection', async () => {
    const first = wsStreamChat(endpoint, payload).next();
    vi.advanceTimersByTime(45_000);
    await expect(first).rejects.toThrow('connection timeout');
    expect(socket.close).toHaveBeenCalledOnce();
    expect(vi.getTimerCount()).toBe(0);
  });

  it('reports send failure and detaches handlers without waiting for close', async () => {
    const first = wsStreamChat(endpoint, payload).next();
    const failure = new Error('send failed');
    socket.send.mockImplementationOnce(() => {
      throw failure;
    });
    socket.open();
    await expect(first).rejects.toBe(failure);
    expect(socket.close).toHaveBeenCalledOnce();
    expect(socket.onerror).toBeNull();
    expect(vi.getTimerCount()).toBe(0);
  });

  it.each(['handshake', 'active'])('wakes on a socket error during %s', async (stage) => {
    const first = wsStreamChat(endpoint, payload).next();
    if (stage === 'active') socket.open();
    socket.onerror?.();
    await expect(first).rejects.toThrow('WebSocket connection');
    expect(socket.close).toHaveBeenCalledOnce();
    expect(vi.getTimerCount()).toBe(0);
  });

  it('drops queued frames on cancellation while the consumer is paused', async () => {
    const controller = new AbortController();
    const stream = wsStreamChat(endpoint, payload, undefined, controller.signal);
    const first = stream.next();
    socket.open();
    socket.onmessage?.({ data: 'first' });
    socket.onmessage?.({ data: 'queued' });
    await expect(first).resolves.toEqual({ done: false, value: 'first' });
    controller.abort();
    expect(vi.getTimerCount()).toBe(0);
    expect(socket.close).toHaveBeenCalledOnce();
    await expect(stream.next()).resolves.toMatchObject({ done: true });
  });

  it('cleans up when the caller stops consuming the stream', async () => {
    const stream = wsStreamChat(endpoint, payload);
    const first = stream.next();
    socket.open();
    socket.onmessage?.({ data: 'first' });
    await first;
    await stream.return(undefined);
    expect(vi.getTimerCount()).toBe(0);
    expect(socket.close).toHaveBeenCalledOnce();
  });

  it('releases the socket and timer when the heartbeat expires', async () => {
    const first = wsStreamChat(endpoint, payload).next();
    socket.open();
    vi.advanceTimersByTime(45_000);
    await expect(first).rejects.toThrow('heartbeat timeout');
    expect(vi.getTimerCount()).toBe(0);
    expect(socket.close).toHaveBeenCalledOnce();
  });
});
