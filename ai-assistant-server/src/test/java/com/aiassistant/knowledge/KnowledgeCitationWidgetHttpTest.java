package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Actual Starter HTTP/index and installed UI; only the proposal and review responses are fixtures.
 */
@EnabledIfEnvironmentVariable(named = "ASSISTANT_TEST_KNOWLEDGE_SDK_SCRIPT", matches = ".+")
@EnabledIfEnvironmentVariable(named = "ASSISTANT_TEST_KNOWLEDGE_WIDGET", matches = "true")
@SpringBootTest(
        classes = KnowledgeLifecycleHttpTest.Host.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "server.address=127.0.0.1",
            "ai-assistant.provider=openai",
            "ai-assistant.api-key=synthetic-citation-model-key",
            "ai-assistant.model=citation-fixture-model",
            "ai-assistant.llm-max-retries=0",
            "ai-assistant.context-path=/helper",
            "ai-assistant.knowledge.enabled=true",
            "ai-assistant.knowledge.allow-client-upstream=false",
            "ai-assistant.knowledge.retrieval-mode=lexical",
            "ai-assistant.knowledge.grounding.enabled=true",
            "ai-assistant.access-token=local-fixture",
            "ai-assistant.allowed-origins=http://127.0.0.1",
            "ai-assistant.rate-limit=0",
            "ai-assistant.database.enabled=false",
            "ai-assistant.warmup-enabled=false",
            "ai-assistant.websocket-enabled=false",
            "ai-assistant.url-fetch-enabled=false",
            "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration"
        })
@DirtiesContext
class KnowledgeCitationWidgetHttpTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final KnowledgeModels.Scope OWNER =
            new KnowledgeModels.Scope("company-a", "alice");
    private static final String COLLECTION = "citation-fixture";
    private static final String FILE_NAME = "synthetic-policy.txt";
    private static final String QUERY = "KB-CITE-120 上海住宿";
    private static final String QUOTE = "上海住宿上限每晚680元。";
    private static final String TEXT = "🐾 合成政策 KB-CITE-120。 " + QUOTE;
    private static final KnowledgePolicy POLICY =
            new KnowledgePolicy("lodging", "2025-01-01", null);
    private static MockWebServer upstream;
    private static final List<String> CALLS = new CopyOnWriteArrayList<>();
    private static final AtomicInteger STARTUP_PROBES = new AtomicInteger();
    private static final AtomicReference<Runnable> REPLACE_ON_REVIEW = new AtomicReference<>();
    private static final AtomicReference<Throwable> FIXTURE_FAILURE = new AtomicReference<>();

    @TempDir static Path directory;
    @LocalServerPort int port;
    @Autowired KnowledgeLifecycleHttpTest.Host host;
    @Autowired KnowledgeService knowledge;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) throws Exception {
        upstream = new MockWebServer();
        upstream.setDispatcher(
                new Dispatcher() {
                    @Override
                    public MockResponse dispatch(RecordedRequest request) {
                        try {
                            return modelReply(request);
                        } catch (Exception | AssertionError failure) {
                            FIXTURE_FAILURE.compareAndSet(null, failure);
                            return new MockResponse().setResponseCode(500);
                        }
                    }
                });
        upstream.start(InetAddress.getByName("127.0.0.1"), 0);
        registry.add(
                "ai-assistant.base-url", () -> "http://127.0.0.1:" + upstream.getPort() + "/v1");
        registry.add(
                "ai-assistant.knowledge.directory", () -> directory.resolve("sources").toString());
    }

    @AfterAll
    static void stopUpstream() throws Exception {
        if (upstream != null) upstream.close();
    }

    private static MockResponse modelReply(RecordedRequest request) throws Exception {
        assertEquals("Bearer synthetic-citation-model-key", request.getHeader("Authorization"));
        if ("GET".equals(request.getMethod()) && "/v1/models".equals(request.getPath())) {
            STARTUP_PROBES.incrementAndGet();
            return new MockResponse()
                    .addHeader("Content-Type", "application/json")
                    .setBody("{\"data\":[]}");
        }
        assertEquals("POST", request.getMethod());
        assertEquals("/v1/chat/completions", request.getPath());
        var body = JSON.readTree(request.getBody().readUtf8());
        assertEquals("citation-fixture-model", body.path("model").asText());
        JsonNode context = null;
        for (var message : body.path("messages")) {
            if ("user".equals(message.path("role").asText())) {
                context = JSON.readTree(message.path("content").asText());
            }
        }
        assertNotNull(context);
        assertEquals(QUERY, context.path("question").asText());
        assertEquals(TEXT, context.at("/sources/0/text").asText());
        var content = JSON.createObjectNode();
        if (context.has("proposal")) {
            CALLS.add("review");
            var claims = context.at("/proposal/claims");
            assertEquals(1, claims.size());
            var citation = claims.get(0).at("/citations/0");
            assertEquals(QUOTE, citation.path("quote").asText());
            content.put("verdict", "supported")
                    .putArray("claims")
                    .addObject()
                    .put("id", claims.get(0).path("id").asText())
                    .put("verdict", "supported");
            if (CALLS.size() == 4) REPLACE_ON_REVIEW.get().run();
        } else {
            CALLS.add("proposal");
            content.put("status", "answered")
                    .putArray("claims")
                    .addObject()
                    .put("text", QUOTE)
                    .putArray("citations")
                    .addObject()
                    .put("source", "来源1")
                    .put("quote", QUOTE);
        }
        var envelope = JSON.createObjectNode();
        envelope.putArray("choices")
                .addObject()
                .put("finish_reason", "stop")
                .putObject("message")
                .put("content", content.toString());
        return new MockResponse()
                .addHeader("Content-Type", "application/json")
                .setBody(envelope.toString());
    }

    @Test
    void installedWidgetHighlightsAnExactQuoteAndRejectsAReplacedRevision() throws Exception {
        host.user.set(new KnowledgeLifecycleHttpTest.User(OWNER.tenantId(), OWNER.userId()));
        var initial = knowledge.ingest(OWNER, COLLECTION, FILE_NAME, TEXT, null, POLICY);
        REPLACE_ON_REVIEW.set(
                () -> {
                    var replaced =
                            knowledge.ingest(
                                    OWNER,
                                    COLLECTION,
                                    FILE_NAME,
                                    TEXT.replace("680", "720"),
                                    initial.id(),
                                    POLICY);
                    assertEquals(initial.version() + 1, replaced.version());
                });

        var consumerScript =
                Path.of(System.getenv("ASSISTANT_TEST_KNOWLEDGE_SDK_SCRIPT")).toRealPath();
        assertEquals("knowledge-package.mjs", consumerScript.getFileName().toString());
        assertEquals(-1, Files.mismatch(Path.of("../e2e/knowledge-package.mjs"), consumerScript));
        var script = Path.of("../e2e/knowledge-citation-widget.mjs").toRealPath();
        var receipt = directory.resolve("citation-browser-receipt.txt");
        var process =
                new ProcessBuilder(
                                "node",
                                script.toString(),
                                Integer.toString(port),
                                initial.id(),
                                Integer.toString(initial.version()))
                        .directory(consumerScript.getParent().toFile())
                        .redirectError(ProcessBuilder.Redirect.INHERIT)
                        .redirectOutput(receipt.toFile())
                        .start();
        try {
            assertTrue(process.waitFor(75, TimeUnit.SECONDS), "Citation browser timed out");
            assertNull(FIXTURE_FAILURE.get(), () -> String.valueOf(FIXTURE_FAILURE.get()));
            assertEquals(0, process.exitValue());
            assertEquals(List.of("proposal", "review", "proposal", "review"), CALLS);
            assertEquals(1, STARTUP_PROBES.get());
            assertEquals(5, upstream.getRequestCount());
            var proof = Files.readString(receipt).trim();
            assertTrue(proof.matches("KNOWLEDGE_CITATION_WIDGET_OK [a-f0-9]{64}"));
            System.out.println(proof);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
            host.user.set(null);
            REPLACE_ON_REVIEW.set(null);
        }
    }
}
