package com.aiassistant.database;

import java.sql.*;
import java.util.*;

final class PgCatalog {
    final Map<String, Map<String, String>> tables = new LinkedHashMap<>();
    final Map<String, Relation> relations = new LinkedHashMap<>();
    private final Map<String, Map<String, String>> rowScopes = new HashMap<>();
    private final Set<String> partitioned = new HashSet<>();

    // An ordinary inheritance child has its own authorization and may duplicate a
    // parent's primary key. Declarative partitions instead store the parent's rows.
    String source(String schema, String table) {
        return (partitioned.contains(table) ? "" : "ONLY ") + ident(schema) + "." + ident(table);
    }

    Map<String, String> rowScope(String table) {
        return rowScopes.getOrDefault(table, Map.of());
    }

    /** Build a separate planning view. Never expose hidden guard columns or bind values. */
    PgCatalog restrict(DatabaseAccessPolicy.Grant grant) {
        PgCatalog visible = new PgCatalog();
        for (var entry : grant.tables().entrySet()) {
            var columns = tables.get(entry.getKey());
            var table = entry.getValue();
            if (columns == null
                    || !columns.keySet().containsAll(table.columns())
                    || !columns.keySet().containsAll(table.rowEquals().keySet()))
                throw new DatabasePermissionException();
        }
        tables.forEach(
                (name, columns) -> {
                    var allowed = grant.tables().get(name);
                    if (allowed == null) return;
                    var selected = new LinkedHashMap<String, String>();
                    columns.forEach(
                            (key, type) -> {
                                if (allowed.columns().contains(key)) selected.put(key, type);
                            });
                    visible.tables.put(name, Collections.unmodifiableMap(selected));
                    if (partitioned.contains(name)) visible.partitioned.add(name);
                    visible.rowScopes.put(name, allowed.rowEquals());
                });
        for (var relation : relations.values()) {
            var child = visible.tables.get(relation.child());
            var parent = visible.tables.get(relation.parent());
            if (child == null
                    || parent == null
                    || relation.columns().isEmpty()
                    || !relation.columns().stream()
                            .allMatch(
                                    pair ->
                                            child.containsKey(pair.left())
                                                    && parent.containsKey(pair.right()))) continue;
            visible.relations.put(
                    "fk" + (visible.relations.size() + 1),
                    new Relation(
                            relation.child(), relation.parent(), List.copyOf(relation.columns())));
        }
        return visible;
    }

    record Pair(String left, String right) {}

    record Relation(String child, String parent, List<Pair> columns) {}

    static PgCatalog read(Connection db, String schema) throws SQLException {
        PgCatalog catalog = new PgCatalog();
        String columns =
                """
            SELECT c.relname, a.attname, format_type(a.atttypid,a.atttypmod), c.relkind='p'
            FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
            JOIN pg_attribute a ON a.attrelid=c.oid
            WHERE n.nspname=? AND c.relkind IN ('r','p') AND a.attnum>0 AND NOT a.attisdropped
              AND has_schema_privilege(n.oid,'USAGE') AND has_column_privilege(c.oid,a.attnum,'SELECT')
            ORDER BY c.relname,a.attnum LIMIT 1201
            """;
        try (var st = db.prepareStatement(columns)) {
            st.setString(1, schema);
            try (var rs = st.executeQuery()) {
                int count = 0;
                while (rs.next()) {
                    if (++count > 1200)
                        throw new IllegalArgumentException("可见字段超过 1200，请缩小只读账号的授权范围");
                    if (rs.getBoolean(4)) catalog.partitioned.add(rs.getString(1));
                    catalog.tables
                            .computeIfAbsent(rs.getString(1), k -> new LinkedHashMap<>())
                            .put(rs.getString(2), rs.getString(3));
                }
            }
        }
        String keys =
                """
            SELECT c.conname, child.relname,parent.relname,a.attname,b.attname
            FROM pg_constraint c JOIN pg_class child ON child.oid=c.conrelid
            JOIN pg_class parent ON parent.oid=c.confrelid AND parent.relnamespace=child.relnamespace
            JOIN pg_namespace n ON n.oid=child.relnamespace
            CROSS JOIN LATERAL unnest(c.conkey,c.confkey) WITH ORDINALITY AS k(src,dst,ord)
            JOIN pg_attribute a ON a.attrelid=child.oid AND a.attnum=k.src
            JOIN pg_attribute b ON b.attrelid=parent.oid AND b.attnum=k.dst
            WHERE c.contype='f' AND n.nspname=? ORDER BY child.relname,c.conname,k.ord
            """;
        try (var st = db.prepareStatement(keys)) {
            st.setString(1, schema);
            try (var rs = st.executeQuery()) {
                while (rs.next()) {
                    String child = rs.getString(2), parent = rs.getString(3);
                    String id = child + "\0" + rs.getString(1);
                    catalog.relations.putIfAbsent(
                            id, new Relation(child, parent, new ArrayList<>()));
                    catalog.relations
                            .get(id)
                            .columns
                            .add(new Pair(rs.getString(4), rs.getString(5)));
                }
            }
        }
        catalog.relations
                .values()
                .removeIf(
                        rel ->
                                rel.columns.stream()
                                        .anyMatch(
                                                pair ->
                                                        !catalog.tables
                                                                        .getOrDefault(
                                                                                rel.child, Map.of())
                                                                        .containsKey(pair.left)
                                                                || !catalog.tables
                                                                        .getOrDefault(
                                                                                rel.parent,
                                                                                Map.of())
                                                                        .containsKey(pair.right)));
        var visibleRelations = List.copyOf(catalog.relations.values());
        catalog.relations.clear();
        for (var relation : visibleRelations)
            catalog.relations.put("fk" + (catalog.relations.size() + 1), relation);
        return catalog;
    }

    String describe() {
        var out = new StringBuilder();
        tables.forEach((name, cols) -> out.append(name).append(' ').append(cols).append('\n'));
        relations.forEach(
                (id, rel) ->
                        out.append(id)
                                .append(": ")
                                .append(rel.child)
                                .append(" -> ")
                                .append(rel.parent)
                                .append(' ')
                                .append(rel.columns)
                                .append('\n'));
        return out.toString();
    }

    static String ident(String value) {
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }
}
