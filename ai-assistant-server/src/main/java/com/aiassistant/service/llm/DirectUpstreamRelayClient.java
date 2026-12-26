package com.aiassistant.service.llm;

import com.aiassistant.audit.AttemptReceipt;
import com.aiassistant.audit.ProviderAttemptObservation;
import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.model.ChatRequest;
import com.aiassistant.security.DefaultSsrfPolicy;
import com.aiassistant.security.SsrfPolicy;
import com.aiassistant.service.LlmRequestBuilder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.util.ClassUtils;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 动态上游 LLM 中继客户端（支持 OpenAI 兼容、Anthropic Messages、Google Gemini 协议）。
 *
 * <p>用于前端配置模型/Key 后通过服务端透传，解决浏览器直连 CORS 跨域并保留服务端 PDF/Word/Excel 解析、限流与 Pii 脱敏能力。每条请求独立构建 URL
 * 与凭据，不在服务端状态或缓存中持久化用户的 {@code apiKey}。
 */
public class DirectUpstreamRelayClient {

    private static final Logger log = LoggerFactory.getLogger(DirectUpstreamRelayClient.class);

    private static final String ANTHROPIC_VERSION = "2023-06-01";
    private static final int MAX_DISCOVER_MODELS = 200;

    private static final ParameterizedTypeReference<ServerSentEvent<String>> SSE_EVENT_TYPE =
            new ParameterizedTypeReference<>() {};

    @FunctionalInterface
    public interface DnsResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private final WebClient webClient;
    private final AiAssistantProperties properties;
    private final SsrfPolicy ssrfPolicy;
    private final DnsResolver dnsResolver;
    private final ObjectMapper objectMapper;
    private final LlmRequestBuilder requestBuilder;
    private final boolean useLegacyCompleteObservation =
            inheritedObservationMustUseLegacy("complete", "completeObserved");
    private final boolean useLegacyStreamObservation =
            inheritedObservationMustUseLegacy("stream", "streamObserved");

    public DirectUpstreamRelayClient(
            WebClient webClient,
            AiAssistantProperties properties,
            SsrfPolicy ssrfPolicy,
            ObjectMapper objectMapper) {
        this(webClient, properties, ssrfPolicy, InetAddress::getAllByName, objectMapper, null);
    }

    public DirectUpstreamRelayClient(
            WebClient webClient,
            AiAssistantProperties properties,
            SsrfPolicy ssrfPolicy,
            DnsResolver dnsResolver,
            ObjectMapper objectMapper,
            LlmRequestBuilder requestBuilder) {
        this.webClient = webClient != null ? webClient : WebClient.builder().build();
        this.properties = properties != null ? properties : new AiAssistantProperties();
        this.ssrfPolicy = ssrfPolicy != null ? ssrfPolicy : DefaultSsrfPolicy.INSTANCE;
        this.dnsResolver = dnsResolver != null ? dnsResolver : InetAddress::getAllByName;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.requestBuilder =
                requestBuilder != null
                        ? requestBuilder
                        : new LlmRequestBuilder(this.properties, this.objectMapper, null);
    }

    public String complete(
            UpstreamTarget target,
            String systemPrompt,
            String userMessage,
            List<ChatRequest.MessageItem> history,
            List<String> imageDataList) {
        return completeNative(target, systemPrompt, userMessage, history, imageDataList, null);
    }

    /**
     * Optional HTTP-attempt observations; inherited support never bypasses a legacy host override.
     */
    public String completeObserved(
            UpstreamTarget target,
            String systemPrompt,
            String userMessage,
            List<ChatRequest.MessageItem> history,
            List<String> imageDataList,
            Consumer<ProviderAttemptObservation> observer) {
        if (observer == null || useLegacyCompleteObservation) {
            return complete(target, systemPrompt, userMessage, history, imageDataList);
        }
        return completeNative(target, systemPrompt, userMessage, history, imageDataList, observer);
    }

    private String completeNative(
            UpstreamTarget target,
            String systemPrompt,
            String userMessage,
            List<ChatRequest.MessageItem> history,
            List<String> imageDataList,
            Consumer<ProviderAttemptObservation> observer) {
        var task = TaskDeadlineScope.capture();
        task.check();
        Integer requestedOutputTokens = KnowledgeModelPolicy.currentMaxOutputTokens();
        Integer effectiveOutputTokens = KnowledgeModelPolicy.currentEffectiveMaxOutputTokens();
        try (var budget = KnowledgeModelPolicy.suspendOutputBudget();
                var boundary = KnowledgeModelAttemptScope.capture();
                var ignored = boundary == null ? null : boundary.attach()) {
            try {
                task.check();
                if (boundary != null) {
                    boundary.throwIfTerminal();
                }
                // Service caps already include their global snapshot; requested caps do not.
                int globalOutputTokens =
                        effectiveOutputTokens == null ? properties.getMaxTokens() : 0;
                if (boundary != null) {
                    boundary.check();
                }
                int maxOutputTokens =
                        effectiveOutputTokens != null
                                ? effectiveOutputTokens
                                : KnowledgeModelPolicy.effectiveMaxOutputTokens(
                                        globalOutputTokens, requestedOutputTokens);
                assertTargetAllowed(target, boundary, task);
                String url = attemptCallback(boundary, task, () -> buildChatUrl(target, false));
                Supplier<ObjectNode> build =
                        () ->
                                buildChatBody(
                                        target,
                                        systemPrompt,
                                        userMessage,
                                        history,
                                        imageDataList,
                                        false,
                                        maxOutputTokens);
                ObjectNode body =
                        attemptCallback(
                                boundary,
                                task,
                                () ->
                                        boundary == null && requestedOutputTokens == null
                                                ? build.get()
                                                : requestBuilder.assembleRequest(
                                                        false,
                                                        () -> {
                                                            task.check();
                                                            if (boundary != null) boundary.check();
                                                        },
                                                        StreamRequestContext.captureBindings(),
                                                        build));
                Duration timeout = Duration.ofSeconds(Math.max(1, properties.getTimeoutSeconds()));
                var client = guardedClient(boundary, task);
                var observed = observer == null ? null : new RelayAttempt(target, body, observer);
                if (observed != null) client = observed.client(client);
                if (boundary != null) {
                    boundary.check();
                }
                String raw;
                try {
                    var request =
                            client.post()
                                    .uri(url)
                                    .headers(headers -> applyHeaders(headers, target, true))
                                    .bodyValue(body)
                                    .retrieve();
                    if (observed == null) {
                        raw =
                                request.bodyToMono(String.class)
                                        .transform(task::guard)
                                        .block(task.remaining(timeout));
                    } else {
                        var response =
                                request.toEntity(String.class)
                                        .doOnNext(
                                                entity ->
                                                        observed.response(
                                                                entity.getStatusCode().value(),
                                                                entity.getHeaders(),
                                                                entity.getBody()))
                                        .transform(task::guard)
                                        .block(task.remaining(timeout));
                        raw = response == null ? null : response.getBody();
                        // Completion describes this exchange, before application JSON/content
                        // parsing.
                        observed.finish(ProviderAttemptObservation.Outcome.SUCCESS);
                    }
                } catch (WebClientResponseException failure) {
                    if (observed != null) observed.failure(failure);
                    task.checkFailure(failure);
                    if (boundary != null) {
                        boundary.checkFailure(failure);
                    }
                    throw new IllegalStateException(formatHttpError(failure, target));
                } catch (RuntimeException failure) {
                    if (observed != null) observed.failure(failure);
                    throw failure;
                }
                if (boundary != null) {
                    boundary.check();
                }
                boolean knowledge = boundary != null || requestedOutputTokens != null;
                return task.callback(
                        () -> extractBlockingResponse(target.protocol(), raw, knowledge));
            } catch (RuntimeException failure) {
                task.checkFailure(failure);
                if (boundary != null) {
                    boundary.checkFailure(failure);
                }
                throw failure;
            }
        }
    }

    private WebClient guardedClient(KnowledgeModelAttemptScope boundary, TaskDeadlineScope task) {
        if (boundary == null && !task.controlled()) return webClient;
        return webClient
                .mutate()
                .filter(
                        (request, next) ->
                                Mono.defer(
                                        () ->
                                                task.callback(
                                                        () ->
                                                                boundary == null
                                                                        ? next.exchange(request)
                                                                        : boundary
                                                                                .guardSubscription(
                                                                                        () ->
                                                                                                next
                                                                                                        .exchange(
                                                                                                                request)))))
                .build();
    }

    private static <T> T attemptCallback(
            KnowledgeModelAttemptScope boundary, TaskDeadlineScope task, Supplier<T> callback) {
        return task.callback(() -> boundary == null ? callback.get() : boundary.callback(callback));
    }

    public Flux<String> stream(
            UpstreamTarget target,
            String systemPrompt,
            String userMessage,
            List<ChatRequest.MessageItem> history,
            List<String> imageDataList) {
        return streamNative(target, systemPrompt, userMessage, history, imageDataList, null);
    }

    /** Each subscription owns its exchange identity and one terminal transport observation. */
    public Flux<String> streamObserved(
            UpstreamTarget target,
            String systemPrompt,
            String userMessage,
            List<ChatRequest.MessageItem> history,
            List<String> imageDataList,
            Consumer<ProviderAttemptObservation> observer) {
        if (observer == null || useLegacyStreamObservation) {
            return stream(target, systemPrompt, userMessage, history, imageDataList);
        }
        return streamNative(target, systemPrompt, userMessage, history, imageDataList, observer);
    }

    private Flux<String> streamNative(
            UpstreamTarget target,
            String systemPrompt,
            String userMessage,
            List<ChatRequest.MessageItem> history,
            List<String> imageDataList,
            Consumer<ProviderAttemptObservation> observer) {
        var task = TaskDeadlineScope.capture();
        // Ordinary streaming has no knowledge-purpose budget, including on a foreign subscriber.
        int maxOutputTokens = Math.max(1, properties.getMaxTokens());
        return task.guard(
                Flux.defer(
                        () -> {
                            task.check();
                            try (var taskContext = task.install();
                                    var budget = KnowledgeModelPolicy.suspendOutputBudget()) {
                                assertTargetAllowed(target, null, task);
                                String url = buildChatUrl(target, true);
                                ObjectNode body =
                                        buildChatBody(
                                                target,
                                                systemPrompt,
                                                userMessage,
                                                history,
                                                imageDataList,
                                                true,
                                                maxOutputTokens);
                                Duration timeout =
                                        Duration.ofSeconds(
                                                Math.max(1, properties.getTimeoutSeconds()));
                                AtomicBoolean inThinking = new AtomicBoolean(false);
                                var observed =
                                        observer == null
                                                ? null
                                                : new RelayAttempt(target, body, observer);
                                var client = guardedClient(null, task);
                                if (observed != null) client = observed.client(client);
                                var request =
                                        client.post()
                                                .uri(url)
                                                .headers(
                                                        headers ->
                                                                applyHeaders(headers, target, true))
                                                .accept(MediaType.TEXT_EVENT_STREAM)
                                                .bodyValue(body);
                                Flux<ServerSentEvent<String>> events =
                                        observed == null
                                                ? request.retrieve().bodyToFlux(SSE_EVENT_TYPE)
                                                : request.exchangeToFlux(
                                                        response -> {
                                                            observed.response(
                                                                    response.statusCode().value(),
                                                                    response.headers()
                                                                            .asHttpHeaders(),
                                                                    null);
                                                            if (response.statusCode().value()
                                                                    >= 400) {
                                                                return response.createException()
                                                                        .flatMapMany(
                                                                                failure ->
                                                                                        Flux
                                                                                                .<ServerSentEvent<
                                                                                                                String>>
                                                                                                        error(
                                                                                                                failure));
                                                            }
                                                            return response.bodyToFlux(
                                                                    SSE_EVENT_TYPE);
                                                        });
                                events = events.timeout(task.remaining(timeout));
                                if (observed != null) {
                                    events =
                                            events.doOnNext(event -> observed.frame(event.data()))
                                                    .doOnComplete(
                                                            () ->
                                                                    observed.finish(
                                                                            ProviderAttemptObservation
                                                                                    .Outcome
                                                                                    .SUCCESS))
                                                    .doOnError(observed::failure)
                                                    .doOnCancel(
                                                            () ->
                                                                    observed.finish(
                                                                            ProviderAttemptObservation
                                                                                    .Outcome
                                                                                    .CANCELLED));
                                }
                                return events.concatMap(
                                                sse ->
                                                        parseStreamEvent(
                                                                target.protocol(),
                                                                sse.data(),
                                                                inThinking))
                                        .switchIfEmpty(
                                                Flux.error(
                                                        new IllegalStateException(
                                                                "Upstream returned no assistant"
                                                                        + " text")))
                                        .concatWith(
                                                Flux.defer(
                                                        () -> {
                                                            if (inThinking.compareAndSet(
                                                                    true, false)) {
                                                                return Flux.just("\n</think>\n");
                                                            }
                                                            return Flux.empty();
                                                        }))
                                        .onErrorMap(
                                                WebClientResponseException.class,
                                                e ->
                                                        new IllegalStateException(
                                                                formatHttpError(e, target)));
                            }
                        }));
    }

    private boolean inheritedObservationMustUseLegacy(String legacyMethod, String observedMethod) {
        try {
            Class<?> concrete = ClassUtils.getUserClass(this);
            return concrete.getMethod(
                                            legacyMethod,
                                            UpstreamTarget.class,
                                            String.class,
                                            String.class,
                                            List.class,
                                            List.class)
                                    .getDeclaringClass()
                            != DirectUpstreamRelayClient.class
                    && concrete.getMethod(
                                            observedMethod,
                                            UpstreamTarget.class,
                                            String.class,
                                            String.class,
                                            List.class,
                                            List.class,
                                            Consumer.class)
                                    .getDeclaringClass()
                            == DirectUpstreamRelayClient.class;
        } catch (ReflectiveOperationException | SecurityException unavailable) {
            return true;
        }
    }

    private static AttemptReceipt.Protocol observationProtocol(String protocol) {
        return switch (protocol) {
            case "openai-responses" -> AttemptReceipt.Protocol.OPENAI_RESPONSES;
            case "anthropic" -> AttemptReceipt.Protocol.ANTHROPIC_MESSAGES;
            case "gemini" -> AttemptReceipt.Protocol.GEMINI_GENERATE_CONTENT;
            default -> AttemptReceipt.Protocol.OPENAI_CHAT;
        };
    }

    /** Only bounded transport/model metadata escapes; this state never reaches the observer. */
    private static final class RelayAttempt {
        private final ProviderAttemptTracker attribution;
        private final Consumer<ProviderAttemptObservation> observer;
        private final AtomicBoolean sent = new AtomicBoolean();
        private volatile long started;
        private volatile Integer status;
        private volatile String requestIdHash;

        RelayAttempt(
                UpstreamTarget target,
                ObjectNode body,
                Consumer<ProviderAttemptObservation> observer) {
            String requestedModel =
                    "gemini".equals(target.protocol())
                            ? target.model()
                            : body.path("model").asText(null);
            attribution =
                    new ProviderAttemptTracker(
                            "byok", observationProtocol(target.protocol()), requestedModel);
            this.observer = observer;
        }

        WebClient client(WebClient base) {
            return base.mutate()
                    .filter(
                            (request, next) ->
                                    Mono.defer(
                                            () -> {
                                                started = System.nanoTime();
                                                attribution.dispatched(request.url());
                                                return next.exchange(request);
                                            }))
                    .build();
        }

        void response(int code, HttpHeaders headers, String raw) {
            status = code;
            requestIdHash = hashRequestId(headers);
            frame(raw);
        }

        void frame(String raw) {
            if (raw != null && !raw.isBlank() && !"[DONE]".equals(raw.strip())) {
                attribution.response(raw);
            }
        }

        void failure(Throwable failure) {
            Throwable current = failure;
            for (int depth = 0;
                    current != null && depth < 32;
                    depth++, current = current.getCause()) {
                if (current instanceof WebClientResponseException http) {
                    response(
                            http.getStatusCode().value(),
                            http.getHeaders(),
                            http.getResponseBodyAsString());
                }
                if (current instanceof java.util.concurrent.CancellationException) {
                    finish(ProviderAttemptObservation.Outcome.CANCELLED);
                    return;
                }
            }
            finish(ProviderAttemptObservation.Outcome.FAILURE);
        }

        void finish(ProviderAttemptObservation.Outcome outcome) {
            var metadata = attribution.snapshot();
            if (metadata == null || !sent.compareAndSet(false, true)) return;
            try {
                observer.accept(
                        new ProviderAttemptObservation(
                                1,
                                outcome,
                                status,
                                requestIdHash,
                                null,
                                AttemptReceipt.UsageSource.MISSING,
                                Math.max(0L, (System.nanoTime() - started) / 1_000_000L),
                                metadata));
            } catch (RuntimeException | Error ignored) {
                log.debug("Relay provider attempt observer rejected an observation");
            }
        }

        private static String hashRequestId(HttpHeaders headers) {
            if (headers == null) return null;
            String id = headers.getFirst("x-request-id");
            if (id == null || id.isBlank()) id = headers.getFirst("request-id");
            if (id == null || id.isBlank()) return null;
            try {
                byte[] digest =
                        MessageDigest.getInstance("SHA-256")
                                .digest(id.getBytes(StandardCharsets.UTF_8));
                return java.util.HexFormat.of().formatHex(digest);
            } catch (java.security.NoSuchAlgorithmException unavailable) {
                return null;
            }
        }
    }

    public List<String> discoverModels(UpstreamTarget target) {
        var task = TaskDeadlineScope.capture();
        assertTargetAllowed(target, null, task);
        String url = buildModelsUrl(target);
        Duration timeout = Duration.ofSeconds(Math.max(1, properties.getTimeoutSeconds()));
        try {
            String raw =
                    guardedClient(null, task)
                            .get()
                            .uri(url)
                            .headers(headers -> applyHeaders(headers, target, false))
                            .retrieve()
                            .bodyToMono(String.class)
                            .transform(task::guard)
                            .block(task.remaining(timeout));
            return task.callback(() -> parseModelList(target.protocol(), raw));
        } catch (WebClientResponseException e) {
            task.checkFailure(e);
            throw new IllegalStateException(formatHttpError(e, target));
        }
    }

    private void assertTargetAllowed(UpstreamTarget target) {
        assertTargetAllowed(target, null, TaskDeadlineScope.capture());
    }

    private void assertTargetAllowed(
            UpstreamTarget target, KnowledgeModelAttemptScope boundary, TaskDeadlineScope task) {
        task.check();
        if (target == null || target.baseUri() == null) {
            throw new UpstreamConfigResolver.InvalidUpstreamException(
                    400, "INVALID_UPSTREAM_CONFIG", "Upstream target is missing");
        }
        if (properties.isClientUpstreamAllowPrivate()) {
            return;
        }
        try {
            attemptCallback(
                    boundary,
                    task,
                    () -> {
                        ssrfPolicy.validate(target.baseUri());
                        return null;
                    });
            String host = target.baseUri().getHost();
            if (host != null && !host.isBlank()) {
                InetAddress[] resolved = resolve(host, boundary, task);
                for (InetAddress address : resolved) {
                    attemptCallback(
                            boundary,
                            task,
                            () -> {
                                ssrfPolicy.validateResolvedAddress(address);
                                return null;
                            });
                }
            }
        } catch (UnknownHostException e) {
            task.checkFailure(e);
            throw new IllegalStateException(
                    "Unable to resolve upstream host: " + target.baseUri().getHost(), e);
        } catch (IllegalArgumentException | SecurityException e) {
            task.checkFailure(e);
            throw new UpstreamConfigResolver.InvalidUpstreamException(
                    403, "SSRF_BLOCKED", e.getMessage());
        }
    }

    private InetAddress[] resolve(
            String host, KnowledgeModelAttemptScope boundary, TaskDeadlineScope task)
            throws UnknownHostException {
        task.check();
        if (boundary != null) boundary.check();
        try (var taskContext = task.install();
                var ignored = boundary == null ? null : boundary.attach()) {
            try {
                return dnsResolver.resolve(host);
            } catch (UnknownHostException | RuntimeException failure) {
                task.checkFailure(failure);
                if (boundary != null) boundary.checkFailure(failure);
                throw failure;
            } finally {
                task.check();
                if (boundary != null) boundary.check();
            }
        }
    }

    private void applyHeaders(
            HttpHeaders headers, UpstreamTarget target, boolean includeJsonContentType) {
        if (includeJsonContentType) {
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        if (!target.hasApiKey()) {
            return;
        }
        String key = target.apiKey();
        switch (target.protocol()) {
            case "anthropic" -> {
                headers.set("anthropic-version", ANTHROPIC_VERSION);
                headers.set("x-api-key", key);
            }
            case "gemini" -> headers.set("x-goog-api-key", key);
            default -> headers.setBearerAuth(key);
        }
    }

    String buildChatUrl(UpstreamTarget target, boolean stream) {
        String clean = stripTrailingSlash(target.baseUri());
        return switch (target.protocol()) {
            case "openai-responses" -> {
                String root = clean.replaceFirst("/(?:responses|chat/completions|models)$", "");
                yield root
                        + (URI.create(root).getPath().isEmpty()
                                        || "/".equals(URI.create(root).getPath())
                                ? "/v1/responses"
                                : "/responses");
            }
            case "anthropic" -> {
                if (clean.endsWith("/messages")) {
                    yield clean;
                }
                yield clean.endsWith("/v1") ? clean + "/messages" : clean + "/v1/messages";
            }
            case "gemini" -> {
                String versioned =
                        (clean.endsWith("/v1beta") || clean.endsWith("/v1"))
                                ? clean
                                : clean + "/v1beta";
                String encodedModel =
                        URLEncoder.encode(target.model(), StandardCharsets.UTF_8)
                                .replace("+", "%20");
                yield stream
                        ? versioned + "/models/" + encodedModel + ":streamGenerateContent?alt=sse"
                        : versioned + "/models/" + encodedModel + ":generateContent";
            }
            default -> {
                if (clean.endsWith("/chat/completions")) {
                    yield clean;
                }
                String path = target.baseUri().getPath();
                if (path == null || path.isBlank() || "/".equals(path)) {
                    yield clean + "/v1/chat/completions";
                }
                yield clean + "/chat/completions";
            }
        };
    }

    String buildModelsUrl(UpstreamTarget target) {
        String clean = stripTrailingSlash(target.baseUri());
        return switch (target.protocol()) {
            case "anthropic" -> {
                String root =
                        clean.endsWith("/messages")
                                ? clean.substring(0, clean.length() - "/messages".length())
                                : clean;
                yield root.endsWith("/v1") ? root + "/models" : root + "/v1/models";
            }
            case "gemini" -> {
                String versioned =
                        (clean.endsWith("/v1beta") || clean.endsWith("/v1"))
                                ? clean
                                : clean + "/v1beta";
                yield versioned + "/models";
            }
            default -> {
                clean = clean.replaceFirst("/(?:responses|chat/completions)$", "");
                if (clean.endsWith("/models")) {
                    yield clean;
                }
                String path = target.baseUri().getPath();
                if (path == null || path.isBlank() || "/".equals(path)) {
                    yield clean + "/v1/models";
                }
                yield clean + "/models";
            }
        };
    }

    private static String stripTrailingSlash(URI uri) {
        String raw = uri.toString();
        while (raw.endsWith("/")) {
            raw = raw.substring(0, raw.length() - 1);
        }
        return raw;
    }

    private ObjectNode buildChatBody(
            UpstreamTarget target,
            String systemPrompt,
            String userMessage,
            List<ChatRequest.MessageItem> history,
            List<String> imageDataList,
            boolean stream,
            int maxOutputTokens) {
        ObjectNode body =
                switch (target.protocol()) {
                    case "openai-responses" ->
                            buildResponsesBody(
                                    target,
                                    systemPrompt,
                                    userMessage,
                                    history,
                                    imageDataList,
                                    stream);
                    case "anthropic" ->
                            buildAnthropicBody(
                                    target,
                                    systemPrompt,
                                    userMessage,
                                    history,
                                    imageDataList,
                                    stream);
                    case "gemini" ->
                            buildGeminiBody(systemPrompt, userMessage, history, imageDataList);
                    default ->
                            buildOpenAiBody(
                                    target,
                                    systemPrompt,
                                    userMessage,
                                    history,
                                    imageDataList,
                                    stream);
                };
        applyOutputBudget(body, target, maxOutputTokens);
        return body;
    }

    private static void applyOutputBudget(
            ObjectNode body, UpstreamTarget target, int maxOutputTokens) {
        body.remove("max_tokens");
        body.remove("max_completion_tokens");
        body.remove("max_output_tokens");
        switch (target.protocol()) {
            case "openai-responses" -> body.put("max_output_tokens", maxOutputTokens);
            case "anthropic" -> body.put("max_tokens", maxOutputTokens);
            case "gemini" ->
                    body.withObject("generationConfig").put("maxOutputTokens", maxOutputTokens);
            default ->
                    body.put(
                            target.reasoningEffort() == null
                                    ? "max_tokens"
                                    : "max_completion_tokens",
                            maxOutputTokens);
        }
    }

    ObjectNode buildOpenAiBody(
            UpstreamTarget target,
            String systemPrompt,
            String userMessage,
            List<ChatRequest.MessageItem> history,
            List<String> imageDataList,
            boolean stream) {
        ObjectNode body =
                requestBuilder.buildRequestBody(
                        systemPrompt, userMessage, stream, history, target.model(), imageDataList);
        body.put("model", target.model());
        if (target.reasoningEffort() != null) {
            body.put("reasoning_effort", target.reasoningEffort());
            body.set("max_completion_tokens", body.remove("max_tokens"));
            body.remove("temperature");
        }
        return body;
    }

    private ObjectNode buildAnthropicBody(
            UpstreamTarget target,
            String systemPrompt,
            String userMessage,
            List<ChatRequest.MessageItem> history,
            List<String> imageDataList,
            boolean stream) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("model", target.model());
        body.put("max_tokens", Math.max(1, properties.getMaxTokens()));
        body.put("temperature", properties.getTemperature());
        body.put("stream", stream);
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            body.put("system", systemPrompt);
        }

        List<AnthropicTurn> turns = new ArrayList<>();
        if (history != null) {
            for (ChatRequest.MessageItem item : history) {
                if (item == null || item.getContent() == null || item.getContent().isBlank()) {
                    continue;
                }
                String role = "assistant".equals(item.getRole()) ? "assistant" : "user";
                appendAnthropicTurn(turns, role, item.getContent(), null);
            }
        }
        appendAnthropicTurn(turns, "user", userMessage, imageDataList);
        if (turns.isEmpty()) {
            appendAnthropicTurn(turns, "user", "Hello", null);
        }

        ArrayNode messages = body.putArray("messages");
        for (AnthropicTurn turn : turns) {
            ObjectNode msg = messages.addObject();
            msg.put("role", turn.role());
            if (turn.images().isEmpty()) {
                msg.put("content", turn.text());
            } else {
                ArrayNode blocks = msg.putArray("content");
                if (!turn.text().isBlank()) {
                    blocks.addObject().put("type", "text").put("text", turn.text());
                }
                for (String img : turn.images()) {
                    ParsedBase64Image parsed = parseDataUri(img);
                    if (parsed != null) {
                        ObjectNode imgBlock = blocks.addObject();
                        imgBlock.put("type", "image");
                        ObjectNode source = imgBlock.putObject("source");
                        source.put("type", "base64");
                        source.put("media_type", parsed.mimeType());
                        source.put("data", parsed.base64Data());
                    }
                }
            }
        }
        return body;
    }

    ObjectNode buildResponsesBody(
            UpstreamTarget target,
            String systemPrompt,
            String userMessage,
            List<ChatRequest.MessageItem> history,
            List<String> imageDataList,
            boolean stream) {
        ObjectNode chat =
                buildOpenAiBody(target, systemPrompt, userMessage, history, imageDataList, stream);
        ObjectNode body = objectMapper.createObjectNode();
        body.put("model", target.model());
        body.put("stream", stream);
        body.put("store", false);
        body.put("max_output_tokens", Math.max(1, properties.getMaxTokens()));
        if (target.reasoningEffort() != null) {
            body.putObject("reasoning").put("effort", target.reasoningEffort());
        }
        ArrayNode input = body.putArray("input");
        List<String> instructions = new ArrayList<>();
        for (JsonNode message : chat.path("messages")) {
            String role = message.path("role").asText("user");
            JsonNode content = message.path("content");
            if ("system".equals(role)) {
                if (content.isTextual()) instructions.add(content.asText());
                continue;
            }
            ObjectNode turn = input.addObject();
            turn.put("role", role);
            ArrayNode parts = turn.putArray("content");
            String textType = "assistant".equals(role) ? "output_text" : "input_text";
            if (content.isTextual()) {
                parts.addObject().put("type", textType).put("text", content.asText());
            } else if (content.isArray()) {
                for (JsonNode part : content) {
                    if ("image_url".equals(part.path("type").asText())) {
                        parts.addObject()
                                .put("type", "input_image")
                                .put("image_url", part.path("image_url").path("url").asText());
                    } else if ("text".equals(part.path("type").asText())) {
                        parts.addObject()
                                .put("type", textType)
                                .put("text", part.path("text").asText());
                    }
                }
            }
        }
        if (!instructions.isEmpty()) body.put("instructions", String.join("\n\n", instructions));
        return body;
    }

    private static void appendAnthropicTurn(
            List<AnthropicTurn> turns, String role, String text, List<String> images) {
        String safeText = text == null ? "" : text;
        List<String> validImages =
                images == null
                        ? List.of()
                        : images.stream().filter(s -> s != null && !s.isBlank()).toList();
        if (!turns.isEmpty() && turns.get(turns.size() - 1).role().equals(role)) {
            AnthropicTurn prev = turns.get(turns.size() - 1);
            List<String> combinedImages = new ArrayList<>(prev.images());
            combinedImages.addAll(validImages);
            String combinedText =
                    prev.text().isEmpty()
                            ? safeText
                            : (safeText.isEmpty() ? prev.text() : prev.text() + "\n\n" + safeText);
            turns.set(turns.size() - 1, new AnthropicTurn(role, combinedText, combinedImages));
            return;
        }
        turns.add(new AnthropicTurn(role, safeText, validImages));
    }

    private ObjectNode buildGeminiBody(
            String systemPrompt,
            String userMessage,
            List<ChatRequest.MessageItem> history,
            List<String> imageDataList) {
        ObjectNode body = objectMapper.createObjectNode();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            ObjectNode sys = body.putObject("systemInstruction");
            sys.putArray("parts").addObject().put("text", systemPrompt);
        }

        ArrayNode contents = body.putArray("contents");
        if (history != null) {
            for (ChatRequest.MessageItem item : history) {
                if (item == null || item.getContent() == null || item.getContent().isBlank()) {
                    continue;
                }
                ObjectNode turn = contents.addObject();
                turn.put("role", "assistant".equals(item.getRole()) ? "model" : "user");
                turn.putArray("parts").addObject().put("text", item.getContent());
            }
        }

        ObjectNode currentTurn = contents.addObject();
        currentTurn.put("role", "user");
        ArrayNode parts = currentTurn.putArray("parts");
        String safeUser = userMessage == null ? "" : userMessage;
        if (!safeUser.isBlank() || imageDataList == null || imageDataList.isEmpty()) {
            parts.addObject().put("text", safeUser);
        }
        if (imageDataList != null) {
            for (String img : imageDataList) {
                ParsedBase64Image parsed = parseDataUri(img);
                if (parsed != null) {
                    ObjectNode inlineNode = parts.addObject().putObject("inlineData");
                    inlineNode.put("mimeType", parsed.mimeType());
                    inlineNode.put("data", parsed.base64Data());
                }
            }
        }

        ObjectNode genConfig = body.putObject("generationConfig");
        genConfig.put("maxOutputTokens", Math.max(1, properties.getMaxTokens()));
        genConfig.put("temperature", properties.getTemperature());
        return body;
    }

    private String extractBlockingResponse(String protocol, String raw, boolean knowledge) {
        if (knowledge) return KnowledgeModelResponse.answerText(protocol, raw);
        if (raw == null || raw.isBlank()) {
            return "";
        }
        try {
            JsonNode root = objectMapper.readTree(raw);
            return switch (protocol) {
                case "openai-responses" -> {
                    if (root.hasNonNull("error"))
                        throw new IllegalStateException(
                                "Upstream Responses error: "
                                        + root.path("error")
                                                .path("message")
                                                .asText("Request failed"));
                    StringBuilder text = new StringBuilder();
                    for (JsonNode item : root.path("output")) {
                        for (JsonNode part : item.path("content")) {
                            if ("output_text".equals(part.path("type").asText()))
                                text.append(part.path("text").asText(""));
                            if ("refusal".equals(part.path("type").asText()))
                                text.append(part.path("refusal").asText(""));
                        }
                    }
                    if (text.isEmpty())
                        throw new IllegalStateException("Upstream returned no assistant text");
                    yield text.toString();
                }
                case "anthropic" -> extractAnthropicBlocking(root);
                case "gemini" ->
                        extractGeminiParts(
                                root.path("candidates").path(0).path("content").path("parts"));
                default -> extractOpenAiBlocking(root);
            };
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Failed to parse upstream response JSON", e);
        }
    }

    private static String extractOpenAiBlocking(JsonNode root) {
        JsonNode message = root.path("choices").path(0).path("message");
        StringBuilder out = new StringBuilder();
        String reasoning = textOrNull(message.get("reasoning_content"));
        if (reasoning == null) {
            reasoning = textOrNull(message.get("reasoning"));
        }
        if (reasoning != null && !reasoning.isEmpty()) {
            out.append("<think>\n").append(reasoning).append("\n</think>\n");
        }
        JsonNode content = message.get("content");
        if (content != null && content.isTextual()) {
            out.append(content.asText(""));
        } else if (content != null && content.isArray()) {
            for (JsonNode part : content) {
                String text = textOrNull(part.get("text"));
                if (text != null) {
                    out.append(text);
                }
            }
        }
        return out.toString();
    }

    private static String extractAnthropicBlocking(JsonNode root) {
        JsonNode blocks = root.path("content");
        if (!blocks.isArray()) {
            return "";
        }
        StringBuilder thinking = new StringBuilder();
        StringBuilder text = new StringBuilder();
        for (JsonNode block : blocks) {
            String type = block.path("type").asText("");
            if ("thinking".equals(type)) {
                thinking.append(block.path("thinking").asText(""));
            } else if ("text".equals(type)) {
                text.append(block.path("text").asText(""));
            }
        }
        if (!thinking.isEmpty()) {
            return "<think>\n" + thinking + "\n</think>\n" + text;
        }
        return text.toString();
    }

    private static String extractGeminiParts(JsonNode parts) {
        if (!parts.isArray()) {
            return "";
        }
        StringBuilder thinking = new StringBuilder();
        StringBuilder answer = new StringBuilder();
        for (JsonNode part : parts) {
            String txt = part.path("text").asText("");
            if (txt.isEmpty()) {
                continue;
            }
            if (part.path("thought").asBoolean(false)) {
                thinking.append(txt);
            } else {
                answer.append(txt);
            }
        }
        if (!thinking.isEmpty()) {
            return "<think>\n" + thinking + "\n</think>\n" + answer;
        }
        return answer.toString();
    }

    private Flux<String> parseStreamEvent(String protocol, String data, AtomicBoolean inThinking) {
        if (data == null || data.isBlank()) {
            return Flux.empty();
        }
        String trimmed = data.trim();
        if ("[DONE]".equals(trimmed)) {
            if (inThinking.compareAndSet(true, false)) {
                return Flux.just("\n</think>\n");
            }
            return Flux.empty();
        }
        try {
            JsonNode root = objectMapper.readTree(trimmed);
            List<String> out = new ArrayList<>();
            if ("openai-responses".equals(protocol)) {
                String type = root.path("type").asText("");
                if (root.hasNonNull("error")
                        || "response.failed".equals(type)
                        || "response.incomplete".equals(type)
                        || "error".equals(type)) {
                    String message = root.path("error").path("message").asText("");
                    if (message.isEmpty())
                        message = root.path("response").path("error").path("message").asText("");
                    if (message.isEmpty())
                        message =
                                root.path("response")
                                        .path("incomplete_details")
                                        .path("reason")
                                        .asText("");
                    if (message.isEmpty()) message = root.path("message").asText(type);
                    return Flux.error(
                            new IllegalStateException("Upstream Responses error: " + message));
                }
                if ("response.output_text.delta".equals(type)
                        || "response.refusal.delta".equals(type)) {
                    emitAnswer(root.path("delta").asText(""), inThinking, out::add);
                }
                return Flux.fromIterable(out);
            }
            switch (protocol) {
                case "anthropic" -> collectAnthropicStreamChunks(root, inThinking, out::add);
                case "gemini" -> collectGeminiStreamChunks(root, inThinking, out::add);
                default -> collectOpenAiStreamChunks(root, inThinking, out::add);
            }
            return out.isEmpty() ? Flux.empty() : Flux.fromIterable(out);
        } catch (Exception e) {
            log.debug("Ignoring non-JSON upstream SSE frame: {}", e.getMessage());
            return Flux.empty();
        }
    }

    private static void collectOpenAiStreamChunks(
            JsonNode root, AtomicBoolean inThinking, Consumer<String> sink) {
        JsonNode delta = root.path("choices").path(0).path("delta");
        String reasoning = textOrNull(delta.get("reasoning_content"));
        if (reasoning == null) {
            reasoning = textOrNull(delta.get("reasoning"));
        }
        if (reasoning != null && !reasoning.isEmpty()) {
            emitThinking(reasoning, inThinking, sink);
        }
        String content = textOrNull(delta.get("content"));
        if (content != null && !content.isEmpty()) {
            emitAnswer(content, inThinking, sink);
        }
    }

    private static void collectAnthropicStreamChunks(
            JsonNode root, AtomicBoolean inThinking, Consumer<String> sink) {
        String eventType = root.path("type").asText("");
        if ("content_block_delta".equals(eventType)) {
            JsonNode delta = root.path("delta");
            String deltaType = delta.path("type").asText("");
            if ("thinking_delta".equals(deltaType)) {
                String thinking = delta.path("thinking").asText("");
                if (!thinking.isEmpty()) {
                    emitThinking(thinking, inThinking, sink);
                }
            } else if ("text_delta".equals(deltaType)) {
                String text = delta.path("text").asText("");
                if (!text.isEmpty()) {
                    emitAnswer(text, inThinking, sink);
                }
            }
        } else if ("message_stop".equals(eventType) && inThinking.compareAndSet(true, false)) {
            sink.accept("\n</think>\n");
        }
    }

    private static void collectGeminiStreamChunks(
            JsonNode root, AtomicBoolean inThinking, Consumer<String> sink) {
        JsonNode parts = root.path("candidates").path(0).path("content").path("parts");
        if (!parts.isArray()) {
            return;
        }
        for (JsonNode part : parts) {
            String txt = part.path("text").asText("");
            if (txt.isEmpty()) {
                continue;
            }
            if (part.path("thought").asBoolean(false)) {
                emitThinking(txt, inThinking, sink);
            } else {
                emitAnswer(txt, inThinking, sink);
            }
        }
    }

    private static void emitThinking(
            String chunk, AtomicBoolean inThinking, Consumer<String> sink) {
        if (inThinking.compareAndSet(false, true)) {
            sink.accept("<think>\n");
        }
        sink.accept(chunk);
    }

    private static void emitAnswer(String chunk, AtomicBoolean inThinking, Consumer<String> sink) {
        if (inThinking.compareAndSet(true, false)) {
            sink.accept("\n</think>\n");
        }
        sink.accept(chunk);
    }

    private List<String> parseModelList(String protocol, String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = objectMapper.readTree(raw);
            Set<String> models = new LinkedHashSet<>();
            if ("gemini".equals(protocol)) {
                JsonNode items = root.path("models");
                if (items.isArray()) {
                    for (JsonNode item : items) {
                        JsonNode methods = item.get("supportedGenerationMethods");
                        if (methods != null
                                && methods.isArray()
                                && !supportsGenerateContent(methods)) {
                            continue;
                        }
                        String name = item.path("name").asText("").trim();
                        if (name.startsWith("models/")) {
                            name = name.substring("models/".length()).trim();
                        }
                        if (!name.isEmpty()) {
                            models.add(name);
                        }
                        if (models.size() >= MAX_DISCOVER_MODELS) {
                            break;
                        }
                    }
                }
                return List.copyOf(models);
            }

            JsonNode listNode = root.has("data") ? root.get("data") : root.get("models");
            if (listNode != null && listNode.isArray()) {
                for (JsonNode item : listNode) {
                    String id =
                            item.isTextual()
                                    ? item.asText("").trim()
                                    : firstNonBlank(
                                            textOrNull(item.get("id")),
                                            textOrNull(item.get("name")));
                    if (id != null && !id.isEmpty()) {
                        models.add(id);
                    }
                    if (models.size() >= MAX_DISCOVER_MODELS) {
                        break;
                    }
                }
            }
            return List.copyOf(models);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to parse upstream model list", e);
        }
    }

    private static boolean supportsGenerateContent(JsonNode methods) {
        for (JsonNode method : methods) {
            if ("generateContent".equals(method.asText(""))) {
                return true;
            }
        }
        return false;
    }

    private static ParsedBase64Image parseDataUri(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (!trimmed.startsWith("data:") || !trimmed.contains(",")) {
            return null;
        }
        int comma = trimmed.indexOf(',');
        String header = trimmed.substring(5, comma);
        String payload = trimmed.substring(comma + 1).trim();
        if (payload.isEmpty() || !header.contains(";base64")) {
            return null;
        }
        String mimeType = header.substring(0, header.indexOf(';')).trim();
        if (mimeType.isEmpty()) {
            mimeType = "image/png";
        }
        return new ParsedBase64Image(mimeType, payload);
    }

    private static String textOrNull(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        return node.asText(null);
    }

    private static String firstNonBlank(String primary, String secondary) {
        if (primary != null && !primary.isBlank()) {
            return primary.trim();
        }
        if (secondary != null && !secondary.isBlank()) {
            return secondary.trim();
        }
        return null;
    }

    private static String formatHttpError(WebClientResponseException e, UpstreamTarget target) {
        String body = e.getResponseBodyAsString();
        String snippet = body == null ? "" : body.replaceAll("\\s+", " ").trim();
        if (target.hasApiKey() && !snippet.isEmpty()) {
            snippet = snippet.replace(target.apiKey(), "***");
        }
        if (snippet.length() > 240) {
            snippet = snippet.substring(0, 240) + "...";
        }
        String prefix =
                "Upstream "
                        + target.protocol()
                        + " request failed ("
                        + e.getStatusCode().value()
                        + ")";
        return snippet.isEmpty() ? prefix : prefix + ": " + snippet;
    }

    private record AnthropicTurn(String role, String text, List<String> images) {}

    private record ParsedBase64Image(String mimeType, String base64Data) {}
}
