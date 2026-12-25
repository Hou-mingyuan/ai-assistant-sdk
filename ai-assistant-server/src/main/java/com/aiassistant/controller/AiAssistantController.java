package com.aiassistant.controller;

import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.database.DatabasePermissionException;
import com.aiassistant.database.DatabaseQuestions;
import com.aiassistant.model.ChatInputLimits;
import com.aiassistant.model.ChatRequest;
import com.aiassistant.model.ChatResponse;
import com.aiassistant.model.ModelCapabilityRegistry;
import com.aiassistant.model.ModelsListResponse;
import com.aiassistant.model.UrlPreviewResponse;
import com.aiassistant.security.ConversationOwner;
import com.aiassistant.service.LlmService;
import com.aiassistant.service.SearchSource;
import com.aiassistant.service.UrlFetchService;
import com.aiassistant.service.WebSearchResult;
import com.aiassistant.stats.UsageStats;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

@RestController
@RequestMapping("${ai-assistant.context-path:/ai-assistant}")
@io.swagger.v3.oas.annotations.tags.Tag(
        name = "AI Assistant",
        description = "Chat, translate, summarize via LLM")
public class AiAssistantController {

    private static final Logger log = LoggerFactory.getLogger(AiAssistantController.class);
    private static final int MAX_WEB_SEARCH_SOURCE_URL_HEADERS = 3;
    private static final ObjectMapper HEADER_JSON = new ObjectMapper();
    private static final String VISION_PROBE_IMAGE =
            "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/p9sAAAAASUVORK5CYII=";

    private final LlmService llmService;
    private final UsageStats usageStats;
    private final UrlFetchService urlFetchService;
    private final AiAssistantProperties assistantProperties;
    private final ModelCapabilityRegistry modelCapabilityRegistry;
    private final com.aiassistant.service.llm.UpstreamConfigResolver upstreamConfigResolver;

    public AiAssistantController(
            LlmService llmService,
            UsageStats usageStats,
            UrlFetchService urlFetchService,
            AiAssistantProperties assistantProperties,
            ModelCapabilityRegistry modelCapabilityRegistry) {
        this(
                llmService,
                usageStats,
                urlFetchService,
                assistantProperties,
                modelCapabilityRegistry,
                new com.aiassistant.service.llm.UpstreamConfigResolver(assistantProperties));
    }

    public AiAssistantController(
            LlmService llmService,
            UsageStats usageStats,
            UrlFetchService urlFetchService,
            AiAssistantProperties assistantProperties,
            ModelCapabilityRegistry modelCapabilityRegistry,
            com.aiassistant.service.llm.UpstreamConfigResolver upstreamConfigResolver) {
        this.llmService = llmService;
        this.usageStats = usageStats;
        this.urlFetchService = urlFetchService;
        this.assistantProperties = assistantProperties;
        this.modelCapabilityRegistry = modelCapabilityRegistry;
        this.upstreamConfigResolver =
                upstreamConfigResolver != null
                        ? upstreamConfigResolver
                        : new com.aiassistant.service.llm.UpstreamConfigResolver(
                                assistantProperties);
    }

    @io.swagger.v3.oas.annotations.Operation(
            summary = "Synchronous chat / translate / summarize",
            description =
                    "Performs a single-turn LLM call. The `action` field selects the mode: "
                            + "`chat` (default), `translate`, or `summarize`.")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
        @io.swagger.v3.oas.annotations.responses.ApiResponse(
                responseCode = "200",
                description = "LLM response"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(
                responseCode = "400",
                description = "Input too large or invalid"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(
                responseCode = "429",
                description = "Token quota exceeded"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(
                responseCode = "503",
                description = "LLM service unavailable")
    })
    public ResponseEntity<ChatResponse> chat(ChatRequest request) {
        return chat(request, null);
    }

    @PostMapping("/chat")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(
            responseCode = "200",
            description = "LLM response",
            content =
                    @io.swagger.v3.oas.annotations.media.Content(
                            mediaType = "application/json",
                            schema =
                                    @io.swagger.v3.oas.annotations.media.Schema(
                                            implementation = ChatResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(
            responseCode = "403",
            description = "Database query is not authorized",
            content =
                    @io.swagger.v3.oas.annotations.media.Content(
                            mediaType = "application/json",
                            schema =
                                    @io.swagger.v3.oas.annotations.media.Schema(
                                            implementation = ChatResponse.class)))
    public ResponseEntity<ChatResponse> chat(
            @Valid @RequestBody ChatRequest request,
            jakarta.servlet.http.HttpServletRequest httpRequest) {
        com.aiassistant.service.llm.UpstreamTarget upstream = null;
        try {
            String tooLarge =
                    ChatInputLimits.validateTotalChars(
                            request, assistantProperties.getChatMaxTotalChars());
            if (tooLarge != null) {
                return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                        .body(ChatResponse.fail("INPUT_TOO_LARGE", tooLarge));
            }
            upstream = upstreamConfigResolver.resolveOptional(httpRequest, request.getModel());
            String action = request.getAction() == null ? "chat" : request.getAction();
            EffectivePageContext pageContext = effectivePageContext(request, action);
            ChatResponse.RuntimeMeta meta =
                    runtimeMeta(request, action, pageContext.webSearch(), upstream);
            String result;
            if (upstream != null) {
                result =
                        switch (action) {
                            case "translate" ->
                                    llmService.translateWithUpstream(
                                            request.getText(),
                                            request.getTargetLang() != null
                                                    ? request.getTargetLang()
                                                    : "zh",
                                            upstream);
                            case "summarize" ->
                                    llmService.summarizeWithUpstream(request.getText(), upstream);
                            default ->
                                    llmService.chatWithUpstream(
                                            request.getText(),
                                            request.getHistory(),
                                            request.getSystemPrompt(),
                                            upstream,
                                            request.resolveImageDataList(),
                                            null, // No host memory on a client relay.
                                            pageContext.value());
                        };
            } else {
                result =
                        switch (action) {
                            case "translate" ->
                                    llmService.translate(
                                            request.getText(),
                                            request.getTargetLang() != null
                                                    ? request.getTargetLang()
                                                    : "zh",
                                            request.getModel());
                            case "summarize" ->
                                    llmService.summarize(request.getText(), request.getModel());
                            default ->
                                    llmService.chat(
                                            request.getText(),
                                            request.getHistory(),
                                            request.getSystemPrompt(),
                                            request.getModel(),
                                            request.resolveImageDataList(),
                                            ConversationOwner.optionalMemoryKey(
                                                    httpRequest, request.getSessionId()),
                                            pageContext.value());
                        };
            }
            usageStats.recordCall(action);
            return ResponseEntity.ok(ChatResponse.ok(result, meta));
        } catch (com.aiassistant.service.llm.UpstreamConfigResolver.InvalidUpstreamException e) {
            usageStats.recordError();
            return ResponseEntity.status(e.getStatusCode())
                    .body(ChatResponse.fail(e.getErrorCode(), e.getMessage()));
        } catch (DatabasePermissionException e) {
            usageStats.recordError();
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ChatResponse.fail(DatabasePermissionException.CODE, e.getMessage()));
        } catch (LlmService.QuotaExceededException e) {
            usageStats.recordError();
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(ChatResponse.fail("QUOTA_EXCEEDED", e.getMessage()));
        } catch (IllegalArgumentException e) {
            usageStats.recordError();
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(ChatResponse.fail("INVALID_REQUEST", e.getMessage()));
        } catch (IllegalStateException e) {
            usageStats.recordError();
            log.warn("POST /chat failed", e);
            String msg =
                    upstream != null && e.getMessage() != null && !e.getMessage().isBlank()
                            ? e.getMessage()
                            : "AI service error. Check server logs for details.";
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(ChatResponse.fail("LLM_UNAVAILABLE", msg));
        } catch (Exception e) {
            usageStats.recordError();
            log.warn("POST /chat failed", e);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(
                            ChatResponse.fail(
                                    "LLM_UNAVAILABLE",
                                    "AI service error. Check server logs for details."));
        }
    }

    @io.swagger.v3.oas.annotations.Operation(
            summary = "Streaming chat / translate / summarize (SSE)",
            description =
                    "`/stream` is the compatibility streaming endpoint used by the official UI "
                            + "and Java client. It returns unnamed SSE data frames where each "
                            + "`data: ` value is a partial LLM token, emitted spec-compliantly "
                            + "with a single separator space after the colon so native "
                            + "EventSource / standard SSE clients keep token leading spaces. "
                            + "Use `/sse` when consumers need typed "
                            + "`message` / `done` / `error` events.")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
        @io.swagger.v3.oas.annotations.responses.ApiResponse(
                responseCode = "200",
                description = "SSE stream of LLM tokens"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(
                responseCode = "400",
                description = "Input too large or invalid")
    })
    public ResponseEntity<Flux<String>> stream(ChatRequest request) {
        return stream(request, null);
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @io.swagger.v3.oas.annotations.responses.ApiResponse(
            responseCode = "200",
            description =
                    "Compatibility SSE stream. A denied database query yields a [DATABASE_PERMISSION_ERROR] frame.",
            content =
                    @io.swagger.v3.oas.annotations.media.Content(
                            mediaType = "text/event-stream",
                            schema = @io.swagger.v3.oas.annotations.media.Schema(type = "string")))
    public ResponseEntity<Flux<String>> stream(
            @Valid @RequestBody ChatRequest request,
            jakarta.servlet.http.HttpServletRequest httpRequest) {
        String tooLarge =
                ChatInputLimits.validateTotalChars(
                        request, assistantProperties.getChatMaxTotalChars());
        if (tooLarge != null) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(Flux.just("[VALIDATION_ERROR] " + tooLarge).map(SseFormatter::specData));
        }
        com.aiassistant.service.llm.UpstreamTarget upstream;
        try {
            upstream = upstreamConfigResolver.resolveOptional(httpRequest, request.getModel());
        } catch (com.aiassistant.service.llm.UpstreamConfigResolver.InvalidUpstreamException e) {
            usageStats.recordError();
            return ResponseEntity.status(e.getStatusCode())
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(
                            Flux.just("[" + e.getErrorCode() + "] " + e.getMessage())
                                    .map(SseFormatter::specData));
        }
        String action = request.getAction() == null ? "chat" : request.getAction();
        long dispatchEpochMs = System.currentTimeMillis();
        EffectivePageContext pageContext = effectivePageContext(request, action);
        ChatResponse.RuntimeMeta meta =
                runtimeMeta(request, action, pageContext.webSearch(), upstream);
        Flux<String> flux;
        try {
            if (upstream != null) {
                flux =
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
                                            pageContext.value());
                        };
            } else {
                flux =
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
                                            pageContext.value());
                        };
            }
        } catch (IllegalArgumentException e) {
            usageStats.recordError();
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(
                            Flux.just("[VALIDATION_ERROR] " + e.getMessage())
                                    .map(SseFormatter::specData));
        }
        usageStats.recordCall("stream_" + action);
        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .headers(runtimeHeaders(meta, action, dispatchEpochMs))
                .body(fluxWithFriendlyErrors(flux).map(SseFormatter::specData));
    }

    private ChatResponse.RuntimeMeta runtimeMeta(
            ChatRequest request,
            String action,
            WebSearchResult webSearch,
            com.aiassistant.service.llm.UpstreamTarget upstream) {
        if (upstream != null) {
            ChatResponse.RuntimeMeta meta = runtimeMeta(request, action, webSearch);
            meta.setProvider(upstream.protocol());
            meta.setEffectiveModel(upstream.model());
            meta.setRequestedModel(upstream.model());
            meta.setFallback(false);
            return meta;
        }
        return runtimeMeta(request, action, webSearch);
    }

    private ChatResponse.RuntimeMeta runtimeMeta(
            ChatRequest request, String action, WebSearchResult webSearch) {
        ChatResponse.RuntimeMeta meta = new ChatResponse.RuntimeMeta();
        meta.setProvider(assistantProperties.getProvider());
        String requestedModel =
                request.getModel() != null && !request.getModel().isBlank()
                        ? request.getModel().trim()
                        : null;
        meta.setRequestedModel(requestedModel);
        String effectiveModel = assistantProperties.resolveEffectiveModel(requestedModel);
        meta.setEffectiveModel(effectiveModel);
        meta.setFallback(
                requestedModel != null
                        && effectiveModel != null
                        && !requestedModel.equals(effectiveModel));
        List<String> imageDataList =
                "chat".equals(action) ? request.resolveImageDataList() : java.util.List.of();
        meta.setVisionInputCount(imageDataList.size());
        if (!imageDataList.isEmpty()) {
            meta.setVisionRoute(
                    "minimax".equalsIgnoreCase(assistantProperties.getProvider())
                            ? "minimax-vlm"
                            : "openai-compatible-vision");
        }
        if (webSearch != null && webSearch.hasAttempt()) {
            meta.setWebSearchEnabled(true);
            meta.setWebSearchProvider(webSearch.provider());
            meta.setWebSearchFallback(webSearch.fallback());
            meta.setWebSearchResultCount(webSearch.resultCount());
            meta.setWebSearchSourceUrls(webSearch.sourceUrls());
            meta.setWebSearchSourcePreviews(webSearch.sources());
            meta.setWebSearchFailureReason(webSearch.failureReason());
            meta.setWebSearchDurationMs(webSearch.durationMs());
            meta.setWebSearchStableDurationMs(webSearch.stableProviderDurationMs());
            meta.setWebSearchFallbackDurationMs(webSearch.fallbackDurationMs());
        }
        return meta;
    }

    private EffectivePageContext effectivePageContext(ChatRequest request, String action) {
        String pageContext = request.getPageContext();
        if ("chat".equals(action) && DatabaseQuestions.matches(request.getText()))
            return new EffectivePageContext(null, null);
        if (!"chat".equals(action) || !request.isWebSearch()) {
            return new EffectivePageContext(pageContext, null);
        }
        WebSearchResult search = urlFetchService.searchWeb(request.getText());
        if (search == null || !search.hasAttempt()) {
            return new EffectivePageContext(pageContext, null);
        }
        if (!search.hasResults()) {
            return new EffectivePageContext(pageContext, search);
        }
        String value =
                java.util.stream.Stream.of(pageContext, search.markdown())
                        .filter(s -> s != null && !s.isBlank())
                        .collect(java.util.stream.Collectors.joining("\n\n"));
        return new EffectivePageContext(value, search);
    }

    private record EffectivePageContext(String value, WebSearchResult webSearch) {}

    private HttpHeaders runtimeHeaders(
            ChatResponse.RuntimeMeta meta, String action, long dispatchEpochMs) {
        HttpHeaders headers = new HttpHeaders();
        addHeader(headers, "X-AI-Request-Action", action);
        headers.add("X-AI-Server-Dispatch-Epoch-Ms", String.valueOf(dispatchEpochMs));
        addHeader(headers, "X-AI-Requested-Model", meta.getRequestedModel());
        addHeader(headers, "X-AI-Effective-Model", meta.getEffectiveModel());
        addHeader(headers, "X-AI-Provider", meta.getProvider());
        headers.add("X-AI-Fallback", String.valueOf(meta.isFallback()));
        headers.add("X-AI-Vision-Input-Count", String.valueOf(meta.getVisionInputCount()));
        addHeader(headers, "X-AI-Vision-Route", meta.getVisionRoute());
        if (meta.isWebSearchEnabled()) {
            headers.add("X-AI-Web-Search", "true");
            addHeader(headers, "X-AI-Web-Search-Provider", meta.getWebSearchProvider());
            headers.add("X-AI-Web-Search-Fallback", String.valueOf(meta.isWebSearchFallback()));
            headers.add(
                    "X-AI-Web-Search-Result-Count", String.valueOf(meta.getWebSearchResultCount()));
            String encodedSourceUrls = encodeWebSearchSourceUrls(meta.getWebSearchSourceUrls());
            addHeader(headers, "X-AI-Web-Search-Source-Urls", encodedSourceUrls);
            addHeader(
                    headers,
                    "X-AI-Web-Search-Source-Previews",
                    encodeWebSearchSourcePreviews(meta.getWebSearchSourcePreviews()));
            addHeader(headers, "X-AI-Web-Search-Failure", meta.getWebSearchFailureReason());
            addNonNegativeLongHeader(
                    headers, "X-AI-Web-Search-Duration-Ms", meta.getWebSearchDurationMs());
            addNonNegativeLongHeader(
                    headers,
                    "X-AI-Web-Search-Stable-Duration-Ms",
                    meta.getWebSearchStableDurationMs());
            addNonNegativeLongHeader(
                    headers,
                    "X-AI-Web-Search-Fallback-Duration-Ms",
                    meta.getWebSearchFallbackDurationMs());
        }
        headers.add(
                HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS,
                "X-AI-Request-Action, X-AI-Server-Dispatch-Epoch-Ms, X-AI-Requested-Model, X-AI-Effective-Model, X-AI-Provider, X-AI-Fallback, X-AI-Vision-Input-Count, X-AI-Vision-Route, X-AI-Web-Search, X-AI-Web-Search-Provider, X-AI-Web-Search-Fallback, X-AI-Web-Search-Result-Count, X-AI-Web-Search-Source-Urls, X-AI-Web-Search-Source-Previews, X-AI-Web-Search-Failure, X-AI-Web-Search-Duration-Ms, X-AI-Web-Search-Stable-Duration-Ms, X-AI-Web-Search-Fallback-Duration-Ms");
        return headers;
    }

    private static String encodeWebSearchSourceUrls(List<String> urls) {
        if (urls == null || urls.isEmpty()) {
            return null;
        }
        return urls.stream()
                .filter(url -> url != null && !url.isBlank())
                .limit(MAX_WEB_SEARCH_SOURCE_URL_HEADERS)
                .map(url -> URLEncoder.encode(url, StandardCharsets.UTF_8))
                .collect(java.util.stream.Collectors.joining(","));
    }

    private static String encodeWebSearchSourcePreviews(List<SearchSource> sources) {
        if (sources == null || sources.isEmpty()) {
            return null;
        }
        try {
            String json = HEADER_JSON.writeValueAsString(sources.stream().limit(3).toList());
            return URLEncoder.encode(json, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    private static void addHeader(HttpHeaders headers, String name, String value) {
        if (value != null && !value.isBlank()) {
            headers.add(name, value);
        }
    }

    private static void addNonNegativeLongHeader(HttpHeaders headers, String name, long value) {
        if (value >= 0) {
            headers.add(name, String.valueOf(value));
        }
    }

    private final AtomicLong lastDeepHealthMs = new AtomicLong();

    @io.swagger.v3.oas.annotations.Operation(
            summary = "Health check",
            description =
                    "Returns service status. Pass `deep=true` to probe LLM reachability (rate-limited to once per minute).")
    @GetMapping("/health")
    public java.util.Map<String, Object> health(
            @RequestParam(value = "deep", required = false, defaultValue = "false") boolean deep) {
        java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("success", true);
        result.put("status", "running");
        result.put("provider", assistantProperties.getProvider());
        result.put("mode", assistantProperties.isDemoProvider() ? "demo" : "live");
        result.put("mock", assistantProperties.isDemoProvider());
        result.put("model", assistantProperties.resolveModel());
        String webSearchProvider = assistantProperties.getUrlFetch().getWebSearchProvider();
        result.put("webSearchProvider", webSearchProvider);
        result.put(
                "webSearchMaxResults", assistantProperties.getUrlFetch().getWebSearchMaxResults());
        result.put(
                "webSearchStableProviderConfigured",
                "tavily".equalsIgnoreCase(webSearchProvider)
                        && assistantProperties.getUrlFetch().getWebSearchApiKey() != null
                        && !assistantProperties.getUrlFetch().getWebSearchApiKey().isBlank());
        result.put("webSearchStats", urlFetchService.webSearchStats());
        if (deep) {
            long now = System.currentTimeMillis();
            long prev = lastDeepHealthMs.get();
            if (now - prev < 60_000) {
                result.put("llmReachable", "rate-limited (1 deep check per minute)");
                result.put("webSearchProbe", "rate-limited (1 deep check per minute)");
            } else if (lastDeepHealthMs.compareAndSet(prev, now)) {
                boolean llmReachable = false;
                try {
                    String test = llmService.chat("ping");
                    llmReachable = test != null && !test.isBlank();
                } catch (Exception e) {
                    log.debug("deep health check failed: {}", e.getMessage());
                }
                result.put("llmReachable", llmReachable);
                result.put("webSearchProbe", urlFetchService.probeWebSearchProvider());
            } else {
                result.put("llmReachable", "rate-limited (1 deep check per minute)");
                result.put("webSearchProbe", "rate-limited (1 deep check per minute)");
            }
        }
        return result;
    }

    @io.swagger.v3.oas.annotations.Operation(
            summary = "List available models",
            description =
                    "Returns server-configured models allowed by `ai-assistant.allowed-models`; "
                            + "returns an empty list when no server model credentials are configured.")
    @GetMapping("/models")
    public ModelsListResponse listModels(
            @RequestParam(value = "probe", required = false, defaultValue = "false")
                    boolean probe) {
        boolean serverKeyConfigured =
                assistantProperties.isDemoProvider()
                        || !assistantProperties.resolveApiKeys().isEmpty();
        if (!serverKeyConfigured) {
            return ModelsListResponse.ok(java.util.List.of(), "", java.util.List.of());
        }
        var models = assistantProperties.listModelsForClient();
        return probe
                ? ModelsListResponse.ok(
                        models,
                        assistantProperties.resolveModel(),
                        modelCapabilityRegistry.describeAllWithVisionProbe(
                                assistantProperties.getProvider(),
                                models,
                                this::probeVisionCapability))
                : ModelsListResponse.ok(
                        models,
                        assistantProperties.resolveModel(),
                        modelCapabilityRegistry.describeAll(
                                assistantProperties.getProvider(), models));
    }

    public ModelsListResponse listModels() {
        return listModels(false);
    }

    private boolean probeVisionCapability(String modelId) {
        try {
            String result =
                    llmService.chat(
                            "Capability probe: reply with OK if this image input request is accepted.",
                            null,
                            null,
                            modelId,
                            java.util.List.of(VISION_PROBE_IMAGE),
                            null,
                            null);
            return result != null;
        } catch (Exception e) {
            log.debug("vision capability probe failed for model {}: {}", modelId, e.getMessage());
            return false;
        }
    }

    @io.swagger.v3.oas.annotations.Operation(
            summary = "URL preview / link unfurl",
            description =
                    "Extracts og:image, title, and summary from a URL for rich link previews.")
    @GetMapping("/url-preview")
    public UrlPreviewResponse urlPreview(
            @RequestParam(value = "url", required = false) String url) {
        return urlFetchService.previewUrl(url);
    }

    @io.swagger.v3.oas.annotations.Operation(
            summary = "Discover models via client-configured upstream",
            description =
                    "Fetches available models from the client-supplied X-AI-Upstream-* provider"
                            + " without exposing upstream endpoints directly to browser CORS.")
    @PostMapping("/models/discover")
    public ResponseEntity<java.util.Map<String, Object>> discoverModels(
            @RequestBody(required = false) java.util.Map<String, String> body,
            jakarta.servlet.http.HttpServletRequest httpRequest) {
        try {
            String protocol = body != null ? body.get("protocol") : null;
            String baseUrl = body != null ? body.get("baseUrl") : null;
            String apiKey = body != null ? body.get("apiKey") : null;
            com.aiassistant.service.llm.UpstreamTarget target =
                    upstreamConfigResolver.resolveForDiscovery(
                            httpRequest, protocol, baseUrl, apiKey);
            java.util.List<String> models = llmService.discoverUpstreamModels(target);
            java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
            result.put("success", true);
            result.put("protocol", target.protocol());
            result.put("models", models);
            return ResponseEntity.ok(result);
        } catch (com.aiassistant.service.llm.UpstreamConfigResolver.InvalidUpstreamException e) {
            java.util.Map<String, Object> err = new java.util.LinkedHashMap<>();
            err.put("success", false);
            err.put("errorCode", e.getErrorCode());
            err.put("error", e.getMessage());
            return ResponseEntity.status(e.getStatusCode()).body(err);
        } catch (Exception e) {
            log.warn("Upstream model discovery failed: {}", e.getMessage());
            java.util.Map<String, Object> err = new java.util.LinkedHashMap<>();
            err.put("success", false);
            err.put("errorCode", "UPSTREAM_DISCOVERY_FAILED");
            err.put("error", e.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(err);
        }
    }

    /**
     * LLM 流中途失败时若直接抛错，Servlet 往往整条 /stream 变成 HTTP 500，前端只能看到 statusText。 转为 200 SSE
     * 单段文案，便于展示具体原因（如上游 429/5xx 信息）。
     */
    private Flux<String> fluxWithFriendlyErrors(Flux<String> flux) {
        return flux.onErrorResume(
                e -> {
                    usageStats.recordError();
                    if (e instanceof DatabasePermissionException denied)
                        return Flux.just(denied.frame());
                    log.warn("Assistant stream failed", e);
                    if (e instanceof LlmService.QuotaExceededException) {
                        return Flux.just("[QUOTA_EXCEEDED] " + e.getMessage());
                    }
                    String msg = e.getMessage();
                    if (msg != null && msg.startsWith("Upstream ")) {
                        return Flux.just("[LLM_ERROR] " + msg);
                    }
                    if (msg != null
                            && (msg.contains("429") || msg.toLowerCase().contains("rate limit"))) {
                        return Flux.just("[RATE_LIMITED] " + msg);
                    }
                    if (msg != null && (msg.contains("timeout") || msg.contains("timed out"))) {
                        return Flux.just("[TIMEOUT] " + msg);
                    }
                    return Flux.just(
                            "[LLM_ERROR] AI service error. Check server logs for details.");
                });
    }
}
