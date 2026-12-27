import type { KnowledgeDocument } from './api';
import type { AiAssistantOptions } from '../types/options';

/** Use a document returned by the same collection's listing. */
export type KnowledgeDraftDocument = Readonly<
  Pick<KnowledgeDocument, 'id' | 'version' | 'sourceName' | 'collection'>
>;

export function validKnowledgeCollection(value: string): boolean {
  return /^[a-zA-Z0-9_-]{1,64}$/.test(value);
}

export function validDraft(text: string, limit = 120000) {
  return typeof text === 'string' && !!text.trim() && !(limit > 0 && text.length > limit);
}

export function validKnowledgeDraft(
  text: string,
  source: KnowledgeDraftDocument,
  knowledge: AiAssistantOptions['knowledge'],
) {
  return (
    !!knowledge &&
    !!source &&
    validDraft(text, 512) &&
    source.collection === (knowledge.collection?.trim() || 'default') &&
    validKnowledgeCollection(source.collection) &&
    typeof source.sourceName === 'string' &&
    !!source.sourceName.trim() &&
    source.sourceName.length <= 240 &&
    typeof source.id === 'string' &&
    /^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$/.test(source.id) &&
    Number.isInteger(source.version) &&
    source.version >= 1 &&
    source.version <= 2147483647
  );
}
