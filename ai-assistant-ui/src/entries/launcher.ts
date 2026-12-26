import type { AiAssistantOptions } from '../types/options';
import type { KnowledgeDocument } from '../utils/api';
import type { LauncherView } from './launcherView';

/** Use a document returned by the same collection's listing. */
export type KnowledgeDraftDocument = Readonly<
  Pick<KnowledgeDocument, 'id' | 'version' | 'sourceName' | 'collection'>
>;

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

function account(options: AiAssistantOptions) {
  return [
    options.scopeKey,
    options.baseUrl,
    options.tenantId,
    options.accessToken,
    options.knowledge?.scopeKey,
    options.knowledge?.collection,
  ];
}

/** A lazy, independent assistant instance. Safe to create during server rendering. */
export function createAssistantLauncher(options: AiAssistantOptions = {}): AssistantLauncher {
  let view: LauncherView | undefined;
  // This snapshot is held by the instance only. Do not replay a pending open
  // if a different login replaces the original trigger while the code loads.
  let owner: ReturnType<typeof account> | undefined;
  let code: Promise<typeof import('./launcherView')> | undefined;
  let opening: Promise<boolean> | undefined;
  let disposed = false;
  let generation = 0;
  const live = () => !disposed && typeof document !== 'undefined' && !!document.body;
  const sameOwner = () => account(options).every((value, i) => owner?.[i] === value);
  const load = () =>
    (code ??= import('./launcherView').catch((error) => {
      code = undefined;
      throw error;
    }));
  function close() {
    generation++;
    opening = undefined;
    view?.close();
  }
  function destroy() {
    if (disposed) return;
    disposed = true;
    close();
    view?.destroy();
    view = undefined;
    owner = undefined;
    code = undefined;
    if (typeof window !== 'undefined') window.removeEventListener('pagehide', hide);
  }
  function hide(event: PageTransitionEvent) {
    if (!event.persisted) destroy();
  }
  function open(): Promise<boolean> {
    if (!live()) return Promise.resolve(false);
    if (owner && !sameOwner()) {
      close();
      view?.destroy();
      view = undefined;
    }
    if (opening) return opening;
    const now = ++generation;
    owner = account(options);
    window.addEventListener('pagehide', hide);
    const active = () => live() && now === generation && sameOwner();
    opening = load()
      .then(async (runtime) => {
        if (!active()) return false;
        view ??= runtime.mountLauncher(options);
        await view.open();
        if (now === generation && !sameOwner()) {
          view.destroy();
          view = undefined;
        }
        return active();
      })
      .catch(() => {
        if (active()) {
          view?.destroy();
          view = undefined;
          try {
            options.onAssistantError?.({
              source: 'launcher',
              message: 'Assistant could not open. Please retry.',
            });
          } catch {
            // A host telemetry error must not block a subsequent retry.
          }
        }
        return false;
      })
      .finally(() => {
        if (generation === now) opening = undefined;
      });
    return opening;
  }
  async function openDraft(text: string) {
    if (typeof text !== 'string' || !text.trim()) return false;
    const result = open();
    const at = generation;
    return !!((await result) && at === generation && sameOwner() && view?.prepareDraft(text));
  }
  async function openKnowledgeDraft(text: string, source: KnowledgeDraftDocument) {
    if (
      !options.knowledge ||
      !source ||
      typeof text !== 'string' ||
      !text.trim() ||
      text.length > 512
    )
      return false;
    const selected = {
      id: source.id,
      version: source.version,
      sourceName: source.sourceName,
      collection: source.collection,
    };
    if (selected.collection !== (options.knowledge.collection?.trim() || 'default')) return false;
    const opened = open();
    const at = generation;
    const active = () => at === generation && sameOwner() && live();
    return !!(
      (await opened) &&
      active() &&
      (await view?.prepareKnowledgeDraft(text, selected, active))
    );
  }
  return {
    preload: () => (live() ? load().then(live, () => false) : Promise.resolve(false)),
    open,
    openDraft,
    openKnowledgeDraft,
    close,
    destroy,
  };
}
