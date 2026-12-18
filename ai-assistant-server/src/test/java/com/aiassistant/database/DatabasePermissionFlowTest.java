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
