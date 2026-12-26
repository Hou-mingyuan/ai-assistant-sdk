package com.aiassistant.database;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.aiassistant.config.AiAssistantAuthFilter;
import java.sql.*;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** Real planning and result flow. The JDBC boundary is a deterministic fixture. */
class DatabasePermissionFlowTest {
    private static final String PLAN =
            """
        {"from":"orders","select":[{"column":"orders.amount","aggregate":"SUM","as":"订单金额"}]}
        """;
    private final Connection connection = mock(Connection.class);
    private final PreparedStatement query = mock(PreparedStatement.class);
    private final AtomicReference<String> sql = new AtomicReference<>();
    private final AtomicBoolean revoked = new AtomicBoolean();
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final AtomicInteger calls = new AtomicInteger();
    private final ResultSet answer = mock(ResultSet.class);
    private MockedStatic<DriverManager> driver;
    private DatabaseQuestions service;
    private static final String MULTIPLIED =
            """
       {"from":"orders","joins":["fk1"],"select":[
        {"column":"orders.amount","aggregate":"SUM","as":"订单金额"},
        {"column":"payments.amount","aggregate":"SUM","as":"收款金额"}],
        "filters":[{"column":"orders.id","op":">","value":10},{"column":"payments.amount","op":">","value":5}],
        "order":[{"as":"订单金额","direction":"DESC"}],"limit":8}
       """;
    private static final String REPAIRED =
            """
       {"from":"orders","preAggregates":[{"relation":"fk1","type":"INNER","as":"p",
        "select":[{"column":"payments.amount","aggregate":"SUM","as":"net"}],
        "filters":[{"column":"payments.amount","op":">","value":5}]}],
        "select":[{"column":"orders.amount","aggregate":"SUM","as":"订单金额"},
                  {"column":"p.net","aggregate":"SUM","as":"收款金额"}],
        "filters":[{"column":"orders.id","op":">","value":10}],
        "order":[{"as":"订单金额","direction":"DESC"}],"limit":8}
       """;

    @BeforeEach
    void openFixture() throws Exception {
        request.setAttribute(AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE, "red");
        request.setUserPrincipal(() -> "alice");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        var settings =
                new DatabaseQuerySettings(
                        "jdbc:postgresql://127.0.0.1:1/not_connected",
                        "reader",
                        null,
                        "scoped_orders",
                        "red",
                        List.of());
        service =
                new DatabaseQuestions(
                        settings,
                        new DatabaseAccessSettings(null, null),
                        subject -> {
                            calls.incrementAndGet();
                            if (revoked.get()) return null;
                            return DatabaseScopeSqlTest.grant(subject.tenantId(), subject.userId());
                        });
        driver = mockStatic(DriverManager.class);
        driver.when(() -> DriverManager.getConnection(eq(settings.url()), any(Properties.class)))
                .thenReturn(connection);
        when(connection.createStatement()).thenAnswer(invocation -> mock(Statement.class));
        when(connection.prepareStatement(anyString()))
                .thenAnswer(
                        invocation -> {
                            String candidate = invocation.getArgument(0);
                            if (candidate.contains("FROM pg_class"))
                                return metadata(
                                        new String[][] {
                                            {"orders", "id", "integer"},
                                            {"orders", "amount", "numeric"},
                                            {"orders", "owner_id", "text"},
                                            {"orders", "tenant_id", "text"},
                                            {"orders", "internal_note", "text"},
                                            {"payments", "order_id", "integer"},
                                            {"payments", "amount", "numeric"},
                                            {"payments", "owner_id", "text"},
                                            {"payments", "tenant_id", "text"},
                                            {"payroll", "salary", "numeric"}
                                        });
                            if (candidate.contains("FROM pg_constraint"))
                                return metadata(
                                        new String[][] {
                                            {"fk", "payments", "orders", "order_id", "id"}
                                        });
                            sql.set(candidate);
                            return query;
                        });
        var meta = mock(ResultSetMetaData.class);
        when(meta.getColumnCount()).thenReturn(1);
        when(meta.getColumnLabel(1)).thenReturn("订单金额");
        when(answer.getMetaData()).thenReturn(meta);
        when(answer.next()).thenReturn(true, false);
        when(answer.getString(1)).thenReturn("120.00");
        when(query.executeQuery()).thenReturn(answer);
    }

    private static PreparedStatement metadata(String[][] data) throws SQLException {
        var statement = mock(PreparedStatement.class);
        var result = mock(ResultSet.class);
        var row = new AtomicInteger(-1);
        when(statement.executeQuery()).thenReturn(result);
        when(result.next()).thenAnswer(i -> row.incrementAndGet() < data.length);
        when(result.getString(anyInt()))
                .thenAnswer(i -> data[row.get()][i.<Integer>getArgument(0) - 1]);
        return statement;
    }

    @AfterEach
    void closeFixture() {
        if (driver != null) driver.close();
        RequestContextHolder.resetRequestAttributes();
    }

    private static void assertPrivate(String view) {
        for (String hidden :
                List.of("payroll", "internal_note", "owner_id", "tenant_id", "alice", "salary"))
            assertFalse(view.contains(hidden), "Unexpected private field: " + hidden);
    }

    @Test
    void metadataAndRetrySeeOnlyTheScopedViewAndExecutionBindsTheSubject() throws SQLException {
        String catalog = service.answer("查库", "red", null, (p, q) -> fail("catalog must be local"));
        assertPrivate(catalog);
        assertTrue(catalog.contains("orders"));
        assertTrue(catalog.contains("fk1"));
        AtomicInteger attempt = new AtomicInteger();
        String result =
                service.answer(
                        "查库：汇总订单金额",
                        "red",
                        null,
                        (prompt, input) -> {
                            assertPrivate(prompt);
                            assertPrivate(input);
                            assertTrue(prompt.contains("orders"));
                            return attempt.getAndIncrement() == 0
                                    ? PLAN.replace("orders.amount", "orders.missing")
                                    : PLAN;
                        });
        assertEquals(2, attempt.get());
        assertTrue(result.contains("120.00"));
        assertPrivate(result);
        assertTrue(sql.get().contains("\"orders\".\"owner_id\""));
        assertTrue(sql.get().contains("\"orders\".\"tenant_id\""));
        assertFalse(sql.get().contains("alice"));
        verify(query).setObject(1, "alice", Types.OTHER);
        verify(query).setObject(2, "red", Types.OTHER);
        verify(query).executeQuery();
        assertTrue(calls.get() >= 5);
    }

    @Test
    void singleTableCorrectionCannotDiscardConditionsOrExposeHiddenSortFields() throws Exception {
        for (String change :
                List.of(
                        "\"filters\":[{\"column\":\"orders.id\",\"op\":\">\",\"value\":7}]",
                        "\"order\":[{\"as\":\"订单金额\",\"direction\":\"DESC\"}]",
                        "\"limit\":1",
                        "\"order\":[],\"filters\":null")) {
            String first =
                    PLAN.replace("orders.amount", "orders.missing")
                            .replace("\"select\":", change + ",\"select\":");
            var attempts = new AtomicInteger();
            var result =
                    service.answer(
                            "查库：只看指定范围的订单",
                            "red",
                            null,
                            (p, q) -> attempts.incrementAndGet() == 1 ? first : PLAN);
            assertTrue(result.contains("条件"));
            assertEquals(2, attempts.get());
        }
        var count = new AtomicInteger();
        var answer =
                service.answer(
                        "查库：只显示名称",
                        "red",
                        null,
                        (p, q) ->
                                count.incrementAndGet() == 1
                                        ? PLAN.replace("\"as\":", "\"hidden\":true,\"as\":")
                                        : PLAN);
        assertTrue(answer.contains("显示"));
        assertEquals(1, count.get());
        verify(query, never()).executeQuery();
    }

    @Test
    void rejectsDroppedOrChangedPostAggregationThresholdsOnRepair() throws Exception {
        String threshold = "\"having\":[{\"as\":\"收款金额\",\"op\":\">\",\"value\":85}],";
        var original = MULTIPLIED.replace("\"order\":", threshold + "\"order\":");
        for (String changed :
                List.of(
                        REPAIRED,
                        REPAIRED.replace(
                                "\"order\":", threshold.replace(":85", ":10") + "\"order\":"))) {
            var attempts = new AtomicInteger();
            var answer =
                    service.answer(
                            "查库：只看实收合计超过85元的组",
                            "red",
                            null,
                            (p, q) -> attempts.incrementAndGet() == 1 ? original : changed);
            assertTrue(answer.contains("汇总"));
            assertEquals(2, attempts.get());
        }
        verify(query, never()).executeQuery();
    }

    @Test
    void neverFallsBackToAnUnfilteredPlanWhenTheThresholdIsInvalid() throws Exception {
        var first =
                PLAN.replace(
                        "\"select\":",
                        "\"having\":[{\"as\":\"订单金额\",\"op\":\">\",\"value\":\"含税\"}],\"select\":");
        var attempts = new AtomicInteger();
        var answer =
                service.answer(
                        "查库：按合计筛选",
                        "red",
                        null,
                        (p, q) -> attempts.incrementAndGet() == 1 ? first : PLAN);
        assertTrue(answer.contains("汇总"));
        assertEquals(1, attempts.get());
        verify(query, never()).executeQuery();
    }

    @Test
    void holdsBothRowFiltersAndSummaryThresholdThroughJoinRepair() throws Exception {
        String threshold = "\"having\":[{\"as\":\"收款金额\",\"op\":\">\",\"value\":\"85.00\"}],";
        var attempts = new AtomicInteger();
        var answer =
                service.answer(
                        "查库：汇总后实收超过85元",
                        "red",
                        null,
                        (p, q) -> {
                            var source = attempts.incrementAndGet() == 1 ? MULTIPLIED : REPAIRED;
                            return source.replace("\"order\":", threshold + "\"order\":");
                        });
        assertTrue(answer.contains("120.00"));
        assertTrue(sql.get().contains(" HAVING SUM("));
        assertFalse(sql.get().contains("85.00"));
        verify(query).setObject(7, "85.00", Types.OTHER);
        verify(query).executeQuery();
    }

    @Test
    void correctionPreservesEachFilterAndDoesNotSendRowRestrictionsToThePlanner() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        var table =
                service.answer(
                        "查库：汇总两种金额",
                        "red",
                        null,
                        (p, q) -> {
                            assertPrivate(p);
                            assertPrivate(q);
                            if (attempts.incrementAndGet() == 1) return MULTIPLIED;
                            assertTrue(q.contains("重复累计"));
                            return REPAIRED;
                        });
        assertEquals(2, attempts.get());
        assertTrue(table.contains("120.00"));
        assertTrue(sql.get().contains(" JOIN (SELECT "));
        assertFalse(sql.get().contains("alice"));
        var params = List.of("alice", "red", "5", "alice", "red", "10");
        for (int i = 0; i < params.size(); i++)
            verify(query).setObject(i + 1, params.get(i), Types.OTHER);
        verify(query, times(1)).executeQuery();
    }

    @Test
    void anIncompleteRepairIsAQuestionNotAnAmountOrAThirdPlan() throws Exception {
        for (String second :
                List.of(
                        MULTIPLIED,
                        PLAN,
                        REPAIRED.replace("INNER", "LEFT"),
                        REPAIRED.replace("\"value\":5", "\"value\":7"),
                        REPAIRED.replace("\"value\":10", "\"value\":1"),
                        REPAIRED.replace("\"limit\":8", "\"limit\":9"),
                        REPAIRED.replace("DESC", "ASC"),
                        REPAIRED.replace(
                                "payments.amount\",\"aggregate\":\"SUM",
                                "payments.amount\",\"aggregate\":\"MAX"),
                        REPAIRED.replace("orders.amount", "orders.id"),
                        REPAIRED.replace("payments.amount", "payments.owner_id"),
                        "{\"describe\":\"orders\"}",
                        "not json",
                        "",
                        "{\"from\":\"orders\",\"from\":\"payments\"}")) {
            AtomicInteger attempts = new AtomicInteger();
            var clarification =
                    service.answer(
                            "查库：汇总两种金额",
                            "red",
                            null,
                            (p, q) -> attempts.incrementAndGet() == 1 ? MULTIPLIED : second);
            assertEquals(2, attempts.get());
            assertTrue(clarification.contains("重复"), second);
            assertFalse(
                    clarification.contains("fk1")
                            || clarification.contains("|")
                            || clarification.contains("SELECT"));
            assertPrivate(clarification);
        }
        assertNull(sql.get());
        verify(query, never()).executeQuery();
    }

    @Test
    void earlierValidationErrorsCannotDropRelationshipsOrFiltersOnRetry() throws Exception {
        for (String first :
                List.of(
                        MULTIPLIED.replace("\"订单金额\"", "\"total\""),
                        MULTIPLIED.replace("\"as\":\"订单金额\"", "\"distinct\":true,\"as\":\"订单金额\""),
                        MULTIPLIED.replace("\"orders.amount\"", "\"orders.unknown\""),
                        MULTIPLIED.replace("\"fk1\"", "\"fk_unknown\""),
                        MULTIPLIED.replace("\"limit\":8", "\"having\":[{\"value\":6}]"),
                        REPAIRED.replace("\"payments.amount\"", "\"payments.unknown\""))) {
            var attempts = new AtomicInteger();
            String result =
                    service.answer(
                            "查库：满足两个门槛的订单金额与实收",
                            "red",
                            null,
                            (p, q) -> attempts.incrementAndGet() == 1 ? first : PLAN);
            assertTrue(result.contains("重复"), first + " returned " + result);
            assertTrue(attempts.get() <= 2);
        }
        assertNull(sql.get());
        verify(query, never()).executeQuery();
    }

    @Test
    void malformedOriginalFiltersNeverBecomeAnUnfilteredRetry() throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        for (String invalid :
                List.of(
                        "\"只统计本月\"",
                        "null",
                        "{}",
                        "[\"昨天\"]",
                        "[false]",
                        "[{}]",
                        "[{\"column\":\"payments.owner_id\",\"op\":\"=\",\"value\":\"other\"}]",
                        "[{\"column\":\"orders.id\",\"op\":\"=\",\"value\":1},null]")) {
            var first = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(MULTIPLIED);
            first.set("filters", json.readTree(invalid));
            var next = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(REPAIRED);
            next.remove("filters");
            ((com.fasterxml.jackson.databind.node.ObjectNode) next.at("/preAggregates/0"))
                    .remove("filters");
            var attempts = new AtomicInteger();
            var answer =
                    service.answer(
                            "查库：只统计本月",
                            "red",
                            null,
                            (p, q) ->
                                    attempts.incrementAndGet() == 1
                                            ? first.toString()
                                            : next.toString());
            assertTrue(answer.contains("重复"));
            assertEquals(1, attempts.get());
        }
        verify(query, never()).executeQuery();
    }

    @Test
    void decimalThresholdsKeepEveryCentBeforeAndAfterARepair() throws Exception {
        var attempts = new AtomicInteger();
        var response =
                service.answer(
                        "查库：只要超过指定金额的订单和收款",
                        "red",
                        null,
                        (p, q) ->
                                (attempts.incrementAndGet() == 1 ? MULTIPLIED : REPAIRED)
                                        .replace("\"value\":5", "\"value\":9007199254740992.01")
                                        .replace("\"value\":10", "\"value\":100.0"));
        assertEquals(2, attempts.get());
        assertTrue(response.contains("120.00"));
        verify(query).setObject(3, "9007199254740992.01", Types.OTHER);
        verify(query).setObject(6, "100", Types.OTHER);
        verify(query).executeQuery();
    }

    @Test
    void refusesAPennyDifferenceEvenForLargeValues() throws Exception {
        var attempts = new AtomicInteger();
        var response =
                service.answer(
                        "查库：仅汇总门槛以上的金额",
                        "red",
                        null,
                        (p, q) ->
                                attempts.incrementAndGet() == 1
                                        ? MULTIPLIED.replace(
                                                "\"value\":5", "\"value\":9007199254740992.01")
                                        : REPAIRED.replace(
                                                "\"value\":5", "\"value\":9007199254740992.02"));
        assertEquals(2, attempts.get());
        assertTrue(response.contains("重复"));
        verify(query, never()).executeQuery();
    }

    @Test
    void unknownConditionsCannotDisappearFromARepair() throws Exception {
        for (String first :
                List.of(
                        MULTIPLIED.replace(
                                "\"limit\":8", "\"limit\":8,\"having\":[{\"value\":12}]"),
                        MULTIPLIED.replace(
                                "\"limit\":8",
                                "\"limit\":8,\"additionalFilters\":{\"year\":2025}"))) {
            var attempts = new AtomicInteger();
            String result =
                    service.answer(
                            "查库：只统计筛选范围",
                            "red",
                            null,
                            (p, q) -> attempts.incrementAndGet() == 1 ? first : REPAIRED);
            assertTrue(result.contains("重复"));
        }
        verify(query, never()).executeQuery();
    }

    @Test
    void keepsTheExistenceRequirementEvenWithoutChildFilters() throws Exception {
        var first =
                MULTIPLIED.replace(
                        ",{\"column\":\"payments.amount\",\"op\":\">\",\"value\":5}", "");
        var corrected =
                REPAIRED.replace(
                        "\"filters\":[{\"column\":\"payments.amount\",\"op\":\">\",\"value\":5}]",
                        "\"filters\":[]");
        for (String next :
                List.of(
                        corrected.replace("INNER", "LEFT"),
                        corrected.replace("\"type\":\"INNER\",", ""))) {
            var attempts = new AtomicInteger();
            var result =
                    service.answer(
                            "查库：只有收款的订单",
                            "red",
                            null,
                            (p, q) -> attempts.incrementAndGet() == 1 ? first : next);
            assertEquals(2, attempts.get());
            assertTrue(result.contains("重复"));
        }
        verify(query, never()).executeQuery();
    }

    @Test
    void anUnspecifiedCountCannotBeReinterpretedOnRetry() throws Exception {
        var ambiguous =
                MULTIPLIED.replace(
                        "\"orders.amount\",\"aggregate\":\"SUM\"", "\"*\",\"aggregate\":\"COUNT\"");
        var attempts = new AtomicInteger();
        var response =
                service.answer(
                        "查库：总共有几条",
                        "red",
                        null,
                        (p, q) -> attempts.incrementAndGet() == 1 ? ambiguous : PLAN);
        assertEquals(1, attempts.get());
        assertTrue(response.contains("重复"));
        verify(query, never()).executeQuery();
    }

    @Test
    void revocationDuringCorrectionStopsBeforeTheQuery() throws Exception {
        var attempts = new AtomicInteger();
        assertThrows(
                SecurityException.class,
                () ->
                        service.answer(
                                "查库：汇总两种金额",
                                "red",
                                null,
                                (p, q) -> {
                                    if (attempts.incrementAndGet() == 1) return MULTIPLIED;
                                    revoked.set(true);
                                    return REPAIRED;
                                }));
        assertEquals(2, attempts.get());
        assertNull(sql.get());
        verify(query, never()).executeQuery();
    }

    @Test
    void noCatalogOrPlannerAfterRevocation() {
        revoked.set(true);
        assertThrows(
                SecurityException.class, () -> service.answer("查库", "red", null, (p, q) -> fail()));
        verifyNoInteractions(connection);
    }

    @Test
    void revokedDuringPlanningDoesNotReachTheReaderOrRetry() throws SQLException {
        AtomicInteger attempts = new AtomicInteger();
        assertThrows(
                SecurityException.class,
                () ->
                        service.answer(
                                "查库：订单金额",
                                "red",
                                null,
                                (p, q) -> {
                                    attempts.incrementAndGet();
                                    revoked.set(true);
                                    return PLAN;
                                }));
        assertEquals(1, attempts.get());
        assertNull(sql.get());
        verify(query, never()).executeQuery();
    }

    @Test
    void aChangedSubjectCannotContinueTheFirstPlan() {
        assertThrows(
                SecurityException.class,
                () ->
                        service.answer(
                                "查库：订单金额",
                                "red",
                                null,
                                (p, q) -> {
                                    request.setUserPrincipal(() -> "bob");
                                    return PLAN;
                                }));
        assertNull(sql.get());
    }

    @Test
    void revocationAppliesToDescriptionsAndClarifications() {
        for (String json :
                List.of(
                        "{\"describe\":\"orders\"}",
                        "{\"describe\":\"*\"}",
                        "{\"clarify\":\"选择年份\"}")) {
            revoked.set(false);
            assertThrows(
                    SecurityException.class,
                    () ->
                            service.answer(
                                    "/db 订单",
                                    "red",
                                    null,
                                    (p, q) -> {
                                        revoked.set(true);
                                        return json;
                                    }));
        }
        assertNull(sql.get());
    }

    @Test
    void anInvalidPlanCannotSelectOrDescribePrivateColumns() {
        for (String json :
                List.of(
                        PLAN.replace("orders.amount", "orders.internal_note"),
                        "{\"describe\":\"payroll\"}",
                        PLAN.replace("\"orders\"", "\"payroll\""))) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> service.answer("/db 订单", "red", null, (p, q) -> json));
        }
        assertNull(sql.get());
    }

    @Test
    void revocationBeforeStatementExecutionStopsRead() throws SQLException {
        doAnswer(
                        i -> {
                            revoked.set(true);
                            return null;
                        })
                .when(query)
                .setMaxRows(anyInt());
        assertThrows(
                SecurityException.class,
                () -> service.answer("/db 订单", "red", null, (p, q) -> PLAN));
        verify(query, never()).executeQuery();
    }

    @Test
    void revocationDuringResultReadingDiscardsTheCompletedTable() throws SQLException {
        when(answer.getString(1))
                .thenAnswer(
                        i -> {
                            revoked.set(true);
                            return "private-after-revocation";
                        });
        SecurityException error =
                assertThrows(
                        SecurityException.class,
                        () -> service.answer("查库：订单金额", "red", null, (p, q) -> PLAN));
        assertFalse(error.getMessage().contains("private-after-revocation"));
        verify(answer).close();
        verify(query).close();
    }
}
