package com.aiassistant.controller;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.database.DatabaseQuerySettings;
import com.aiassistant.database.DatabaseQuestions;
import com.aiassistant.model.ChatRequest;
import com.aiassistant.model.ModelCapabilityRegistry;
import com.aiassistant.service.LlmService;
import com.aiassistant.service.UrlFetchService;
import com.aiassistant.service.llm.ChatCompletionClient;
import com.aiassistant.stats.UsageStats;
import com.aiassistant.tool.ToolRegistry;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class DatabaseAccessHttpTest {
    private final AiAssistantProperties props = new AiAssistantProperties();
    private final UrlFetchService urls = mock(UrlFetchService.class);
    private final ChatCompletionClient model = mock(ChatCompletionClient.class);
    private final UsageStats stats = new UsageStats();
    private final LlmService llm;
    private final AiAssistantController controller;

    DatabaseAccessHttpTest() {
        props.setModel("test-model");
        llm =
                new LlmService(
                        props, urls, model, null, new ToolRegistry(List.of()), null, null, null);
        var db =
                new DatabaseQuestions(
                        new DatabaseQuerySettings(
                                "jdbc:postgresql://127.0.0.1:1/not_connected",
                                "isolated_reader",
                                null,
                                "scoped_orders",
                                "default",
                                List.of()));
        ReflectionTestUtils.setField(llm, "databaseQuestions", db);
        controller =
                new AiAssistantController(llm, stats, urls, props, new ModelCapabilityRegistry());
    }

    @Test
    void blockedQueryHasAnExplicitForbiddenResponseAndDoesNotSearchTheWeb() throws Exception {
        var mvc =
                MockMvcBuilders.standaloneSetup(controller)
                        .addPlaceholderValue("ai-assistant.context-path", "/ai-assistant")
                        .build();
        mvc.perform(
                        post("/ai-assistant/chat")
                                .contentType(MediaType.APPLICATION_JSON)
                                .header("X-User-Id", "alice")
                                .content(
                                        """
                {"action":"chat","text":"查库：统计我的订单金额","webSearch":true,"sessionId":"same"}
                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("DATABASE_PERMISSION_ERROR"));
        verifyNoInteractions(urls, model);
    }

    @Test
    void bothStreamContractsDistinguishPermissionDenialFromProviderErrors() {
        var request = new ChatRequest();
        request.setAction("chat");
        request.setText("/db 统计订单");
        request.setWebSearch(true);
        var compatibility =
                controller.stream(request).getBody().collectList().block(Duration.ofSeconds(5));
        assertNotNull(compatibility);
        assertEquals(1, compatibility.size());
        assertTrue(compatibility.getFirst().strip().startsWith("[DATABASE_PERMISSION_ERROR]"));
        var typed =
                new SseStreamController(llm, stats, props)
                        .sse(request)
                        .getBody()
                        .collectList()
                        .block(Duration.ofSeconds(5));
        assertNotNull(typed);
        assertEquals(1, typed.size());
        assertEquals("error", typed.getFirst().event());
        assertTrue(typed.getFirst().data().contains("[DATABASE_PERMISSION_ERROR]"));
        verifyNoInteractions(urls, model);
    }
}
