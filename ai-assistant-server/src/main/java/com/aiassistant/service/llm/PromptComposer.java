package com.aiassistant.service.llm;

import com.aiassistant.memory.ConversationMemory;
import com.aiassistant.service.LlmRequestBuilder;
import com.aiassistant.spi.ConversationMemoryProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Builds the system prompt for chat calls, layering optional conversation memory and page context.
 */
public class PromptComposer {

    private static final Logger log = LoggerFactory.getLogger(PromptComposer.class);

    private final LlmRequestBuilder requestBuilder;
    private final ConversationMemoryProvider memoryProvider;

    public PromptComposer(
            LlmRequestBuilder requestBuilder, ConversationMemoryProvider memoryProvider) {
        this.requestBuilder = requestBuilder;
        this.memoryProvider = memoryProvider;
    }

    public String composeChatSystemPrompt(
            String requestSystemPrompt, String sessionId, String userMessage) {
        return composeChatSystemPrompt(requestSystemPrompt, sessionId, userMessage, null);
    }

    public String composeChatSystemPrompt(
            String requestSystemPrompt, String sessionId, String userMessage, String pageContext) {
        return composeWithMemory(requestSystemPrompt, openMemory(sessionId), pageContext);
    }

    /** Use the same memory handle for reading and completion, even after a stream thread switch. */
    public String composeWithMemory(
            String requestSystemPrompt, ConversationMemory memory, String pageContext) {
        String prompt = requestBuilder.resolveSystemPrompt(requestSystemPrompt);
        prompt = appendMemory(prompt, memory);
        prompt = enrichWithPageContext(prompt, pageContext);
        return prompt;
    }

    public String enrichWithPageContext(String systemPrompt, String pageContext) {
        if (pageContext == null || pageContext.isBlank()) {
            return systemPrompt;
        }
        return systemPrompt + "\n\n" + pageContext;
    }

    public String enrichWithMemory(String systemPrompt, String sessionId) {
        return appendMemory(systemPrompt, openMemory(sessionId));
    }

    public ConversationMemory openMemory(String sessionId) {
        if (memoryProvider == null || sessionId == null || sessionId.isBlank()) {
            return null;
        }
        try {
            return memoryProvider.getMemory(sessionId);
        } catch (Exception e) {
            log.debug("Memory unavailable: {}", e.getClass().getSimpleName());
            return null;
        }
    }

    private String appendMemory(String systemPrompt, ConversationMemory memory) {
        if (memory == null) return systemPrompt;
        try {
            String memoryPrompt = memory.buildMemoryPrompt();
            if (memoryPrompt != null && !memoryPrompt.isBlank()) {
                return systemPrompt + "\n\n" + memoryPrompt;
            }
        } catch (Exception e) {
            log.debug("Memory enrichment skipped: {}", e.getClass().getSimpleName());
        }
        return systemPrompt;
    }
}
