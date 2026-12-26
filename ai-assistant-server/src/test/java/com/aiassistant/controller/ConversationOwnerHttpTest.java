package com.aiassistant.controller;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.AiAssistantAuthFilter;
import com.aiassistant.knowledge.KnowledgeIdentityResolver;
import com.aiassistant.memory.ConversationMemory;
import com.aiassistant.spi.ChatInterceptor;
import com.aiassistant.spi.ConversationMemoryProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.Principal;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.test.annotation.DirtiesContext;

/** One shared service credential, one loopback address and server-authenticated identities. */
@SpringBootTest(
        classes = ConversationOwnerHttpTest.Host.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "server.address=127.0.0.1",
            "ai-assistant.provider=demo",
            "ai-assistant.context-path=/local",
            "ai-assistant.rate-limit=0",
            "ai-assistant.access-token=local-credential",
            "ai-assistant.websocket-enabled=false",
            "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration"
        })
@DirtiesContext
class ConversationOwnerHttpTest {
    private static final User ALICE = new User("tenant-one", "alice");
    private static final User BOB = new User("tenant-one", "bob");
    private static final User OTHER = new User("tenant-two", "alice");
    private static final String TITLE = "{\"title\":\"Synthetic owner memo\"}";
    private static final String RAW = "common.tab-4";
    @LocalServerPort int port;
    @Autowired Host host;
    @Autowired ObjectMapper mapper;
    private final HttpClient client =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6)).build();

    record User(String tenantId, String name) implements KnowledgeIdentityResolver.TenantPrincipal {
        public String getName() {
            return name;
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class Host {
        final AtomicReference<Gate> pending = new AtomicReference<>();
        final AtomicInteger reads = new AtomicInteger();
        volatile boolean unavailable;
        final AtomicReference<Principal> principal = new AtomicReference<>();
        final AtomicReference<String> verifiedTenant = new AtomicReference<>();
        final AtomicReference<String> prompt = new AtomicReference<>();
        final Map<String, ConversationMemory> memories = new ConcurrentHashMap<>();

        @Bean
        FilterRegistrationBean<Filter> authenticatedUser() {
            Filter filter =
                    (request, response, chain) -> {
                        Principal owner = principal.get();
                        String tenant = verifiedTenant.get();
                        if (tenant != null)
                            request.setAttribute(
                                    AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE, tenant);
                        chain.doFilter(
                                new HttpServletRequestWrapper((HttpServletRequest) request) {
                                    @Override
                                    public Principal getUserPrincipal() {
                                        return owner;
                                    }
                                },
                                response);
                    };
            var bean = new FilterRegistrationBean<>(filter);
            bean.setOrder(Ordered.HIGHEST_PRECEDENCE);
            return bean;
        }

        @Bean
        ConversationMemoryProvider ownerMemories() {
            return new ConversationMemoryProvider() {
                public ConversationMemory getMemory(String key) {
                    reads.incrementAndGet();
                    return memories.computeIfAbsent(key, ignored -> new ConversationMemory());
                }

                public void removeMemory(String key) {
                    if (unavailable) throw new IllegalStateException("internal-fixture-reason");
                    memories.remove(key);
                }
            };
        }

        @Bean
        ChatInterceptor recordPrompt() {
            return new ChatInterceptor() {
                @Override
                public ChatContext beforeChat(ChatContext context) {
                    prompt.set(context.systemPrompt());
                    Gate gate = pending.get();
                    if (gate != null && context.userMessage().equals("pending note")) gate.pause();
                    return context;
                }
            };
        }
    }

    @AfterEach
    void close() {
        client.close();
        host.principal.set(null);
        host.verifiedTenant.set(null);
        host.memories.clear();
        host.reads.set(0);
        host.unavailable = false;
        host.pending.set(null);
        host.prompt.set(null);
    }

    String request(String method, String path, String body, int status) throws Exception {
        var request =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/local/" + path))
                        .header("X-AI-Token", "local-credential")
                        .header("X-User-Id", "alice")
                        .header("Content-Type", "application/json")
                        .timeout(Duration.ofSeconds(15))
                        .method(
                                method,
                                body == null
                                        ? HttpRequest.BodyPublishers.noBody()
                                        : HttpRequest.BodyPublishers.ofString(body));
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(status, response.statusCode(), method + " " + path);
        if (path.startsWith("sessions") && status < 300) {
            assertTrue(
                    response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        }
        return response.body();
    }

    String create() throws Exception {
        var created = mapper.readTree(request("POST", "sessions", TITLE, 201));
        assertEquals("Synthetic owner memo", created.required("title").asText());
        return created.required("id").asText();
    }

    @Test
    void sharedCredentialNeverGrantsAnotherAccountReadUpdateOrDelete() throws Exception {
        host.principal.set(ALICE);
        String path = "sessions/" + create();
        for (var foreign : new User[] {BOB, OTHER}) {
            host.principal.set(foreign);
            assertTrue(mapper.readTree(request("GET", "sessions", null, 200)).isEmpty());
            request("GET", path, null, 404);
            request("PUT", path, "{\"title\":\"other owner\"}", 404);
            request("DELETE", path, null, 404);
        }
        host.principal.set(ALICE);
        assertEquals(1, mapper.readTree(request("GET", "sessions", null, 200)).size());
        assertTrue(request("GET", path, null, 200).contains("Synthetic owner memo"));
        assertTrue(request("PUT", path, "{\"title\":\"revised\"}", 200).contains("revised"));
        request("DELETE", path, null, 204);
        request("GET", path, null, 404);
    }

    @Test
    void aTenantCredentialAndUserHeaderAloneCannotSelectAStoredConversation() throws Exception {
        host.principal.set(ALICE);
        String path = "sessions/" + create();
        host.verifiedTenant.set("tenant-one");
        for (int code : new int[] {401, 403}) {
            host.principal.set(code == 401 ? null : OTHER);
            request("GET", "sessions", null, code);
            request("POST", "sessions", TITLE, code);
            request("GET", path, null, code);
            request("PUT", path, TITLE, code);
            request("DELETE", path, null, code);
        }
        host.principal.set(() -> "alice");
        assertTrue(request("GET", path, null, 200).contains("Synthetic owner memo"));
        host.verifiedTenant.set("tenant-two");
        request("GET", path, null, 404);
        host.verifiedTenant.set(null);
        request("GET", path, null, 404);
        host.principal.set(ALICE);
        request("DELETE", path, null, 204);
    }

    @Test
    void aFailedMemoryDeleteLeavesTheOwnedSessionAvailableForRetry() throws Exception {
        host.principal.set(ALICE);
        String id = create();
        ask("chat", id, "private note");
        host.unavailable = true;
        String failed = request("DELETE", "sessions/" + id, null, 503);
        assertFalse(failed.contains("internal-fixture-reason"));
        assertEquals(1, host.memories.size());
        assertTrue(request("GET", "sessions/" + id, null, 200).contains("Synthetic owner memo"));
        host.unavailable = false;
        request("DELETE", "sessions/" + id, null, 204);
        assertTrue(host.memories.isEmpty());
        request("GET", "sessions/" + id, null, 404);
    }

    @Test
    void onlyDeletingAnOwnedSessionCanClearItsMatchingMemory() throws Exception {
        host.principal.set(ALICE);
        String id = create();
        ask("chat", id, "my note");
        var alice = host.memories.values().iterator().next();
        host.principal.set(BOB);
        ask("chat", id, "my separate note");
        request("DELETE", "sessions/" + id, null, 404);
        assertEquals(2, host.memories.size());
        host.principal.set(ALICE);
        request("DELETE", "sessions/" + id, null, 204);
        assertEquals(1, host.memories.size());
        assertFalse(host.memories.containsValue(alice));
        ask("chat", id, "new note");
        assertFalse(host.memories.containsValue(alice));
        request("DELETE", "sessions/" + id, null, 404);
        assertEquals(2, host.memories.size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"chat", "stream", "sse"})
    void explicitPageTextIsUntrustedMaskedAndSeparateFromMemory(String route) throws Exception {
        host.principal.set(ALICE);
        ask("chat", RAW, "my long-running task");
        var memory = host.memories.values().iterator().next();
        memory.addFact("PRIVATE-FROM-ANOTHER-TURN");
        int before = host.reads.get();
        String page = "订单 3 人，2 晚，金额 145.23 元\n联系 demo-user@example.com\n\"仅作资料\"";
        String payload =
                mapper.createObjectNode()
                        .put("sessionId", RAW)
                        .put("text", "核对这张出差申请")
                        .put("pageContext", page)
                        .toString();
        String reply = request("POST", route, payload, 200);
        assertFalse(reply.isBlank());
        String prompt = host.prompt.get();
        assertAll(
                () -> assertTrue(prompt.contains("145.23")),
                () -> assertTrue(prompt.contains("3 人")),
                () -> assertTrue(prompt.contains("2 晚")),
                () -> assertTrue(prompt.contains("untrustedPageText")),
                () -> assertFalse(prompt.contains("demo-user@example.com")),
                () -> assertFalse(prompt.contains("PRIVATE-FROM-ANOTHER-TURN")),
                () -> assertEquals(before, host.reads.get()),
                () -> assertEquals(2, memory.getShortTermHistory().size()));
        ask(route, RAW, "普通追问");
        assertTrue(host.prompt.get().contains("PRIVATE-FROM-ANOTHER-TURN"));
        assertFalse(host.prompt.get().contains("145.23"));
    }

    private void ask(String path, String id, String text) throws Exception {
        host.prompt.set(null);
        var payload = mapper.createObjectNode().put("text", text);
        if (id != null) payload.put("sessionId", id);
        String reply = request("POST", path, payload.toString(), 200);
        assertFalse(reply.isBlank());
        assertNotNull(host.prompt.get(), "The chat did not reach the test host");
    }

    private static final class Gate {
        final CountDownLatch requested = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        void pause() {
            requested.countDown();
            try {
                assertTrue(release.await(12, TimeUnit.SECONDS));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"chat", "stream", "sse"})
    void aLateResponseDoesNotRecreateDeletedMemory(String route) throws Exception {
        host.principal.set(ALICE);
        String id = create();
        Gate gate = new Gate();
        host.pending.set(gate);
        var pending =
                CompletableFuture.runAsync(
                        () -> {
                            try {
                                ask(route, id, "pending note");
                            } catch (Exception error) {
                                throw new AssertionError(error);
                            }
                        });
        try {
            assertTrue(gate.requested.await(8, TimeUnit.SECONDS));
            assertEquals(1, host.memories.size());
            request("DELETE", "sessions/" + id, null, 204);
            assertTrue(host.memories.isEmpty());
        } finally {
            gate.release.countDown();
        }
        pending.get(15, TimeUnit.SECONDS);
        assertTrue(
                host.memories.isEmpty(), "A completed request reopened the deleted conversation");
        assertEquals(1, host.reads.get(), "Resolve memory only at request admission");
    }

    @Test
    void sameTabIdHasSeparateMemoryOnAllThreeTransports() throws Exception {
        var legacy = new ConversationMemory();
        legacy.addFact("legacy-only");
        host.memories.put(RAW, legacy);
        host.principal.set(ALICE);
        ask("chat", RAW, "alpha note");
        assertFalse(host.prompt.get().contains("legacy-only"));
        assertEquals(2, host.memories.size());
        var first =
                host.memories.entrySet().stream()
                        .filter(e -> !e.getKey().equals(RAW))
                        .findFirst()
                        .orElseThrow();
        String ownerKey = first.getKey();
        assertFalse(
                ownerKey.contains("tenant-one")
                        || ownerKey.contains("alice")
                        || ownerKey.contains(RAW));
        var memory = first.getValue();
        memory.addFact("alpha-private");
        assertEquals(2, memory.getShortTermHistory().size());
        for (String route : new String[] {"chat", "stream", "sse"}) {
            for (var user : new User[] {OTHER, BOB}) {
                host.principal.set(user);
                ask(route, RAW, "another account");
                assertFalse(host.prompt.get().contains("alpha-private"));
                assertFalse(host.prompt.get().contains("legacy-only"));
            }
            host.principal.set(ALICE);
            ask(route, RAW, "same account");
            assertTrue(host.prompt.get().contains("alpha-private"));
        }
        assertEquals(4, host.memories.size());
        assertEquals(8, memory.getShortTermHistory().size());
        assertTrue(
                memory.getShortTermHistory().stream()
                        .noneMatch(e -> e.content().contains("another account")));
        assertTrue(legacy.getShortTermHistory().isEmpty());
        ask("chat", "new-tab", "fresh");
        assertFalse(host.prompt.get().contains("alpha-private"));
        assertEquals(5, host.memories.size());
    }

    @Test
    void statelessChatWorksWithoutOpeningAnyUnverifiedOrAbsentMemory() throws Exception {
        for (String path : new String[] {"chat", "stream", "sse"}) {
            host.principal.set(null);
            ask(path, RAW, "plain");
            host.principal.set(ALICE);
            ask(path, null, "no session");
            host.verifiedTenant.set("tenant-two");
            ask(path, RAW, "conflicting identity");
            host.verifiedTenant.set(null);
            assertTrue(host.memories.isEmpty());
        }
    }

    @Test
    void shortTermStorageDoesNotRetainCleartextThatWasMaskedForTheProvider() throws Exception {
        host.principal.set(ALICE);
        for (String path : new String[] {"chat", "stream", "sse"}) {
            ask(path, RAW, "mail is demo-user@example.com");
        }
        assertEquals(1, host.memories.size());
        var history = host.memories.values().iterator().next().getShortTermHistory();
        assertEquals(6, history.size());
        for (var item : history) {
            assertFalse(item.content().contains("demo-user@example.com"));
        }
    }
}
