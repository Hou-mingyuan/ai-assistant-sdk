// Single-file consumers can inline the import as a plain object without module markers.
export const loadKnowledgeChat = () =>
  import('./KnowledgeChat.vue').then(({ default: component }) => component);
