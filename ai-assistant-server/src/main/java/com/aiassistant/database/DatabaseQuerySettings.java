package com.aiassistant.database;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("ai-assistant.database")
public record DatabaseQuerySettings(
        String url,
        String username,
        String password,
        String schema,
        String tenant,
        List<String> trustedModelUrls) {
    public DatabaseQuerySettings {
        schema = schema == null ? "public" : schema;
        tenant = tenant == null ? "default" : tenant;
        trustedModelUrls = trustedModelUrls == null ? List.of() : List.copyOf(trustedModelUrls);
    }

    @Override
    public String toString() {
        return "DatabaseQuerySettings[schema=" + schema + "]";
    }
}
