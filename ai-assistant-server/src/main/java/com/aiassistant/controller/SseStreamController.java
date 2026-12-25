package com.aiassistant.controller;

import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.database.DatabasePermissionException;
import com.aiassistant.model.ChatInputLimits;
import com.aiassistant.model.ChatRequest;
import com.aiassistant.security.ConversationOwner;
import com.aiassistant.service.LlmService;
import com.aiassistant.stats.UsageStats;
import jakarta.validation.Valid;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

/**
 * Standardized {@code /sse} streaming endpoint with proper event types.
 *
 * <pre>
 * Event types:
 *   event: message   — content delta chunk
 *   event: done      — stream complete (data: [DONE])
 *   event: error     — error occurred (data: error description)
 * </pre>
 */
@RestController
@RequestMapping("${ai-assistant.context-path:/ai-assistant}")
public class SseStreamController {

    private static final Logger log = LoggerFactory.getLogger(SseStreamController.class);

    private final LlmService llmService;
    private final UsageStats usageStats;
    private final AiAssistantProperties properties;
    private final com.aiassistant.service.llm.UpstreamConfigResolver upstreamConfigResolver;
    private final AtomicLong eventCounter = new AtomicLong();

    public SseStreamController(
            LlmService llmService, UsageStats usageStats, AiAssistantProperties properties) {
        this(
                llmService,
                usageStats,
                properties,
                new com.aiassistant.service.llm.UpstreamConfigResolver(properties));
    }

    public SseStreamController(
            LlmService llmService,
            UsageStats usageStats,
            AiAssistantProperties properties,
            com.aiassistant.service.llm.UpstreamConfigResolver upstreamConfigResolver) {
        this.llmService = llmService;
        this.usageStats = usageStats;
        this.properties = properties;
        this.upstreamConfigResolver =
                upstreamConfigResolver != null
                        ? upstreamConfigResolver
                        : new com.aiassistant.service.llm.UpstreamConfigResolver(properties);
    }

    public ResponseEntity<Flux<ServerSentEvent<String>>> sse(ChatRequest request) {
        return sse(request, null);
    }

    @PostMapping(value = "/sse", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @io.swagger.v3.oas.annotations.responses.ApiResponse(
            responseCode = "200",
            description =
                    "Typed SSE stream. A denied database query yields an error event with [DATABASE_PERMISSION_ERROR].",
            content =
                    @io.swagger.v3.oas.annotations.media.Content(
                            mediaType = "text/event-stream",
                            schema = @io.swagger.v3.oas.annotations.media.Schema(type = "string")))
    public ResponseEntity<Flux<ServerSentEvent<String>>> sse(
            @Valid @RequestBody ChatRequest request,
            jakarta.servlet.http.HttpServletRequest httpRequest) {
        String tooLarge =
                ChatInputLimits.validateTotalChars(request, properties.getChatMaxTotalChars());
        if (tooLarge != null) {
            Flux<ServerSentEvent<String>> errFlux =
                    Flux.just(
                            ServerSentEvent.<String>builder()
                                    .event("error")
                                    .data(tooLarge)
                                    .build());
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(errFlux);
        }

        String action = request.getAction() == null ? "chat" : request.getAction();
        Flux<String> rawFlux;
        try {
            com.aiassistant.service.llm.UpstreamTarget upstream =
                    upstreamConfigResolver.resolveOptional(httpRequest, request.getModel());
            if (upstream != null) {
                rawFlux =
                        switch (action) {
                            case "translate" ->
                                    llmService.translateStreamWithUpstream(
                                            request.getText(),
                                            request.getTargetLang() != null
                                                    ? request.getTargetLang()
                                                    : "zh",
                                            upstream);
                            case "summarize" ->
                                    llmService.summarizeStreamWithUpstream(
                                            request.getText(), upstream);
                            default ->
                                    llmService.chatStreamWithUpstream(
                                            request.getText(),
                                            request.getHistory(),
                                            request.getSystemPrompt(),
                                            upstream,
                                            request.resolveImageDataList(),
                                            null, // No host memory on a client relay.
                                            request.getPageContext());
                        };
            } else {
                rawFlux =
                        switch (action) {
                            case "translate" ->
                                    llmService.translateStream(
                                            request.getText(),
                                            request.getTargetLang() != null
                                                    ? request.getTargetLang()
                                                    : "zh",
                                            request.getModel());
                            case "summarize" ->
                                    llmService.summarizeStream(
                                            request.getText(), request.getModel());
                            default ->
                                    llmService.chatStream(
                                            request.getText(),
                                            request.getHistory(),
                                            request.getSystemPrompt(),
                                            request.getModel(),
                                            request.resolveImageDataList(),
                                            ConversationOwner.optionalMemoryKey(
                                                    httpRequest, request.getSessionId()),
                                            request.getPageContext());
                        };
            }
        } catch (com.aiassistant.service.llm.UpstreamConfigResolver.InvalidUpstreamException e) {
            usageStats.recordError();
            return ResponseEntity.status(e.getStatusCode())
                    .body(
                            Flux.just(
                                    ServerSentEvent.<String>builder()
                                            .event("error")
                                            .data(e.getMessage())
                                            .build()));
        } catch (IllegalArgumentException e) {
            usageStats.recordError();
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(
                            Flux.just(
                                    ServerSentEvent.<String>builder()
                                            .event("error")
                                            .data(e.getMessage())
                                            .build()));
        }
        usageStats.recordCall("sse_" + action);

        Flux<ServerSentEvent<String>> sseFlux =
                rawFlux.onBackpressureBuffer(
                                256,
                                dropped ->
                                        log.warn("SSE backpressure: dropped chunk for slow client"))
                        .timeout(Duration.ofMinutes(5))
                        .map(
                                chunk ->
                                        ServerSentEvent.<String>builder()
                                                .id(String.valueOf(eventCounter.incrementAndGet()))
                                                .event("message")
                                                // 按 SSE 规范补一个分隔空格，保留 token 自带前导空格
                                                .data(SseFormatter.specData(chunk))
                                                .build())
                        .concatWith(
                                Flux.just(
                                        ServerSentEvent.<String>builder()
                                                .event("done")
                                                .data("[DONE]")
                                                .build()))
                        .onErrorResume(
                                e -> {
                                    usageStats.recordError();
                                    if (e instanceof DatabasePermissionException denied)
                                        return Flux.just(
                                                ServerSentEvent.<String>builder()
                                                        .event("error")
                                                        .data(denied.frame())
                                                        .build());
                                    log.warn("SSE stream failed", e);
                                    return Flux.just(
                                            ServerSentEvent.<String>builder()
                                                    .event("error")
                                                    .data(
                                                            "AI service encountered an error. Please try again.")
                                                    .build());
                                });

        return ResponseEntity.ok()
                .header("X-Accel-Buffering", "no")
                .header("Cache-Control", "no-cache")
                .body(sseFlux);
    }
}
