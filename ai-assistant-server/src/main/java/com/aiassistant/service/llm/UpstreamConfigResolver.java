package com.aiassistant.service.llm;

import com.aiassistant.config.AiAssistantProperties;
import com.aiassistant.security.DefaultSsrfPolicy;
import com.aiassistant.security.SsrfPolicy;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.Locale;
import java.util.Set;

/**
 * 解析并校验前端透传的 {@code X-AI-Upstream-*} 请求头（protocol / baseUrl / apiKey / model）。
 *
 * <p>当请求未携带任何 {@code X-AI-Upstream-*} 头时返回 {@code null}，由原有服务端配置执行；携带上游配置时直接按前端选择转发， 并保留协议校验和
 * {@link SsrfPolicy} 防护。
 */
public class UpstreamConfigResolver {

    public static final String HEADER_PROTOCOL = "X-AI-Upstream-Protocol";
    public static final String HEADER_BASE_URL = "X-AI-Upstream-Base-Url";
    public static final String HEADER_API_KEY = "X-AI-Upstream-Key";
    public static final String HEADER_MODEL = "X-AI-Upstream-Model";

    private static final Set<String> SUPPORTED_PROTOCOLS =
            Set.of("openai", "openai-responses", "anthropic", "gemini");

    private final AiAssistantProperties properties;
    private final SsrfPolicy ssrfPolicy;

    public UpstreamConfigResolver(AiAssistantProperties properties) {
        this(properties, DefaultSsrfPolicy.INSTANCE);
    }

    public UpstreamConfigResolver(AiAssistantProperties properties, SsrfPolicy ssrfPolicy) {
        this.properties = properties != null ? properties : new AiAssistantProperties();
        this.ssrfPolicy = ssrfPolicy != null ? ssrfPolicy : DefaultSsrfPolicy.INSTANCE;
    }

    /** 解析对话/文件接口携带的上游配置；未传任何上游头时返回 {@code null}。 */
    public UpstreamTarget resolveOptional(HttpServletRequest request, String fallbackModel) {
        if (request == null) {
            return null;
        }
        UpstreamTarget target =
                resolveFromValues(
                        request.getHeader(HEADER_PROTOCOL),
                        request.getHeader(HEADER_BASE_URL),
                        request.getHeader(HEADER_API_KEY),
                        request.getHeader(HEADER_MODEL),
                        fallbackModel,
                        true,
                        false);
        String effort = header(request, "X-AI-Upstream-Reasoning-Effort");
        if (effort == null) return target;
        if (target == null
                || !Set.of("openai", "openai-responses").contains(target.protocol())
                || !Set.of("low", "medium", "high", "xhigh", "max").contains(effort)) {
            throw new InvalidUpstreamException(
                    400, "INVALID_UPSTREAM_CONFIG", "Invalid reasoning effort for upstream");
        }
        return new UpstreamTarget(
                target.protocol(), target.baseUri(), target.apiKey(), target.model(), effort);
    }

    /** 解析仅拉取模型列表场景的配置（不要求传 model，允许通过请求头或显式参数传入）。 */
    public UpstreamTarget resolveForDiscovery(
            HttpServletRequest request,
            String explicitProtocol,
            String explicitBaseUrl,
            String explicitApiKey) {
        String protocol = firstNonBlank(explicitProtocol, header(request, HEADER_PROTOCOL));
        String baseUrl = firstNonBlank(explicitBaseUrl, header(request, HEADER_BASE_URL));
        String apiKey = firstNonBlank(explicitApiKey, header(request, HEADER_API_KEY));
        return resolveFromValues(protocol, baseUrl, apiKey, null, null, false, true);
    }

    public UpstreamTarget resolveFromValues(
            String rawProtocol,
            String rawBaseUrl,
            String rawApiKey,
            String rawModel,
            String fallbackModel,
            boolean requireModel,
            boolean forceRequired) {
        String protocol = trimToNull(rawProtocol);
        String baseUrl = trimToNull(rawBaseUrl);
        String apiKey = trimToNull(rawApiKey);
        String modelHeader = trimToNull(rawModel);

        boolean anyUpstreamHint =
                forceRequired
                        || protocol != null
                        || baseUrl != null
                        || apiKey != null
                        || modelHeader != null;
        if (!anyUpstreamHint) {
            return null;
        }

        String normalizedProtocol = protocol == null ? "openai" : protocol.toLowerCase(Locale.ROOT);
        if (!SUPPORTED_PROTOCOLS.contains(normalizedProtocol)) {
            throw new InvalidUpstreamException(
                    400,
                    "INVALID_UPSTREAM_CONFIG",
                    "Unsupported upstream protocol: "
                            + normalizedProtocol
                            + " (expected openai, openai-responses, anthropic, or gemini)");
        }

        if (baseUrl == null) {
            throw new InvalidUpstreamException(
                    400,
                    "INVALID_UPSTREAM_CONFIG",
                    "Header " + HEADER_BASE_URL + " is required when using client upstream");
        }

        URI uri = parseAndValidateUri(baseUrl);
        String resolvedModel = firstNonBlank(modelHeader, trimToNull(fallbackModel));
        if (requireModel && resolvedModel == null) {
            throw new InvalidUpstreamException(
                    400,
                    "INVALID_UPSTREAM_CONFIG",
                    "Model is required via " + HEADER_MODEL + " or request.model");
        }

        return new UpstreamTarget(normalizedProtocol, uri, apiKey, resolvedModel);
    }

    private URI parseAndValidateUri(String rawBaseUrl) {
        URI uri;
        try {
            uri = URI.create(rawBaseUrl.trim());
        } catch (IllegalArgumentException e) {
            throw new InvalidUpstreamException(
                    400, "INVALID_UPSTREAM_CONFIG", "Invalid upstream base URL");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"https".equals(scheme) && !"http".equals(scheme)) {
            throw new InvalidUpstreamException(
                    400, "INVALID_UPSTREAM_CONFIG", "Upstream base URL must use http or https");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new InvalidUpstreamException(
                    400, "INVALID_UPSTREAM_CONFIG", "Upstream base URL must include a host");
        }
        if (!properties.isClientUpstreamAllowPrivate()) {
            try {
                ssrfPolicy.validate(uri);
            } catch (IllegalArgumentException | SecurityException e) {
                throw new InvalidUpstreamException(403, "SSRF_BLOCKED", e.getMessage());
            }
        }
        return uri;
    }

    private static String header(HttpServletRequest request, String name) {
        return request != null ? trimToNull(request.getHeader(name)) : null;
    }

    private static String firstNonBlank(String primary, String secondary) {
        String p = trimToNull(primary);
        return p != null ? p : trimToNull(secondary);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** 客户自带上游校验或权限异常，携带精准 HTTP 状态码与错误码，便于控制器统一返回。 */
    public static class InvalidUpstreamException extends RuntimeException {

        private final int statusCode;
        private final String errorCode;

        public InvalidUpstreamException(int statusCode, String errorCode, String message) {
            super(message);
            this.statusCode = statusCode;
            this.errorCode = errorCode;
        }

        public int getStatusCode() {
            return statusCode;
        }

        public String getErrorCode() {
            return errorCode;
        }
    }
}
