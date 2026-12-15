package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.security.Principal;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The trusted user comes from a test-only host filter, never from client headers. */
@SpringBootTest(
        classes = KnowledgeLifecycleHttpTest.Host.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "server.address=127.0.0.1",
            "ai-assistant.provider=demo",
            "ai-assistant.context-path=/helper",
            "ai-assistant.knowledge.enabled=true",
            "ai-assistant.access-token=local-fixture",
            "ai-assistant.rate-limit=0",
            "ai-assistant.websocket-enabled=false",
            "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration"
        })
@DirtiesContext
class KnowledgeLifecycleHttpTest {
    @TempDir static Path directory;
    @LocalServerPort int port;
    @Autowired ObjectMapper mapper;
    @Autowired Host host;
    private final HttpClient client =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final User ALICE = new User("company-a", "alice");
    private static final String SEARCH = "{\"query\":\"ROOM-210\",\"asOf\":\"2025-07-01\"}";

    record User(String tenantId, String name) implements KnowledgeIdentityResolver.TenantPrincipal {
        @Override
        public String getName() {
            return name;
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class Host {
        final AtomicReference<User> user = new AtomicReference<>();

        @Bean
        FilterRegistrationBean<Filter> testIdentity() {
            Filter filter =
                    (request, response, chain) -> {
                        User owner = user.get();
                        chain.doFilter(
                                new HttpServletRequestWrapper((HttpServletRequest) request) {
                                    @Override
                                    public Principal getUserPrincipal() {
                                        return owner;
                                    }
                                },
                                response);
                    };
            var registration = new FilterRegistrationBean<>(filter);
            registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
            return registration;
        }
    }

    @DynamicPropertySource
    static void storage(DynamicPropertyRegistry registry) {
        registry.add("ai-assistant.knowledge.directory", () -> directory.toString());
    }

    @AfterEach
    void close() {
        host.user.set(null);
        client.close();
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/helper/knowledge/" + path))
                .timeout(Duration.ofSeconds(8))
                .header("X-User-Id", "alice")
                .header("X-Tenant-Id", "company-a")
                .header("X-AI-Token", "local-fixture");
    }

    private JsonNode send(HttpRequest.Builder builder, int status) throws Exception {
        var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(status, response.statusCode());
        return response.body().length == 0 ? mapper.nullNode() : mapper.readTree(response.body());
    }

    private HttpRequest.Builder upload(String path, String text) {
        String body =
                "--local-boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"policy.txt\"\r\n"
                        + "Content-Type: text/plain; charset=UTF-8\r\n\r\n"
                        + text
                        + "\r\n--local-boundary--\r\n";
        return request(path)
                .header("Content-Type", "multipart/form-data; boundary=local-boundary")
                .POST(HttpRequest.BodyPublishers.ofString(body));
    }

    private HttpRequest.Builder search(String query) {
        return request("search")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(query));
    }

    private HttpRequest.Builder ask(String question, String asOf) {
        var payload =
                mapper.createObjectNode().put("collection", "policy").put("question", question);
        if (asOf != null) payload.put("asOf", asOf);
        return request("answer")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString()));
    }

    @Test
    void answerNeedsIdentityAndUsesOnlyApplicablePrivateSources() throws Exception {
        String question = "截至2025-07-01，2人同行的住宿标准";
        send(ask(question, null), 401);
        host.user.set(ALICE);
        var uploaded =
                send(
                        upload(
                                "documents?collection=policy&policyKey=room&effectiveFrom=2025-07-01",
                                "2人同行的住宿标准为每晚680元。"),
                        201);
        try {
            var range = send(ask("昨天到今天的住宿标准", "2025-07-01"), 200);
            assertEquals("date_clarification", range.required("groundingStatus").asText());
            assertFalse(range.required("modelCalled").asBoolean());
            assertTrue(range.required("evidence").isEmpty());
            assertEquals("住宿标准", range.at("/refinement/query").asText());
            assertEquals("CLARIFY", range.at("/refinement/basis").asText());
            assertFalse(range.at("/refinement/asOf").isTextual());
            var conflict = send(ask("截至2025-07-01，2人同行的住宿标准", "2025-06-30"), 200);
            assertEquals("date_clarification", conflict.required("groundingStatus").asText());
            assertEquals("2人同行的住宿标准", conflict.at("/refinement/query").asText());
            assertFalse(conflict.at("/refinement/asOf").isTextual());
            var revised = send(ask(conflict.at("/refinement/query").asText(), "2025-07-01"), 200);
            assertEquals("2025-07-01", revised.at("/refinement/asOf").asText());
            assertEquals("EXPLICIT", revised.at("/refinement/basis").asText());
            assertEquals(uploaded.required("id"), revised.at("/evidence/0/documentId"));
            var before = send(ask("2人同行的住宿标准", "2025-06-30"), 200);
            assertEquals("no_evidence", before.required("groundingStatus").asText());
            assertFalse(before.required("modelCalled").asBoolean());
            var answer = send(ask(question, null), 200);
            assertEquals("TEXT", answer.at("/refinement/basis").asText());
            assertEquals("2人同行的住宿标准", answer.at("/refinement/query").asText());
            int suffix = answer.at("/refinement/sourceListStart").intValue();
            assertTrue(
                    suffix > 0
                            && answer.required("answer").asText().startsWith("\n\n[来源]\n", suffix));
            assertTrue(answer.required("modelCalled").asBoolean());
            assertEquals(
                    "evidence_provided_unverified", answer.required("groundingStatus").asText());
            assertEquals(
                    uploaded.required("id"),
                    answer.required("evidence").required(0).required("documentId"));
            for (var other :
                    new User[] {new User("company-a", "bob"), new User("company-b", "alice")}) {
                host.user.set(other);
                var result = send(ask(question, null), 200);
                assertFalse(result.required("modelCalled").asBoolean());
                assertEquals("no_evidence", result.required("groundingStatus").asText());
                assertTrue(result.required("evidence").isEmpty());
                assertFalse(result.toString().contains("680"));
            }
        } finally {
            host.user.set(ALICE);
            send(
                    request("documents/" + uploaded.required("id").asText() + "?collection=policy")
                            .DELETE(),
                    204);
        }
        var deleted = send(ask(question, null), 200);
        assertFalse(deleted.required("modelCalled").asBoolean());
        assertTrue(deleted.required("evidence").isEmpty());
    }

    @Test
    void aSharedTokenCannotReplaceIdentityAndOtherOwnersCannotReadReplaceOrDelete()
            throws Exception {
        send(request("capabilities"), 401);
        send(upload("documents", "anonymous"), 401);
        host.user.set(ALICE);
        assertTrue(send(request("capabilities"), 200).path("privatePerUser").asBoolean());
        String path = "documents?policyKey=stay&effectiveFrom=2025-07-01&effectiveUntil=2025-08-01";
        String id = send(upload(path, "ROOM-210 上海住宿 500 元"), 201).required("id").asText();
        assertTrue(
                send(search(SEARCH.replace("07-01", "08-01")), 200).required("evidence").isEmpty());
        assertEquals(
                1,
                send(search(SEARCH), 200)
                        .required("evidence")
                        .required(0)
                        .required("version")
                        .asInt());
        for (User other :
                new User[] {new User("company-b", "alice"), new User("company-a", "bob")}) {
            host.user.set(other);
            assertTrue(send(request("documents"), 200).isEmpty());
            assertTrue(send(search(SEARCH), 200).required("evidence").isEmpty());
            send(upload(path + "&replaceId=" + id, "ROOM-210 forged"), 404);
            send(request("documents/" + id).DELETE(), 404);
        }
        host.user.set(ALICE);
        send(upload(path + "&replaceId=" + id, "ROOM-210 上海住宿 680 元"), 200);
        var hit = send(search(SEARCH), 200).required("evidence").required(0);
        assertEquals(2, hit.required("version").asInt());
        assertEquals("ROOM-210 上海住宿 680 元", hit.required("text").asText());
        host.user.set(null);
        send(request("documents/" + id).DELETE(), 401);
        host.user.set(ALICE);
        send(request("documents/" + id).DELETE(), 204);
        assertTrue(send(search(SEARCH), 200).required("evidence").isEmpty());
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(
            named = "ASSISTANT_TEST_KNOWLEDGE_SDK_SCRIPT",
            matches = ".+")
    void publicPackageCompletesTheRealHttpLifecycle() throws Exception {
        host.user.set(ALICE);
        var script = Path.of(System.getenv("ASSISTANT_TEST_KNOWLEDGE_SDK_SCRIPT")).toRealPath();
        assertEquals("knowledge-package.mjs", script.getFileName().toString());
        assertEquals(
                -1, java.nio.file.Files.mismatch(Path.of("../e2e/knowledge-package.mjs"), script));
        boolean browser = "true".equals(System.getenv("ASSISTANT_TEST_KNOWLEDGE_WIDGET"));
        var command = new ProcessBuilder("node", script.toString(), Integer.toString(port));
        if (browser)
            command.command().add(Path.of("../e2e/knowledge-widget.mjs").toRealPath().toString());
        var receipt = directory.resolve("consumer-result.txt");
        var process =
                command.directory(script.getParent().toFile())
                        .redirectError(ProcessBuilder.Redirect.INHERIT)
                        .redirectOutput(receipt.toFile())
                        .start();
        try {
            assertTrue(process.waitFor(browser ? 90 : 45, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
            var proof = java.nio.file.Files.readString(receipt).trim();
            assertTrue(proof.matches("KNOWLEDGE_PACKAGE_OK [a-f0-9]{64}"));
            if (browser) System.out.println("KNOWLEDGE_WIDGET_OK");
            System.out.println(proof);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    @Test
    void queuedJobIsBoundToOwnerAndAnIdempotentRetryReturnsTheSameJob() throws Exception {
        String path = "ingestions?collection=async";
        String body = "ROOM-210 合成异步资料";
        host.user.set(ALICE);
        var job = send(upload(path, body).header("Idempotency-Key", "run-1"), 202);
        String id = job.required("id").asText();
        assertEquals(
                id,
                send(upload(path, body).header("Idempotency-Key", "run-1"), 202)
                        .required("id")
                        .asText());
        send(upload(path, body + " changed").header("Idempotency-Key", "run-1"), 409);
        host.user.set(new User("company-b", "alice"));
        send(request("ingestions/" + id), 404);
        send(request("ingestions/" + id).DELETE(), 404);
        host.user.set(ALICE);
        long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
        while (System.nanoTime() < deadline) {
            job = send(request("ingestions/" + id), 200);
            if ("succeeded".equals(job.required("state").asText())) break;
            Thread.sleep(40);
        }
        assertEquals("succeeded", job.required("state").asText());
        assertTrue(send(search(SEARCH), 200).required("evidence").isEmpty());
        String scoped = SEARCH.replace("{", "{\"collection\":\"async\",");
        assertEquals(
                body,
                send(search(scoped), 200)
                        .required("evidence")
                        .required(0)
                        .required("text")
                        .asText());
    }
}
