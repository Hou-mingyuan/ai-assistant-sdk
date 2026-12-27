package com.aiassistant.service.llm;

import com.aiassistant.audit.ProviderAttemptObservation;
import com.aiassistant.tool.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Blocking-side tool-calling loop, extracted from the historical 39 KB {@code LlmService} so the
 * algorithm can be unit-tested in isolation and replaced without touching the main service.
 *
 * <p>Given an initial assistant response containing {@code "finish_reason": "tool_calls"}, this
 * class executes each tool, appends the result back into the conversation, and re-invokes the
 * non-streaming chat completion until either:
 *
 * <ul>
 *   <li>the assistant returns a non-tool finish_reason (success — return its content);
 *   <li>{@link #getMaxRounds()} is hit (return the last assistant content);
 *   <li>the response is malformed (return a friendly error string).
 * </ul>
 *
 * <p>State-free; thread-safe; can be reused across requests. Each {@code execute} call mutates the
 * supplied {@code body} (appends messages), so callers should not share the same body across
 * threads.
 */
public final class ToolCallingLoop {

    private static final Logger log = LoggerFactory.getLogger(ToolCallingLoop.class);

    // Tool failures can include private business records or credentials. The outcome of
    // a failed write may be unknown, so do not suggest retrying the call.
    static final String TOOL_FAILURE =
            "Error: Tool execution failed. Do not assume success or repeat the action.";

    private final ToolRegistry toolRegistry;
    private final ChatCompletionClient chatClient;
    private final ResponsePostProcessor responsePostProcessor;
    private final ObjectMapper objectMapper;
    private final int maxRounds;

    public ToolCallingLoop(
            ToolRegistry toolRegistry,
            ChatCompletionClient chatClient,
            ResponsePostProcessor responsePostProcessor,
            ObjectMapper objectMapper,
            int maxRounds) {
        this.toolRegistry = toolRegistry;
        this.chatClient = chatClient;
        this.responsePostProcessor = responsePostProcessor;
        this.objectMapper = objectMapper;
        this.maxRounds = Math.max(1, Math.min(maxRounds, 16));
    }

    public int getMaxRounds() {
        return maxRounds;
    }

    /**
     * Run the tool-calling loop. If {@code toolRegistry} is null/empty the loop is a no-op and the
     * already-parsed content is returned.
     *
     * @param body the OpenAI-compatible request body (the {@code messages} array will be appended
     *     to in-place across rounds)
     * @param rawResponse the raw JSON response from the first non-streaming call
     * @param apiKey bearer token to forward to subsequent calls
     * @return final assistant content
     */
    public String execute(ObjectNode body, String rawResponse, String apiKey) {
        return execute(body, rawResponse, apiKey, null);
    }

    /**
     * Run the loop with an optional observer for the follow-up provider HTTP calls. The initial
     * response belongs to the caller; executing a tool does not create a provider observation. The
     * callback belongs only to this execution and is never retained on the shared loop.
     */
    public String execute(
            ObjectNode body,
            String rawResponse,
            String apiKey,
            Consumer<ProviderAttemptObservation> attemptObserver) {
        var task = TaskDeadlineScope.capture();
        task.check();
        var context = task.controlled() ? StreamRequestContext.capture() : null;
        boolean nativeChat = OpenAiCompatibleChatClient.usesNativeChat(chatClient);
        if (toolRegistry == null || task.callback(toolRegistry::isEmpty)) {
            if (nativeChat) return finalAnswer(rawResponse);
            return parseContent(task, rawResponse);
        }
        String modelId = body.path("model").asText("");
        for (int round = 0; round < maxRounds; round++) {
            task.check();
            JsonNode root;
            try {
                root =
                        nativeChat
                                ? OpenAiCompatibleChatClient.readChatResponse(rawResponse, true)
                                : objectMapper.readTree(rawResponse);
            } catch (Exception e) {
                task.checkFailure(e);
                if (nativeChat && e instanceof IllegalStateException failure) throw failure;
                log.warn("Failed to parse LLM response in tool loop (round {})", round);
                return "AI service returned an unparseable response.";
            }
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                return parseContent(task, rawResponse);
            }

            JsonNode firstChoice = choices.get(0);
            JsonNode msg = firstChoice.path("message");
            String finishReason = firstChoice.path("finish_reason").asText("");
            JsonNode toolCalls = msg.path("tool_calls");

            if (!"tool_calls".equals(finishReason) || !toolCalls.isArray() || toolCalls.isEmpty()) {
                task.check();
                return msg.path("content").asText("");
            }

            JsonNode messagesNode = body.get("messages");
            if (messagesNode == null || !messagesNode.isArray()) {
                throw new RuntimeException("Malformed request body: 'messages' is not an array");
            }
            ArrayNode messages = (ArrayNode) messagesNode;
            ObjectNode assistantMsg = messages.addObject();
            assistantMsg.put("role", "assistant");
            if (msg.has("content") && !msg.get("content").isNull()) {
                assistantMsg.put("content", msg.get("content").asText(""));
            } else {
                assistantMsg.putNull("content");
            }
            assistantMsg.set("tool_calls", toolCalls);

            for (JsonNode tc : toolCalls) {
                task.check();
                String callId = tc.path("id").asText();
                String fnName = tc.path("function").path("name").asText();
                String argsStr = tc.path("function").path("arguments").asText("{}");
                String toolResult;
                try {
                    JsonNode args = objectMapper.readTree(argsStr);
                    toolResult = host(task, context, () -> toolRegistry.execute(fnName, args));
                } catch (Exception e) {
                    task.checkFailure(e);
                    toolResult = TOOL_FAILURE;
                    log.warn("Tool execution failed in round {}", round);
                }
                task.check();
                ObjectNode toolMsg = messages.addObject();
                toolMsg.put("role", "tool");
                toolMsg.put("tool_call_id", callId);
                toolMsg.put("content", toolResult);
            }

            rawResponse =
                    task.callback(
                            () -> {
                                try (var ignored = context == null ? null : context.attach()) {
                                    return completeRaw(body, apiKey, attemptObserver);
                                }
                            });
            String completedResponse = rawResponse;
            task.callback(() -> responsePostProcessor.extractAndRecord(completedResponse, modelId));
        }
        return nativeChat ? finalAnswer(rawResponse) : parseContent(task, rawResponse);
    }

    private static String finalAnswer(String raw) {
        return OpenAiCompatibleChatClient.readChatResponse(raw, false)
                .path("choices")
                .path(0)
                .path("message")
                .path("content")
                .textValue();
    }

    private String completeRaw(
            ObjectNode body, String apiKey, Consumer<ProviderAttemptObservation> attemptObserver) {
        if (attemptObserver != null
                && chatClient instanceof ObservedChatCompletionClient observed) {
            return observed.completeRawObserved(
                    body, apiKey, observation -> safelyObserve(attemptObserver, observation));
        }
        return chatClient.completeRaw(body, apiKey);
    }

    private void safelyObserve(
            Consumer<ProviderAttemptObservation> observer, ProviderAttemptObservation observation) {
        try {
            observer.accept(observation);
        } catch (RuntimeException | Error observerFailure) {
            log.debug("Provider attempt observer failed");
        }
    }

    private String parseContent(TaskDeadlineScope task, String rawResponse) {
        return task.callback(() -> responsePostProcessor.parseContentFromRaw(rawResponse));
    }

    private static <T> T host(
            TaskDeadlineScope task,
            StreamRequestContext context,
            java.util.concurrent.Callable<T> callback)
            throws Exception {
        task.check();
        try (var taskBinding = task.install();
                var requestBinding = context == null ? null : context.attach()) {
            try {
                T value = callback.call();
                task.check();
                return value;
            } catch (Exception failure) {
                task.checkFailure(failure);
                throw failure;
            }
        }
    }
}
