package com.aiassistant.service.llm;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.config.AiAssistantProperties;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class UpstreamConfigResolverTest {

    // Pin the accepted test URI so header/model checks never depend on public DNS.
    private static UpstreamConfigResolver withMockUpstream(
            AiAssistantProperties props, String baseUrl) {
        return new UpstreamConfigResolver(props, uri -> assertEquals(baseUrl, uri.toString()));
    }

    @Test
    void returnsNullWhenNoUpstreamHeadersProvided() {
        AiAssistantProperties props = new AiAssistantProperties();
        UpstreamConfigResolver resolver = new UpstreamConfigResolver(props);

        MockHttpServletRequest request = new MockHttpServletRequest();
        assertNull(resolver.resolveOptional(request, "gpt-4o-mini"));
        assertNull(resolver.resolveOptional(null, "gpt-4o-mini"));
    }

    @Test
    void resolvesClientModelWithoutServerConfiguration() {
        AiAssistantProperties props = new AiAssistantProperties();
        String baseUrl = "https://openai.test/v1";
        UpstreamConfigResolver resolver = withMockUpstream(props, baseUrl);

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(UpstreamConfigResolver.HEADER_BASE_URL, baseUrl);
        request.addHeader(UpstreamConfigResolver.HEADER_API_KEY, "sk-test");
        request.addHeader(UpstreamConfigResolver.HEADER_MODEL, "client-model");

        UpstreamTarget target = resolver.resolveOptional(request, "server-model");
        assertEquals("client-model", target.model());
        assertEquals("sk-test", target.apiKey());
        assertTrue(props.resolveApiKeys().isEmpty());
    }

    @Test
    void resolvesOpenAiAnthropicGeminiAndMasksApiKeyInToString() {
        AiAssistantProperties props = new AiAssistantProperties();
        String baseUrl = "https://anthropic.test";
        UpstreamConfigResolver resolver = withMockUpstream(props, baseUrl);

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(UpstreamConfigResolver.HEADER_PROTOCOL, "anthropic");
        request.addHeader(UpstreamConfigResolver.HEADER_BASE_URL, baseUrl);
        request.addHeader(UpstreamConfigResolver.HEADER_API_KEY, "sk-ant-secret-key");
        request.addHeader(UpstreamConfigResolver.HEADER_MODEL, "claude-sonnet-4-20250514");

        UpstreamTarget target = resolver.resolveOptional(request, null);
        assertNotNull(target);
        assertEquals("anthropic", target.protocol());
        assertEquals(baseUrl, target.baseUri().toString());
        assertEquals("sk-ant-secret-key", target.apiKey());
        assertEquals("claude-sonnet-4-20250514", target.model());
        assertFalse(target.toString().contains("sk-ant-secret-key"));
    }

    @Test
    void fallsBackToRequestModelAndDefaultOpenAiProtocol() {
        AiAssistantProperties props = new AiAssistantProperties();
        String baseUrl = "https://deepseek.test/v1";
        UpstreamConfigResolver resolver = withMockUpstream(props, baseUrl);

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(UpstreamConfigResolver.HEADER_BASE_URL, baseUrl);
        request.addHeader(UpstreamConfigResolver.HEADER_API_KEY, "sk-ds-123");

        UpstreamTarget target = resolver.resolveOptional(request, "deepseek-chat");
        assertNotNull(target);
        assertEquals("openai", target.protocol());
        assertEquals("deepseek-chat", target.model());
    }

    @Test
    void rejectsUnsupportedProtocolMissingModelAndSsrfAddresses() {
        AiAssistantProperties props = new AiAssistantProperties();
        UpstreamConfigResolver resolver = new UpstreamConfigResolver(props);

        MockHttpServletRequest badProto = new MockHttpServletRequest();
        badProto.addHeader(UpstreamConfigResolver.HEADER_PROTOCOL, "bedrock");
        badProto.addHeader(UpstreamConfigResolver.HEADER_BASE_URL, "https://example.com/v1");
        badProto.addHeader(UpstreamConfigResolver.HEADER_MODEL, "m");
        assertEquals(
                400,
                assertThrows(
                                UpstreamConfigResolver.InvalidUpstreamException.class,
                                () -> resolver.resolveOptional(badProto, null))
                        .getStatusCode());

        MockHttpServletRequest missingModel = new MockHttpServletRequest();
        String baseUrl = "https://openai.test/v1";
        var modelResolver = withMockUpstream(props, baseUrl);
        missingModel.addHeader(UpstreamConfigResolver.HEADER_BASE_URL, baseUrl);
        assertEquals(
                400,
                assertThrows(
                                UpstreamConfigResolver.InvalidUpstreamException.class,
                                () -> modelResolver.resolveOptional(missingModel, null))
                        .getStatusCode());

        MockHttpServletRequest localhostUrl = new MockHttpServletRequest();
        localhostUrl.addHeader(UpstreamConfigResolver.HEADER_BASE_URL, "http://127.0.0.1:11434");
        localhostUrl.addHeader(UpstreamConfigResolver.HEADER_MODEL, "llama3");
        UpstreamConfigResolver.InvalidUpstreamException ssrfEx =
                assertThrows(
                        UpstreamConfigResolver.InvalidUpstreamException.class,
                        () -> resolver.resolveOptional(localhostUrl, null));
        assertEquals(403, ssrfEx.getStatusCode());
        assertEquals("SSRF_BLOCKED", ssrfEx.getErrorCode());

        MockHttpServletRequest metadataUrl = new MockHttpServletRequest();
        metadataUrl.addHeader(
                UpstreamConfigResolver.HEADER_BASE_URL, "http://169.254.169.254/latest");
        metadataUrl.addHeader(UpstreamConfigResolver.HEADER_MODEL, "m");
        assertEquals(
                403,
                assertThrows(
                                UpstreamConfigResolver.InvalidUpstreamException.class,
                                () -> resolver.resolveOptional(metadataUrl, null))
                        .getStatusCode());
    }

    @Test
    void allowPrivateFlagPermitsLoopbackForLocalDevelopment() {
        AiAssistantProperties props = new AiAssistantProperties();
        props.setClientUpstreamAllowPrivate(true);
        UpstreamConfigResolver resolver = new UpstreamConfigResolver(props);

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(UpstreamConfigResolver.HEADER_BASE_URL, "http://127.0.0.1:11434/v1");
        request.addHeader(UpstreamConfigResolver.HEADER_MODEL, "qwen2.5");

        UpstreamTarget target = resolver.resolveOptional(request, null);
        assertNotNull(target);
        assertEquals("qwen2.5", target.model());
    }
}
