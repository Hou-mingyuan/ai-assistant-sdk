import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { AiAssistantOptions } from '../types/options';
import { createAssistantLauncher, type AssistantLauncher } from './launcher';

const mounted = vi.hoisted(() => vi.fn());
const loadKnowledgeChat = vi.hoisted(() => vi.fn());
vi.mock('../components/loadKnowledgeChat', () => ({ loadKnowledgeChat }));
vi.mock('./launcherView', () => ({ mountLauncher: mounted }));

function newView() {
  return {
    open: vi.fn().mockResolvedValue(undefined),
    isOpen: vi.fn().mockReturnValue(true),
    prepareDraft: vi.fn().mockReturnValue(true),
    prepareKnowledgeDraft: vi.fn().mockResolvedValue(true),
    close: vi.fn(),
    destroy: vi.fn(),
  };
}

describe('on-demand assistant', () => {
  let launched: AssistantLauncher;
  let view: ReturnType<typeof newView>;
  beforeEach(() => {
    view = newView();
    mounted.mockReset().mockReturnValue(view);
    loadKnowledgeChat.mockReset().mockResolvedValue({});
    launched = createAssistantLauncher({ locale: 'zh' });
  });
  afterEach(() => {
    launched.destroy();
    vi.unstubAllGlobals();
  });

  it('does nothing until open and coalesces clicks even after preloading', async () => {
    expect(mounted).not.toHaveBeenCalled();
    expect(await launched.preload()).toBe(true);
    expect(mounted).not.toHaveBeenCalled();
    const opening = launched.open();
    expect(launched.open()).toBe(opening);
    expect(await opening).toBe(true);
    expect(view.open).toHaveBeenCalledTimes(1);
    launched.close();
    expect(view.close).toHaveBeenCalledOnce();
    expect(await launched.open()).toBe(true);
    expect(mounted).toHaveBeenCalledOnce();
    expect(view.open).toHaveBeenCalledTimes(2);
  });

  it('offers a question only to the currently opened login and respects a busy editor', async () => {
    expect(await launched.openDraft('  ')).toBe(false);
    expect(mounted).not.toHaveBeenCalled();
    expect(await launched.openDraft('3 人 2 晚')).toBe(true);
    expect(view.prepareDraft).toHaveBeenCalledWith('3 人 2 晚');
    view.prepareDraft.mockReturnValueOnce(false);
    expect(await launched.openDraft('第二问')).toBe(false);
    const stale = launched.openDraft('不会出现');
    launched.close();
    expect(await stale).toBe(false);
    expect(view.prepareDraft).toHaveBeenCalledTimes(2);
  });

  it('closing before the dynamic import settles cannot open a late panel', async () => {
    const pending = launched.open();
    launched.close();
    expect(await pending).toBe(false);
    expect(mounted).not.toHaveBeenCalled();
    expect(await launched.open()).toBe(true);
    expect(mounted).toHaveBeenCalledOnce();
  });

  it('only offers a versioned knowledge draft in the current collection and account', async () => {
    const source = { id: 'report', version: 3, sourceName: 'test.pdf', collection: 'finance' };
    const topic = 'First question';
    expect(await launched.openKnowledgeDraft(topic, source)).toBe(false);
    const opts = { locale: 'zh' as const, knowledge: { collection: 'finance', scopeKey: 'a' } };
    launched = createAssistantLauncher(opts);
    expect(await launched.openKnowledgeDraft(topic, { ...source, collection: 'other' })).toBe(
      false,
    );
    expect(mounted).not.toHaveBeenCalled();
    const pending = launched.openKnowledgeDraft(topic, source);
    source.version = 4;
    expect(await pending).toBe(true);
    expect(view.prepareKnowledgeDraft).toHaveBeenCalledWith(
      topic,
      { ...source, version: 3 },
      expect.any(Function),
      expect.any(Object),
    );
    expect(view.prepareDraft).not.toHaveBeenCalled();
    const active = view.prepareKnowledgeDraft.mock.calls[0]![2] as () => boolean;
    expect(active()).toBe(true);
    opts.knowledge.scopeKey = 'b';
    expect(active()).toBe(false);
    const stale = launched.openKnowledgeDraft(topic, source);
    launched.close();
    expect(await stale).toBe(false);
    expect(view.prepareKnowledgeDraft).toHaveBeenCalledTimes(1);
  });

  it('distinguishes a busy editor, rejected input and a safe, retryable launch failure', async () => {
    const onAssistantError = vi.fn();
    const api = createAssistantLauncher({ onAssistantError, maxUserMessageChars: 6 });
    try {
      expect(await api.openDraftWithStatus('  ')).toBe('invalid');
      expect(await api.openDraftWithStatus('1234567')).toBe('invalid');
      expect(mounted).not.toHaveBeenCalled();
      view.open.mockRejectedValueOnce(new Error('private-host-url'));
      expect(await api.openDraftWithStatus('试一下')).toBe('unavailable');
      expect(JSON.stringify(onAssistantError.mock.calls)).not.toContain('private-host-url');
      view.prepareDraft.mockReturnValueOnce(false);
      expect(await api.openDraftWithStatus('保留旧稿')).toBe('busy');
      expect(await api.openDraftWithStatus('请核对')).toBe('ready');
      expect(onAssistantError).toHaveBeenCalledTimes(1);
    } finally {
      api.destroy();
    }
  });

  it('does not open chat for a missing, malformed or mismatched selected file', async () => {
    const api = createAssistantLauncher({ knowledge: { collection: 'sales' } });
    try {
      const file = { id: 'report', version: 3, sourceName: 'June', collection: 'sales' };
      for (const change of [
        { id: '' },
        { version: 0 },
        { version: 3.5 },
        { sourceName: ' ' },
        { collection: 'default' },
      ]) {
        expect(await api.openKnowledgeDraftWithStatus('核对金额', { ...file, ...change })).toBe(
          'invalid',
        );
      }
      expect(await api.openKnowledgeDraftWithStatus('x'.repeat(513), file)).toBe('invalid');
      expect(await api.openKnowledgeDraft('金额', { ...file, version: -1 })).toBe(false);
      expect(mounted).not.toHaveBeenCalled();
    } finally {
      api.destroy();
    }
  });

  it('rejects invalid collection names even if both sides use the same name', async () => {
    for (const collection of ['a/b', 'x'.repeat(65)]) {
      const api = createAssistantLauncher({ knowledge: { collection } });
      const file = { id: 'report', version: 1, sourceName: 'June', collection };
      try {
        expect(await api.openKnowledgeDraftWithStatus('收入', file)).toBe('invalid');
        expect(loadKnowledgeChat).not.toHaveBeenCalled();
        expect(mounted).not.toHaveBeenCalled();
      } finally {
        api.destroy();
      }
    }
  });

  it('cancels pending work on a cached page and ignores a late import error', async () => {
    const onAssistantError = vi.fn();
    const api = createAssistantLauncher({ knowledge: {}, onAssistantError });
    const file = { id: 'report', version: 1, sourceName: 'June', collection: 'default' };
    let fail!: (error: Error) => void;
    loadKnowledgeChat.mockReturnValueOnce(
      new Promise((_, reject) => {
        fail = reject;
      }),
    );
    try {
      const result = api.openKnowledgeDraftWithStatus('收入', file);
      window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true }));
      expect(await result).toBe('cancelled');
      expect(mounted).not.toHaveBeenCalled();
      expect(await api.openDraftWithStatus('页面已恢复')).toBe('ready');
      fail(new Error('stale import'));
      await Promise.resolve();
      await Promise.resolve();
      expect(view.destroy).not.toHaveBeenCalled();
      expect(onAssistantError).not.toHaveBeenCalled();
      expect(view.prepareKnowledgeDraft).not.toHaveBeenCalled();
    } finally {
      api.destroy();
    }
  });

  it('changing collections cancels stale knowledge without deleting an existing chat', async () => {
    const options = { scopeKey: 'a', knowledge: { collection: 'east' } };
    const api = createAssistantLauncher(options);
    const file = { id: 'report', version: 1, sourceName: 'June', collection: 'east' };
    try {
      expect(await api.openDraft('已编辑内容')).toBe(true);
      const pending = api.openKnowledgeDraftWithStatus('金额', file);
      options.knowledge.collection = 'west';
      expect(await pending).toBe('cancelled');
      view.prepareDraft.mockReturnValueOnce(false);
      expect(await api.openDraftWithStatus('新草稿')).toBe('busy');
      expect(view.prepareKnowledgeDraft).not.toHaveBeenCalled();
      expect(view.destroy).not.toHaveBeenCalled();
      expect(mounted).toHaveBeenCalledOnce();
    } finally {
      api.destroy();
    }
  });

  it('cancels a single offer without closing or clearing an existing editor', async () => {
    const api = createAssistantLauncher();
    try {
      expect(await api.open()).toBe(true);
      const stop = new AbortController();
      const first = api.openDraftWithStatus('取消这条', stop.signal);
      stop.abort();
      expect(await first).toBe('cancelled');
      expect(await api.openDraftWithStatus('不要显示', stop.signal)).toBe('cancelled');
      expect(view.close).not.toHaveBeenCalled();
      expect(view.prepareDraft).not.toHaveBeenCalled();
      expect(await api.openDraftWithStatus('新草稿')).toBe('ready');
      expect(view.prepareDraft).toHaveBeenCalledExactlyOnceWith('新草稿');
    } finally {
      api.destroy();
    }
  });

  it('settles on cancel before a delayed mount completes and ignores its late failure', async () => {
    let fail!: (e: Error) => void;
    const stalled = new Promise<void>((_, reject) => {
      fail = reject;
    });
    const onAssistantError = vi.fn();
    const api = createAssistantLauncher({ onAssistantError });
    const stop = new AbortController();
    view.open.mockReturnValueOnce(stalled);
    try {
      const first = api.openDraftWithStatus('旧请求', stop.signal);
      await vi.waitFor(() => expect(view.open).toHaveBeenCalledOnce());
      expect(await api.openDraftWithStatus('重复请求')).toBe('busy');
      stop.abort();
      expect(await first).toBe('cancelled');
      expect(await api.openDraftWithStatus('新请求')).toBe('ready');
      fail(new Error('late private context'));
      await Promise.resolve();
      expect(onAssistantError).not.toHaveBeenCalled();
      expect(view.prepareDraft).toHaveBeenCalledExactlyOnceWith('新请求');
    } finally {
      api.destroy();
    }
  });

  it('never reports success to a changed login after an asynchronous draft handoff', async () => {
    const options = { tenantId: 'east', knowledge: { collection: 'monthly' } };
    const api = createAssistantLauncher(options);
    const file = { id: 'm', sourceName: 'June', version: 3, collection: 'monthly' };
    view.prepareKnowledgeDraft.mockImplementationOnce(async () => {
      options.tenantId = 'west';
      return true;
    });
    try {
      expect(await api.openKnowledgeDraftWithStatus('收入', file)).toBe('cancelled');
      expect(view.destroy).toHaveBeenCalledOnce();
      expect(view.prepareDraft).not.toHaveBeenCalled();
    } finally {
      api.destroy();
    }
  });

  it('destroy is final even if code is still loading', async () => {
    const pending = launched.open();
    launched.destroy();
    launched.destroy();
    expect(await pending).toBe(false);
    expect(await launched.open()).toBe(false);
    expect(await launched.preload()).toBe(false);
    expect(mounted).not.toHaveBeenCalled();
  });

  it('preload does not access login state or mount any UI', async () => {
    const access = vi.fn(() => 'local');
    launched = createAssistantLauncher({
      get accessToken() {
        return access();
      },
    });
    await Promise.all([launched.preload(), launched.preload()]);
    expect(access).not.toHaveBeenCalled();
    expect(mounted).not.toHaveBeenCalled();
  });

  it('ignores an old login before mounting and removes a mounted view on the next account', async () => {
    const options: AiAssistantOptions = {
      scopeKey: 'a',
      accessToken: 'synthetic-1',
      knowledge: { collection: 'travel', scopeKey: 'a' },
    };
    launched = createAssistantLauncher(options);
    const early = launched.open();
    options.scopeKey = 'b';
    expect(await early).toBe(false);
    expect(mounted).not.toHaveBeenCalled();
    expect(await launched.open()).toBe(true);
    const next = newView();
    mounted.mockReturnValue(next);
    options.knowledge!.scopeKey = 'c';
    expect(await launched.open()).toBe(true);
    expect(mounted).toHaveBeenCalledTimes(2);
    expect(view.destroy).toHaveBeenCalledOnce();
    expect(next.open).toHaveBeenCalledOnce();
  });

  it('a replaced login while mount settles cannot report success', async () => {
    const options = { tenantId: 'east' };
    launched = createAssistantLauncher(options);
    view.open.mockImplementationOnce(() => {
      options.tenantId = 'west';
      return Promise.resolve();
    });
    expect(await launched.open()).toBe(false);
    expect(view.destroy).toHaveBeenCalledOnce();
    expect(await launched.open()).toBe(true);
  });

  it('keeps a new request active when the old pending call finishes', async () => {
    let release!: () => void;
    const first = new Promise<void>((resolve) => {
      release = resolve;
    });
    view.open.mockReturnValueOnce(first);
    const initial = launched.open();
    await vi.waitFor(() => expect(view.open).toHaveBeenCalledOnce());
    launched.close();
    const second = launched.open();
    release();
    expect(await initial).toBe(false);
    expect(await second).toBe(true);
    expect(mounted).toHaveBeenCalledOnce();
  });

  it('cleans up a failed mount and reports only a generic error before a retry', async () => {
    const onAssistantError = vi.fn(() => {
      throw new Error('host telemetry unavailable');
    });
    launched = createAssistantLauncher({ onAssistantError });
    view.open.mockRejectedValueOnce(new Error('synthetic-private-url'));
    expect(await launched.open()).toBe(false);
    expect(view.destroy).toHaveBeenCalledOnce();
    expect(onAssistantError).toHaveBeenCalledOnce();
    expect(JSON.stringify(onAssistantError.mock.calls)).not.toContain('synthetic-private-url');
    expect(await launched.open()).toBe(true);
    expect(mounted).toHaveBeenCalledTimes(2);
  });

  it('retains a cached page and unmounts only on real navigation', async () => {
    await launched.open();
    window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true }));
    expect(view.destroy).not.toHaveBeenCalled();
    window.dispatchEvent(new PageTransitionEvent('pagehide'));
    expect(view.destroy).toHaveBeenCalledOnce();
    expect(await launched.open()).toBe(false);
  });

  it('can be imported and used in a server render without document', async () => {
    vi.stubGlobal('document', undefined);
    expect(await launched.preload()).toBe(false);
    expect(await launched.open()).toBe(false);
    expect(mounted).not.toHaveBeenCalled();
  });
});
