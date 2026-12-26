export { default, AiAssistant } from '../core-plugin';
export { useAiAssistant } from '../composables/useAiAssistant';
export { AiAssistantApiError, postChat, streamChat } from '../utils/api';
export type { AiAssistantOptions } from '../core-plugin';
export type {
  StreamOptions,
  ChatTurnOptions,
  ConversationOptions,
} from '../composables/useAiAssistant';
export type { HistoryPair } from '../composables/chatContext';
export type { ChatPayload, ChatResult, ChatRuntimeMeta } from '../utils/api';
export {
  fetchKnowledgeCapabilities,
  listKnowledgeDocuments,
  uploadKnowledgeDocument,
  deleteKnowledgeDocument,
  searchKnowledge,
  answerKnowledge,
  submitKnowledgeIngestion,
  listKnowledgeIngestions,
  getKnowledgeIngestion,
  cancelKnowledgeIngestion,
} from '../utils/api';
export type {
  KnowledgeCapabilities,
  KnowledgeDocument,
  KnowledgeSearchPayload,
  KnowledgeSearchResult,
  KnowledgeAnswerPayload,
  KnowledgeDocumentRef,
  KnowledgeAnswerResult,
  KnowledgeAnswerOptions,
  KnowledgeRequestOptions,
  KnowledgeUploadOptions,
  KnowledgeIngestionJob,
  KnowledgeIngestionOptions,
  KnowledgeEvidence,
  KnowledgePolicy,
} from '../utils/api';
