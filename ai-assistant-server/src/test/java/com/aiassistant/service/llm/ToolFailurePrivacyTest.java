package com.aiassistant.service.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import com.aiassistant.service.OpenAiResponseParser;
import com.aiassistant.tool.ToolDefinition;
import com.aiassistant.tool.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class ToolFailurePrivacyTest {
    private static final String PRIVATE_DETAIL = "synthetic-private-host-record-42";
    private static final String REQUEST =
            """
            {"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant",
              "tool_calls":[{"id":"c1","type":"function","function":{"name":"lookup","arguments":"{}"}}]}}]}
            """;
    private static final String DONE =
            """
            {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"done"}}]}
            """;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedToolDoesNotDiscloseHostDiagnostics(boolean streaming, CapturedOutput output)
            throws Exception {
        var mapper = new ObjectMapper();
        var body = mapper.createObjectNode().put("model", "local");
        body.putArray("messages");
        var tool = mock(ToolDefinition.class);
        when(tool.name()).thenReturn("lookup");
        when(tool.execute(any())).thenThrow(new IllegalStateException(PRIVATE_DETAIL));
        var registry = new ToolRegistry(List.of(tool));
        var post = new ResponsePostProcessor(null, null, new OpenAiResponseParser(mapper));
        var client = mock(ChatCompletionClient.class);
        var nextBody = new AtomicReference<ObjectNode>();
        when(client.completeRaw(any(), anyString()))
                .thenAnswer(
                        invocation -> {
                            ObjectNode sent = invocation.getArgument(0);
                            if (sent.path("messages").isEmpty()) return REQUEST;
                            nextBody.set(sent.deepCopy());
                            return DONE;
                        });
        String visible;
        if (streaming) {
            var loop = new StreamingToolCallingLoop(registry, client, post, mapper, 3, 1000);
            visible =
                    String.join(
                            "",
                            loop.stream(body, "local", null)
                                    .collectList()
                                    .block(Duration.ofSeconds(5)));
        } else {
            var loop = new ToolCallingLoop(registry, client, post, mapper, 3);
            visible = loop.execute(body, REQUEST, "local");
        }
        verify(tool).execute(any());
        assertThat(visible).contains("done").doesNotContain(PRIVATE_DETAIL);
        var reply = nextBody.get().path("messages").get(1);
        assertThat(reply.path("tool_call_id").asText()).isEqualTo("c1");
        assertThat(reply.path("content").asText())
                .startsWith("Error:")
                .doesNotContain(PRIVATE_DETAIL);
        assertThat(output.getAll()).doesNotContain(PRIVATE_DETAIL);
    }
}
