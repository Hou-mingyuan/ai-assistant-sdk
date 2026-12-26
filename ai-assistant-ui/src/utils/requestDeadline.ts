// Preserve the existing time limit even if the caller supplies a cancellation signal.
export function withDeadline(ms: number, signal?: AbortSignal) {
  if (signal?.aborted) return signal;
  const timeout = AbortSignal.timeout(ms);
  if (!signal) return timeout;
  if (typeof AbortSignal.any === 'function') return AbortSignal.any([signal, timeout]);
  const controller = new AbortController();
  const abort = () => {
    signal.removeEventListener('abort', abort);
    timeout.removeEventListener('abort', abort);
    controller.abort(signal.aborted ? signal.reason : timeout.reason);
  };
  signal.addEventListener('abort', abort);
  timeout.addEventListener('abort', abort);
  return controller.signal;
}
