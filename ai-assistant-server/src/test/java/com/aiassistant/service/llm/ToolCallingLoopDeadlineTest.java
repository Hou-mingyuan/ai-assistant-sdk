package com.aiassistant.service.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.aiassistant.execution.TaskDeadlineExceededException;
import com.aiassistant.execution.TaskExecutionControl;
import com.aiassistant.service.OpenAiResponseParser;
import com.aiassistant.tool.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ToolCallingLoopDeadlineTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void terminalFirstToolCannotRunSecondToolOrFollowupEvenAfterClearingInterrupt(
            boolean clientCancelled, boolean throwsAfterTerminal) throws Exception {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        var calls = new AtomicInteger();
        var client = mock(ChatCompletionClient.class);
        var tools = mock(ToolRegistry.class);
        doAnswer(
                        invocation -> {
                            calls.incrementAndGet();
                            if (clientCancelled) control.cancel();
                            else control.expire();
                            Thread.interrupted();
                            if (throwsAfterTerminal) throw new IOException("late host error");
                            return "late tool result";
                        })
                .when(tools)
                .execute(anyString(), any());
        try (var ignored = control.install()) {
            var failure =
                    assertThrows(
                            TaskDeadlineExceededException.class,
                            () -> loop(tools, client).execute(body(), twoTools(), "key"));
            assertThat(failure.reason())
                    .isEqualTo(
                            clientCancelled
                                    ? TaskDeadlineExceededException.Reason.CLIENT_CANCELLED
                                    : TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED);
        }
        assertThat(calls).hasValue(1);
        verifyNoInteractions(client);
        assertThat(TaskExecutionControl.current()).isNull();
    }

    @Test
    void wrappedTypedToolFailureRemainsTerminalWithoutAnAmbientControl() throws Exception {
        var terminal =
                new TaskDeadlineExceededException(
                        TaskDeadlineExceededException.Reason.DEADLINE_EXCEEDED);
        var calls = new AtomicInteger();
        var tools = mock(ToolRegistry.class);
        var client = mock(ChatCompletionClient.class);
        doAnswer(
                        invocation -> {
                            calls.incrementAndGet();
                            throw new IOException("host wrapper", terminal);
                        })
                .when(tools)
                .execute(anyString(), any());
        assertThat(
                        assertThrows(
                                TaskDeadlineExceededException.class,
                                () -> loop(tools, client).execute(body(), twoTools(), "key")))
                .isSameAs(terminal);
        assertThat(calls).hasValue(1);
        verifyNoInteractions(client);
    }

    @Test
    void alreadyTerminatedControlDoesNotEvenInspectToolRegistry() {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        control.expire();
        var tools = mock(ToolRegistry.class);
        var client = mock(ChatCompletionClient.class);
        try (var ignored = control.install()) {
            assertThrows(
                    TaskDeadlineExceededException.class,
                    () -> loop(tools, client).execute(body(), twoTools(), "key"));
        }
        verifyNoInteractions(tools, client);
    }

    @Test
    void lateFollowupCannotRecordUsageOrReturnSuccess() throws Exception {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        var tools = mock(ToolRegistry.class);
        doAnswer(invocation -> "tool result").when(tools).execute(anyString(), any());
        var client = mock(ChatCompletionClient.class);
        doAnswer(
                        invocation -> {
                            control.expire();
                            return finalResponse();
                        })
                .when(client)
                .completeRaw(any(), anyString());
        var records = new AtomicInteger();
        var post =
                new ResponsePostProcessor(null, null, new OpenAiResponseParser(MAPPER)) {
                    @Override
                    public int[] extractAndRecord(String raw, String model) {
                        records.incrementAndGet();
                        return new int[] {1, 1};
                    }
                };
        try (var ignored = control.install()) {
            assertThrows(
                    TaskDeadlineExceededException.class,
                    () ->
                            new ToolCallingLoop(tools, client, post, MAPPER, 3)
                                    .execute(body(), twoTools(), "key"));
        }
        assertThat(records).hasValue(0);
    }

    @Test
    void ordinaryToolFailureStillAllowsRemainingToolsAndFollowup() throws Exception {
        var control = TaskExecutionControl.start(Duration.ofSeconds(30));
        var tools = mock(ToolRegistry.class);
        var calls = new AtomicInteger();
        doAnswer(
                        invocation -> {
                            if (calls.incrementAndGet() == 1) throw new IOException("tool failed");
                            return "second tool result";
                        })
                .when(tools)
                .execute(anyString(), any());
        var client = mock(ChatCompletionClient.class);
        doAnswer(invocation -> finalResponse()).when(client).completeRaw(any(), anyString());
        try (var ignored = control.install()) {
            assertThat(loop(tools, client).execute(body(), twoTools(), "key")).isEqualTo("answer");
            control.check();
        }
        assertThat(calls).hasValue(2);
    }

    private static ToolCallingLoop loop(ToolRegistry tools, ChatCompletionClient client) {
        return new ToolCallingLoop(
                tools,
                client,
                new ResponsePostProcessor(null, null, new OpenAiResponseParser(MAPPER)),
                MAPPER,
                3);
    }

    private static ObjectNode body() {
        var body = MAPPER.createObjectNode().put("model", "fixture");
        body.putArray("messages");
        return body;
    }

    private static String twoTools() {
        var root = MAPPER.createObjectNode();
        var choice = root.putArray("choices").addObject().put("finish_reason", "tool_calls");
        var calls = choice.putObject("message").putArray("tool_calls");
        for (int i = 0; i < 2; i++) {
            calls.addObject()
                    .put("id", "call-" + i)
                    .putObject("function")
                    .put("name", "tool-" + i)
                    .put("arguments", "{}");
        }
        return root.toString();
    }

    private static String finalResponse() {
        return "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"answer\"}}]}";
    }
}
