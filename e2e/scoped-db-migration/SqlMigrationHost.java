import com.aiassistant.database.DatabaseAccessPolicy;
import com.aiassistant.knowledge.KnowledgeIdentityResolver;
import com.aiassistant.security.HmacTenantTokens;
import com.aiassistant.service.llm.ChatCompletionClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.Principal;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import reactor.core.publisher.Flux;

@Configuration(proxyBeanMethods = false)
@EnableAutoConfiguration
public class SqlMigrationHost {
    static final String TENANT = "fixture-verified-tenant";
    static final String ALICE = "synthetic-orders-alice";
    static final String BOB = "synthetic-orders-bob";
    static final String KEY = System.getenv("ONLY_LOCAL_FIXTURE_HMAC_SECRET");
    static final String ALICE_PROOF = UUID.randomUUID().toString();
    static final String BOB_PROOF = UUID.randomUUID().toString();
    static final String SESSION = "local-migration-proof-session";
    static final String DB_QUESTION = "查库：列出我的订单金额";
    static final String TOTALS = "查库：汇总我的订单金额、商品明细金额、净收款和订单数，仅统计有明细且有收款的订单";
    static final String AMBIGUOUS = "查库：合并订单明细和收款以后算几笔";
    static final String EXACT = "查库：授信额度恰好等于 9007199254740992.01 的订单数";
    static final String OVER = "查库：按订单合计净收款，只列出超过100.06元的订单号，按合计降序";
    static final String UNDER = "查库：按订单合计净收款，只列出超过100.08元的订单号，按合计降序";
    static final String GROUPED = """
            {"from":"payments","joins":["fk2"],
             "select":[{"column":"orders.id","as":"订单号"},
                       {"column":"payments.amount","aggregate":"SUM","as":"合计","hidden":true}],
             "having":[{"as":"合计","op":">","value":"100.06"}],
             "order":[{"as":"合计","direction":"DESC"}]}
            """;
    static final String ORDINARY_QUESTION = "普通问题：用一句话介绍测试环境";
    static final String ORDINARY_RESULT = "正常会话仍能回答。";
    static final String ONLY_AMOUNT = "120.07";
    static final String OTHER_OWNER_AMOUNT = "981.42";
    static final String OTHER_TENANT_AMOUNT = "777.77";
    static final String HIDDEN_NOTE = "fixture-unlisted-private-note";
    static final String ARCHIVED = "604.19";
    static final String VIEW = "legacy_readonly_view";
    static final String PLAN = """
            {"from":"orders","select":[{"column":"orders.amount","as":"订单金额"}]}
            """;
    // Two lines and three payments for one order would produce six rows in a raw join.
    static final String UNSAFE_TOTALS = """
            {"from":"orders","joins":["fk1","fk2"],"select":[
             {"column":"orders.amount","aggregate":"SUM","as":"订单金额"},
             {"column":"items.price","multiply":"items.qty","aggregate":"SUM","as":"明细金额"},
             {"column":"payments.amount","aggregate":"SUM","as":"净收款"},
             {"column":"orders.id","aggregate":"COUNT","as":"订单数"}]}
            """;
    static final String SAFE_TOTALS = """
            {"from":"orders","preAggregates":[
             {"relation":"fk1","type":"INNER","as":"lines","select":[
              {"column":"items.price","multiply":"items.qty","aggregate":"SUM","as":"subtotal"}]},
             {"relation":"fk2","type":"INNER","as":"receipts","select":[
              {"column":"payments.amount","aggregate":"SUM","as":"subtotal"}]}],
             "select":[{"column":"orders.amount","aggregate":"SUM","as":"订单金额"},
             {"column":"lines.subtotal","aggregate":"SUM","as":"明细金额"},
             {"column":"receipts.subtotal","aggregate":"SUM","as":"净收款"},
             {"column":"orders.id","aggregate":"COUNT","as":"订单数"}]}
            """;
    static final ObjectMapper JSON = new ObjectMapper();
    static final AtomicInteger PLANS = new AtomicInteger();
    static final AtomicInteger TOTAL_PLANS = new AtomicInteger();
    static final AtomicInteger THRESHOLD_PLANS = new AtomicInteger();
    static final AtomicInteger GROUP_PLANS = new AtomicInteger();
    static final AtomicInteger NORMAL = new AtomicInteger();
    static final AtomicInteger POLICY = new AtomicInteger();
    static volatile boolean REVOKED;

    record FixturePrincipal(String tenantId, String name) implements KnowledgeIdentityResolver.TenantPrincipal {
        @Override public String getName() { return name; }
    }
    @Bean FilterRegistrationBean<Filter> localHostIdentity() {
        var filter = new FilterRegistrationBean<Filter>((request, response, chain) -> {
            var http = (HttpServletRequest) request;
            String proof = http.getHeader("X-Only-Local-Host-Fixture");
            Principal principal = ALICE_PROOF.equals(proof) ? new FixturePrincipal(TENANT, ALICE)
                    : BOB_PROOF.equals(proof) ? new FixturePrincipal(TENANT, BOB) : null;
            chain.doFilter(new HttpServletRequestWrapper(http) {
                @Override public Principal getUserPrincipal() { return principal; }
            }, response);
        });
        filter.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return filter;
    }
    @Bean @ConditionalOnProperty(name = "fixture.policy.enabled", havingValue = "true")
    DatabaseAccessPolicy migratedPolicy() {
        return subject -> {
            POLICY.incrementAndGet();
            if (REVOKED || !TENANT.equals(subject.tenantId()) || !ALICE.equals(subject.userId())) return null;
            var rows = Map.of("tenant_id", TENANT, "owner_id", ALICE);
            return new DatabaseAccessPolicy.Grant("scope-fixture-start-v1", Map.of(
                "orders", new DatabaseAccessPolicy.Table(Set.of("id", "amount", "credit_limit"), rows),
                "items", new DatabaseAccessPolicy.Table(Set.of("order_id", "price", "qty"), rows),
                "payments", new DatabaseAccessPolicy.Table(Set.of("order_id", "amount"), rows)));
        };
    }
    @Bean ChatCompletionClient deterministicLocalClient() {
        return new ChatCompletionClient() {
            @Override public String complete(ObjectNode request, String unused) {
                String wire = request.path("messages").toString();
                if (wire.contains("Plan one read-only PostgreSQL query")) {
                    require(wire.contains("orders") && wire.contains("amount"),
                            "Planner did not receive scoped catalog and question");
                    require(!wire.contains("owner_id") && !wire.contains("tenant_id") && !wire.contains("private_note"),
                            "Planning catalog contains hidden columns");
                    require(!wire.contains(VIEW) && !wire.contains("orders_history") && !wire.contains(ALICE) && !wire.contains(BOB) && !wire.contains(TENANT)
                            && !containsPrivateValues(wire), "Planning catalog contains hidden view, row identifiers or data");
                    if (wire.contains("按订单合计净收款")) {
                        GROUP_PLANS.incrementAndGet();
                        require(wire.contains("having") && wire.contains("hidden"), "Missing aggregate rules");
                        require(wire.contains("100.06") != wire.contains("100.08"), "Threshold missing or reused");
                        return wire.contains("100.06") ? GROUPED : GROUPED.replace("100.06","100.08");
                    }
                    if (wire.contains("授信额度恰好等于")) {
                        THRESHOLD_PLANS.incrementAndGet();
                        require(wire.contains("9007199254740992.01"), "Lost the requested decimal threshold");
                        return """
                            {"from":"orders","select":[{"column":"orders.id","aggregate":"COUNT","as":"订单数"}],
                             "filters":[{"column":"orders.credit_limit","op":"=","value":9007199254740992.01}]}
                            """;
                    }
                    if (wire.contains("汇总我的订单金额") || wire.contains("合并订单明细")) {
                        TOTAL_PLANS.incrementAndGet();
                        require(wire.contains("items") && wire.contains("payments") && wire.contains("fk2"),
                                "Visible relationships missing from plan");
                        if (wire.contains("合并订单明细")) return UNSAFE_TOTALS.replace("orders.id", "*");
                        if (!wire.contains("Previous plan:")) return UNSAFE_TOTALS;
                        require(wire.contains("preAggregates"), "Planner has no supported correction");
                        return SAFE_TOTALS;
                    }
                    require(wire.contains("列出我的订单金额"), "Unexpected planning question");
                    PLANS.incrementAndGet();
                    return PLAN;
                }
                require(wire.contains(ORDINARY_QUESTION), "Unexpected normal chat fixture request");
                require(!wire.contains(DB_QUESTION) && !containsPrivateValues(wire) && !wire.contains("订单金额")
                        && !wire.contains("净收款") && !wire.contains("合并订单明细") && !wire.contains("9007199254740992"),
                        "Scoped question or answer crossed into ordinary provider history");
                NORMAL.incrementAndGet();
                return ORDINARY_RESULT;
            }
            @Override public Flux<String> completeStream(ObjectNode request, String unused) {
                return Flux.just(complete(request, unused));
            }
        };
    }

    private static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
    private static boolean containsPrivateValues(String value) {
        return value.contains(ONLY_AMOUNT) || value.contains(OTHER_OWNER_AMOUNT) || value.contains(OTHER_TENANT_AMOUNT)
                || value.contains("100.07") || value.contains("720.42") || value.contains(ARCHIVED) || value.contains(HIDDEN_NOTE);
    }
    private static void seedFixture() throws Exception {
        String url = System.getenv("ONLY_LOCAL_FIXTURE_DATABASE");
        require(url != null && url.matches("jdbc:postgresql://127[.]0[.]0[.]1:[1-9][0-9]{3,4}/postgres"), "Owned local fixture required");
        String reader = System.getenv("AI_ASSISTANT_DATABASE_PASSWORD");
        require(reader != null && reader.matches("[a-f0-9]{48}"), "Synthetic reader password required");
        try (var db = java.sql.DriverManager.getConnection(url, "scope_fixture_bootstrap",
                     System.getenv("ONLY_LOCAL_FIXTURE_BOOTSTRAP_PASSWORD")); var st = db.createStatement()) {
            st.execute("CREATE SCHEMA scoped_orders");
            st.execute("CREATE TABLE scoped_orders.orders(id integer primary key, amount numeric(8,2), tenant_id text, owner_id text, private_note text)");
            st.execute("INSERT INTO scoped_orders.orders VALUES (1,120.07,'fixture-verified-tenant','synthetic-orders-alice','fixture-unlisted-private-note'), (2,981.42,'fixture-verified-tenant','synthetic-orders-bob','fixture-unlisted-private-note'), (3,777.77,'other-signed-tenant','synthetic-orders-alice','fixture-unlisted-private-note')");
            st.execute("CREATE VIEW scoped_orders.legacy_readonly_view AS SELECT id,amount FROM scoped_orders.orders");
            // Conventional inheritance can return the same parent key a second time.
            // This child is not in the grant. Declarative payment partitions are part of the grant.
            st.execute("CREATE TABLE scoped_orders.orders_history() INHERITS(scoped_orders.orders)");
            st.execute("INSERT INTO scoped_orders.orders_history VALUES (1,604.19,'fixture-verified-tenant','synthetic-orders-alice','fixture-unlisted-private-note')");
            st.execute("ALTER TABLE scoped_orders.orders ADD COLUMN credit_limit numeric(20,2) DEFAULT 9007199254740992.01");
            st.execute("CREATE TABLE scoped_orders.items(order_id int REFERENCES scoped_orders.orders(id), price numeric(8,2), qty int, tenant_id text, owner_id text)");
            st.execute("CREATE TABLE scoped_orders.payments(order_id int REFERENCES scoped_orders.orders(id), amount numeric(8,2), tenant_id text, owner_id text) PARTITION BY LIST (tenant_id)");
            st.execute("CREATE TABLE scoped_orders.red_payments PARTITION OF scoped_orders.payments FOR VALUES IN ('fixture-verified-tenant')");
            st.execute("CREATE TABLE scoped_orders.other_payments PARTITION OF scoped_orders.payments DEFAULT");
            st.execute("INSERT INTO scoped_orders.items VALUES (1,14.03,3,'fixture-verified-tenant','synthetic-orders-alice'), (1,77.98,1,'fixture-verified-tenant','synthetic-orders-alice'), (1,981.42,1,'fixture-verified-tenant','synthetic-orders-bob'), (1,777.77,1,'other-signed-tenant','synthetic-orders-alice'), (2,100,1,'fixture-verified-tenant','synthetic-orders-alice')");
            st.execute("INSERT INTO scoped_orders.payments VALUES (1,80.02,'fixture-verified-tenant','synthetic-orders-alice'), (1,30.05,'fixture-verified-tenant','synthetic-orders-alice'), (1,-10.00,'fixture-verified-tenant','synthetic-orders-alice'), (1,981.42,'fixture-verified-tenant','synthetic-orders-bob'), (1,777.77,'other-signed-tenant','synthetic-orders-alice'), (3,100,'fixture-verified-tenant','synthetic-orders-alice')");
            st.execute("CREATE ROLE scope_fixture_reader LOGIN PASSWORD '" + reader + "'");
            st.execute("GRANT USAGE ON SCHEMA scoped_orders TO scope_fixture_reader");
            st.execute("GRANT SELECT ON scoped_orders.orders, scoped_orders.items, scoped_orders.payments, scoped_orders.legacy_readonly_view TO scope_fixture_reader");
        }
        try (var db = java.sql.DriverManager.getConnection(url, "scope_fixture_reader", reader);
             var st = db.createStatement(); var rows = st.executeQuery("SELECT (SELECT COUNT(*) FROM scoped_orders.orders), has_table_privilege('scoped_orders.orders','SELECT'), has_table_privilege('scoped_orders.orders','INSERT'), has_table_privilege('scoped_orders.orders','UPDATE'), has_table_privilege('scoped_orders.orders','DELETE')")) {
            require(rows.next() && rows.getInt(1) == 4 && rows.getBoolean(2) && !rows.getBoolean(3)
                    && !rows.getBoolean(4) && !rows.getBoolean(5), "Fixture reader privilege/row controls invalid");
        }
    }

    private static HttpResponse<String> send(HttpClient client, int port, String endpoint, String question, String token, String proof) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/auth-scope/" + endpoint))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                .header("X-AI-Token", token).header("X-Tenant-Id", "untrusted-tenant-override")
                .header("X-User-Id", ALICE).POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                    Map.of("action", "chat", "text", question, "sessionId", SESSION))));
        if (proof != null) request.header("X-Only-Local-Host-Fixture", proof);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
    private static void expectDenied(HttpResponse<String> response, String stage) throws Exception {
        require(response.statusCode() == 403 && "DATABASE_PERMISSION_ERROR".equals(JSON.readTree(response.body()).path("errorCode").asText()),
                stage + " expected explicit database-permission denial, got " + response.statusCode());
        require(!containsPrivateValues(response.body()), stage + " denied body contained values");
    }
    private static void expectScopedRows(String answer, String stage) {
        require(answer.contains("订单金额") && answer.contains(ONLY_AMOUNT), stage + " missing approved row");
        require(!answer.contains(OTHER_OWNER_AMOUNT) && !answer.contains(OTHER_TENANT_AMOUNT)
                        && !answer.contains(ARCHIVED) && !answer.contains(HIDDEN_NOTE),
                stage + " out-of-scope or private data returned");
    }
    private static void normal(HttpClient client, int port, String token) throws Exception {
        var response = send(client, port, "chat", ORDINARY_QUESTION, token, ALICE_PROOF);
        require(response.statusCode() == 200 && JSON.readTree(response.body()).path("result").asText().equals(ORDINARY_RESULT),
                "Ordinary chat did not recover");
    }
    public static void main(String[] options) throws Exception {
        require(KEY != null && KEY.matches("[a-f0-9]{48}"), "Synthetic signing key required");
        seedFixture();
        try (var client = HttpClient.newBuilder().proxy(ProxySelector.of(null)).connectTimeout(Duration.ofSeconds(5)).build()) {
            for (boolean scoped : new boolean[]{false, true}) {
                var app = new SpringApplication(SqlMigrationHost.class);
                app.setWebApplicationType(WebApplicationType.SERVLET);
                var args = Arrays.copyOf(options, options.length + 1);
                args[options.length] = "--fixture.policy.enabled=" + scoped;
                try (var server = app.run(args)) {
                    int port = ((WebServerApplicationContext) server).getWebServer().getPort();
                    String token = HmacTenantTokens.issue(TENANT, 90, KEY, Instant.now());
                    if (!scoped) {
                        expectDenied(send(client, port, "chat", DB_QUESTION, token, ALICE_PROOF), "old connection only");
                        require(PLANS.get() == 0 && POLICY.get() == 0, "Legacy unscoped request reached planner or policy");
                        normal(client, port, token);
                        continue;
                    }
                    var paid = send(client, port, "chat", DB_QUESTION, token, ALICE_PROOF);
                    require(paid.statusCode() == 200, "Allowed planned /chat status=" + paid.statusCode());
                    expectScopedRows(JSON.readTree(paid.body()).path("result").asText(), "chat");
                    var streamed = send(client, port, "sse", DB_QUESTION, token, ALICE_PROOF);
                    require(streamed.statusCode() == 200 && streamed.body().contains("event:message"), "Allowed typed SSE missing message");
                    expectScopedRows(streamed.body(), "sse");
                    require(PLANS.get() == 2 && POLICY.get() >= 8, "SQL plan or dynamic authorization checks missing");
                    var sums = send(client, port, "chat", TOTALS, token, ALICE_PROOF);
                    String table = JSON.readTree(sums.body()).path("result").asText();
                    require(sums.statusCode() == 200 && table.equals(
                            "| 订单金额 | 明细金额 | 净收款 | 订单数 |\n| --- | --- | --- | --- |\n| 120.07 | 120.07 | 100.07 | 1 |"),
                            "Incorrect synthetic order totals: " + table);
                    var totalsStream = send(client, port, "sse", TOTALS, token, ALICE_PROOF);
                    require(totalsStream.statusCode() == 200 && totalsStream.body().contains("event:message")
                            && totalsStream.body().contains("| 120.07 | 120.07 | 100.07 | 1 |"),
                            "Streaming result differs from authorized totals");
                    var uncertain = send(client, port, "chat", AMBIGUOUS, token, ALICE_PROOF);
                    String clarification = JSON.readTree(uncertain.body()).path("result").asText();
                    require(uncertain.statusCode() == 200 && clarification.contains("重复")
                            && !clarification.contains("|") && !clarification.contains("fk1")
                            && !containsPrivateValues(clarification), "Ambiguous count needs clarification");
                    require(TOTAL_PLANS.get() == 5, "Expected two corrections and one immediate clarification");
                    var exact = send(client, port, "chat", EXACT, token, ALICE_PROOF);
                    require(exact.statusCode() == 200 && JSON.readTree(exact.body()).path("result").asText()
                            .equals("| 订单数 |\n| --- |\n| 1 |") && THRESHOLD_PLANS.get() == 1,
                            "The decimal threshold must reach the database to the cent");
                    var over = send(client, port, "chat", OVER, token, ALICE_PROOF);
                    require(over.statusCode() == 200 && JSON.readTree(over.body()).path("result").asText()
                            .equals("| 订单号 |\n| --- |\n| 1 |"), "Hidden total must not become an extra column");
                    var emptyGroup = send(client, port, "sse", UNDER, token, ALICE_PROOF);
                    require(emptyGroup.statusCode() == 200 && emptyGroup.body().contains("没有找到符合条件的记录")
                            && !emptyGroup.body().contains("订单号") && !containsPrivateValues(emptyGroup.body())
                            && GROUP_PLANS.get() == 2, "Scope, refunds or cents changed after grouping");
                    normal(client, port, token);
                    expectDenied(send(client, port, "chat", OVER, token, BOB_PROOF), "other user's summary");
                    require(GROUP_PLANS.get() == 2, "Denied group request reached planner");
                    expectDenied(send(client, port, "chat", DB_QUESTION, token, BOB_PROOF), "other same-tenant principal");
                    expectDenied(send(client, port, "chat", DB_QUESTION, token, null), "self-reported identity");
                    String otherTenant = HmacTenantTokens.issue("other-signed-tenant", 90, KEY, Instant.now());
                    expectDenied(send(client, port, "chat", DB_QUESTION, otherTenant, ALICE_PROOF), "signed tenant conflict");
                    REVOKED = true;
                    expectDenied(send(client, port, "chat", DB_QUESTION, token, ALICE_PROOF), "revoked principal");
                    var deniedSse = send(client, port, "sse", DB_QUESTION, token, ALICE_PROOF);
                    require(deniedSse.statusCode() == 200 && deniedSse.body().contains("event:error")
                            && !deniedSse.body().contains("event:message") && !containsPrivateValues(deniedSse.body()), "Revoked SSE emitted message or values");
                    normal(client, port, token);
                    require(PLANS.get() == 2 && TOTAL_PLANS.get() == 5 && NORMAL.get() == 3, "Denied request reached planner or chat recovery was not exercised");
                }
            }
        }
        System.out.println("MIGRATION_SQL_OK oldConnection=403 scopedChat=200 scopedSse=200 retainedRows=1 otherOwnerRows=0 otherTenantRows=0 sameTenantOther=403 forged=403 conflictingTenant=403 revoked=403 revokedSse=typedError ordinary=3 privateValuesInOrdinaryPayload=0 externalProvider=0 orderTotal=120.07 lines=120.07 netPaid=100.07 orders=1 correctedChatAndSse=2 clarified=1 exactDecimal=1 inheritedRows=0 groupedOver=1 groupedUnder=0 hiddenTotals=0");
    }
}
