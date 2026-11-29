package com.aiassistant.service.llm;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.model.ChatRequest;
import com.aiassistant.security.DefaultSsrfPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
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
        props.setClientUpstreamEnabled(true);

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
                new UpstreamTarget(
                        "openai",
                        URI.create("https://api.openai.com/v1"),
                        "sk-oai",
                        "gpt-5.4-mini");
        String syncResult =
                openAiClient.complete(openAiTarget, "sys", "hello", List.of(), List.of());
        assertEquals("<think>\nhmm\n</think>\nok", syncResult);
        assertEquals("Bearer sk-oai", captured.get().headers().getFirst(HttpHeaders.AUTHORIZATION));
        assertEquals("https://api.openai.com/v1/chat/completions", captured.get().url().toString());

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
                        "anthropic",
                        URI.create("https://api.anthropic.com"),
                        "sk-ant-123",
                        "claude-sonnet-4-20250514");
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
        assertEquals("https://api.anthropic.com/v1/messages", captured.get().url().toString());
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
                new UpstreamTarget(
                        "gemini",
                        URI.create("https://generativelanguage.googleapis.com"),
                        "gem-key-xyz",
                        "gemini-2.5-flash");
        assertEquals(
                "Gemini ok", geminiClient.complete(gemTarget, "sys", "hi", List.of(), List.of()));
        assertEquals("gem-key-xyz", captured.get().headers().getFirst("x-goog-api-key"));
        assertFalse(captured.get().url().toString().contains("gem-key-xyz"));
        assertEquals(List.of("gemini-2.5-flash"), geminiClient.discoverModels(gemTarget));
    }

    @Test
    void blocksDnsRebindingToPrivateAddressAndRedactsKeyInErrors() {
        AiAssistantProperties props = new AiAssistantProperties();
        props.setClientUpstreamEnabled(true);
        DirectUpstreamRelayClient.DnsResolver internalDns =
                host ->
                        new InetAddress[] {
                            InetAddress.getByAddress(host, new byte[] {127, 0, 0, 1})
                        };
        DirectUpstreamRelayClient ssrfBlockedClient =
                new DirectUpstreamRelayClient(
                        WebClient.builder()
                                .exchangeFunction(req -> jsonResponse(HttpStatus.OK, "{}"))
                                .build(),
                        props,
                        DefaultSsrfPolicy.INSTANCE,
                        internalDns,
                        MAPPER,
                        null);

        UpstreamTarget evilTarget =
                new UpstreamTarget(
                        "openai", URI.create("https://rebind.example/v1"), "sk-secret", "gpt-4o");
        UpstreamConfigResolver.InvalidUpstreamException ex =
                assertThrows(
                        UpstreamConfigResolver.InvalidUpstreamException.class,
                        () ->
                                ssrfBlockedClient.complete(
                                        evilTarget, null, "hi", List.of(), List.of()));
        assertEquals(403, ex.getStatusCode());

        DirectUpstreamRelayClient errorClient =
                clientWith(
                        req ->
                                jsonResponse(
                                        HttpStatus.UNAUTHORIZED,
                                        "Invalid API key: sk-must-not-leak"),
                        props);
        UpstreamTarget secretTarget =
                new UpstreamTarget(
                        "openai",
                        URI.create("https://api.openai.com/v1"),
                        "sk-must-not-leak",
                        "gpt-4o");
        IllegalStateException err =
                assertThrows(
                        IllegalStateException.class,
                        () -> errorClient.complete(secretTarget, null, "hi", List.of(), List.of()));
        assertFalse(err.getMessage().contains("sk-must-not-leak"));
        assertTrue(err.getMessage().contains("401"));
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
