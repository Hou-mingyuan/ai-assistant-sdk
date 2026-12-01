package com.aiassistant.service.llm;

import java.net.URI;

/**
 * 前端逐请求传入的用户自备上游配置（BYOK）。
 *
 * <p>{@link #toString()} 故意省略 {@code apiKey}，防止在日志、堆栈或异常信息中泄露用户密钥。
 */
public record UpstreamTarget(
        String protocol, URI baseUri, String apiKey, String model, String reasoningEffort) {

    public UpstreamTarget(String protocol, URI baseUri, String apiKey, String model) {
        this(protocol, baseUri, apiKey, model, null);
    }

    public UpstreamTarget {
        protocol = protocol == null ? "openai" : protocol.trim().toLowerCase();
        apiKey = apiKey == null ? "" : apiKey.trim();
        model = model == null ? "" : model.trim();
    }

    public boolean hasApiKey() {
        return !apiKey.isEmpty();
    }

    public UpstreamTarget withModel(String nextModel) {
        return new UpstreamTarget(protocol, baseUri, apiKey, nextModel, reasoningEffort);
    }

    @Override
    public String toString() {
        return "UpstreamTarget[protocol="
                + protocol
                + ", host="
                + (baseUri != null ? baseUri.getHost() : "")
                + ", model="
                + model
                + "]";
    }
}
