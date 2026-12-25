package com.aiassistant.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;

import com.aiassistant.model.SessionData;
import com.aiassistant.security.ConversationOwner;
import com.aiassistant.service.RedisSessionStore;
import com.aiassistant.service.SessionStore;
import com.aiassistant.stats.RedisTokenUsageTracker;
import com.aiassistant.stats.TokenUsageTracker;
import jakarta.servlet.FilterChain;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The same cross-replica scenarios run with Redis 7 in Testcontainers or a disposable local
 * process. No endpoint, data directory or password can be supplied by the caller.
 */
@EnabledIf("hasRuntime")
class RedisCrossReplicaE2ETest {
    private static final String BINARY = System.getenv("ASSISTANT_TEST_REDIS_BIN");
    private static GenericContainer<?> docker;
    private static Process process;
    private static Socket control;
    private static RedisStandaloneConfiguration server;
    @TempDir static Path work;

    private LettuceConnectionFactory connectionFactory;
    private LettuceConnectionFactory secondConnection;
    private StringRedisTemplate template;
    private StringRedisTemplate replica;

    static boolean hasRuntime() {
        return (BINARY != null && !BINARY.isBlank())
                || DockerClientFactory.instance().isDockerAvailable();
    }

    @BeforeAll
    static void start() throws Exception {
        if (BINARY == null || BINARY.isBlank()) {
            docker =
                    new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
                            .withExposedPorts(6379);
            docker.start();
            server = new RedisStandaloneConfiguration(docker.getHost(), docker.getMappedPort(6379));
            return;
        }
        Path binary = Path.of(BINARY);
        assertTrue(
                binary.isAbsolute() && Files.isRegularFile(binary) && Files.isExecutable(binary),
                "ASSISTANT_TEST_REDIS_BIN must point to a trusted local redis-server executable");
        String host = "127.0.0.1";
        int port;
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName(host))) {
            port = socket.getLocalPort();
        }
        String password = UUID.randomUUID().toString();
        server = new RedisStandaloneConfiguration(host, port);
        server.setPassword(password);
        // Keep the temporary password out of command lines and test reports.
        Path config = work.resolve("test-redis.conf");
        Files.writeString(
                config,
                "bind 127.0.0.1\nprotected-mode yes\ndaemonize no\n"
                        + "save \"\"\nappendonly no\nport "
                        + port
                        + "\nrequirepass "
                        + password
                        + "\n");
        process =
                new ProcessBuilder(binary.toString(), config.getFileName().toString())
                        .directory(work.toFile())
                        .redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .start();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (process.isAlive() && System.nanoTime() < end) {
            var client = new Socket();
            try {
                client.connect(new InetSocketAddress(host, port), 250);
                client.setSoTimeout(3000);
                var out = client.getOutputStream();
                out.write(("AUTH " + password + "\r\n").getBytes(StandardCharsets.US_ASCII));
                out.flush();
                if (!"+OK\r\n"
                        .equals(
                                new String(
                                        client.getInputStream().readNBytes(5),
                                        StandardCharsets.US_ASCII))) {
                    throw new IOException("Local Redis authentication failed");
                }
                control = client;
                return;
            } catch (IOException starting) {
                client.close();
                Thread.sleep(50);
            }
        }
        fail("Temporary Redis failed to listen on loopback");
    }

    @AfterAll
    static void stop() throws Exception {
        if (docker != null) docker.close();
        if (process != null) {
            try (Socket client = control) {
                // Only the authenticated control channel created for this process may stop it.
                if (client != null && process.isAlive()) {
                    var out = client.getOutputStream();
                    out.write("SHUTDOWN NOSAVE\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    process.waitFor(5, TimeUnit.SECONDS);
                }
            } finally {
                if (process.isAlive()) process.destroyForcibly();
            }
            assertTrue(process.waitFor(5, TimeUnit.SECONDS), "Temporary Redis is still running");
            try (var check = new Socket()) {
                check.connect(new InetSocketAddress("127.0.0.1", server.getPort()), 4000);
                fail("Temporary Redis listener was not released");
            } catch (java.net.ConnectException closed) {
                System.out.println("REDIS_LOOPBACK_CLOSED port=" + server.getPort());
            }
        }
    }

    @BeforeEach
    void setUp() {
        connectionFactory = new LettuceConnectionFactory(server);
        connectionFactory.afterPropertiesSet();
        secondConnection = new LettuceConnectionFactory(server);
        secondConnection.afterPropertiesSet();
        template = new StringRedisTemplate(connectionFactory);
        replica = new StringRedisTemplate(secondConnection);
        try (var connection = connectionFactory.getConnection()) {
            var info = connection.serverCommands().info("server");
            assertNotNull(info);
            String version = info.getProperty("redis_version", "");
            assertTrue(version.startsWith("7."), "Use Redis 7 for the cross-replica checks");
            System.out.println(
                    "REDIS_REPLICA_TEST "
                            + (process == null ? "docker" : "loopback")
                            + " "
                            + version);
        }
    }

    @AfterEach
    void tearDown() {
        if (secondConnection != null) secondConnection.destroy();
        if (connectionFactory != null) connectionFactory.destroy();
    }

    private RedisRateLimitFilter rateLimitFilter(int limit, LongSupplier clock) {
        AiAssistantProperties props = new AiAssistantProperties();
        props.setRateLimit(limit);
        return new RedisRateLimitFilter(props, template, clock);
    }

    private boolean sendChat(RedisRateLimitFilter filter, String ip) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/ai-assistant/chat");
        req.setRemoteAddr(ip);
        MockHttpServletResponse res = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);
        filter.doFilter(req, res, chain);
        return res.getStatus() != 429;
    }

    @Test
    void rateLimit_enforcedGloballyAcrossReplicas() throws Exception {
        AtomicLong clock = new AtomicLong(1_000_000);
        RedisRateLimitFilter replicaA = rateLimitFilter(3, clock::get);
        var config = new AiAssistantProperties();
        config.setRateLimit(3);
        RedisRateLimitFilter replicaB = new RedisRateLimitFilter(config, replica, clock::get);
        String ip = "10.0.0.1";

        assertTrue(sendChat(replicaA, ip));
        assertTrue(sendChat(replicaB, ip));
        assertTrue(sendChat(replicaA, ip));
        assertFalse(sendChat(replicaB, ip), "4th request across replicas must be blocked globally");
    }

    @Test
    void rateLimit_slidingWindowReleasesAfterWindow() throws Exception {
        AtomicLong clock = new AtomicLong(5_000_000);
        RedisRateLimitFilter filter = rateLimitFilter(2, clock::get);
        String ip = "10.0.0.2";

        assertTrue(sendChat(filter, ip));
        assertTrue(sendChat(filter, ip));
        assertFalse(sendChat(filter, ip)); // still within the trailing 60s window

        clock.addAndGet(60_001); // slide past the window
        assertTrue(sendChat(filter, ip), "capacity frees up after the window slides");
    }

    @Test
    void tokenQuota_enforcedGloballyAcrossReplicas() {
        TokenUsageTracker replicaA = new RedisTokenUsageTracker(template);
        TokenUsageTracker replicaB = new RedisTokenUsageTracker(replica);
        String tenant = "e2e-tenant-1";
        replicaA.setQuota(tenant, 100);

        assertTrue(replicaA.tryReserveQuota(tenant, 60)); // reserved = 60
        assertTrue(replicaB.tryReserveQuota(tenant, 30)); // reserved = 90 (B sees A's reservation)
        assertFalse(replicaB.tryReserveQuota(tenant, 30)); // 90 + 30 > 100 -> rejected
        assertTrue(replicaA.tryReserveQuota(tenant, 10)); // reserved = 100 (exact boundary)
        assertFalse(replicaB.tryReserveQuota(tenant, 1)); // 100 + 1 > 100 -> globally consistent
    }

    @Test
    void session_visibleAcrossReplicas() {
        SessionStore replicaA = new RedisSessionStore(template);
        SessionStore replicaB = new RedisSessionStore(replica);
        String user = "e2e-user-1";
        SessionData input = new SessionData();
        input.setTitle("from A");

        SessionData created = replicaA.create(user, input);
        assertNotNull(created.getId());

        SessionData seenByB = replicaB.get(user, created.getId());
        assertNotNull(seenByB, "session created on replica A must be visible on replica B");
        assertEquals("from A", seenByB.getTitle());
        assertEquals(1, replicaB.list(user).size());
    }

    @Test
    void sharedGatewayDoesNotMergeConversationOwnersAcrossIndependentClients() {
        var storeA = new RedisSessionStore(template);
        var storeB = new RedisSessionStore(replica);
        var same = new MockHttpServletRequest();
        same.setUserPrincipal(() -> "owner");
        same.setAttribute(AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE, "north");
        same.addHeader("X-AI-Token", "shared");
        String key = ConversationOwner.require(same).storageKey();
        SessionData input = new SessionData();
        input.setTitle("original");
        String id = storeA.create(key, input).getId();
        for (var identity : List.of(List.of("south", "owner"), List.of("north", "another"))) {
            var different = new MockHttpServletRequest();
            different.addHeader("X-AI-Token", "shared");
            different.setUserPrincipal(() -> identity.get(1));
            different.setAttribute(
                    AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE, identity.get(0));
            String other = ConversationOwner.require(different).storageKey();
            assertTrue(storeB.list(other).isEmpty());
            assertNull(storeB.get(other, id));
            assertNull(storeB.update(other, id, new SessionData()));
            assertFalse(storeB.delete(other, id));
        }
        assertEquals("original", storeB.get(key, id).getTitle());
        assertTrue(storeB.delete(key, id));
        assertNull(storeA.get(key, id));
    }
}
