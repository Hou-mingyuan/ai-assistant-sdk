package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.aiassistant.execution.TaskDeadlineExceededException;
import com.aiassistant.execution.TaskExecutionControl;
import com.aiassistant.knowledge.embedding.EmbeddingProvider;
import com.aiassistant.observability.ExecutionProgress;
import com.aiassistant.service.LlmService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

class KnowledgeDocumentAnswerTest {
    private static final KnowledgeModels.Scope OWNER =
            new KnowledgeModels.Scope("default", "reader");
    private static final String PATH =
            "/ai-assistant/knowledge/documents/{id}/versions/{version}/answer";
    private static final String ASK =
            """
        {"collection":"reports","question":"本期营业收入","limit":1,"asOf":"2025-08-10"}
        """;
    private final KnowledgeProperties options = new KnowledgeProperties();
    private final LlmService model = mock(LlmService.class);
    private final AtomicReference<String> payload = new AtomicReference<>();
    @TempDir Path directory;
    private KnowledgeService service;
    private KnowledgeAnswerService answers;
    private MockMvc http;
    private String id;
    private String other;

    @BeforeEach
    void setUp() {
        options.setDirectory(directory.toString());
        service =
                new KnowledgeService(options, new FileKnowledgeStore(options, new ObjectMapper()));
        answers = new KnowledgeAnswerService(service, model, null, options);
        http =
                MockMvcBuilders.standaloneSetup(
                                new KnowledgeAnswerController(
                                        answers,
                                        KnowledgeIdentityResolver.authenticatedPrincipal()))
                        .build();
        id = service.ingest(OWNER, "reports", "chosen.txt", "营业收入为 123 元。", null).id();
        other =
                service.ingest(OWNER, "reports", "skip.txt", "本期营业收入。本期营业收入 987 元，另外提供独立分红。", null)
                        .id();
        when(model.answerKnowledge(anyString(), anyString(), any(), any()))
                .thenAnswer(
                        call -> {
                            payload.set(call.getArgument(1));
                            return "123 元[来源1]";
                        });
    }

    private KnowledgeDocumentRef selected() {
        return new KnowledgeDocumentRef(id, 1);
    }

    @Test
    void selectedStatementUsesTheRequestedDateAndKeepsUntrustedLabelsOutOfInstructions()
            throws Exception {
        String table =
                "单位：万元\n"
                        + "项目 | 2024年12月31日 | 增加 | 处置 | 2025年12月31日\n"
                        + "设备 | 50 | 8 | 2 | 56\n合计 | 98 | 12 | 5 | 105\n"
                        + "Document-specific text 7654321";
        var document = service.ingest(OWNER, "reports", "设备.txt", table, null);
        doReturn("设备期末余额为 56 万元。[来源1]")
                .when(model)
                .answerKnowledge(anyString(), anyString(), any(), any());

        http.perform(
                        post(PATH, document.id(), document.version())
                                .principal(() -> "reader")
                                .contentType("application/json")
                                .content(ASK.replace("本期营业收入", "设备期末余额是多少？")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.groundingStatus").value("evidence_provided_unverified"))
                .andExpect(jsonPath("$.evidence.length()").value(1))
                .andExpect(jsonPath("$.evidence[0].text").value(table))
                .andExpect(
                        jsonPath("$.answer").value(org.hamcrest.Matchers.containsString("56 万元")));

        verify(model)
                .answerKnowledge(
                        argThat(
                                system ->
                                        system.contains("closing balance")
                                                && system.contains("原始单位")
                                                && !system.contains("7654321")),
                        contains("7654321"),
                        any(),
                        any());
    }

    @Test
    void returningAMovementInsteadOfTheClosingBalanceHidesOnlyTheGeneratedResponse()
            throws Exception {
        String table = "单位：万元\n项目 | 期初余额 | 增加 | 处置 | 期末余额\n合计 | 98 | 12 | 5 | 105";
        var report = service.ingest(OWNER, "reports", "余额.txt", table, null);
        doReturn("期末余额为 7 万元。[来源1]", "期末余额为 105 万元。[来源1]")
                .when(model)
                .answerKnowledge(anyString(), anyString(), any(), any());
        var query =
                post(PATH, report.id(), report.version())
                        .principal(() -> "reader")
                        .contentType("application/json")
                        .content(ASK.replace("本期营业收入", "期末余额合计是多少？"));
        http.perform(query)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.groundingStatus").value("insufficient_support"))
                .andExpect(jsonPath("$.modelCalled").value(true))
                .andExpect(jsonPath("$.claims").isEmpty())
                .andExpect(jsonPath("$.evidence[0].text").value(table))
                .andExpect(jsonPath("$.answer").value(org.hamcrest.Matchers.containsString("净变动")))
                .andExpect(
                        jsonPath("$.answer")
                                .value(
                                        org.hamcrest.Matchers.not(
                                                org.hamcrest.Matchers.containsString("7 万元"))));
        verify(model).answerKnowledge(anyString(), contains("tableFocus"), any(), any());
        http.perform(query)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.groundingStatus").value("evidence_provided_unverified"))
                .andExpect(
                        jsonPath("$.answer").value(org.hamcrest.Matchers.containsString("105 万元")));
        verify(model, times(2)).answerKnowledge(anyString(), contains("tableFocus"), any(), any());
    }

    @Test
    void selectedTableChecksEachDateAndKeepsEvidenceForAManualRetry() throws Exception {
        String table = "单位：万元\n项目 | 2025年4月30日 | 调整额 | 2025年8月31日\n应收款 | 50 | 12 | 62";
        var report = service.ingest(OWNER, "reports", "应收款.txt", table, null);
        doReturn("2025年8月31日为12万元，2025年4月30日为50万元。[来源1]", "2025年4月30日为50万元，2025年8月31日为62万元。[来源1]")
                .when(model)
                .answerKnowledge(anyString(), anyString(), any(), any());
        var query =
                post(PATH, report.id(), report.version())
                        .principal(() -> "reader")
                        .contentType("application/json")
                        .content(ASK.replace("本期营业收入", "表中2025年8月31日列和4月30日列的应收款分别是多少？"));
        http.perform(query)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.groundingStatus").value("insufficient_support"))
                .andExpect(jsonPath("$.claims").isEmpty())
                .andExpect(jsonPath("$.evidence[0].text").value(table))
                .andExpect(
                        jsonPath("$.answer")
                                .value(
                                        org.hamcrest.Matchers.not(
                                                org.hamcrest.Matchers.containsString("12万元"))));
        verify(model).answerKnowledge(anyString(), contains("otherDate"), any(), any());
        http.perform(query)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.groundingStatus").value("evidence_provided_unverified"))
                .andExpect(
                        jsonPath("$.answer").value(org.hamcrest.Matchers.containsString("62万元")));
        verify(model, times(2)).answerKnowledge(anyString(), contains("otherDate"), any(), any());
    }

    @Test
    void doesNotPublishAnAmountWithoutTheSelectedTablesScale() throws Exception {
        String table = "单位：万元\n项目 | 本期 | 上期\n营业收入 | 356 | 210";
        var report = service.ingest(OWNER, "reports", "本期.txt", table, null);
        doReturn("营业收入为356元。[来源1]", "营业收入为356万元。[来源1]")
                .when(model)
                .answerKnowledge(anyString(), anyString(), any(), any());
        var query =
                post(PATH, report.id(), report.version())
                        .principal(() -> "reader")
                        .contentType("application/json")
                        .content(ASK.replace("本期营业收入", "本期营业收入是多少？"));
        http.perform(query)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.modelCalled").value(true))
                .andExpect(jsonPath("$.groundingStatus").value("insufficient_support"))
                .andExpect(jsonPath("$.claims").isArray())
                .andExpect(jsonPath("$.claims").isEmpty())
                .andExpect(jsonPath("$.evidence.length()").value(1))
                .andExpect(jsonPath("$.evidence[0].text").value(table))
                .andExpect(jsonPath("$.answer").value(org.hamcrest.Matchers.containsString("单位")))
                .andExpect(
                        jsonPath("$.answer")
                                .value(
                                        org.hamcrest.Matchers.not(
                                                org.hamcrest.Matchers.containsString("356元"))))
                .andExpect(jsonPath("$.refinement.sourceListStart").isNumber());
        verify(model, times(1)).answerKnowledge(anyString(), anyString(), any(), any());
        http.perform(query)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.groundingStatus").value("evidence_provided_unverified"))
                .andExpect(
                        jsonPath("$.answer").value(org.hamcrest.Matchers.containsString("356万元")));
        verify(model, times(2)).answerKnowledge(anyString(), anyString(), any(), any());
    }

    @Test
    void filtersBeforeRankingAndNeverUsesAnotherFileWhenTheFirstHasNoHits() throws Exception {
        http.perform(
                        post(PATH, id, 1)
                                .principal(() -> "reader")
                                .contentType("application/json")
                                .content(ASK))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.modelCalled").value(true))
                .andExpect(jsonPath("$.evidence.length()").value(1))
                .andExpect(jsonPath("$.evidence[0].documentId").value(id))
                .andExpect(jsonPath("$.evidence[0].version").value(1))
                .andExpect(jsonPath("$.evidence[0].text").value("营业收入为 123 元。"));
        assertTrue(payload.get().contains("123"));
        assertFalse(payload.get().contains("987") || payload.get().contains("skip.txt"));
        payload.set(null);
        http.perform(
                        post(PATH, id, 1)
                                .principal(() -> "reader")
                                .contentType("application/json")
                                .content(ASK.replace("本期营业收入", "独立分红")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.modelCalled").value(false))
                .andExpect(jsonPath("$.answer").value(org.hamcrest.Matchers.containsString("所选资料")))
                .andExpect(jsonPath("$.evidence").isEmpty());
        assertNull(payload.get());
        assertEquals(
                other,
                service.searchForAnswer(OWNER, "reports", "独立分红", 1)
                        .evidence()
                        .getFirst()
                        .documentId());
    }

    @Test
    void checksIdentityBeforeResolutionAndDoesNotRevealOtherUsersVersions() throws Exception {
        http.perform(
                        post(PATH, id, 1)
                                .header("X-User-Id", "reader")
                                .contentType("application/json")
                                .content(ASK))
                .andExpect(status().isUnauthorized());
        http.perform(
                        post(PATH, id, 99)
                                .principal(() -> "other")
                                .contentType("application/json")
                                .content(ASK))
                .andExpect(status().isNotFound());
        http.perform(
                        post(PATH, id, 99)
                                .principal(() -> "reader")
                                .contentType("application/json")
                                .content(ASK.replace("reports", "elsewhere")))
                .andExpect(status().isNotFound());
        for (String value : List.of("0", "01", "1.5", "2147483648", "-1")) {
            http.perform(
                            post(PATH, id, value)
                                    .principal(() -> "reader")
                                    .contentType("application/json")
                                    .content(ASK))
                    .andExpect(status().isBadRequest());
        }
        for (String value : List.of("", " ", "x".repeat(513))) {
            http.perform(
                            post(PATH, id, 1)
                                    .principal(() -> "reader")
                                    .contentType("application/json")
                                    .content(ASK.replace("本期营业收入", value)))
                    .andExpect(status().isBadRequest());
        }
        assertThrows(
                ResponseStatusException.class,
                () ->
                        answers.answer(
                                new KnowledgeModels.Scope("other", "reader"),
                                "reports",
                                "营业收入",
                                2,
                                null,
                                null,
                                null,
                                selected()));
        verifyNoInteractions(model);
    }

    @Test
    void aChangedOrDeletedSelectionCannotFallBackToTheCollection() throws Exception {
        var current = service.ingest(OWNER, "reports", "chosen.txt", "营业收入为 456 元。", id);
        assertEquals(2, current.version());
        http.perform(
                        post(PATH, id, 1)
                                .principal(() -> "reader")
                                .contentType("application/json")
                                .content(ASK))
                .andExpect(status().isConflict());
        assertTrue(service.delete(OWNER, "reports", id));
        http.perform(
                        post(PATH, id, 2)
                                .principal(() -> "reader")
                                .contentType("application/json")
                                .content(ASK))
                .andExpect(status().isNotFound());
        verifyNoInteractions(model);
    }

    @Test
    void rechecksTheVersionAfterTheProviderCompletes() {
        when(model.answerKnowledge(anyString(), anyString(), any(), any()))
                .thenAnswer(
                        call -> {
                            service.ingest(OWNER, "reports", "chosen.txt", "营业收入为 321 元。", id);
                            return "123 元[来源1]";
                        });
        var failure =
                assertThrows(
                        ResponseStatusException.class,
                        () ->
                                answers.answer(
                                        OWNER, "reports", "营业收入", 3, null, null, null, selected()));
        assertEquals(409, failure.getStatusCode().value());
        assertFalse(failure.getMessage().contains("123"));
    }

    @Test
    void refusesANonApplicableVersionAndStillChecksConflictingPoliciesOutsideIt() {
        var t = new KnowledgePolicy("travel", "2025-06-01", "2026-01-01");
        var policy = service.ingest(OWNER, "rules", "priority.md", "差旅餐补 300 元。", null, t);
        var focus = new KnowledgeDocumentRef(policy.id(), policy.version());
        var early = answers.answer(OWNER, "rules", "差旅餐补", 2, null, null, "2025-01-01", focus);
        assertFalse(early.modelCalled());
        assertTrue(early.evidence().isEmpty());
        service.ingest(
                OWNER,
                "rules",
                "conflict.md",
                "差旅餐补 400 元。",
                null,
                new KnowledgePolicy("travel", "2025-07-01", "2026-01-01"));
        var conflict = answers.answer(OWNER, "rules", "差旅餐补", 2, null, null, "2025-08-10", focus);
        assertEquals("policy_conflict", conflict.groundingStatus());
        assertTrue(conflict.evidence().isEmpty());
        verifyNoInteractions(model);
    }

    @Test
    void applyingEmployeeAndDateConditionsCannotDiscardTheDocument() {
        var date = new KnowledgeApplicability("2025-08-10", null).within(selected());
        var filter = KnowledgeEmployeeAudience.resolve("正式员工").apply(date);
        assertEquals(selected(), filter.document());
        assertTrue(
                service.searchWithContext(OWNER, "reports", "独立分红", 1, filter)
                        .evidence()
                        .isEmpty());
        var compared = KnowledgeEmployeeAudience.resolve("比较正式员工与试用期员工").apply(date);
        assertEquals(selected(), compared.document());
        assertTrue(compared.declaredAudienceRequired());
    }

    @Test
    void cancellationWhenAnInapplicableSearchFinishesStillWins() {
        var task = TaskExecutionControl.start(Duration.ofSeconds(30));
        var inactive = new KnowledgeApplicability("2025-08-10", 2025).within(selected());
        try (var binding = task.install();
                var observer =
                        ExecutionProgress.attach(
                                event -> {
                                    if (event.stage() == ExecutionProgress.Stage.RETRIEVAL
                                            && event.state() == ExecutionProgress.State.FINISHED)
                                        task.cancel();
                                })) {
            var cancelled =
                    assertThrows(
                            TaskDeadlineExceededException.class,
                            () ->
                                    service.searchForAnswerApplicable(
                                            OWNER, "reports", "营业收入", 1, inactive));
            assertEquals(TaskDeadlineExceededException.Reason.CLIENT_CANCELLED, cancelled.reason());
        }
        verifyNoInteractions(model);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aHostIdentityChangeStopsDispatchOrPublication(boolean beforeDispatch) throws Exception {
        var active = new AtomicReference<>(OWNER);
        var different = new KnowledgeModels.Scope("another-tenant", "reader");
        var endpoint =
                MockMvcBuilders.standaloneSetup(
                                new KnowledgeAnswerController(answers, ignored -> active.get()))
                        .build();
        when(model.answerKnowledge(anyString(), anyString(), any(), any()))
                .thenAnswer(
                        call -> {
                            active.set(different);
                            return "123 元[来源1]";
                        });
        try (var progress =
                ExecutionProgress.attach(
                        event -> {
                            if (beforeDispatch
                                    && event.stage() == ExecutionProgress.Stage.RETRIEVAL
                                    && event.state() == ExecutionProgress.State.FINISHED)
                                active.set(different);
                        })) {
            endpoint.perform(post(PATH, id, 1).contentType("application/json").content(ASK))
                    .andExpect(status().isForbidden())
                    .andExpect(
                            content()
                                    .string(
                                            org.hamcrest.Matchers.not(
                                                    org.hamcrest.Matchers.containsString("123"))));
        }
        verify(model, times(beforeDispatch ? 0 : 1))
                .answerKnowledge(anyString(), anyString(), any(), any());
    }

    @Test
    void documentAndCollectionVectorCachesCannotPolluteOneAnother() {
        var calls = new ArrayList<String>();
        var embedding =
                new EmbeddingProvider() {
                    public Model model() {
                        return new Model("demo", "local", "one", 2);
                    }

                    public List<List<Double>> embed(List<String> texts) {
                        calls.addAll(texts);
                        return texts.stream()
                                .map(s -> s.contains("123") ? List.of(.1, .9) : List.of(1d, 0d))
                                .toList();
                    }
                };
        options.setRetrievalMode("hybrid");
        options.getEmbedding().setDimensions(2);
        var hybrid =
                new KnowledgeService(
                        options, new FileKnowledgeStore(options, new ObjectMapper()), embedding);
        var day = new KnowledgeApplicability("2025-08-10", null);
        var one = day.within(selected());
        var two = day.within(new KnowledgeDocumentRef(other, 1));
        assertEquals(
                id,
                hybrid.searchWithContext(OWNER, "reports", "营业收入", 1, one)
                        .evidence()
                        .getFirst()
                        .documentId());
        assertFalse(calls.stream().anyMatch(s -> s.contains("987")));
        assertEquals(
                other,
                hybrid.searchWithContext(OWNER, "reports", "独立分红", 1, day)
                        .evidence()
                        .getFirst()
                        .documentId());
        assertTrue(calls.stream().anyMatch(s -> s.contains("987")));
        for (int i = 0; i < 2; i++) {
            assertTrue(
                    hybrid.searchWithContext(OWNER, "reports", "本期营业收入", 5, one).evidence().stream()
                            .allMatch(selected()::matches));
            assertEquals(
                    other,
                    hybrid.searchWithContext(OWNER, "reports", "本期营业收入", 1, two)
                            .evidence()
                            .getFirst()
                            .documentId());
        }
        assertThrows(IllegalArgumentException.class, () -> one.within(two.document()));
        calls.clear();
        var denied = new KnowledgeModels.Scope("default", "unknown");
        assertThrows(
                ResponseStatusException.class,
                () -> hybrid.searchWithContext(denied, "reports", "问", 1, one));
        assertTrue(calls.isEmpty());
    }
}
