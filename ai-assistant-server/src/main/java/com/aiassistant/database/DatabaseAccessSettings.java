package com.aiassistant.database;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Fixed mappings for a verified tenant and/or an authenticated application principal. */
@ConfigurationProperties(prefix = "ai-assistant.database.access", ignoreUnknownFields = false)
public record DatabaseAccessSettings(Mode mode, Map<String, Table> tables) {
    public enum Mode {
        SCOPED,
        SHARED_READER
    }

    public DatabaseAccessSettings {
        mode = mode == null ? Mode.SCOPED : mode;
        tables = tables == null ? Map.of() : Map.copyOf(tables);
        if (mode == Mode.SHARED_READER && !tables.isEmpty())
            throw new IllegalArgumentException("Cannot mix shared-reader with per-table grants");
    }

    public record Table(Set<String> columns, String tenantColumn, String userColumn) {
        public Table {
            columns = columns == null ? Set.of() : Set.copyOf(columns);
            if (columns.isEmpty()
                    || (tenantColumn == null && userColumn == null)
                    || (tenantColumn != null
                            && (tenantColumn.isBlank() || tenantColumn.equals(userColumn)))
                    || (userColumn != null && userColumn.isBlank()))
                throw new IllegalArgumentException(
                        "Each database table needs columns and a distinct scope key");
        }
    }

    DatabaseAccessPolicy.Grant resolve(String tenant, String user) {
        if (tables.isEmpty()) throw new SecurityException("请先配置数据库访问范围");
        var grant = new LinkedHashMap<String, DatabaseAccessPolicy.Table>();
        tables.forEach(
                (name, table) -> {
                    var predicates = new LinkedHashMap<String, String>();
                    if (table.tenantColumn == null && !"default".equals(tenant))
                        throw new SecurityException("多租户查库需要租户列");
                    if (table.tenantColumn != null) predicates.put(table.tenantColumn, tenant);
                    if (table.userColumn != null) {
                        if (user == null) throw new SecurityException("查库需要已登录用户");
                        predicates.put(table.userColumn, user);
                    }
                    grant.put(name, new DatabaseAccessPolicy.Table(table.columns, predicates));
                });
        return new DatabaseAccessPolicy.Grant("configured", grant);
    }
}
