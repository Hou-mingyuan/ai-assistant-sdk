import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { AiAssistantOptions } from '../types/options';
import { createAssistantLauncher, type AssistantLauncher } from './launcher';

const mounted = vi.hoisted(() => vi.fn());
vi.mock('./launcherView', () => ({ mountLauncher: mounted }));

function newView() {
  return {
    open: vi.fn().mockResolvedValue(undefined),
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
