import type { DraftStatus } from '@ai-assistant/vue/launcher'

export function bindDraftEntry(options: {
  open: (signal: AbortSignal) => Promise<DraftStatus>
  ready: () => string
  busy: string
  invalid: string
}) {
  const ask = document.querySelector<HTMLButtonElement>('#ask')!
  const label = ask.querySelector<HTMLElement>('[data-ask-label]')!
  const original = label.textContent
  const cancel = document.querySelector<HTMLButtonElement>('#cancel-open')!
  const status = document.querySelector<HTMLElement>('#status')!
  let pending: AbortController | undefined
  let retrying = false
  const cancelled = '已取消打开，问题未发送。'

  function show(message: string, state: DraftStatus | 'opening' | 'idle') {
    const opening = state === 'opening'
    if (!opening) retrying = state === 'unavailable'
    ask.disabled = opening
    ask.setAttribute('aria-busy', String(opening))
    label.textContent = state === 'unavailable' ? '重试打开' : original
    cancel.hidden = !opening
    status.dataset.state = state
    status.textContent = message
  }

  function interrupt(message: string, interrupted = message) {
    const current = pending
    pending = undefined
    current?.abort()
    show(current ? interrupted : message, current ? 'cancelled' : 'idle')
  }

  function cancelOpen() {
    if (!pending) return
    interrupt(cancelled)
    ask.focus({ preventScroll: true })
  }
  cancel.addEventListener('click', cancelOpen)
  cancel.addEventListener('keydown', (event) => {
    if (event.key !== 'Escape' || event.isComposing || event.keyCode === 229) return
    event.preventDefault()
    cancelOpen()
  })
  window.addEventListener('pagehide', () => {
    if (pending) interrupt(cancelled)
  })

  ask.addEventListener('click', async () => {
    if (pending) return
    const current = new AbortController()
    pending = current
    show('正在打开小助手…', 'opening')
    cancel.focus({ preventScroll: true })
    let result: DraftStatus
    try {
      result = await options.open(current.signal)
    } catch {
      result = 'unavailable'
    }
    // An earlier load can finish after cancellation, a host edit or a new request.
    if (pending !== current) return
    pending = undefined
    const restore = document.activeElement === cancel
    const messages = {
      ready: options.ready(),
      busy: options.busy,
      invalid: options.invalid,
      cancelled,
      unavailable: retrying
        ? '仍未能打开小助手。请先保存页面内容，再刷新页面并重试。'
        : '未能打开小助手。请点击“重试打开”，问题尚未发送。',
    }
    show(messages[result], result)
    if (restore && result !== 'ready') ask.focus({ preventScroll: true })
  })

  return { interrupt }
}
