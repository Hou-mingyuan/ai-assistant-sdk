package com.aiassistant.database;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.aiassistant.config.AiAssistantAuthFilter;
import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.config.TenantContext;
import com.aiassistant.knowledge.KnowledgeIdentityResolver;
import com.aiassistant.service.LlmService;
import com.aiassistant.service.UrlFetchService;
import com.aiassistant.service.llm.ChatCompletionClient;
import com.aiassistant.tool.ToolRegistry;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class DatabaseBoundaryTest {
    private final DatabaseQuerySettings settings =
            new DatabaseQuerySettings(
                    "jdbc:postgresql://127.0.0.1:1/not_connected",
                    "isolated_reader",
                    null,
                    "shop",
                    "red",
                    List.of());

    @AfterEach
    void cleanup() {
        RequestContextHolder.resetRequestAttributes();
        TenantContext.clear();
    }

    private static MockHttpServletRequest principal(String user) {
        var request = new MockHttpServletRequest();
        request.setAttribute(AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE, "red");
        request.setUserPrincipal(() -> user);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        return request;
    }

    @Test
    void enablingAReaderDoesNotGrantEveryUserItsWholeCatalog() {
        principal("alice");
        try (var drivers = mockStatic(DriverManager.class)) {
            var db = new DatabaseQuestions(settings);
            assertThrows(
                    SecurityException.class,
                    () -> db.answer("查库", "red", null, (p, q) -> fail("must not call planner")));
            drivers.verifyNoInteractions();
        }
    }

    private DatabaseAccessSettings access(String userColumn) {
        return new DatabaseAccessSettings(
                null,
                Map.of(
                        "orders",
                        new DatabaseAccessSettings.Table(
                                Set.of("amount"), "tenant_id", userColumn)));
    }

    @Test
    void clientHeadersCannotGrantATenantOrAUser() {
        var request = new MockHttpServletRequest();
        request.addHeader("X-Tenant-Id", "red");
        request.addHeader("X-User-Id", "alice");
        request.addHeader("X-AI-Token", "synthetic-not-a-verified-tenant");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        var db = new DatabaseQuestions(settings, access("owner_id"), null);
        try (var drivers = mockStatic(DriverManager.class)) {
            assertThrows(
                    SecurityException.class, () -> db.answer("查库", "red", null, (p, q) -> fail()));
            request.setUserPrincipal(() -> "alice");
            assertThrows(
                    SecurityException.class, () -> db.answer("查库", "red", null, (p, q) -> fail()));
            request.setAttribute(AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE, "blue");
            assertThrows(
                    SecurityException.class, () -> db.answer("查库", "red", null, (p, q) -> fail()));
            request.setAttribute(AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE, "red");
            assertThrows(
                    SecurityException.class, () -> db.answer("查库", "blue", null, (p, q) -> fail()));
            assertThrows(
                    SecurityException.class,
                    () -> db.answer("查库", "red", "https://unlisted.invalid", (p, q) -> fail()));
            drivers.verifyNoInteractions();
        }
    }

    @Test
    void aVerifiedTenantMayUseOnlyAnExplicitTenantWideMappingWithoutAUser() {
        var request = principal("alice");
        request.setUserPrincipal(null);
        assertThrows(
                SecurityException.class,
                () -> new DatabaseAuthorization(access("owner_id"), null).check("red"));
        var tenant = new DatabaseAuthorization(access(null), null);
        var grant = tenant.check("red").grant();
        assertEquals(Map.of("tenant_id", "red"), grant.tables().get("orders").rowEquals());
        request.removeAttribute(AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE);
        assertThrows(SecurityException.class, () -> tenant.check("red"));
    }

    @Test
    void principalAndVerifiedTenantMustAgree() {
        var request = principal("alice");
        request.setUserPrincipal(
                new KnowledgeIdentityResolver.TenantPrincipal() {
                    public String getName() {
                        return "alice";
                    }

                    public String tenantId() {
                        return "blue";
                    }
                });
        var auth = new DatabaseAuthorization(access("owner_id"), null);
        assertThrows(SecurityException.class, () -> auth.check("red"));
        assertThrows(SecurityException.class, () -> auth.check("blue"));
    }

    @Test
    void ordinaryPrincipalIsOnlyForTheDefaultTenant() {
        var request = principal("alice");
        request.removeAttribute(AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE);
        var auth = new DatabaseAuthorization(access("owner_id"), null);
        var result = auth.check("default");
        assertEquals(
                Map.of("tenant_id", "default", "owner_id", "alice"),
                result.grant().tables().get("orders").rowEquals());
        assertThrows(SecurityException.class, () -> auth.check("red"));
        assertFalse(result.toString().contains("alice"));
    }

    @Test
    void hostFailureOrEmptyPolicyCannotFallBackToTheAccount() {
        principal("alice");
        var access = new DatabaseAccessSettings(null, null);
        for (var policy :
                List.<DatabaseAccessPolicy>of(
                        s -> null,
                        s -> {
                            throw new IllegalStateException("private-directory-data");
                        })) {
            var auth = new DatabaseAuthorization(access, policy);
            var failure = assertThrows(SecurityException.class, () -> auth.check("red"));
            assertFalse(failure.getMessage().contains("private-directory-data"));
            assertNull(failure.getCause());
        }
    }

    @Test
    void rechecksSubjectAndGrantEvenIfTheRevisionIsAccidentallyReused() {
        var request = principal("alice");
        var grant = new AtomicReference<>(DatabaseScopeSqlTest.grant("red", "alice"));
        var auth =
                new DatabaseAuthorization(
                        new DatabaseAccessSettings(null, null), subject -> grant.get());
        var before = auth.check("red");
        request.setUserPrincipal(() -> "bob");
        assertThrows(SecurityException.class, () -> auth.recheck("red", before));
        request.setUserPrincipal(() -> "alice");
        grant.set(DatabaseScopeSqlTest.grant("red", "bob"));
        assertThrows(SecurityException.class, () -> auth.recheck("red", before));
        grant.set(new DatabaseAccessPolicy.Grant("changed", before.grant().tables()));
        assertThrows(SecurityException.class, () -> auth.recheck("red", before));
    }

    @Test
    void sharedReaderMustBeExplicitAndCannotOverrideAScope() {
        var shared = DatabaseAccessSettings.Mode.SHARED_READER;
        var config = new DatabaseAccessSettings(shared, null);
        var full = DatabaseScopeSqlTest.fixture();
        var auth = new DatabaseAuthorization(config, null);
        assertSame(full, auth.check("default").visible(full));
        assertThrows(SecurityException.class, () -> auth.check("red"));
        var request = principal("alice");
        assertSame(full, auth.check("red").visible(full));
        request.removeAttribute(AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE);
        request.addHeader("X-Tenant-Id", "red");
        assertThrows(SecurityException.class, () -> auth.check("red"));
        assertThrows(
                IllegalArgumentException.class, () -> new DatabaseAuthorization(config, s -> null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new DatabaseAuthorization(access("owner_id"), s -> null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new DatabaseAccessSettings(shared, access("owner_id").tables()));
        assertThrows(
                IllegalArgumentException.class,
                () -> new DatabaseAccessSettings.Table(Set.of("amount"), null, null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new DatabaseAccessSettings.Table(Set.of("amount"), "owner_id", "owner_id"));
    }

    @Test
    void nonDefaultTenantRequiresAnExplicitTenantColumn() {
        principal("alice");
        var mapping =
                new DatabaseAccessSettings(
                        null,
                        Map.of(
                                "orders",
                                new DatabaseAccessSettings.Table(
                                        Set.of("amount"), null, "owner_id")));
        assertThrows(
                SecurityException.class,
                () -> new DatabaseAuthorization(mapping, null).check("red"));
    }

    @Test
    void blockingAndDelayedStreamingUseTheOriginalServletSubject() {
        var provider = mock(ChatCompletionClient.class);
        var props = new AiAssistantProperties();
        props.setModel("test-model");
        var urls = mock(UrlFetchService.class);
        var memory = mock(com.aiassistant.spi.ConversationMemoryProvider.class);
        var llm =
                new LlmService(
                        props,
                        urls,
                        provider,
                        null,
                        new ToolRegistry(List.of()),
                        null,
                        null,
                        null,
                        memory,
                        List.of(),
                        null);
        var db = mock(DatabaseQuestions.class);
        var auth = new DatabaseAuthorization(access("owner_id"), null);
        when(db.answer(anyString(), anyString(), isNull(), any()))
                .thenAnswer(i -> auth.check(i.getArgument(1)).user());
        ReflectionTestUtils.setField(llm, "databaseQuestions", db);
        TenantContext.set(new TenantContext.TenantInfo("red"));
        principal("alice");
        assertEquals("alice", llm.chat("查库", null, null, null, null, "common"));
        var first = llm.chatStream("查库", null, null, null, null, "common");
        principal("bob");
        var second = llm.chatStream("查库", null, null, null, null, "common");
        assertEquals("bob", second.blockLast(Duration.ofSeconds(5)));
        assertEquals("alice", first.blockLast(Duration.ofSeconds(5)));
        assertEquals("bob", auth.check("red").user());
        verifyNoInteractions(provider, urls, memory);
    }
}
