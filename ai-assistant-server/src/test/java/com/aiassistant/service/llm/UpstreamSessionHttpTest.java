package com.aiassistant.service.llm;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.aiassistant.audit.ProviderAttemptObservation;
import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.memory.ConversationMemory;
import com.aiassistant.model.ChatRequest;
import com.aiassistant.service.LlmService;
import com.aiassistant.tool.ToolDefinition;
import com.aiassistant.tool.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;
import reactor.test.publisher.TestPublisher;

class UpstreamSessionHttpTest {
    private static final String FIRST =
            "data: {\"choices\":[{\"delta\":{\"content\":\"first\"}}]}\n\n";
    private static final String DONE = "data: [DONE]\n\n";
    private static final String USAGE =
            "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":2,\"total_tokens\":13}}\n\n";
    private static final Duration LIMIT = Duration.ofSeconds(10);
    private final MockWebServer server = new MockWebServer();
    private final ConversationMemory memory = new ConversationMemory();
    private final AiAssistantProperties props = new AiAssistantProperties();
    private OpenAiCompatibleChatClient client;

    @BeforeEach
    void start() throws IOException {
        server.start();
        props.setBaseUrl(server.url("/v1").toString());
        props.setApiKey("test-key");
        props.setModel("test-model");
        props.setTimeoutSeconds(4);
        props.setLlmMaxRetries(2);
        client = new OpenAiCompatibleChatClient(props);
    }

    @AfterEach
    void stop() throws IOException {
        client.destroy();
        server.shutdown();
    }

    private LlmService service(ChatCompletionClient provider, ToolRegistry tools) {
        return LlmService.builder()
                .properties(props)
                .chatCompletionClient(provider)
                .memoryProvider(id -> memory)
                .toolRegistry(tools)
                .build();
    }

    private Flux<String> chat(ChatCompletionClient provider) {
        return service(provider, null)
                .chatStream("question", List.of(), null, null, null, "session");
    }

    private static final String PARTIAL =
            """
            {"choices":[{"message":{"content":"private partial"},"finish_reason":"length"}]}
            """;
    private static final String ANSWER =
            """
            {"choices":[{"message":{"content":"confirmed"}}]}
            """;
    private static final String CALL =
            """
            {"choices":[{"finish_reason":"tool_calls","message":{"content":null,
             "tool_calls":[{"id":"lookup-1","type":"function",
             "function":{"name":"lookup","arguments":"{}"}}]}}]}
            """;

    private void enqueueJson(String body) {
        server.enqueue(
                new MockResponse().setHeader("Content-Type", "application/json").setBody(body));
    }

    @Test
    void failedTurnIsAbsentFromTheNextRequestAndMemory() throws Exception {
        var service = service(client, null);
        String question = "请安排 2026-12-28 的 17 人会议";
        enqueue(FIRST + "data: {\"error\":\"private\"}\n\n");
        enqueue("data: {\"choices\":[{\"delta\":{\"content\":\"confirmed\"}}]}\n\n" + DONE);
        StepVerifier.create(
                        service.chatStream(
                                "aborted-question", List.of(), null, null, null, "session"))
                .expectNext("first")
                .expectError(IllegalStateException.class)
                .verify(LIMIT);
        assertTrue(memory.getShortTermHistory().isEmpty());
        var history =
                memory.getShortTermHistory().stream()
                        .map(
                                entry -> {
                                    var message = new ChatRequest.MessageItem();
                                    message.setRole(entry.role());
                                    message.setContent(entry.content());
                                    return message;
                                })
                        .toList();
        assertEquals(
                "confirmed",
                service.chatStream(question, history, null, null, null, "session")
                        .blockLast(LIMIT));
        assertEquals(2, server.getRequestCount());
        assertTrue(server.takeRequest().getBody().readUtf8().contains("aborted-question"));
        var messages =
                new ObjectMapper()
                        .readTree(server.takeRequest().getBody().readUtf8())
                        .path("messages");
        assertEquals(question, messages.path(messages.size() - 1).path("content").textValue());
        assertFalse(messages.toString().contains("aborted-question"));
        assertFalse(messages.toString().contains("\"first\""));
        for (var message : messages) assertNotEquals("assistant", message.path("role").textValue());
        assertEquals(
                List.of(question, "confirmed"),
                memory.getShortTermHistory().stream()
                        .map(ConversationMemory.MemoryEntry::content)
                        .toList());
    }

    @Test
    void newSubscriptionCannotAppendToAnAbortedAnswer() {
        enqueue(FIRST + "data: {\"error\":\"private\"}\n\n");
        enqueue(FIRST + DONE);
        var stream = chat(client);
        StepVerifier.create(stream)
                .expectNext("first")
                .expectError(IllegalStateException.class)
                .verify(LIMIT);
        StepVerifier.create(stream).expectNext("first").expectComplete().verify(LIMIT);
        assertEquals(2, memory.getShortTermHistory().size());
        assertEquals("first", memory.getShortTermHistory().getLast().content());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                PARTIAL,
                "{\"error\":{\"message\":\"private\"}}",
                "{\"choices\":[{\"message\":{\"content\":\"private\"},\"finish_reason\":\"content_filter\"}]}",
                "{\"choices\":[{\"message\":{\"content\":42}}]}",
                "{\"choices\":[]}",
                "{\"choices\": private",
                ANSWER + " private",
                "{\"choices\":[{\"message\":{\"content\":\"private\"},\"finish_reason\":\"length\",\"finish_reason\":\"stop\"}]}"
            })
    void invalidBlockingAnswerCannotEnterMemory(String body) {
        enqueueJson(body);
        enqueueJson(ANSWER);
        var service = service(client, null);
        var error =
                assertThrows(
                        IllegalStateException.class,
                        () -> service.chat("question", List.of(), null, null, null, "session"));
        assertFalse(error.getMessage().contains("private"));
        assertNull(error.getCause());
        assertTrue(memory.getShortTermHistory().isEmpty());
        assertEquals(1, server.getRequestCount());
        assertEquals("confirmed", service.chat("next", List.of(), null, null, null, "session"));
        assertEquals(2, memory.getShortTermHistory().size());
    }

    @Test
    void defaultProviderRejectsIncompleteChatWhileRawTransportPreservesEnvelope() {
        props.setProvider("openai");
        var provider = new ProviderAwareChatCompletionClient(props);
        try {
            enqueueJson(PARTIAL);
            enqueueJson(PARTIAL);
            var service = service(provider, null);
            assertThrows(
                    IllegalStateException.class,
                    () -> service.chat("question", List.of(), null, null, null, "session"));
            assertTrue(memory.getShortTermHistory().isEmpty());
            assertEquals(
                    PARTIAL,
                    provider.completeRaw(JsonNodeFactory.instance.objectNode(), "test-key"));
        } finally {
            provider.destroy();
        }
    }

    @Test
    void invalidToolBatchCannotExecuteItsFirstCall() throws Exception {
        var tool = lookup();
        var service = service(client, new ToolRegistry(List.of(tool)));
        var batch = new ObjectMapper().readTree(CALL);
        var calls =
                (com.fasterxml.jackson.databind.node.ArrayNode)
                        batch.at("/choices/0/message/tool_calls");
        calls.addObject()
                .put("id", "lookup-2")
                .putObject("function")
                .put("name", "lookup")
                .put("arguments", "{private");
        enqueueJson(batch.toString());
        enqueueJson(ANSWER);
        var error =
                assertThrows(
                        IllegalStateException.class,
                        () -> service.chat("question", List.of(), null, null, null, "session"));
        assertFalse(error.getMessage().contains("private"));
        verify(tool, org.mockito.Mockito.never()).execute(any());
        assertTrue(memory.getShortTermHistory().isEmpty());
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void directTextDoesNotAcceptExplicitTruncation() {
        enqueueJson(PARTIAL);
        assertThrows(
                IllegalStateException.class,
                () -> client.complete(JsonNodeFactory.instance.objectNode(), "test-key"));
        assertEquals(1, server.getRequestCount());
    }

    private ToolDefinition lookup() throws Exception {
        var tool = mock(ToolDefinition.class);
        when(tool.name()).thenReturn("lookup");
        when(tool.description()).thenReturn("test lookup");
        when(tool.parametersSchema())
                .thenReturn(JsonNodeFactory.instance.objectNode().put("type", "object"));
        when(tool.execute(any())).thenReturn("lookup-result");
        return tool;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void validToolCallRunsOnceButIncompleteFollowUpNeverCommits(boolean streaming)
            throws Exception {
        var tool = lookup();
        var service = service(client, new ToolRegistry(List.of(tool)));
        enqueueJson(CALL);
        enqueueJson(PARTIAL);
        if (streaming) {
            StepVerifier.create(
                            service.chatStream("question", List.of(), null, null, null, "session"))
                    .expectNextMatches(chunk -> chunk.contains("<tool_call>"))
                    .expectNextMatches(chunk -> chunk.contains("lookup-result"))
                    .expectError(IllegalStateException.class)
                    .verify(LIMIT);
        } else {
            assertThrows(
                    IllegalStateException.class,
                    () -> service.chat("question", List.of(), null, null, null, "session"));
        }
        verify(tool).execute(any());
        assertTrue(memory.getShortTermHistory().isEmpty());
        assertEquals(2, server.getRequestCount());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void completedToolAnswerKeepsOnlyFinalText(boolean streaming) throws Exception {
        var tool = lookup();
        var service = service(client, new ToolRegistry(List.of(tool)));
        enqueueJson(CALL);
        enqueueJson(ANSWER);
        String answer =
                streaming
                        ? service.chatStream("question", List.of(), null, null, null, "session")
                                .blockLast(LIMIT)
                        : service.chat("question", List.of(), null, null, null, "session");
        assertEquals("confirmed", answer);
        verify(tool).execute(any());
        assertEquals(2, server.getRequestCount());
        assertEquals(2, memory.getShortTermHistory().size());
        assertEquals("confirmed", memory.getShortTermHistory().getLast().content());
    }

    @Test
    void reasoningIsVisibleDuringStreamingButNotStoredAsAnAnswer() {
        String reasoning =
                "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"private\"}}]}\n\n";
        enqueue(reasoning + DONE);
        enqueue(reasoning + FIRST + DONE);
        assertEquals(List.of("<think>private</think>"), chat(client).collectList().block(LIMIT));
        assertTrue(memory.getShortTermHistory().isEmpty());
        assertEquals("first", chat(client).blockLast(LIMIT));
        assertEquals("first", memory.getShortTermHistory().getLast().content());
    }

    private void enqueue(String body) {
        server.enqueue(
                new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "data: {\"error\":{\"message\":\"private\"}}",
                "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"cancelled\"}]}",
                "data: {\"choices\":[{\"delta\":{\"error\":\"private\"}}]}",
                "event: error\ndata: {\"message\":\"private\"}",
                "data: {\"choices\": private",
                "data: {\"choices\":[{\"delta\":{\"content\":42}}]}",
                "data: {\"choices\":[{\"finish_reason\":\"length\",\"finish_reason\":\"stop\"}]}",
                "data: {\"choices\":[]} private",
                "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"length\"}]}",
                "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"content_filter\"}]}"
            })
    void partialFailureDoesNotRetryOrCommit(String frame) {
        enqueue(FIRST + frame + "\n\n" + DONE);
        enqueue(FIRST + DONE);
        var signals = chat(client).materialize().collectList().block(LIMIT);
        assertNotNull(signals);
        assertEquals("first", signals.getFirst().get());
        assertAll(
                () -> assertTrue(signals.getLast().isOnError(), signals.toString()),
                () -> assertFalse(signals.toString().contains("private")),
                () -> assertEquals(1, server.getRequestCount()),
                () -> assertEquals(List.of(), memory.getShortTermHistory()));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                DONE,
                "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" + USAGE + DONE
            })
    void recordsOnlyTextOnOrdinaryCompletion(String end) {
        enqueue(FIRST + end);
        assertEquals(List.of("first"), chat(client).collectList().block(LIMIT));
        assertEquals(2, memory.getShortTermHistory().size());
        assertEquals("first", memory.getShortTermHistory().getLast().content());
    }

    @Test
    void malformedFirstFrameIsNotRetriedOrExposed() {
        enqueue("data: {private\n\n");
        enqueue(FIRST + DONE);
        var failure =
                assertThrows(IllegalStateException.class, () -> chat(client).blockLast(LIMIT));
        assertFalse(failure.getMessage().contains("private"));
        assertNull(failure.getCause());
        assertEquals(1, server.getRequestCount());
        assertTrue(memory.getShortTermHistory().isEmpty());
    }

    @Test
    void cancellationDoesNotCommit() {
        enqueue(FIRST + FIRST + DONE);
        assertEquals("first", chat(client).take(1).blockLast(LIMIT));
        assertTrue(memory.getShortTermHistory().isEmpty());
    }

    @Test
    void usageWithoutAnAnswerDoesNotCommit() {
        enqueue(USAGE + DONE);
        assertEquals(List.of(), chat(client).collectList().block(LIMIT));
        assertTrue(memory.getShortTermHistory().isEmpty());
    }

    @Test
    void observedFailureKeepsUsageAndReportsOneFailedAttempt() {
        enqueue(FIRST + USAGE + "data: {\"error\":\"private\"}\n\n");
        var observations = new ArrayList<ProviderAttemptObservation>();
        var stream =
                client.completeStreamObserved(
                        JsonNodeFactory.instance.objectNode(), "test-key", observations::add);
        StepVerifier.create(stream)
                .expectNext("first")
                .expectError(IllegalStateException.class)
                .verify(LIMIT);
        assertEquals(1, observations.size());
        assertEquals(ProviderAttemptObservation.Outcome.FAILURE, observations.getFirst().outcome());
        assertNotNull(observations.getFirst().usage());
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void slowConsumerCannotCommitAnAnswerWithDroppedChunks() {
        var upstream = mock(ChatCompletionClient.class);
        var source = TestPublisher.<String>create();
        when(upstream.completeStream(any(), any())).thenReturn(source.flux());
        StepVerifier.create(chat(upstream), 0)
                .then(
                        () -> {
                            for (int i = 0; i < 300; i++) source.next(String.valueOf(i));
                            source.complete();
                        })
                .thenRequest(300)
                .thenConsumeWhile(value -> true)
                .expectErrorMatches(Exceptions::isOverflow)
                .verify(LIMIT);
        assertTrue(memory.getShortTermHistory().isEmpty());
    }
}
