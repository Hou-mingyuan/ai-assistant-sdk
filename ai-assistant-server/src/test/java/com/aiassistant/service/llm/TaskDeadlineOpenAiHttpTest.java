package com.aiassistant.service.llm;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.execution.TaskDeadlineExceededException;
import com.aiassistant.execution.TaskExecutionControl;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.Test;

class TaskDeadlineOpenAiHttpTest {
    @Test
    void taskCancelsHeldRealHttpBeforeLocalTimeoutAndAllowsANewUncontrolledCall() throws Exception {
        try (var server = new MockWebServer();
                var worker = Executors.newSingleThreadExecutor()) {
            server.start();
            var settings = settings(server);
            var client = new OpenAiCompatibleChatClient(settings);
            try {
                server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
                var control = TaskExecutionControl.start(Duration.ofSeconds(30));
                var pending =
                        worker.submit(
                                () -> {
                                    try (var ignored = control.install()) {
                                        return assertThrows(
                                                TaskDeadlineExceededException.class,
                                                () ->
                                                        client.completeRaw(
                                                                request(), "synthetic-key"));
                                    }
                                });
                assertNotNull(server.takeRequest(3, TimeUnit.SECONDS));
                control.expire();
                assertEquals(
                        TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED,
                        pending.get(2, TimeUnit.SECONDS).reason());
                assertEquals(1, server.getRequestCount());
                server.enqueue(
                        new MockResponse()
                                .setHeader("Content-Type", "application/json")
                                .setBody(
                                        "{\"choices\":[{\"message\":{\"content\":\"recovered\"}}]}"));
                assertEquals("recovered", client.complete(request(), "another-key"));
                assertEquals(2, server.getRequestCount());
            } finally {
                client.destroy();
            }
        }
    }

    @Test
    void retryBackoffCannotStartAnotherRequestAfterTheOriginalTaskExpires() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var client = new OpenAiCompatibleChatClient(settings(server));
            try {
                // Initialize the HTTP resources before measuring a deliberately shorter backoff.
                server.enqueue(new MockResponse().setBody("warm"));
                assertEquals("warm", client.completeRaw(request(), "synthetic-key"));
                server.enqueue(new MockResponse().setResponseCode(503).setBody("busy"));
                server.enqueue(new MockResponse().setBody("must not be requested"));
                var control = TaskExecutionControl.start(Duration.ofMillis(100));
                try (var ignored = control.install()) {
                    var error =
                            assertThrows(
                                    TaskDeadlineExceededException.class,
                                    () -> client.completeRaw(request(), "synthetic-key"));
                    assertEquals(
                            TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED, error.reason());
                }
                assertEquals(
                        2, server.getRequestCount(), "only warmup and the initial 503 exchange");
            } finally {
                client.destroy();
            }
        }
    }

    private static AiAssistantProperties settings(MockWebServer server) {
        var settings = new AiAssistantProperties();
        settings.setBaseUrl(server.url("/v1").toString());
        settings.setTimeoutSeconds(30);
        settings.setLlmMaxRetries(3);
        return settings;
    }

    private static ObjectNode request() {
        var request = new ObjectMapper().createObjectNode().put("model", "controlled-model");
        request.putArray("messages").addObject().put("role", "user").put("content", "question");
        return request;
    }
}
