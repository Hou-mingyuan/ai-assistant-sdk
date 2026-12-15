package com.aiassistant.service.llm;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.config.TaskExecutionProperties;
import com.aiassistant.execution.ChatExecutionBoundary;
import com.aiassistant.execution.TaskExecutionRunner;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;
import reactor.netty.resources.ConnectionProvider;

/** An opaque provider's empty/error signal is not evidence that its private work has exited. */
class NativeChatHttpProviderBoundaryTest {
    @ParameterizedTest(name = "terminal={0}")
    @ValueSource(strings = {"empty", "opaque-failure", "scheduler-rejection"})
    void unknownProviderTerminalsCannotReturnTheAdmission(String terminal) throws Exception {
        var calls = new AtomicInteger();
        ConnectionProvider provider =
                (config, observer, address, resolver) -> {
                    calls.incrementAndGet();
                    return switch (terminal) {
                        case "empty" -> Mono.empty();
                        case "scheduler-rejection" ->
                                Mono.error(
                                        new RejectedExecutionException(
                                                "private event loop rejected handoff"));
                        default -> Mono.error(new IllegalStateException("opaque provider failed"));
                    };
                };
        var settings = new TaskExecutionProperties();
        settings.setEnabled(true);
        settings.setChatEnabled(true);
        settings.setWorkers(1);
        settings.setQueueCapacity(0);
        settings.setTimeout(Duration.ofSeconds(30));
        try (var runner = new TaskExecutionRunner(settings)) {
            var properties = new AiAssistantProperties();
            properties.setBaseUrl("http://opaque-native-provider.test/v1");
            properties.setLlmMaxRetries(0);
            var client =
                    new OpenAiCompatibleChatClient(properties, provider, UnaryOperator.identity());
            try {
                var lease = new ChatExecutionBoundary(runner).admit(Instant.EPOCH);
                var request = new ObjectMapper().createObjectNode().put("model", "opaque-test");
                request.putArray("messages").addObject().put("role", "user").put("content", "q");
                assertThrows(
                        IllegalStateException.class,
                        () -> lease.call(() -> client.completeRaw(request, "test-key")));
                assertEquals(1, calls.get(), "unknown failure must not replay the request");
                assertThrows(
                        RejectedExecutionException.class,
                        () -> new ChatExecutionBoundary(runner).admit(Instant.EPOCH));
                lease.cancel();
                assertThrows(
                        RejectedExecutionException.class,
                        () -> new ChatExecutionBoundary(runner).admit(Instant.EPOCH),
                        "logical cancellation cannot acknowledge an opaque provider's exit");
            } finally {
                client.destroy();
            }
        }
    }
}
