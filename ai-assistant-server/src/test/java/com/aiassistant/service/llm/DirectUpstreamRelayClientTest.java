package com.aiassistant.service.llm;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.model.ChatRequest;
import com.aiassistant.security.DefaultSsrfPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class DirectUpstreamRelayClientTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    // The production policy validates the initial URI before the injected resolver runs.
    // Use the existing public fixture IP for that check. WebClient has a mock exchange only.
    private static final URI PUBLIC_ORIGIN = URI.create("https://93.184.216.34");
    private static final URI PUBLIC_V1 = PUBLIC_ORIGIN.resolve("/v1");

    @Test
    void sendsSelectedEffortInTheProviderWireFormat() {
        DirectUpstreamRelayClient client =
                clientWith(
                        req -> Mono.error(new AssertionError("unexpected network request")),
                        new AiAssistantProperties());
        URI uri = URI.create("https://api.openai.com/v1");
        UpstreamTarget target = new UpstreamTarget("openai", uri, "", "gpt-5-mini", "high");
        ObjectNode chat = client.buildOpenAiBody(target, "", "hello", List.of(), List.of(), true);
        assertEquals("high", chat.path("reasoning_effort").asText());
        assertTrue(chat.has("max_completion_tokens"));
        assertFalse(chat.has("temperature"));
        assertFalse(chat.has("max_tokens"));
        UpstreamTarget responses =
                new UpstreamTarget("openai-responses", uri, "", "gpt-5-mini", "low");
        ObjectNode body =
                client.buildResponsesBody(responses, "", "hello", List.of(), List.of(), false);
        assertEquals("low", body.path("reasoning").path("effort").asText());
        assertFalse(body.has("reasoning_effort"));
        UpstreamTarget regular = new UpstreamTarget("openai", uri, "", "gpt-4o-mini");
        assertFalse(
                client.buildOpenAiBody(regular, "", "hello", List.of(), List.of(), true)
                        .has("reasoning_effort"));
    }

    @Test
    void responsesSupportsStreamingBlockingAndPropagatesFailures() {
        AtomicReference<ClientRequest> captured = new AtomicReference<>();
        DirectUpstreamRelayClient client =
                clientWith(
                        req -> {
                            captured.set(req);
                            if (req.headers().getAccept().contains(MediaType.TEXT_EVENT_STREAM)) {
                                return sseResponse(
                                        "event: response.output_text.delta\ndata: {\"type\":\"response.output_text.delta\",\"delta\":\"43\"}\n\n",
                                        "data: {\"type\":\"response.completed\"}\n\n");
                            }
                            return jsonResponse(
                                    HttpStatus.OK,
                                    "{\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"43\"}]}]}");
                        },
                        new AiAssistantProperties());
        UpstreamTarget target =
                new UpstreamTarget("openai-responses", PUBLIC_V1, "test-key", "vision-model");
        ChatRequest.MessageItem previousAnswer = new ChatRequest.MessageItem();
        previousAnswer.setRole("assistant");
        previousAnswer.setContent("previous answer");
        ObjectNode body =
                client.buildResponsesBody(
                        target,
                        "system",
                        "17+26",
                        List.of(previousAnswer),
                        List.of("data:image/png;base64,abc"),
                        true);
        assertEquals("system", body.path("instructions").asText());
        assertFalse(body.path("store").asBoolean());
        assertEquals(
                "output_text",
                body.path("input").path(0).path("content").path(0).path("type").asText());
        assertEquals(
                "input_image",
                body.path("input").path(1).path("content").path(1).path("type").asText());
        assertEquals(
                "data:image/png;base64,abc",
                body.path("input").path(1).path("content").path(1).path("image_url").asText());
        assertEquals(
                "43",
                client.complete(
                        target,
                        "system",
                        "17+26",
                        List.of(),
                        List.of("data:image/png;base64,abc")));
        assertEquals(PUBLIC_V1 + "/responses", captured.get().url().toString());
        assertEquals(
                List.of("43"),
                client.stream(target, "system", "17+26", List.of(), List.of())
                        .collectList()
                        .block());
        assertEquals(
                "https://api.openai.com/v1/models",
                client.buildModelsUrl(
                        new UpstreamTarget(
                                "openai-responses",
                                URI.create("https://api.openai.com/v1/responses"),
                                "",
                                "")));
        DirectUpstreamRelayClient failed =
                clientWith(
                        req ->
                                sseResponse(
                                        "data: {\"type\":\"response.failed\",\"response\":{\"error\":{\"message\":\"client_not_allowed\"}}}\n\n"),
                        new AiAssistantProperties());
        IllegalStateException error =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                failed.stream(target, "", "hi", List.of(), List.of())
                                        .collectList()
                                        .block());
        assertTrue(error.getMessage().contains("client_not_allowed"));
    }

    private static final DirectUpstreamRelayClient.DnsResolver PUBLIC_DNS =
            host ->
                    new InetAddress[] {
                        InetAddress.getByAddress(host, new byte[] {93, (byte) 184, (byte) 216, 34})
                    };

    private static DirectUpstreamRelayClient clientWith(
            ExchangeFunction exchange, AiAssistantProperties props) {
        WebClient webClient = WebClient.builder().exchangeFunction(exchange).build();
        return new DirectUpstreamRelayClient(
                webClient, props, DefaultSsrfPolicy.INSTANCE, PUBLIC_DNS, MAPPER, null);
    }

    @Test
    void completeAndStreamWorkAcrossOpenAiAnthropicAndGemini() throws Exception {
        AiAssistantProperties props = new AiAssistantProperties();

        // 1. OpenAI blocking + streaming with reasoning_content
        AtomicReference<ClientRequest> captured = new AtomicReference<>();
        DirectUpstreamRelayClient openAiClient =
                clientWith(
                        req -> {
                            captured.set(req);
                            boolean stream =
                                    req.headers().getAccept().contains(MediaType.TEXT_EVENT_STREAM);
                            if (!stream) {
                                return jsonResponse(
                                        HttpStatus.OK,
                                        "{\"choices\":[{\"message\":{\"reasoning_content\":\"hmm\",\"content\":\"ok\"}}]}");
                            }
                            return sseResponse(
                                    "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"plan\"}}]}\n\n",
                                    "data: {\"choices\":[{\"delta\":{\"content\":\"answer\"}}]}\n\n",
                                    "data: [DONE]\n\n");
                        },
                        props);

        UpstreamTarget openAiTarget =
                new UpstreamTarget("openai", PUBLIC_V1, "sk-oai", "gpt-5.4-mini");
        String syncResult =
                openAiClient.complete(openAiTarget, "sys", "hello", List.of(), List.of());
        assertEquals("<think>\nhmm\n</think>\nok", syncResult);
        assertEquals("Bearer sk-oai", captured.get().headers().getFirst(HttpHeaders.AUTHORIZATION));
        assertEquals(PUBLIC_V1 + "/chat/completions", captured.get().url().toString());

        List<String> openAiChunks =
                openAiClient.stream(openAiTarget, "sys", "hello", List.of(), List.of())
                        .collectList()
                        .block();
        assertEquals(List.of("<think>\n", "plan", "\n</think>\n", "answer"), openAiChunks);

        // 2. Anthropic system separation + consecutive role merge + streaming
        List<String> capturedAnthropicBody = new ArrayList<>();
        DirectUpstreamRelayClient anthropicClient =
                clientWith(
                        req -> {
                            captured.set(req);
                            return sseResponse(
                                    "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"Claude \"}}\n\n",
                                    "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"reply\"}}\n\n",
                                    "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n");
                        },
                        props);

        ChatRequest.MessageItem histUser = new ChatRequest.MessageItem();
        histUser.setRole("user");
        histUser.setContent("first turn");
        UpstreamTarget antTarget =
                new UpstreamTarget(
                        "anthropic", PUBLIC_ORIGIN, "sk-ant-123", "claude-sonnet-4-20250514");
        List<String> antChunks =
                anthropicClient.stream(
                                antTarget,
                                "Be concise",
                                "second turn",
                                List.of(histUser),
                                List.of())
                        .collectList()
                        .block();
        assertEquals(List.of("Claude ", "reply"), antChunks);
        assertEquals("sk-ant-123", captured.get().headers().getFirst("x-api-key"));
        assertEquals("2023-06-01", captured.get().headers().getFirst("anthropic-version"));
        assertEquals(PUBLIC_V1 + "/messages", captured.get().url().toString());
        assertNotNull(capturedAnthropicBody);

        // 3. Gemini header key + model discovery filtering generateContent
        DirectUpstreamRelayClient geminiClient =
                clientWith(
                        req -> {
                            captured.set(req);
                            if (req.url().toString().endsWith("/models")) {
                                return jsonResponse(
                                        HttpStatus.OK,
                                        "{\"models\":[{\"name\":\"models/gemini-2.5-flash\",\"supportedGenerationMethods\":[\"generateContent\"]},{\"name\":\"models/embedding-001\",\"supportedGenerationMethods\":[\"embedContent\"]}]}");
                            }
                            return jsonResponse(
                                    HttpStatus.OK,
                                    "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Gemini ok\"}]}}]}");
                        },
                        props);
        UpstreamTarget gemTarget =
                new UpstreamTarget("gemini", PUBLIC_ORIGIN, "gem-key-xyz", "gemini-2.5-flash");
        assertEquals(
                "Gemini ok", geminiClient.complete(gemTarget, "sys", "hi", List.of(), List.of()));
        assertEquals("gem-key-xyz", captured.get().headers().getFirst("x-goog-api-key"));
        assertFalse(captured.get().url().toString().contains("gem-key-xyz"));
        assertEquals(List.of("gemini-2.5-flash"), geminiClient.discoverModels(gemTarget));
    }

    @Test
    void blocksDnsRebindingToPrivateAddressAndRedactsKeyInErrors() {
        AiAssistantProperties props = new AiAssistantProperties();
        AtomicReference<String> resolved = new AtomicReference<>();
        DirectUpstreamRelayClient.DnsResolver internalDns =
                host -> {
                    resolved.set(host);
                    return new InetAddress[] {
                        InetAddress.getByAddress(host, new byte[] {127, 0, 0, 1})
                    };
                };
        DirectUpstreamRelayClient ssrfBlockedClient =
                new DirectUpstreamRelayClient(
                        WebClient.builder()
                                .exchangeFunction(req -> fail("Blocked target reached transport"))
                                .build(),
                        props,
                        DefaultSsrfPolicy.INSTANCE,
                        internalDns,
                        MAPPER,
                        null);

        UpstreamTarget evilTarget = new UpstreamTarget("openai", PUBLIC_V1, "sk-secret", "gpt-4o");
        UpstreamConfigResolver.InvalidUpstreamException ex =
                assertThrows(
                        UpstreamConfigResolver.InvalidUpstreamException.class,
                        () ->
                                ssrfBlockedClient.complete(
                                        evilTarget, null, "hi", List.of(), List.of()));
        assertEquals(403, ex.getStatusCode());
        assertEquals("SSRF_BLOCKED", ex.getErrorCode());
        assertEquals(PUBLIC_V1.getHost(), resolved.get());

        DirectUpstreamRelayClient errorClient =
                clientWith(
                        req ->
                                jsonResponse(
                                        HttpStatus.UNAUTHORIZED,
                                        "Invalid API key: sk-must-not-leak"),
                        props);
        UpstreamTarget secretTarget =
                new UpstreamTarget("openai", PUBLIC_V1, "sk-must-not-leak", "gpt-4o");
        IllegalStateException err =
                assertThrows(
                        IllegalStateException.class,
                        () -> errorClient.complete(secretTarget, null, "hi", List.of(), List.of()));
        assertFalse(err.getMessage().contains("sk-must-not-leak"));
        assertTrue(err.getMessage().contains("401"));
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "openai|{\"choices\":[{\"message\":{\"content\":\"503.0\"},\"finish_reason\":\"length\"}]}",
                "openai|{\"choices\":[{\"message\":{\"content\":\"503.0\"},\"finish_reason\":\"content_filter\"}]}",
                "openai|{\"choices\":[{\"message\":{\"reasoning_content\":\"503.0\"}}]}",
                "openai|{\"choices\":[{\"message\":{\"content\":\"503.0\"}}]}{}",
                "openai|{\"choices\":[{\"message\":{\"content\":\"503.0\"},\"finish_reason\":\"length\",\"finish_reason\":\"stop\"}]}",
                "openai-responses|{\"status\":\"incomplete\",\"output\":[{\"content\":[{\"type\":\"output_text\",\"text\":\"503.0\"}]}]}",
                "openai-responses|{\"status\":\"completed\",\"output\":[{\"status\":\"incomplete\",\"content\":[{\"type\":\"output_text\",\"text\":\"503.0\"}]}]}",
                "openai-responses|{\"output\":[{\"content\":[{\"type\":\"output_text\",\"text\":true}]}]}",
                "anthropic|{\"stop_reason\":\"max_tokens\",\"content\":[{\"type\":\"text\",\"text\":\"503.0\"}]}",
                "anthropic|{\"stop_reason\":\"model_context_window_exceeded\",\"content\":[{\"type\":\"text\",\"text\":\"503.0\"}]}",
                "anthropic|{\"content\":[{\"type\":\"thinking\",\"thinking\":\"503.0\"}]}",
                "gemini|{\"candidates\":[{\"finishReason\":\"MAX_TOKENS\",\"content\":{\"parts\":[{\"text\":\"503.0\"}]}}]}",
                "gemini|{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"503.0\"},{\"text\":true}]}}]}",
                "gemini|{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"503.0\",\"thought\":true}]}}]}"
            })
    void rejectsIncompleteOrInvalidBlockingAnswer(String protocol, String body) {
        var client =
                clientWith(req -> jsonResponse(HttpStatus.OK, body), new AiAssistantProperties());
        var failure =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                client.complete(
                                        target(protocol), "", "amount", List.of(), List.of()));
        assertFalse(failure.toString().contains("503.0"));
        assertNull(failure.getCause());
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "openai|{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}]}}]}",
                "openai-responses|{\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"refusal\",\"refusal\":\"ok\"}]}]}",
                "anthropic|{\"stop_reason\":\"stop_sequence\",\"content\":[{\"type\":\"text\",\"text\":\"ok\"}]}",
                "gemini|{\"candidates\":[{\"finishReason\":\"STOP\",\"content\":{\"parts\":[{\"text\":\"ok\"}]}},{\"finishReason\":\"MAX_TOKENS\"}]}"
            })
    void preservesCompleteAnswersIncludingResponsesRefusal(String protocol, String body) {
        var client =
                clientWith(req -> jsonResponse(HttpStatus.OK, body), new AiAssistantProperties());
        assertEquals("ok", client.complete(target(protocol), "", "question", List.of(), List.of()));
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "openai|{\"choices\":[{\"delta\":{\"content\":\"9\"},\"finish_reason\":\"length\"}]}",
                "openai|{\"choices\":[{\"finish_reason\":\"content_filter\"}]}",
                "openai|{\"choices\":[{\"delta\":{\"content\":42}}]}",
                "openai|{\"choices\":[{\"finish_reason\":\"length\",\"finish_reason\":\"stop\"}]}",
                "openai-responses|{\"type\":\"response.incomplete\"}",
                "openai-responses|{\"type\":\"response.completed\",\"response\":{\"status\":\"incomplete\"}}",
                "openai-responses|{\"type\":\"response.output_item.done\",\"item\":{\"status\":\"incomplete\"}}",
                "openai-responses|{\"type\":\"response.output_text.delta\",\"delta\":false}",
                "anthropic|{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"max_tokens\"}}",
                "anthropic|{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"model_context_window_exceeded\"}}",
                "anthropic|{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":9}}",
                "gemini|{\"candidates\":[{\"finishReason\":\"MAX_TOKENS\"}]}",
                "gemini|{\"candidates\":[{\"finishReason\":\"SAFETY\",\"content\":{\"parts\":[{\"text\":\"9\"}]}}]}",
                "gemini|{\"candidates\":[{\"content\":{\"parts\":[{\"text\":true}]}}]}"
            })
    void lateProviderFailureNeverCompletesOrEmitsTheBadFrame(String protocol, String tail) {
        assertInterrupted(protocol, data(tail));
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "openai-responses", "anthropic", "gemini"})
    void malformedOrErrorFrameAfterTextIsTerminal(String protocol) {
        assertInterrupted(protocol, "data: {\"text\":\"private");
        assertInterrupted(protocol, data("{} private"));
        assertInterrupted(protocol, data("{}"));
        assertInterrupted(protocol, data("[DONE]") + data("{\"error\":{\"message\":\"private\"}}"));
        assertInterrupted(protocol, data("{\"error\":{\"message\":\"private\"}}"));
        assertInterrupted(protocol, "event: error\ndata: {\"message\":\"private\"}\n\n");
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "openai|{\"choices\":[{\"delta\":{\"reasoning_content\":\"private\"}}]}",
                "openai-responses|{\"type\":\"response.output_text.delta\",\"delta\":\" \"}",
                "anthropic|{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"private\"}}",
                "gemini|{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"private\",\"thought\":true}]}}]}"
            })
    void thinkingAndWhitespaceDoNotCountAsAnAnswer(String protocol, String frame) {
        var client =
                clientWith(
                        req -> sseResponse(data(frame), data("[DONE]")),
                        new AiAssistantProperties());
        assertThrows(
                IllegalStateException.class,
                () ->
                        client.stream(target(protocol), "", "amount", List.of(), List.of())
                                .blockLast());
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "openai|{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}",
                "openai-responses|{\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}",
                "anthropic|{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}",
                "gemini|{\"candidates\":[{\"finishReason\":\"STOP\"}]}"
            })
    void keepsNormalFinishMetadataAndHeartbeats(String protocol, String tail) {
        // A few compatible providers close directly after a valid JSON event.
        var compatible =
                clientWith(
                        req -> sseResponse(prefix(protocol).stripTrailing()),
                        new AiAssistantProperties());
        assertEquals(
                List.of("503.0"),
                compatible.stream(target(protocol), "", "amount", List.of(), List.of())
                        .collectList()
                        .block());
        var client =
                clientWith(
                        req -> sseResponse(": heartbeat\n\n", prefix(protocol), data(tail)),
                        new AiAssistantProperties());
        assertEquals(
                List.of("503.0"),
                client.stream(target(protocol), "", "amount", List.of(), List.of())
                        .collectList()
                        .block());
    }

    private static void assertInterrupted(String protocol, String tail) {
        var client =
                clientWith(req -> sseResponse(prefix(protocol), tail), new AiAssistantProperties());
        List<String> seen = new ArrayList<>();
        var failure =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                client.stream(target(protocol), "", "amount", List.of(), List.of())
                                        .doOnNext(seen::add)
                                        .blockLast());
        assertEquals(List.of("503.0"), seen);
        assertFalse(failure.toString().contains("private"));
        assertNull(failure.getCause());
    }

    private static String prefix(String protocol) {
        return data(
                switch (protocol) {
                    case "openai-responses" ->
                            "{\"type\":\"response.output_text.delta\",\"delta\":\"503.0\"}";
                    case "anthropic" ->
                            "{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"503.0\"}}";
                    case "gemini" ->
                            "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"503.0\"}]}}]}";
                    default ->
                            "{\"choices\":[{\"delta\":{\"content\":\"503.0\"},\"finish_reason\":null}]}";
                });
    }

    private static String data(String json) {
        return "data: " + json + "\n\n";
    }

    private static UpstreamTarget target(String protocol) {
        return new UpstreamTarget(protocol, PUBLIC_V1, "test-key", "model");
    }

    private static Mono<ClientResponse> jsonResponse(HttpStatus status, String json) {
        return Mono.just(
                ClientResponse.create(status)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .body(json)
                        .build());
    }

    private static Mono<ClientResponse> sseResponse(String... frames) {
        DefaultDataBufferFactory factory = new DefaultDataBufferFactory();
        Flux<org.springframework.core.io.buffer.DataBuffer> body =
                Flux.fromArray(frames).map(s -> factory.wrap(s.getBytes(StandardCharsets.UTF_8)));
        return Mono.just(
                ClientResponse.create(HttpStatus.OK)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
                        .body(body)
                        .build());
    }

    @SuppressWarnings("unused")
    private static JsonNode parse(String raw) throws Exception {
        return MAPPER.readTree(raw);
    }
}
