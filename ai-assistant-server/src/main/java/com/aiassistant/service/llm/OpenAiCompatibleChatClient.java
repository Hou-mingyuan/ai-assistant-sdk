package com.aiassistant.service.llm;

import com.aiassistant.audit.AttemptReceipt;
import com.aiassistant.audit.ProviderAttemptObservation;
import com.aiassistant.config.AiAssistantProperties;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.netty.channel.ChannelOption;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.util.ClassUtils;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;
import reactor.util.retry.Retry;

public class OpenAiCompatibleChatClient
        implements ObservedChatCompletionClient, org.springframework.beans.factory.DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleChatClient.class);

    private final AiAssistantProperties properties;
    private final ObjectMapper mapper = new ObjectMapper();
    private static final ObjectReader RESPONSE_READER =
            new ObjectMapper()
                    .reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private final Duration timeout;
    private final int maxRetries;
    private final ConnectionProvider connectionProvider;
    private final ReactorClientHttpConnector clientConnector;
    private final HttpClient trackedHttpClient;
    private final ExchangeStrategies exchangeStrategies;
    private final boolean useLegacyRawObservation =
            inheritedObservationMustUseLegacy("completeRaw", "completeRawObserved");
    private final boolean useLegacyStreamObservation =
            inheritedObservationMustUseLegacy("completeStream", "completeStreamObserved");

    public OpenAiCompatibleChatClient(AiAssistantProperties properties) {
        this(properties, UnaryOperator.identity());
    }

    /** Package-local transport customization for deterministic real-channel lifecycle tests. */
    OpenAiCompatibleChatClient(
            AiAssistantProperties properties, UnaryOperator<HttpClient> transport) {
        this(
                properties,
                ConnectionProvider.builder("llm-chat-completions")
                        .maxConnections(64)
                        .pendingAcquireMaxCount(256)
                        .build(),
                transport);
    }

    /** The client owns the supplied pool; package-local for real acquisition lifecycle tests. */
    OpenAiCompatibleChatClient(
            AiAssistantProperties properties,
            ConnectionProvider provider,
            UnaryOperator<HttpClient> transport) {
        this.properties = properties;
        this.timeout =
                Duration.ofSeconds(Math.max(1, Math.min(properties.getTimeoutSeconds(), 600)));
        this.maxRetries = Math.max(0, Math.min(5, properties.getLlmMaxRetries()));
        int codecBytes =
                Math.min(
                        32 * 1024 * 1024,
                        Math.max(4 * 1024 * 1024, properties.getChatMaxTotalChars() * 4));
        this.exchangeStrategies =
                ExchangeStrategies.builder()
                        .codecs(c -> c.defaultCodecs().maxInMemorySize(codecBytes))
                        .build();
        int connectMs = Math.min(60_000, Math.max(5_000, properties.getTimeoutSeconds() * 250));
        this.connectionProvider = provider;
        HttpClient reactorHttpClient =
                transport.apply(
                        HttpClient.create(new NativeChatConnectionProvider(connectionProvider))
                                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, connectMs));
        this.clientConnector = new ReactorClientHttpConnector(reactorHttpClient);
        this.trackedHttpClient = NativeChatHttpConnector.instrument(reactorHttpClient);
    }

    @Override
    public void destroy() {
        connectionProvider.dispose();
        log.debug("LLM ConnectionProvider disposed");
    }

    private WebClient webClient() {
        return webClient(properties.resolveBaseUrl());
    }

    private WebClient minimaxVisionWebClient() {
        return webClient(properties.resolveMinimaxVlmBaseUrl());
    }

    private WebClient webClient(String baseUrl) {
        String base = baseUrl;
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return WebClient.builder()
                .baseUrl(base)
                .clientConnector(clientConnector)
                .exchangeStrategies(exchangeStrategies)
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .build();
    }

    @Override
    public String completeRaw(ObjectNode requestBody, String apiKey) {
        return completeRawNative(requestBody, apiKey, null);
    }

    @Override
    public String completeRawObserved(
            ObjectNode requestBody, String apiKey, Consumer<ProviderAttemptObservation> observer) {
        if (useLegacyRawObservation) {
            // An inherited optional capability must not bypass a host's existing override.
            // Its transport work is opaque here, so do not synthesize an HTTP observation.
            return completeRaw(requestBody, apiKey);
        }
        return completeRawNative(requestBody, apiKey, observer);
    }

    private String completeRawNative(
            ObjectNode requestBody, String apiKey, Consumer<ProviderAttemptObservation> observer) {
        try (var attempt = KnowledgeModelAttemptScope.capture();
                var ignored = attempt == null ? null : attempt.attach()) {
            return completeRawWithAttempt(
                    requestBody, apiKey, attempt, TaskDeadlineScope.capture(), observer);
        }
    }

    private boolean inheritedObservationMustUseLegacy(String legacyMethod, String observedMethod) {
        try {
            Class<?> concrete = ClassUtils.getUserClass(this);
            return concrete.getMethod(legacyMethod, ObjectNode.class, String.class)
                                    .getDeclaringClass()
                            != OpenAiCompatibleChatClient.class
                    && concrete.getMethod(
                                            observedMethod,
                                            ObjectNode.class,
                                            String.class,
                                            Consumer.class)
                                    .getDeclaringClass()
                            == OpenAiCompatibleChatClient.class;
        } catch (ReflectiveOperationException | SecurityException unavailable) {
            // Prefer the established public SPI when its override metadata cannot be inspected.
            return true;
        }
    }

    private String completeRawWithAttempt(
            ObjectNode requestBody,
            String apiKey,
            KnowledgeModelAttemptScope boundary,
            TaskDeadlineScope task,
            Consumer<ProviderAttemptObservation> observer) {
        for (int attempt = 0; ; attempt++) {
            checkAttempt(boundary, task);
            long started = observer == null ? 0 : System.nanoTime();
            AtomicBoolean httpStarted = observer == null ? null : new AtomicBoolean();
            ProviderAttemptTracker tracker = null;
            boolean observationSent = false;
            try {
                var bodyToSend =
                        observer == null
                                ? requestBody
                                : attemptCallback(boundary, task, requestBody::deepCopy);
                tracker =
                        observer == null
                                ? null
                                : new ProviderAttemptTracker(
                                        attemptCallback(boundary, task, properties::getProvider),
                                        AttemptReceipt.Protocol.OPENAI_CHAT,
                                        bodyToSend.path("model").isTextual()
                                                ? bodyToSend.path("model").textValue()
                                                : null);
                var currentTracker = tracker;
                var client =
                        attemptCallback(
                                boundary,
                                task,
                                () -> guardedClient(webClient(), boundary, task, currentTracker));
                String body;
                Integer responseStatus = null;
                HttpHeaders responseHeaders = null;
                if (observer == null) {
                    body =
                            client.post()
                                    .uri("/chat/completions")
                                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                                    .bodyValue(bodyToSend)
                                    .retrieve()
                                    .bodyToMono(String.class)
                                    .transform(task::guard)
                                    .timeout(task.remaining(timeout))
                                    .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                                    .block();
                } else {
                    var response =
                            client.post()
                                    .uri("/chat/completions")
                                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                                    .bodyValue(bodyToSend)
                                    .retrieve()
                                    .toEntity(String.class)
                                    .transform(task::guard)
                                    .timeout(task.remaining(timeout))
                                    .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                                    .doOnSubscribe(ignored -> httpStarted.set(true))
                                    .block();
                    body = response == null ? null : response.getBody();
                    responseStatus =
                            response == null || response.getStatusCode() == null
                                    ? null
                                    : response.getStatusCode().value();
                    responseHeaders = response == null ? null : response.getHeaders();
                    observe(
                            observer,
                            attempt + 1,
                            ProviderAttemptObservation.Outcome.SUCCESS,
                            responseStatus,
                            responseHeaders,
                            body,
                            started,
                            tracker);
                    observationSent = true;
                }
                checkAttempt(boundary, task);
                return body != null ? body : "";
            } catch (IllegalStateException e) {
                if (httpStarted != null && httpStarted.get() && !observationSent) {
                    observe(
                            observer,
                            attempt + 1,
                            isCancellation(e)
                                    ? ProviderAttemptObservation.Outcome.CANCELLED
                                    : ProviderAttemptObservation.Outcome.FAILURE,
                            null,
                            null,
                            null,
                            started,
                            tracker);
                }
                checkFailure(boundary, task, e);
                throw e;
            } catch (WebClientResponseException e) {
                if (httpStarted != null) {
                    httpStarted.set(true);
                }
                if (observer != null && !observationSent) {
                    observe(
                            observer,
                            attempt + 1,
                            isCancellation(e)
                                    ? ProviderAttemptObservation.Outcome.CANCELLED
                                    : ProviderAttemptObservation.Outcome.FAILURE,
                            e.getStatusCode().value(),
                            e.getHeaders(),
                            e.getResponseBodyAsString(),
                            started,
                            tracker);
                    observationSent = true;
                }
                checkFailure(boundary, task, e);
                int code = e.getStatusCode().value();
                log.warn(
                        "chat completion raw HTTP {} (try {}/{})",
                        code,
                        attempt + 1,
                        maxRetries + 1);
                if (attempt < maxRetries && isRetriableStatus(code)) {
                    sleepBackoff(attempt, boundary, task);
                    continue;
                }
                throw new IllegalStateException("LLM error: HTTP " + code, e);
            } catch (Exception e) {
                if (httpStarted != null && httpStarted.get() && !observationSent) {
                    observe(
                            observer,
                            attempt + 1,
                            isCancellation(e)
                                    ? ProviderAttemptObservation.Outcome.CANCELLED
                                    : ProviderAttemptObservation.Outcome.FAILURE,
                            null,
                            null,
                            null,
                            started,
                            tracker);
                }
                checkFailure(boundary, task, e);
                if (attempt < maxRetries && isRetriableNetwork(e)) {
                    sleepBackoff(attempt, boundary, task);
                    continue;
                }
                throw new IllegalStateException("LLM request failed: " + e.getMessage(), e);
            }
        }
    }

    private ProviderAttemptObservation observation(
            int attemptNumber,
            ProviderAttemptObservation.Outcome outcome,
            Integer status,
            HttpHeaders headers,
            String rawBody,
            long started,
            ProviderAttemptTracker tracker) {
        JsonNode root = null;
        if (rawBody != null && !rawBody.isBlank()) {
            try {
                root = mapper.readTree(rawBody);
            } catch (Exception unavailableMetadata) {
                /* optional */
            }
        }
        if (tracker != null) tracker.response(root);
        return observationWithUsage(
                attemptNumber,
                outcome,
                status,
                headers,
                parseProviderUsage(root),
                started,
                tracker);
    }

    private ProviderAttemptObservation observationWithUsage(
            int attemptNumber,
            ProviderAttemptObservation.Outcome outcome,
            Integer status,
            HttpHeaders headers,
            AttemptReceipt.Usage usage,
            long started,
            ProviderAttemptTracker tracker) {
        return new ProviderAttemptObservation(
                attemptNumber,
                outcome,
                status,
                hashProviderRequestId(headers),
                usage,
                usage == null
                        ? AttemptReceipt.UsageSource.MISSING
                        : AttemptReceipt.UsageSource.PROVIDER,
                Math.max(0L, (System.nanoTime() - started) / 1_000_000L),
                tracker == null ? null : tracker.snapshot());
    }

    private void observe(
            Consumer<ProviderAttemptObservation> observer,
            int attemptNumber,
            ProviderAttemptObservation.Outcome outcome,
            Integer status,
            HttpHeaders headers,
            String rawBody,
            long started,
            ProviderAttemptTracker tracker) {
        if (observer != null && tracker != null && tracker.snapshot() != null) {
            safeObserve(
                    observer,
                    observation(
                            attemptNumber, outcome, status, headers, rawBody, started, tracker));
        }
    }

    private void safeObserve(
            Consumer<ProviderAttemptObservation> observer, ProviderAttemptObservation observation) {
        if (observer == null) return;
        try {
            observer.accept(observation);
        } catch (RuntimeException | Error ignored) {
            log.debug("Provider attempt observer rejected an observation");
        }
    }

    private AttemptReceipt.Usage parseProviderUsage(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) return null;
        try {
            return parseProviderUsage(mapper.readTree(rawBody));
        } catch (Exception ignored) {
            return null;
        }
    }

    private AttemptReceipt.Usage parseProviderUsage(JsonNode root) {
        if (root == null) return null;
        try {
            JsonNode usage = root.path("usage");
            if (!usage.isObject()) return null;
            JsonNode inputNode = usage.path("prompt_tokens");
            JsonNode outputNode = usage.path("completion_tokens");
            JsonNode totalNode = usage.path("total_tokens");
            if (!inputNode.isIntegralNumber()
                    || !outputNode.isIntegralNumber()
                    || !totalNode.isIntegralNumber()
                    || !inputNode.canConvertToLong()
                    || !outputNode.canConvertToLong()
                    || !totalNode.canConvertToLong()) return null;
            long input = inputNode.longValue();
            long output = outputNode.longValue();
            long total = totalNode.longValue();
            if (input < 0
                    || output < 0
                    || total < 0
                    || input > Integer.MAX_VALUE
                    || output > Integer.MAX_VALUE
                    || total > Integer.MAX_VALUE
                    || input + output != total) return null;
            return new AttemptReceipt.Usage((int) input, (int) output, (int) total);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String hashProviderRequestId(HttpHeaders headers) {
        if (headers == null) return null;
        String id = headers.getFirst("x-request-id");
        if (id == null || id.isBlank()) id = headers.getFirst("request-id");
        if (id == null || id.isBlank()) return null;
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(id.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte value : digest) hex.append(String.format("%02x", value));
            return hex.toString();
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean isCancellation(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof java.util.concurrent.CancellationException) return true;
        }
        return false;
    }

    @Override
    public String complete(ObjectNode requestBody, String apiKey) {
        try (var boundary = KnowledgeModelAttemptScope.capture();
                var ignored = boundary == null ? null : boundary.attach()) {
            return completeWithAttempt(requestBody, apiKey, boundary, TaskDeadlineScope.capture());
        }
    }

    private String completeWithAttempt(
            ObjectNode requestBody,
            String apiKey,
            KnowledgeModelAttemptScope boundary,
            TaskDeadlineScope task) {
        checkAttempt(boundary, task);
        if (shouldUseMinimaxVision(requestBody)) {
            return completeMinimaxVision(requestBody, apiKey, boundary, task);
        }
        for (int attempt = 0; ; attempt++) {
            checkAttempt(boundary, task);
            try {
                var client =
                        attemptCallback(
                                boundary, task, () -> guardedClient(webClient(), boundary, task));
                String body =
                        client.post()
                                .uri("/chat/completions")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                                .bodyValue(requestBody)
                                .retrieve()
                                .bodyToMono(String.class)
                                .transform(task::guard)
                                .timeout(task.remaining(timeout))
                                .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                                .block();
                checkAttempt(boundary, task);
                String result = parseNonStreamContent(body);
                checkAttempt(boundary, task);
                return result;
            } catch (IllegalStateException e) {
                checkFailure(boundary, task, e);
                throw e;
            } catch (WebClientResponseException e) {
                checkFailure(boundary, task, e);
                int code = e.getStatusCode().value();
                log.warn(
                        "chat completion HTTP {} (try {}/{}): {}",
                        code,
                        attempt + 1,
                        maxRetries + 1,
                        truncateForLog(e.getResponseBodyAsString()));
                if (attempt < maxRetries && isRetriableStatus(code)) {
                    sleepBackoff(attempt, boundary, task);
                    continue;
                }
                throw new IllegalStateException("LLM error: HTTP " + code, e);
            } catch (Exception e) {
                checkFailure(boundary, task, e);
                if (attempt < maxRetries && isRetriableNetwork(e)) {
                    log.warn(
                            "chat completion transient error (try {}/{}): {}",
                            attempt + 1,
                            maxRetries + 1,
                            e.toString());
                    sleepBackoff(attempt, boundary, task);
                    continue;
                }
                throw new IllegalStateException("LLM request failed: " + e.getMessage(), e);
            }
        }
    }

    private WebClient guardedClient(
            WebClient client, KnowledgeModelAttemptScope boundary, TaskDeadlineScope task) {
        return guardedClient(client, boundary, task, null);
    }

    private WebClient guardedClient(
            WebClient client,
            KnowledgeModelAttemptScope boundary,
            TaskDeadlineScope task,
            ProviderAttemptTracker tracker) {
        if (boundary == null && !task.controlled() && tracker == null) return client;
        var builder = client.mutate();
        if (task.chatLease() != null)
            builder.clientConnector(
                    new NativeChatHttpConnector(trackedHttpClient, task.chatLease()));
        if (boundary != null || task.controlled())
            builder.filter(
                    (request, next) ->
                            Mono.defer(
                                    () ->
                                            task.callback(
                                                    () ->
                                                            boundary == null
                                                                    ? next.exchange(request)
                                                                    : boundary.guardSubscription(
                                                                            () ->
                                                                                    next.exchange(
                                                                                            request)))));
        if (tracker != null)
            builder.filter(
                    (request, next) ->
                            Mono.defer(
                                    () -> {
                                        tracker.dispatched(request.url());
                                        return next.exchange(request);
                                    }));
        return builder.build();
    }

    private static void checkAttempt(KnowledgeModelAttemptScope boundary, TaskDeadlineScope task) {
        task.check();
        if (boundary != null) boundary.check();
    }

    private static void checkFailure(
            KnowledgeModelAttemptScope boundary, TaskDeadlineScope task, Throwable failure) {
        task.checkFailure(failure);
        if (boundary != null) boundary.checkFailure(failure);
    }

    private static <T> T attemptCallback(
            KnowledgeModelAttemptScope boundary, TaskDeadlineScope task, Supplier<T> callback) {
        return task.callback(() -> boundary == null ? callback.get() : boundary.callback(callback));
    }

    private void sleepBackoff(
            int attempt, KnowledgeModelAttemptScope boundary, TaskDeadlineScope task) {
        attemptCallback(
                boundary,
                task,
                () -> {
                    task.pause(Duration.ofMillis(Math.min(10_000L, 200L * (1L << attempt))));
                    return null;
                });
    }

    private static boolean isRetriableStatus(int code) {
        return code == 408 || code == 429 || code == 502 || code == 503 || code == 504;
    }

    private static boolean isRetriableNetwork(Throwable e) {
        for (Throwable c = e; c != null; c = c.getCause()) {
            if (c instanceof WebClientRequestException || c instanceof TimeoutException) {
                return true;
            }
            if (c instanceof IOException) {
                return true;
            }
        }
        return false;
    }

    private static String truncateForLog(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replace('\n', ' ').trim();
        return t.length() > 500 ? t.substring(0, 500) + "…" : t;
    }

    @Override
    public Flux<String> completeStream(ObjectNode requestBody, String apiKey) {
        return completeStream(requestBody, apiKey, null);
    }

    @Override
    public Flux<String> completeStreamObserved(
            ObjectNode requestBody, String apiKey, Consumer<ProviderAttemptObservation> observer) {
        if (observer == null || useLegacyStreamObservation || shouldUseMinimaxVision(requestBody)) {
            return completeStream(requestBody, apiKey);
        }
        return completeStream(requestBody, apiKey, observer);
    }

    private Flux<String> completeStream(
            ObjectNode requestBody, String apiKey, Consumer<ProviderAttemptObservation> observer) {
        var task = TaskDeadlineScope.capture();
        if (shouldUseMinimaxVision(requestBody)) {
            return task.guard(
                    Flux.defer(
                            () ->
                                    Flux.just(
                                            task.callback(
                                                    () ->
                                                            completeMinimaxVision(
                                                                    requestBody,
                                                                    apiKey,
                                                                    null,
                                                                    task)))));
        }
        return task.guard(
                Flux.defer(
                        () -> {
                            task.check();
                            AtomicBoolean emittedChunk = new AtomicBoolean(false);
                            AtomicInteger attemptNumber = new AtomicInteger();
                            Flux<String> lines =
                                    streamEventLines(
                                                    requestBody,
                                                    apiKey,
                                                    task,
                                                    observer,
                                                    attemptNumber)
                                            .doOnNext(
                                                    s -> {
                                                        if (!s.isEmpty()) {
                                                            emittedChunk.set(true);
                                                        }
                                                    });
                            if (observer == null) {
                                lines = lines.timeout(task.remaining(timeout));
                            }
                            if (maxRetries <= 0) {
                                return lines;
                            }
                            return lines.retryWhen(
                                    Retry.backoff(maxRetries, Duration.ofMillis(200))
                                            .maxBackoff(Duration.ofSeconds(10))
                                            .filter(err -> canRetryStream(task, emittedChunk, err))
                                            .jitter(0.1)
                                            .doBeforeRetry(
                                                    sig ->
                                                            log.warn(
                                                                    "LLM stream retry (no text chunks yet): {}",
                                                                    sig.failure())));
                        }));
    }

    private boolean canRetryStream(
            TaskDeadlineScope task, AtomicBoolean emittedChunk, Throwable failure) {
        task.checkFailure(failure);
        return !emittedChunk.get() && isRetriableStreamError(Exceptions.unwrap(failure));
    }

    private Flux<String> streamEventLines(
            ObjectNode requestBody, String apiKey, TaskDeadlineScope task) {
        return guardedClient(webClient(), null, task)
                .post()
                .uri("/chat/completions")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .bodyValue(requestBody)
                .retrieve()
                .bodyToFlux(new ParameterizedTypeReference<ServerSentEvent<String>>() {})
                .concatMapIterable(event -> parseStreamDeltas(event, null, null));
    }

    private Flux<String> streamEventLines(
            ObjectNode requestBody,
            String apiKey,
            TaskDeadlineScope task,
            Consumer<ProviderAttemptObservation> observer,
            AtomicInteger attemptCounter) {
        if (observer == null) return streamEventLines(requestBody, apiKey, task);
        return Flux.defer(
                () -> {
                    int attemptNumber = attemptCounter.incrementAndGet();
                    long started = System.nanoTime();
                    AtomicBoolean requestStarted = new AtomicBoolean();
                    AtomicBoolean observationSent = new AtomicBoolean();
                    AtomicReference<Integer> status = new AtomicReference<>();
                    AtomicReference<HttpHeaders> headers = new AtomicReference<>();
                    AtomicReference<String> errorBody = new AtomicReference<>();
                    AtomicReference<AttemptReceipt.Usage> providerUsage = new AtomicReference<>();
                    var bodyToSend = task.callback(requestBody::deepCopy);
                    var tracker =
                            new ProviderAttemptTracker(
                                    task.callback(properties::getProvider),
                                    AttemptReceipt.Protocol.OPENAI_CHAT,
                                    bodyToSend.path("model").isTextual()
                                            ? bodyToSend.path("model").textValue()
                                            : null);
                    Flux<ServerSentEvent<String>> events =
                            guardedClient(webClient(), null, task, tracker)
                                    .post()
                                    .uri("/chat/completions")
                                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                                    .accept(MediaType.TEXT_EVENT_STREAM)
                                    .bodyValue(bodyToSend)
                                    .exchangeToFlux(
                                            response -> {
                                                status.set(response.statusCode().value());
                                                headers.set(response.headers().asHttpHeaders());
                                                if (response.statusCode().is2xxSuccessful()) {
                                                    return response.bodyToFlux(
                                                            new ParameterizedTypeReference<
                                                                    ServerSentEvent<String>>() {});
                                                }
                                                return response.createException()
                                                        .flatMapMany(
                                                                failure -> {
                                                                    errorBody.set(
                                                                            failure
                                                                                    .getResponseBodyAsString());
                                                                    return Flux
                                                                            .<ServerSentEvent<
                                                                                            String>>
                                                                                    error(failure);
                                                                });
                                            })
                                    .doOnSubscribe(ignored -> requestStarted.set(true));
                    Flux<String> chunks =
                            events.concatMapIterable(
                                    event -> parseStreamDeltas(event, providerUsage::set, tracker));
                    // Keep local idle timeouts inside the observed attempt: a timeout fails the
                    // exchange, whereas downstream cancellation uses doOnCancel below.
                    return chunks.timeout(task.remaining(timeout))
                            .doOnComplete(
                                    () ->
                                            observeStreamAttempt(
                                                    observer,
                                                    attemptNumber,
                                                    ProviderAttemptObservation.Outcome.SUCCESS,
                                                    status,
                                                    headers,
                                                    errorBody,
                                                    providerUsage,
                                                    started,
                                                    requestStarted,
                                                    observationSent,
                                                    tracker))
                            .doOnError(
                                    failure ->
                                            observeStreamAttempt(
                                                    observer,
                                                    attemptNumber,
                                                    isCancellation(failure)
                                                            ? ProviderAttemptObservation.Outcome
                                                                    .CANCELLED
                                                            : ProviderAttemptObservation.Outcome
                                                                    .FAILURE,
                                                    status,
                                                    headers,
                                                    errorBody,
                                                    providerUsage,
                                                    started,
                                                    requestStarted,
                                                    observationSent,
                                                    tracker))
                            .doOnCancel(
                                    () ->
                                            observeStreamAttempt(
                                                    observer,
                                                    attemptNumber,
                                                    ProviderAttemptObservation.Outcome.CANCELLED,
                                                    status,
                                                    headers,
                                                    errorBody,
                                                    providerUsage,
                                                    started,
                                                    requestStarted,
                                                    observationSent,
                                                    tracker));
                });
    }

    private void observeStreamAttempt(
            Consumer<ProviderAttemptObservation> observer,
            int attemptNumber,
            ProviderAttemptObservation.Outcome outcome,
            AtomicReference<Integer> status,
            AtomicReference<HttpHeaders> headers,
            AtomicReference<String> errorBody,
            AtomicReference<AttemptReceipt.Usage> providerUsage,
            long started,
            AtomicBoolean requestStarted,
            AtomicBoolean observationSent,
            ProviderAttemptTracker tracker) {
        if (!requestStarted.get()
                || tracker.snapshot() == null
                || !observationSent.compareAndSet(false, true)) return;
        AttemptReceipt.Usage usage = providerUsage.get();
        if (usage == null) usage = parseProviderUsage(errorBody.get());
        tracker.response(errorBody.get());
        safeObserve(
                observer,
                observationWithUsage(
                        attemptNumber,
                        outcome,
                        status.get(),
                        headers.get(),
                        usage,
                        started,
                        tracker));
    }

    private boolean isRetriableStreamError(Throwable e) {
        if (e instanceof WebClientResponseException w) {
            return isRetriableStatus(w.getStatusCode().value());
        }
        return isRetriableNetwork(e);
    }

    // completeRaw is a transport SPI shared with knowledge endpoints (which own their own
    // finish-reason policy) and custom providers. Apply the chat policy only at consumption.
    static boolean usesNativeChat(ChatCompletionClient client) {
        return client instanceof ProviderAwareChatCompletionClient
                || (client instanceof OpenAiCompatibleChatClient
                        && ClassUtils.getUserClass(client) == OpenAiCompatibleChatClient.class);
    }

    static JsonNode readChatResponse(String raw, boolean allowTools) {
        if (raw == null || raw.isBlank()) throw invalidResponse();
        JsonNode root = readJson(raw);
        validateChatResponse(root, allowTools);
        return root;
    }

    private static JsonNode readJson(String raw) {
        try {
            return RESPONSE_READER.readTree(raw);
        } catch (IOException ignored) {
            // A parser exception can echo private input and is classified as retryable I/O.
            throw invalidResponse();
        }
    }

    private static void validateChatResponse(JsonNode root, boolean allowTools) {
        validateStreamFrame(root);
        JsonNode choice = root.path("choices").path(0);
        JsonNode message = choice.path("message");
        JsonNode calls = message.path("tool_calls");
        String finish = choice.path("finish_reason").asText("stop");
        if (message.hasNonNull("error")) throw invalidResponse();
        if (allowTools && "tool_calls".equals(finish)) {
            if (!calls.isArray()
                    || calls.isEmpty()
                    || (message.hasNonNull("content") && !message.path("content").isTextual())) {
                throw invalidResponse();
            }
            // Validate the entire batch before dispatching its first tool.
            var ids = new java.util.HashSet<String>();
            for (JsonNode call : calls) {
                JsonNode function = call.path("function");
                String id = call.path("id").textValue();
                String name = function.path("name").textValue();
                String args = function.path("arguments").textValue();
                if (id == null
                        || id.isBlank()
                        || !ids.add(id)
                        || name == null
                        || name.isBlank()
                        || (call.has("type") && !"function".equals(call.path("type").textValue()))
                        || args == null
                        || !readJson(args).isObject()) throw invalidResponse();
            }
            return;
        }
        if (!"stop".equals(finish)
                || (message.hasNonNull("tool_calls") && (!calls.isArray() || !calls.isEmpty()))
                || !message.path("content").isTextual()
                || message.path("content").textValue().isBlank()) throw invalidResponse();
    }

    private String parseNonStreamContent(String json) {
        if (json == null || json.isBlank()) return "";
        JsonNode root = readJson(json);
        JsonNode err = root.path("error");
        if (err.isObject() && err.has("message")) {
            throw new IllegalStateException(err.get("message").asText("LLM error"));
        }
        validateChatResponse(root, false);
        return root.path("choices").path(0).path("message").path("content").textValue();
    }

    private boolean shouldUseMinimaxVision(ObjectNode requestBody) {
        return "minimax".equalsIgnoreCase(properties.getProvider())
                && !firstImageUrl(requestBody).isBlank();
    }

    private String completeMinimaxVision(ObjectNode requestBody, String apiKey) {
        return completeMinimaxVision(requestBody, apiKey, null, TaskDeadlineScope.capture());
    }

    private String completeMinimaxVision(
            ObjectNode requestBody,
            String apiKey,
            KnowledgeModelAttemptScope boundary,
            TaskDeadlineScope task) {
        List<String> imageUrls = imageUrls(requestBody);
        if (imageUrls.size() <= 1) {
            return completeMinimaxVisionImage(
                    firstUserText(requestBody), imageUrls.get(0), apiKey, boundary, task);
        }
        String prompt = firstUserText(requestBody);
        List<String> results = new ArrayList<>(imageUrls.size());
        for (int i = 0; i < imageUrls.size(); i++) {
            String imagePrompt = prompt + "\n\nImage " + (i + 1) + " of " + imageUrls.size() + ".";
            String content =
                    completeMinimaxVisionImage(
                            imagePrompt, imageUrls.get(i), apiKey, boundary, task);
            results.add("Image " + (i + 1) + ":\n" + content);
        }
        return String.join("\n\n", results);
    }

    private String completeMinimaxVisionImage(
            String prompt,
            String imageUrl,
            String apiKey,
            KnowledgeModelAttemptScope boundary,
            TaskDeadlineScope task) {
        checkAttempt(boundary, task);
        ObjectNode vlmBody = mapper.createObjectNode();
        vlmBody.put("prompt", prompt);
        vlmBody.put("image_url", imageUrl);
        try {
            var client =
                    attemptCallback(
                            boundary,
                            task,
                            () -> guardedClient(minimaxVisionWebClient(), boundary, task));
            String body =
                    client.post()
                            .uri("/coding_plan/vlm")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                            .bodyValue(vlmBody)
                            .retrieve()
                            .bodyToMono(String.class)
                            .transform(task::guard)
                            .timeout(task.remaining(timeout))
                            .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                            .block();
            checkAttempt(boundary, task);
            String result = parseMinimaxVisionContent(body);
            checkAttempt(boundary, task);
            return result;
        } catch (WebClientResponseException e) {
            checkFailure(boundary, task, e);
            throw new IllegalStateException(
                    "MiniMax VLM error: HTTP " + e.getStatusCode().value(), e);
        } catch (Exception e) {
            checkFailure(boundary, task, e);
            if (e instanceof IllegalStateException ise) {
                throw ise;
            }
            throw new IllegalStateException("MiniMax VLM request failed: " + e.getMessage(), e);
        }
    }

    private String parseMinimaxVisionContent(String json) throws Exception {
        if (json == null || json.isBlank()) {
            throw new IllegalStateException("MiniMax VLM returned empty content");
        }
        JsonNode root = mapper.readTree(json);
        JsonNode err = root.path("error");
        if (err.isObject() && err.has("message")) {
            throw new IllegalStateException(err.get("message").asText("MiniMax VLM error"));
        }
        JsonNode baseResp = root.path("base_resp");
        if (baseResp.isObject()
                && baseResp.has("status_code")
                && baseResp.path("status_code").asInt(0) != 0) {
            throw new IllegalStateException(
                    baseResp.path("status_msg").asText("MiniMax VLM error"));
        }
        String content = firstContentText(root);
        if (content.isBlank()) {
            throw new IllegalStateException("MiniMax VLM returned empty content");
        }
        return content;
    }

    private String firstContentText(JsonNode root) {
        String direct = firstText(root, "content", "output", "text", "result");
        if (!direct.isBlank()) return direct;
        JsonNode choices = root.path("choices");
        if (choices.isArray() && choices.size() > 0) {
            JsonNode message = choices.get(0).path("message");
            String choiceContent = firstText(message, "content");
            if (!choiceContent.isBlank()) return choiceContent;
        }
        return "";
    }

    private String firstUserText(ObjectNode requestBody) {
        JsonNode messages = requestBody.path("messages");
        if (!messages.isArray()) return "";
        for (int i = messages.size() - 1; i >= 0; i--) {
            JsonNode msg = messages.get(i);
            if (!"user".equals(msg.path("role").asText())) continue;
            JsonNode content = msg.path("content");
            if (content.isTextual()) return content.asText("");
            if (content.isArray()) {
                for (JsonNode part : content) {
                    if ("text".equals(part.path("type").asText()) && part.hasNonNull("text")) {
                        return part.get("text").asText("");
                    }
                }
            }
        }
        return "";
    }

    private String firstImageUrl(ObjectNode requestBody) {
        JsonNode messages = requestBody.path("messages");
        if (!messages.isArray()) return "";
        for (JsonNode msg : messages) {
            JsonNode content = msg.path("content");
            if (!content.isArray()) continue;
            for (JsonNode part : content) {
                if (!"image_url".equals(part.path("type").asText())) continue;
                String url = part.path("image_url").path("url").asText("");
                if (!url.isBlank()) return url;
            }
        }
        return "";
    }

    private List<String> imageUrls(ObjectNode requestBody) {
        JsonNode messages = requestBody.path("messages");
        if (!messages.isArray()) return List.of();
        List<String> urls = new ArrayList<>();
        for (JsonNode msg : messages) {
            JsonNode content = msg.path("content");
            if (!content.isArray()) continue;
            for (JsonNode part : content) {
                if (!"image_url".equals(part.path("type").asText())) continue;
                String url = part.path("image_url").path("url").asText("");
                if (!url.isBlank()) urls.add(url);
            }
        }
        return List.copyOf(urls);
    }

    private List<String> parseStreamDeltas(
            ServerSentEvent<String> event,
            Consumer<AttemptReceipt.Usage> usageObserver,
            ProviderAttemptTracker tracker) {
        if ("error".equalsIgnoreCase(event.event())) throw invalidResponse();
        String data = event.data();
        if (data == null || data.isBlank() || "[DONE]".equals(data.strip())) return List.of();
        JsonNode root = readJson(data);
        if (tracker != null) tracker.response(root);
        if (usageObserver != null) {
            AttemptReceipt.Usage usage = parseProviderUsage(root);
            // Usage frames are cumulative snapshots, including duplicates; never add them.
            if (usage != null) usageObserver.accept(usage);
        }
        validateStreamFrame(root);
        JsonNode choice = root.path("choices").path(0);
        if (choice.hasNonNull("finish_reason")
                && !"stop".equals(choice.path("finish_reason").textValue())) {
            throw invalidResponse();
        }
        JsonNode delta = choice.path("delta");
        if (delta.hasNonNull("error")
                || delta.hasNonNull("tool_calls")
                || delta.hasNonNull("function_call")) {
            // Tool calls are handled by the non-streaming probe, never by the text stream.
            throw invalidResponse();
        }
        List<String> out = new ArrayList<>(2);
        String reasoning = firstText(delta, "reasoning_content", "reasoningContent");
        if (!reasoning.isEmpty()) out.add("<think>" + reasoning + "</think>");
        if (delta.hasNonNull("content")) out.add(delta.get("content").asText(""));
        return out;
    }

    /** Accept metadata and usage frames, but never turn explicit truncation into completion. */
    static void validateStreamFrame(JsonNode root) {
        if (!root.isObject()
                || root.hasNonNull("error")
                || "error".equals(root.path("type").asText())) {
            throw invalidResponse();
        }
        JsonNode choices = root.path("choices");
        if (choices.isMissingNode() && root.path("usage").isObject()) return;
        if (!choices.isArray()) throw invalidResponse();
        if (choices.isEmpty()) return;
        JsonNode choice = choices.get(0);
        if (!choice.isObject()
                || choice.hasNonNull("error")
                || (choice.hasNonNull("delta") && !choice.get("delta").isObject())) {
            throw invalidResponse();
        }
        JsonNode delta = choice.path("delta");
        if (delta.hasNonNull("content") && !delta.get("content").isTextual())
            throw invalidResponse();
        switch (choice.path("finish_reason").asText("")) {
            case "length", "content_filter", "error" -> throw invalidResponse();
        }
    }

    private static IllegalStateException invalidResponse() {
        return new IllegalStateException("Invalid or incomplete upstream response");
    }

    private String firstText(JsonNode node, String... fields) {
        for (String field : fields) {
            if (node.hasNonNull(field)) {
                return node.get(field).asText("");
            }
        }
        return "";
    }
}
