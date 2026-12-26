package com.aiassistant.service.llm;

import com.aiassistant.audit.AuditEvent;
import com.aiassistant.audit.ProviderAttemptObservation;
import com.aiassistant.execution.ExecutionIdentity;
import com.aiassistant.model.ChatRequest;
import com.aiassistant.routing.ModelRouter;
import com.aiassistant.service.ApiKeyRotator;
import com.aiassistant.service.LlmRequestBuilder;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Blocking-side LLM call orchestrator (K28).
 *
 * <p>Extracted from {@code LlmService.callLlm(...)} so the attempt + fallback + key-rotation +
 * tool-calling loop integration + audit emission has a single owner that can be unit-tested in
 * isolation. The historical {@code callLlm} private method is now a 3-line forwarder.
 *
 * <p>Algorithm:
 *
 * <ol>
 *   <li>Build the OpenAI-compatible request body via {@link LlmRequestBuilder}; strip {@code
 *       "tools"} when the operation is not {@code "chat"}.
 *   <li>Pick an API key via {@link ApiKeyRotator#nextKey()}.
 *   <li>POST to {@link ChatCompletionClient#completeRaw}. On upstream failure, mark the key bad and
 *       ask {@link ModelRouter#nextFallback} for a fallback model; if one exists, retry.
 *   <li>On success, record token usage, run {@link ToolCallingLoop#execute} to handle any tool
 *       calls, filter PII via {@link ResponsePostProcessor#filterSync}, mark the key healthy, and
 *       return.
 * </ol>
 *
 * <p>Audit events are emitted via the injected {@link AuditEmitter} callback so this class does not
 * depend on tenant context plumbing.
 *
 * <p>State-free; thread-safe; reuse across requests.
 */
public final class BlockingLlmCallExecutor {

    private static final Logger log = LoggerFactory.getLogger(BlockingLlmCallExecutor.class);
    private static final int DEFAULT_MAX_ATTEMPTS = 3;

    private final LlmRequestBuilder requestBuilder;
    private final ApiKeyRotator keyRotator;
    private final ChatCompletionClient chatClient;
    private final ResponsePostProcessor responsePostProcessor;
    private final ToolCallingLoop toolCallingLoop;
    private final ModelRouter modelRouter;
    private final MeterRegistry meterRegistry;
    private final AuditEmitter auditEmitter;
    private final ProviderAttemptObserver attemptObserver;
    private final int maxAttempts;

    /** Side-channel audit emission so this class avoids tenant-context dependencies. */
    @FunctionalInterface
    public interface AuditEmitter {
        void emit(
                String operation,
                String modelId,
                int promptTokens,
                int completionTokens,
                long latencyMs,
                AuditEvent.Outcome outcome);
    }

    /** Receives the explicit top-level execution identity with each transport observation. */
    @FunctionalInterface
    public interface ProviderAttemptObserver {
        void observe(ExecutionIdentity identity, ProviderAttemptObservation observation);
    }

    public BlockingLlmCallExecutor(
            LlmRequestBuilder requestBuilder,
            ApiKeyRotator keyRotator,
            ChatCompletionClient chatClient,
            ResponsePostProcessor responsePostProcessor,
            ToolCallingLoop toolCallingLoop,
            ModelRouter modelRouter,
            MeterRegistry meterRegistry,
            AuditEmitter auditEmitter) {
        this(
                requestBuilder,
                keyRotator,
                chatClient,
                responsePostProcessor,
                toolCallingLoop,
                modelRouter,
                meterRegistry,
                auditEmitter,
                DEFAULT_MAX_ATTEMPTS,
                (ProviderAttemptObserver) null);
    }

    public BlockingLlmCallExecutor(
            LlmRequestBuilder requestBuilder,
            ApiKeyRotator keyRotator,
            ChatCompletionClient chatClient,
            ResponsePostProcessor responsePostProcessor,
            ToolCallingLoop toolCallingLoop,
            ModelRouter modelRouter,
            MeterRegistry meterRegistry,
            AuditEmitter auditEmitter,
            ProviderAttemptObserver attemptObserver) {
        this(
                requestBuilder,
                keyRotator,
                chatClient,
                responsePostProcessor,
                toolCallingLoop,
                modelRouter,
                meterRegistry,
                auditEmitter,
                DEFAULT_MAX_ATTEMPTS,
                attemptObserver);
    }

    public BlockingLlmCallExecutor(
            LlmRequestBuilder requestBuilder,
            ApiKeyRotator keyRotator,
            ChatCompletionClient chatClient,
            ResponsePostProcessor responsePostProcessor,
            ToolCallingLoop toolCallingLoop,
            ModelRouter modelRouter,
            MeterRegistry meterRegistry,
            AuditEmitter auditEmitter,
            int maxAttempts) {
        this(
                requestBuilder,
                keyRotator,
                chatClient,
                responsePostProcessor,
                toolCallingLoop,
                modelRouter,
                meterRegistry,
                auditEmitter,
                maxAttempts,
                (ProviderAttemptObserver) null);
    }

    /**
     * Construct an executor with optional per-provider-attempt observation. The observer is
     * deliberately independent from {@link AuditEvent}; it receives only sanitized transport
     * metadata and never controls the provider result.
     */
    public BlockingLlmCallExecutor(
            LlmRequestBuilder requestBuilder,
            ApiKeyRotator keyRotator,
            ChatCompletionClient chatClient,
            ResponsePostProcessor responsePostProcessor,
            ToolCallingLoop toolCallingLoop,
            ModelRouter modelRouter,
            MeterRegistry meterRegistry,
            AuditEmitter auditEmitter,
            int maxAttempts,
            ProviderAttemptObserver attemptObserver) {
        this.requestBuilder = requestBuilder;
        this.keyRotator = keyRotator;
        this.chatClient = chatClient;
        this.responsePostProcessor = responsePostProcessor;
        this.toolCallingLoop = toolCallingLoop;
        this.modelRouter = modelRouter;
        this.meterRegistry = meterRegistry;
        this.auditEmitter = auditEmitter;
        this.attemptObserver = attemptObserver;
        this.maxAttempts = Math.max(1, Math.min(maxAttempts, 8));
    }

    public int getMaxAttempts() {
        return maxAttempts;
    }

    /**
     * Execute one blocking LLM call with attempt + fallback + tool-calling.
     *
     * @return the final assistant content
     * @throws RuntimeException upstream LLM error after all fallbacks are exhausted
     */
    public String execute(
            String systemPrompt,
            String userMessage,
            List<ChatRequest.MessageItem> history,
            String operation,
            String modelId,
            String imageData) {
        return execute(
                systemPrompt,
                userMessage,
                history,
                operation,
                modelId,
                ChatRequest.resolveImageDataList(imageData, null));
    }

    public String execute(
            String systemPrompt,
            String userMessage,
            List<ChatRequest.MessageItem> history,
            String operation,
            String modelId,
            List<String> imageDataList) {
        return execute(
                systemPrompt,
                userMessage,
                history,
                operation,
                modelId,
                imageDataList,
                StreamRequestContext.currentIdentity().orElse(null));
    }

    public String execute(
            String systemPrompt,
            String userMessage,
            List<ChatRequest.MessageItem> history,
            String operation,
            String modelId,
            List<String> imageDataList,
            ExecutionIdentity identity) {
        var task = TaskDeadlineScope.capture();
        task.check();
        boolean knowledge = "knowledge_answer".equals(operation);
        Integer maxOutputTokens = knowledge ? KnowledgeModelPolicy.currentMaxOutputTokens() : null;
        boolean effectiveBudget =
                knowledge && KnowledgeModelPolicy.currentEffectiveMaxOutputTokens() != null;
        try (var ignored = knowledge ? null : KnowledgeModelAttemptScope.suspend();
                var ignoredBudget = KnowledgeModelPolicy.suspendOutputBudget();
                var attempts = knowledge ? KnowledgeModelAttemptScope.capture() : null) {
            return executeAdmitted(
                    systemPrompt,
                    userMessage,
                    history,
                    operation,
                    modelId,
                    imageDataList,
                    attempts,
                    task,
                    maxOutputTokens,
                    effectiveBudget,
                    identity);
        }
    }

    private String executeAdmitted(
            String systemPrompt,
            String userMessage,
            List<ChatRequest.MessageItem> history,
            String operation,
            String modelId,
            List<String> imageDataList,
            KnowledgeModelAttemptScope attempts,
            TaskDeadlineScope task,
            Integer maxOutputTokens,
            boolean effectiveBudget,
            ExecutionIdentity identity) {
        String clampedUser =
                task.callback(
                        () ->
                                Set.of("database_plan", "knowledge_answer").contains(operation)
                                        ? requestBuilder.requireCompleteStructuredInput(
                                                userMessage, systemPrompt)
                                        : requestBuilder.clampUserMessage(
                                                userMessage, history, systemPrompt));
        String currentModel = modelId;
        RuntimeException lastError = null;
        long startMs = System.currentTimeMillis();

        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            check(attempts, task);
            String attemptModel = currentModel;
            ObjectNode body =
                    callback(
                            attempts,
                            task,
                            () ->
                                    requestBuilder.assembleRequest(
                                            "chat".equals(operation),
                                            () -> check(attempts, task),
                                            StreamRequestContext.captureBindings(),
                                            () ->
                                                    requestBuilder.buildRequestBody(
                                                            systemPrompt,
                                                            clampedUser,
                                                            false,
                                                            history,
                                                            attemptModel,
                                                            imageDataList)));
            if (maxOutputTokens != null) {
                body.put(
                        "max_tokens",
                        effectiveBudget
                                ? maxOutputTokens
                                : KnowledgeModelPolicy.effectiveMaxOutputTokens(
                                        body.path("max_tokens").asInt(), maxOutputTokens));
            }
            check(attempts, task);
            String key = callback(attempts, task, keyRotator::nextKey);
            check(attempts, task);
            Timer.Sample sample = meterRegistry != null ? Timer.start(meterRegistry) : null;
            String rawResponse;
            try {
                rawResponse = callback(attempts, task, () -> completeRaw(body, key, identity));
            } catch (RuntimeException e) {
                task.checkFailure(e);
                if (attempts != null) {
                    attempts.checkFailure(e);
                }
                callback(
                        attempts,
                        task,
                        () -> {
                            keyRotator.markFailed(key);
                            return null;
                        });
                if (sample != null) sample.stop(completionTimer(operation, "error"));
                lastError = e;
                String fallback =
                        modelRouter != null
                                ? callback(
                                        attempts,
                                        task,
                                        () -> modelRouter.nextFallback(attemptModel))
                                : null;
                check(attempts, task);
                if (fallback != null) {
                    log.warn("Model {} failed, falling back to {}", currentModel, fallback);
                    currentModel = fallback;
                    continue;
                }
                emit(operation, currentModel, 0, 0, startMs, AuditEvent.Outcome.ERROR);
                throw e;
            }
            try {
                int[] tokenCounts =
                        callback(
                                attempts,
                                task,
                                () ->
                                        responsePostProcessor.extractAndRecord(
                                                rawResponse, attemptModel));
                String parsed =
                        callback(
                                attempts,
                                task,
                                () ->
                                        "chat".equals(operation)
                                                ? toolCallingLoop.execute(
                                                        body,
                                                        rawResponse,
                                                        key,
                                                        attemptObserver == null
                                                                ? null
                                                                : observation ->
                                                                        notifyAttemptObserver(
                                                                                identity,
                                                                                observation))
                                                : "knowledge_answer".equals(operation)
                                                        ? KnowledgeModelResponse.chatContent(
                                                                rawResponse)
                                                        : responsePostProcessor.parseContentFromRaw(
                                                                rawResponse));
                String result =
                        callback(attempts, task, () -> responsePostProcessor.filterSync(parsed));
                callback(
                        attempts,
                        task,
                        () -> {
                            keyRotator.markSuccess(key);
                            return null;
                        });
                if (sample != null) sample.stop(completionTimer(operation, "success"));
                emit(
                        operation,
                        currentModel,
                        tokenCounts[0],
                        tokenCounts[1],
                        startMs,
                        AuditEvent.Outcome.SUCCESS);
                task.check();
                return result;
            } catch (RuntimeException e) {
                task.checkFailure(e);
                if (attempts != null) {
                    attempts.checkFailure(e);
                }
                if (sample != null) sample.stop(completionTimer(operation, "error"));
                emit(operation, currentModel, 0, 0, startMs, AuditEvent.Outcome.ERROR);
                throw e;
            }
        }
        task.check();
        throw lastError != null ? lastError : new RuntimeException("All fallback models exhausted");
    }

    private String completeRaw(ObjectNode body, String key, ExecutionIdentity identity) {
        if (attemptObserver != null
                && chatClient instanceof ObservedChatCompletionClient observed) {
            return observed.completeRawObserved(
                    body, key, observation -> notifyAttemptObserver(identity, observation));
        }
        return chatClient.completeRaw(body, key);
    }

    private void notifyAttemptObserver(
            ExecutionIdentity identity, ProviderAttemptObservation observation) {
        try {
            attemptObserver.observe(identity, observation);
        } catch (RuntimeException | Error observerFailure) {
            log.debug("Provider attempt observer failed");
        }
    }

    private static void check(KnowledgeModelAttemptScope attempts, TaskDeadlineScope task) {
        task.check();
        if (attempts != null) {
            attempts.check();
        }
    }

    private static <T> T callback(
            KnowledgeModelAttemptScope attempts,
            TaskDeadlineScope task,
            java.util.function.Supplier<T> action) {
        return task.callback(() -> attempts == null ? action.get() : attempts.callback(action));
    }

    private Timer completionTimer(String operation, String outcome) {
        return Timer.builder("aiassistant.llm.completion")
                .description("LLM /chat/completions (non-stream) latency")
                .tag("operation", operation)
                .tag("outcome", outcome)
                .register(meterRegistry);
    }

    private void emit(
            String operation,
            String modelId,
            int promptTokens,
            int completionTokens,
            long startMs,
            AuditEvent.Outcome outcome) {
        if (auditEmitter == null) return;
        try {
            auditEmitter.emit(
                    operation,
                    modelId,
                    promptTokens,
                    completionTokens,
                    System.currentTimeMillis() - startMs,
                    outcome);
        } catch (Exception e) {
            log.debug("Audit emit threw: {}", e.getMessage());
        }
    }
}
