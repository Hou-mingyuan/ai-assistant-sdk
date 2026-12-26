export { default, AiAssistant, AiAssistantPlugin } from './core-plugin';
export type { AiAssistantOptions } from './types/options';
/* Public API surface: focused on the floating orb chat widget,
 * Markdown/code rendering, file upload Q&A, session management,
 * host page context, and form auto-fill. */
export { useAiAssistant } from './composables/useAiAssistant';
export { useSessionSearch, highlightSearchInHtml } from './composables/useSessionSearch';
export { useAiMarkdownRenderer } from './composables/useAiMarkdownRenderer';
export type {
  StreamOptions,
  ChatTurnOptions,
  ConversationOptions,
} from './composables/useAiAssistant';
export type { HistoryPair } from './composables/chatContext';
export type {
  ChatPayload,
  ChatResult,
  ChatRuntimeMeta,
  ModelsListResult,
  UrlPreviewResult,
} from './utils/api';
export {
  AiAssistantApiError,
  postChat,
  streamChat,
  uploadFile,
  fetchUrlPreview,
  fetchModels,
} from './utils/api';
export { collectPageContextText, collectSmartPageContext } from './utils/pageContextDom';
export type { PageContextBlock, PageContextOptions } from './utils/pageContextDom';
export { wsStreamChat } from './utils/wsChat';
export { useStreamWithFallback } from './composables/useStreamWithFallback';
export { useMultiSession } from './composables/useMultiSession';
export type { SessionEntry } from './composables/useMultiSession';
export { useMessageVirtualScroll } from './composables/useMessageVirtualScroll';
export type {
  UseMessageVirtualScrollOptions,
  VirtualWindow,
} from './composables/useMessageVirtualScroll';
export { useCommandPalette } from './composables/useCommandPalette';
export type { UseCommandPaletteOptions } from './composables/useCommandPalette';
export type { CommandItem } from './types/command-palette';
export { usePromptHistory } from './composables/usePromptHistory';
export type {
  UsePromptHistoryOptions,
  UsePromptHistoryReturn,
} from './composables/usePromptHistory';
export {
  useCrossSessionSearch,
  buildSnippet,
  escapeHtml,
} from './composables/useCrossSessionSearch';
export type {
  CrossSessionMatch,
  CrossSessionSearchSessionView,
  CrossSessionSearchMessageView,
  UseCrossSessionSearchOptions,
  UseCrossSessionSearchReturn,
} from './composables/useCrossSessionSearch';
/** @deprecated Import form-fill helpers from `@ai-assistant/vue/form-fill` in v2-ready code. */
export { useFormAutoFill } from './composables/useFormAutoFill';
export type {
  FormAutoFillOptions,
  TableModeOptions,
  TableModeInfo,
  UseFormAutoFillReturn,
  UseFormAutoFillDeps,
} from './composables/useFormAutoFill';
export {
  parseFormData,
  parseFormDataAsTable,
  splitInlineSegments,
  unquote,
} from './utils/formAutoFill/parser';
export type {
  ParsedPair,
  ParseFormDataOptions,
  ParsedTable,
  ParseFormDataAsTableOptions,
} from './utils/formAutoFill/parser';
export { scanFormFields, scanFormRows } from './utils/formAutoFill/scanner';
export type {
  FormField,
  FormFieldOption,
  FormFieldType,
  ScanFormFieldsOptions,
  FormRow,
  ScanFormRowsOptions,
} from './utils/formAutoFill/scanner';
export {
  matchFields,
  normalize as normalizeFieldLabel,
  levenshteinDistance,
  levenshteinSimilarity,
  longestCommonSubstring,
} from './utils/formAutoFill/matcher';
export type { MatchResult, MatchStrategy, MatcherOptions } from './utils/formAutoFill/matcher';
export {
  fillField,
  undoFills,
  highlightFilledField,
  clearFillHighlights,
} from './utils/formAutoFill/filler';
export { useEdgeDockStyle, EDGE_DOCK_STYLES } from './composables/useEdgeDockStyle';
export type { EdgeDockStyle, EdgeDockStyleOption } from './composables/useEdgeDockStyle';
export {
  useConnectionConfig,
  CONNECTION_CONFIG_KEY,
  DIRECT_MODEL_PRESETS,
  createDefaultConnectionConfig,
  createProviderFromPreset,
  createCustomProvider,
} from './composables/useConnectionConfig';
export type {
  ConnectionConfig,
  ConnectionMode,
  DirectModelPreset,
  DirectProviderConfig,
  ProviderProtocol,
} from './composables/useConnectionConfig';
export type { FillRecord } from './utils/formAutoFill/filler';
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
} from './utils/api';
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
} from './utils/api';
