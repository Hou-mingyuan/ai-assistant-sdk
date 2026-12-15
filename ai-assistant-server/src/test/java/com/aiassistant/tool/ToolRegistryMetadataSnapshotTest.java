package com.aiassistant.tool;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.TenantContext;
import com.aiassistant.service.llm.StreamRequestContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** Metadata snapshots cannot share mutable state or another request's authorization context. */
class ToolRegistryMetadataSnapshotTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void everyLegacyReadReturnsAnIndependentArrayAndNestedMetadataTree() {
        var registry =
                new ToolRegistry(
                        List.of(
                                tool(
                                        "original",
                                        () -> "description",
                                        ToolRegistryMetadataSnapshotTest::schema)));

        ArrayNode first = registry.toOpenAiToolsArray();
        ArrayNode second = registry.toOpenAiToolsArray();

        assertEquals(first, second);
        assertNotSame(first, second);
        assertNotSame(first.get(0), second.get(0));
        assertNotSame(function(first), function(second));
        function(first).put("name", "corrupted");
        function(first).withObject("parameters").put("title", "caller mutation");
        first.addObject().put("type", "unexpected");

        assertEquals(Set.of("original"), names(second));
        ArrayNode third = registry.toOpenAiToolsArray();
        assertEquals(second, third);
        assertNotSame(second, third);
        assertFalse(function(third).path("parameters").has("title"));
    }

    @Test
    void hostSchemaMutationDoesNotRewritePriorSnapshotsAndLaterReadsStayFresh() {
        ObjectNode hostSchema = schema();
        hostSchema.put("title", "version one");
        var registry =
                new ToolRegistry(
                        List.of(tool("mutable_schema", () -> "description", () -> hostSchema)));

        ArrayNode first = registry.toOpenAiToolsArray();
        hostSchema.put("title", "version two");
        ArrayNode second = registry.toOpenAiToolsArray();

        assertEquals("version one", function(first).path("parameters").path("title").asText());
        assertEquals("version two", function(second).path("parameters").path("title").asText());
        assertNotSame(hostSchema, function(second).path("parameters"));
        ((ObjectNode) function(second).path("parameters")).put("title", "client mutation");
        assertEquals("version two", hostSchema.path("title").asText());
        assertEquals(
                "version two",
                function(registry.toOpenAiToolsArray()).path("parameters").path("title").asText());
    }

    @Test
    void aLegacyWarmReadCannotLeakMetadataAcrossPrincipalOrTenantBoundaries() {
        var registry =
                new ToolRegistry(
                        List.of(
                                tool(
                                        "context_tool",
                                        ToolRegistryMetadataSnapshotTest::currentIdentity,
                                        ToolRegistryMetadataSnapshotTest::schema)));
        ArrayNode alice;
        try (var ignored = identity("tenant-one", "alice").attach()) {
            alice = registry.toOpenAiToolsArray();
        }
        var bob = identity("tenant-one", "bob");
        ArrayNode sameTenant =
                registry.withMetadataScope(() -> {}, bob, registry::toOpenAiToolsArray);
        var otherTenant = identity("tenant-two", "bob");
        ArrayNode other =
                registry.withMetadataScope(() -> {}, otherTenant, registry::toOpenAiToolsArray);

        assertEquals("tenant-one/alice", function(alice).path("description").asText());
        assertEquals("tenant-one/bob", function(sameTenant).path("description").asText());
        assertEquals("tenant-two/bob", function(other).path("description").asText());
        assertNotSame(alice, sameTenant);
        assertNotSame(sameTenant, other);
    }

    private enum Mutation {
        REGISTER,
        UNREGISTER,
        REPLACE
    }

    @ParameterizedTest(name = "mutation={0}")
    @EnumSource(Mutation.class)
    void aScopedSnapshotRejectsConcurrentMembershipChangesAndDoesNotRetainStaleMetadata(
            Mutation mutation) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var registry =
                new ToolRegistry(
                        List.of(
                                tool(
                                        "original",
                                        () -> {
                                            entered.countDown();
                                            try {
                                                if (!release.await(10, TimeUnit.SECONDS))
                                                    throw new IllegalStateException(
                                                            "Metadata gate was not released");
                                            } catch (InterruptedException interrupted) {
                                                Thread.currentThread().interrupt();
                                                throw new IllegalStateException(
                                                        "Metadata gate interrupted", interrupted);
                                            }
                                            return "original description";
                                        },
                                        ToolRegistryMetadataSnapshotTest::schema)));
        var context = identity("snapshot-tenant", "snapshot-user");
        try (var workers = Executors.newFixedThreadPool(2)) {
            var snapshot =
                    workers.submit(
                            () ->
                                    registry.withMetadataScope(
                                            () -> {}, context, registry::toOpenAiToolsArray));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS), "Metadata getter did not start");
                var change =
                        workers.submit(
                                () -> {
                                    switch (mutation) {
                                        case REGISTER ->
                                                registry.register(
                                                        tool(
                                                                "added",
                                                                () -> "added description",
                                                                ToolRegistryMetadataSnapshotTest
                                                                        ::schema));
                                        case UNREGISTER ->
                                                assertTrue(registry.unregister("original"));
                                        case REPLACE ->
                                                registry.register(
                                                        tool(
                                                                "original",
                                                                () -> "replacement description",
                                                                ToolRegistryMetadataSnapshotTest
                                                                        ::schema));
                                    }
                                });
                change.get(1, TimeUnit.SECONDS);
                assertEquals(
                        1,
                        release.getCount(),
                        "Registry writers must not wait behind host metadata");
                release.countDown();
                ExecutionException failure =
                        assertThrows(
                                ExecutionException.class, () -> snapshot.get(5, TimeUnit.SECONDS));
                assertInstanceOf(IllegalStateException.class, failure.getCause());

                ArrayNode current =
                        registry.withMetadataScope(() -> {}, context, registry::toOpenAiToolsArray);
                assertEquals(
                        switch (mutation) {
                            case REGISTER -> Set.of("original", "added");
                            case UNREGISTER -> Set.of();
                            case REPLACE -> Set.of("original");
                        },
                        names(current));
                if (mutation == Mutation.REPLACE)
                    assertEquals(
                            "replacement description",
                            function(current).path("description").asText());
                assertEquals(current, registry.toOpenAiToolsArray());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void nestedMetadataScopesRestoreTheOuterContextAndCancellationCheck() {
        var registry =
                new ToolRegistry(
                        List.of(
                                tool(
                                        "nested",
                                        ToolRegistryMetadataSnapshotTest::currentIdentity,
                                        ToolRegistryMetadataSnapshotTest::schema)));
        var outer = identity("outer-tenant", "outer-user");
        var inner = identity("inner-tenant", "inner-user");
        var outerChecks = new AtomicInteger();
        var innerChecks = new AtomicInteger();
        try (var ignored = identity("ambient-tenant", "ambient-user").attach()) {
            registry.withMetadataScope(
                    outerChecks::incrementAndGet,
                    outer,
                    () -> {
                        assertEquals("outer-tenant/outer-user", currentIdentity());
                        assertEquals(
                                "outer-tenant/outer-user",
                                function(registry.toOpenAiToolsArray())
                                        .path("description")
                                        .asText());
                        int beforeInner = outerChecks.get();
                        ArrayNode innerResult =
                                registry.withMetadataScope(
                                        innerChecks::incrementAndGet,
                                        inner,
                                        registry::toOpenAiToolsArray);
                        assertEquals(
                                "inner-tenant/inner-user",
                                function(innerResult).path("description").asText());
                        assertEquals("outer-tenant/outer-user", currentIdentity());
                        int afterInner = outerChecks.get();
                        assertTrue(afterInner >= beforeInner);
                        assertEquals(
                                "outer-tenant/outer-user",
                                function(registry.toOpenAiToolsArray())
                                        .path("description")
                                        .asText());
                        assertTrue(
                                outerChecks.get() > afterInner,
                                "The outer check must be restored after the inner scope");
                        return null;
                    });
            assertEquals("ambient-tenant/ambient-user", currentIdentity());
        }
        assertTrue(innerChecks.get() > 0);
    }

    @Test
    void anAssemblyExceptionRestoresTheAmbientContextAndRemovesItsCheck() {
        var registry =
                new ToolRegistry(
                        List.of(
                                tool(
                                        "exception",
                                        ToolRegistryMetadataSnapshotTest::currentIdentity,
                                        ToolRegistryMetadataSnapshotTest::schema)));
        var context = identity("request-tenant", "request-user");
        var cancelled = new AtomicBoolean();
        Runnable check =
                () -> {
                    if (cancelled.get()) throw new CancellationException("Scoped check leaked");
                };
        var expected = new IllegalStateException("assembly failure");
        try (var ignored = identity("ambient-tenant", "ambient-user").attach()) {
            IllegalStateException failure =
                    assertThrows(
                            IllegalStateException.class,
                            () ->
                                    registry.withMetadataScope(
                                            check,
                                            context,
                                            () -> {
                                                assertEquals(
                                                        "request-tenant/request-user",
                                                        currentIdentity());
                                                cancelled.set(true);
                                                throw expected;
                                            }));
            assertSame(expected, failure);
            assertEquals("ambient-tenant/ambient-user", currentIdentity());
            ArrayNode next = assertDoesNotThrow(registry::toOpenAiToolsArray);
            assertEquals(
                    "ambient-tenant/ambient-user", function(next).path("description").asText());
        }
    }

    @Test
    void metadataScopePreservesLegacyRegistryVirtualDispatch() {
        var emptyChecks = new AtomicInteger();
        var arrays = new AtomicInteger();
        var registry =
                new ToolRegistry(
                        List.of(
                                tool(
                                        "legacy",
                                        ToolRegistryMetadataSnapshotTest::currentIdentity,
                                        ToolRegistryMetadataSnapshotTest::schema))) {
                    @Override
                    public boolean isEmpty() {
                        emptyChecks.incrementAndGet();
                        assertEquals("legacy-tenant/legacy-user", currentIdentity());
                        return super.isEmpty();
                    }

                    @Override
                    public ArrayNode toOpenAiToolsArray() {
                        arrays.incrementAndGet();
                        assertEquals("legacy-tenant/legacy-user", currentIdentity());
                        return super.toOpenAiToolsArray();
                    }
                };
        var context = identity("legacy-tenant", "legacy-user");

        ArrayNode result =
                registry.withMetadataScope(
                        () -> {},
                        context,
                        () -> {
                            assertFalse(registry.isEmpty());
                            return registry.toOpenAiToolsArray();
                        });

        assertEquals(1, emptyChecks.get());
        assertEquals(1, arrays.get());
        assertEquals("legacy-tenant/legacy-user", function(result).path("description").asText());
    }

    @Test
    void aLegacyOverrideCallingSuperRetainsPerGetterCancellationAndThenRecovers() {
        var armed = new AtomicBoolean();
        var cancelFromName = new AtomicBoolean(true);
        var cancelled = new AtomicBoolean();
        var names = new AtomicInteger();
        var descriptions = new AtomicInteger();
        var schemas = new AtomicInteger();
        ToolDefinition definition =
                new ToolDefinition() {
                    @Override
                    public String name() {
                        if (armed.get()) {
                            names.incrementAndGet();
                            if (cancelFromName.get()) cancelled.set(true);
                        }
                        return "cancelled_metadata";
                    }

                    @Override
                    public String description() {
                        descriptions.incrementAndGet();
                        return "description";
                    }

                    @Override
                    public JsonNode parametersSchema() {
                        schemas.incrementAndGet();
                        return schema();
                    }

                    @Override
                    public String execute(JsonNode arguments) {
                        throw new AssertionError("Unexpected execution");
                    }
                };
        var overrides = new AtomicInteger();
        var registry =
                new ToolRegistry(List.of(definition)) {
                    @Override
                    public ArrayNode toOpenAiToolsArray() {
                        overrides.incrementAndGet();
                        return super.toOpenAiToolsArray();
                    }
                };
        armed.set(true);
        Runnable check =
                () -> {
                    if (cancelled.get()) throw new CancellationException("metadata cancelled");
                };
        var context = identity("cancel-tenant", "cancel-user");

        assertThrows(
                CancellationException.class,
                () -> registry.withMetadataScope(check, context, registry::toOpenAiToolsArray));
        assertEquals(1, overrides.get());
        assertEquals(1, names.get());
        assertEquals(0, descriptions.get());
        assertEquals(0, schemas.get());

        cancelFromName.set(false);
        cancelled.set(false);
        ArrayNode fresh = registry.withMetadataScope(check, context, registry::toOpenAiToolsArray);
        assertEquals(Set.of("cancelled_metadata"), names(fresh));
        assertEquals(2, overrides.get());
        assertEquals(2, names.get());
        assertEquals(1, descriptions.get());
        assertEquals(1, schemas.get());
    }

    private static ToolDefinition tool(
            String name, Supplier<String> description, Supplier<? extends JsonNode> parameters) {
        return new ToolDefinition() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description() {
                return description.get();
            }

            @Override
            public JsonNode parametersSchema() {
                return parameters.get();
            }

            @Override
            public String execute(JsonNode arguments) {
                throw new AssertionError("Unexpected tool execution");
            }
        };
    }

    private static ObjectNode schema() {
        return MAPPER.createObjectNode().put("type", "object");
    }

    private static ObjectNode function(ArrayNode array) {
        return (ObjectNode) array.get(0).path("function");
    }

    private static Set<String> names(ArrayNode array) {
        var names = new HashSet<String>();
        array.forEach(node -> names.add(node.path("function").path("name").asText()));
        return names;
    }

    private static String currentIdentity() {
        var attributes = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        var principal = attributes == null ? null : attributes.getRequest().getUserPrincipal();
        return TenantContext.tenantId()
                + "/"
                + (principal == null ? "anonymous" : principal.getName());
    }

    private static StreamRequestContext identity(String tenant, String principal) {
        var previousTenant = TenantContext.get();
        var previousRequest = RequestContextHolder.getRequestAttributes();
        try {
            TenantContext.set(new TenantContext.TenantInfo(tenant));
            var request = new MockHttpServletRequest();
            request.setUserPrincipal(() -> principal);
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
            return StreamRequestContext.capture();
        } finally {
            if (previousTenant == null) TenantContext.clear();
            else TenantContext.set(previousTenant);
            if (previousRequest == null) RequestContextHolder.resetRequestAttributes();
            else RequestContextHolder.setRequestAttributes(previousRequest);
        }
    }
}
