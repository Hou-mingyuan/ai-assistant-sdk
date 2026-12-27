import type { AiAssistantOptions } from '../types/options';
import type { KnowledgeDraftDocument } from '../utils/draftValidation';
import { validDraft, validKnowledgeDraft } from '../utils/draftValidation';
import { loadKnowledgeChat } from '../components/loadKnowledgeChat';
import type { LauncherView } from './launcherView';

export type { KnowledgeDraftDocument } from '../utils/draftValidation';

/** Only ready means a draft was inserted. No result authorizes sending it. */
export type DraftStatus = 'ready' | 'busy' | 'invalid' | 'cancelled' | 'unavailable';

export interface AssistantLauncher {
  /** Load UI code and styles only. Does not mount, read the page or contact a model. */
  preload(): Promise<boolean>;
  /** Open the panel once. Returns false if closed, disposed, superseded or unavailable. */
  open(): Promise<boolean>;
  /** Offer an editable question. Never overwrite existing input, send, read or modify the page. */
  openDraft(text: string): Promise<boolean>;
  /** Prepare a question for a single document version. The user still sends it. */
  openKnowledgeDraft(text: string, source: KnowledgeDraftDocument): Promise<boolean>;
  close(): void;
  destroy(): void;
}

/** The factory exposes status methods without requiring older host adapters to implement them. */
export interface AssistantLauncherWithStatus extends AssistantLauncher {
  /** Abort only the pending offer. Never close an editor or erase existing input. */
  openDraftWithStatus(text: string, signal?: AbortSignal): Promise<DraftStatus>;
  openKnowledgeDraftWithStatus(
    text: string,
    source: KnowledgeDraftDocument,
    signal?: AbortSignal,
  ): Promise<DraftStatus>;
}

function account(options: AiAssistantOptions) {
  return [
    options.scopeKey,
    options.baseUrl,
    options.tenantId,
    options.accessToken,
    options.knowledge?.scopeKey,
  ];
}

function snapshotDocument({ id, version, sourceName, collection }: KnowledgeDraftDocument) {
  return { id, version, sourceName, collection };
}

function unavailable(options: AiAssistantOptions): DraftStatus {
  try {
    options.onAssistantError?.({
      source: 'launcher',
      message: 'Assistant could not open. Please retry.',
    });
  } catch {
    // A host telemetry error must not block a subsequent retry.
  }
  return 'unavailable';
}

/** A lazy, independent assistant instance. Safe to create during server rendering. */
export function createAssistantLauncher(
  options: AiAssistantOptions = {},
): AssistantLauncherWithStatus {
  let view: LauncherView | undefined;
  // Never replay a pending open across login changes while the code loads.
  let owner: ReturnType<typeof account> | undefined;
  let code: Promise<typeof import('./launcherView')> | undefined;
  let opening: Promise<boolean> | undefined;
  let cancelPending: (() => void) | undefined;
  let disposed = false;
  let generation = 0;
  const live = () => !disposed && typeof document !== 'undefined' && !!document.body;
  const sameOwner = () => account(options).every((value, i) => owner?.[i] === value);
  const load = () =>
    (code ??= import('./launcherView').catch((error) => {
      code = undefined;
      throw error;
    }));

  function invalidate() {
    generation++;
    opening = undefined;
    cancelPending?.();
  }
  function close() {
    invalidate();
    view?.close();
  }
  function unmount() {
    const stale = view;
    view = undefined;
    owner = undefined;
    stale?.destroy();
  }
  function destroy() {
    if (disposed) return;
    disposed = true;
    close();
    unmount();
    code = undefined;
    if (typeof window !== 'undefined') window.removeEventListener('pagehide', hide);
  }
  function hide(event: PageTransitionEvent) {
    if (event.persisted) invalidate();
    else destroy();
  }
  async function start(
    text?: string,
    source?: KnowledgeDraftDocument,
    signal?: AbortSignal,
  ): Promise<DraftStatus> {
    if (disposed || signal?.aborted) return 'cancelled';
    if (!live()) return 'unavailable';
    if (owner && !sameOwner()) {
      invalidate();
      unmount();
    }
    if (cancelPending) return 'busy';
    const now = ++generation;
    owner = account(options);
    window.addEventListener('pagehide', hide);
    const active = () =>
      live() &&
      now === generation &&
      sameOwner() &&
      (!source ||
        (!!options.knowledge &&
          source.collection === (options.knowledge.collection?.trim() || 'default')));
    let cancel!: () => void;
    const cancelled = new Promise<'cancelled'>((resolve) => {
      cancel = () => {
        if (cancelPending !== cancel) return;
        cancelPending = undefined;
        if (now === generation) generation++;
        resolve('cancelled');
      };
    });
    cancelPending = cancel;
    signal?.addEventListener('abort', cancel, { once: true });

    // A dynamic import cannot be aborted. Let the caller return immediately and
    // check ownership again before each side effect, including late failures.
    async function enter(): Promise<DraftStatus> {
      let mounting = false;
      try {
        const [runtime, knowledge] = await Promise.all([load(), source && loadKnowledgeChat()]);
        if (!active()) return 'cancelled';
        mounting = !view;
        view ??= runtime.mountLauncher(options, invalidate, () => {
          // The component synchronously clears private state for a reactive login change.
          invalidate();
          owner = account(options);
        });
        if (source && text !== undefined && knowledge) {
          const accepted = await view.prepareKnowledgeDraft(text, source, active, knowledge);
          if (!active() || !view?.isOpen()) return 'cancelled';
          return accepted ? 'ready' : 'busy';
        }
        if (source) return unavailable(options);
        await view.open();
        if (!active() || !view?.isOpen()) return 'cancelled';
        if (text === undefined) return 'ready';
        const accepted = view.prepareDraft(text);
        if (!active()) return 'cancelled';
        return accepted ? 'ready' : 'busy';
      } catch {
        if (!active()) return 'cancelled';
        if (mounting) unmount();
        return unavailable(options);
      } finally {
        if (now === generation && owner && !sameOwner()) unmount();
      }
    }
    try {
      return await Promise.race([enter(), cancelled]);
    } finally {
      signal?.removeEventListener('abort', cancel);
      if (cancelPending === cancel) cancelPending = undefined;
    }
  }
  function open(): Promise<boolean> {
    if (opening && sameOwner()) return opening;
    if (cancelPending && sameOwner()) return Promise.resolve(false);
    const request = start().then((status) => status === 'ready');
    opening = request;
    void request.finally(() => {
      if (opening === request) opening = undefined;
    });
    return request;
  }
  async function openDraftWithStatus(text: string, signal?: AbortSignal): Promise<DraftStatus> {
    if (!validDraft(text, options.maxUserMessageChars)) return 'invalid';
    return start(text, undefined, signal);
  }
  async function openKnowledgeDraftWithStatus(
    text: string,
    source: KnowledgeDraftDocument,
    signal?: AbortSignal,
  ): Promise<DraftStatus> {
    if (!source || !validDraft(text, options.maxUserMessageChars)) return 'invalid';
    const selected = snapshotDocument(source);
    if (!validKnowledgeDraft(text, selected, options.knowledge)) return 'invalid';
    return start(text, selected, signal);
  }
  return {
    preload: () => (live() ? load().then(live, () => false) : Promise.resolve(false)),
    open,
    openDraft: async (text) => (await openDraftWithStatus(text)) === 'ready',
    openKnowledgeDraft: async (text, source) =>
      (await openKnowledgeDraftWithStatus(text, source)) === 'ready',
    openDraftWithStatus,
    openKnowledgeDraftWithStatus,
    close,
    destroy,
  };
}
