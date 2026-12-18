package com.aiassistant.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import com.aiassistant.config.AiAssistantAuthFilter;
import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.config.TenantContext;
import com.aiassistant.security.HmacTenantTokens;
import jakarta.servlet.FilterChain;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** Tests for the security filter-order contract in {@link AiAssistantSecurityAutoConfiguration}. */
class AiAssistantSecurityAutoConfigurationHardeningTest {

    private final WebApplicationContextRunner contextRunner =
            new WebApplicationContextRunner()
                    .withPropertyValues("server.port=0")
                    .withBean(AiAssistantProperties.class)
                    .withConfiguration(
                            AutoConfigurations.of(AiAssistantSecurityAutoConfiguration.class));

    @Test
    void filterOrderContractIsStable() {
        assertThat(AiAssistantSecurityAutoConfiguration.FILTER_ORDER_API_VERSION).isEqualTo(-5);
        assertThat(AiAssistantSecurityAutoConfiguration.FILTER_ORDER_TRACING).isEqualTo(-4);
        assertThat(AiAssistantSecurityAutoConfiguration.FILTER_ORDER_SSE_COMPRESSION).isEqualTo(-3);
        assertThat(AiAssistantSecurityAutoConfiguration.FILTER_ORDER_TENANT).isEqualTo(-2);
        assertThat(AiAssistantSecurityAutoConfiguration.FILTER_ORDER_REQUEST_ID).isEqualTo(-1);
        assertThat(AiAssistantSecurityAutoConfiguration.FILTER_ORDER_RATE_LIMIT).isEqualTo(0);
        assertThat(AiAssistantSecurityAutoConfiguration.FILTER_ORDER_AUTH).isEqualTo(1);
    }

    @Test
    void propertiesObjectAvailable() {
        contextRunner.run(
                ctx -> {
                    assertThat(ctx.getStartupFailure()).isNull();
                    assertThat(ctx.getBean(AiAssistantProperties.class)).isNotNull();
                });
    }

    @Test
    void hmacContextUsesVerifiedTrimmedTenantNotTheUnsignedHeader() throws Exception {
        var properties = properties("hmac", "synthetic-filter-key");
        var chain = registeredFilterChain(properties);
        var token =
                HmacTenantTokens.issue(
                        "  fixture-tenant  ", 90, properties.getAccessToken(), Instant.now());
        var response = chain.send(token, "another-tenant");

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(chain.tenant.get()).isEqualTo("fixture-tenant");
        assertThat(chain.verifiedTenant.get()).isEqualTo("fixture-tenant");
        assertThat(TenantContext.get()).isNull();
    }

    @Test
    void hmacRejectionStillIncludesTraceAndHonorsExistingRateLimit() throws Exception {
        var properties = properties("hmac", "synthetic-filter-key");
        properties.setRateLimit(1);
        var chain = registeredFilterChain(properties);
        var rejected = chain.send(null, "unverified-tenant");

        assertThat(rejected.getStatus()).isEqualTo(401);
        assertThat(rejected.getHeader("X-Trace-Id")).isEqualTo("filter-order-regression");
        assertThat(rejected.getHeader("X-Request-Id")).isEqualTo("filter-order-regression");
        assertThat(rejected.getHeader("X-RateLimit-Limit")).isEqualTo("1");
        assertThat(chain.send(null, "other-unverified-tenant").getStatus()).isEqualTo(429);
        assertThat(chain.tenant.get()).isNull();
        assertThat(TenantContext.get()).isNull();
    }

    @Test
    void sharedAuthenticationKeepsExistingOrderAndTenantSelection() throws Exception {
        var properties = properties("shared", "synthetic-shared-key");
        var chain = registeredFilterChain(properties);
        var valid = chain.send(properties.getAccessToken(), "  shared-fixture  ");

        assertThat(valid.getStatus()).isEqualTo(200);
        assertThat(chain.tenant.get()).isEqualTo("shared-fixture");
        assertThat(chain.verifiedTenant.get()).isNull();
        assertThat(chain.send("wrong-key", "another-tenant").getStatus()).isEqualTo(401);
        assertThat(chain.tenant.get()).isNull();
        assertThat(TenantContext.get()).isNull();
    }

    @Test
    void hmacWithoutConfiguredAuthStillDoesNotTrustTheUnsignedHeader() throws Exception {
        var chain = registeredFilterChain(properties("hmac", null));
        var response = chain.send(null, "unverified-tenant");

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(chain.tenant.get()).isEqualTo("default");
        assertThat(chain.verifiedTenant.get()).isNull();
        assertThat(TenantContext.get()).isNull();
    }

    private static AiAssistantProperties properties(String mode, String key) {
        var properties = new AiAssistantProperties();
        properties.setContextPath("/ai-assistant");
        properties.setAuthMode(mode);
        properties.setAccessToken(key);
        properties.setRateLimit(0);
        return properties;
    }

    // Use production filter registrations and their runtime order, not a manually ordered chain.
    private static RegisteredFilterChain registeredFilterChain(AiAssistantProperties properties) {
        var config = new AiAssistantSecurityAutoConfiguration();
        List<FilterRegistrationBean<?>> filters =
                new ArrayList<>(
                        List.of(
                                config.aiAssistantApiVersionFilter(properties),
                                config.aiAssistantTracingFilter(properties),
                                config.aiAssistantSseCompressionFilter(properties),
                                config.aiAssistantTenantFilter(properties),
                                config.aiAssistantRequestIdFilter(properties),
                                config.aiAssistantLocalRateLimitFilterWhenRedisDisabled(
                                        properties)));
        if (properties.getAccessToken() != null)
            filters.add(config.aiAssistantAuthFilter(properties));
        filters.sort(Comparator.comparingInt(FilterRegistrationBean::getOrder));
        return new RegisteredFilterChain(filters);
    }

    private static final class RegisteredFilterChain {
        private final AtomicReference<String> tenant = new AtomicReference<>();
        private final AtomicReference<Object> verifiedTenant = new AtomicReference<>();
        private final FilterChain chain;

        private RegisteredFilterChain(List<FilterRegistrationBean<?>> filters) {
            FilterChain next =
                    (req, res) -> {
                        tenant.set(TenantContext.tenantId());
                        verifiedTenant.set(
                                req.getAttribute(AiAssistantAuthFilter.VERIFIED_TENANT_ATTRIBUTE));
                    };
            for (var registration : filters.reversed()) {
                FilterChain downstream = next;
                next = (req, res) -> registration.getFilter().doFilter(req, res, downstream);
            }
            chain = next;
        }

        private MockHttpServletResponse send(String token, String unsignedTenant) throws Exception {
            tenant.set(null);
            verifiedTenant.set(null);
            var req = new MockHttpServletRequest("POST", "/ai-assistant/chat");
            req.setRemoteAddr("127.0.0.1");
            req.addHeader("X-Request-Id", "filter-order-regression");
            if (token != null) req.addHeader("X-AI-Token", token);
            if (unsignedTenant != null) req.addHeader("X-Tenant-Id", unsignedTenant);
            var response = new MockHttpServletResponse();
            chain.doFilter(req, response);
            return response;
        }
    }
}
