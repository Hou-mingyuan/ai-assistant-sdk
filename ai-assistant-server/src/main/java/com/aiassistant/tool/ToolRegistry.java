package com.aiassistant.tool;

import com.aiassistant.service.llm.StreamRequestContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Central registry for tools available to the LLM. Auto-populated from all {@link ToolDefinition}
 * beans; also supports programmatic registration.
 */
public class ToolRegistry {

    private static final Logger log = LoggerFactory.getLogger(ToolRegistry.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, ToolDefinition> tools = new ConcurrentHashMap<>();
    private final Object membershipLock = new Object();
    private long generation;
    private final ThreadLocal<MetadataScope> metadataScopes = new ThreadLocal<>();

    private record MetadataScope(Runnable check, StreamRequestContext context) {}

    public ToolRegistry(List<ToolDefinition> definitions) {
        if (definitions != null) {
            for (ToolDefinition d : definitions) {
                register(d);
            }
        }
        log.info("ToolRegistry initialized with {} tools: {}", tools.size(), tools.keySet());
    }

    public void register(ToolDefinition tool) {
        String name = tool.name();
        synchronized (membershipLock) {
            tools.put(name, tool);
            generation++;
        }
    }

    public boolean unregister(String toolName) {
        synchronized (membershipLock) {
            boolean removed = tools.remove(toolName) != null;
            if (removed) generation++;
            return removed;
        }
    }

    public int unregisterByPrefix(String prefix) {
        synchronized (membershipLock) {
            List<String> toRemove =
                    tools.keySet().stream().filter(name -> name.startsWith(prefix)).toList();
            toRemove.forEach(tools::remove);
            if (!toRemove.isEmpty()) generation++;
            return toRemove.size();
        }
    }

    public ToolDefinition get(String name) {
        return tools.get(name);
    }

    public boolean isEmpty() {
        return tools.isEmpty();
    }

    public Map<String, ToolDefinition> all() {
        return Collections.unmodifiableMap(tools);
    }

    /**
     * Scope synchronous request assembly without bypassing host overrides of the existing methods.
     * Nested scopes restore the previous binding, including after a failed host callback.
     */
    public <T> T withMetadataScope(
            Runnable check, StreamRequestContext context, Supplier<T> assembly) {
        var previous = metadataScopes.get();
        metadataScopes.set(
                new MetadataScope(
                        java.util.Objects.requireNonNull(check),
                        java.util.Objects.requireNonNull(context)));
        try {
            return metadataCallback(assembly);
        } finally {
            if (previous == null) metadataScopes.remove();
            else metadataScopes.set(previous);
        }
    }

    /** Invoke one host callback using the active request assembly scope, if present. */
    public <T> T metadataCallback(Supplier<T> callback) {
        MetadataScope scope = metadataScopes.get();
        if (scope == null) return callback.get();
        scope.check().run();
        T result;
        try (var ignored = scope.context().attach()) {
            result = callback.get();
        }
        scope.check().run();
        return result;
    }

    /**
     * Build an independent metadata snapshot. Host metadata may depend on the current user or
     * permissions, so it is never globally reused or shared with a caller's mutable JSON.
     */
    public ArrayNode toOpenAiToolsArray() {
        MetadataScope scope = metadataScopes.get();
        if (scope != null) scope.check().run();
        List<ToolDefinition> members;
        long version;
        synchronized (membershipLock) {
            members = List.copyOf(tools.values());
            version = generation;
        }

        ArrayNode arr = mapper.createArrayNode();
        for (ToolDefinition t : members) {
            ObjectNode tool = arr.addObject();
            tool.put("type", "function");
            ObjectNode fn = tool.putObject("function");
            fn.put("name", metadataCallback(t::name));
            fn.put("description", metadataCallback(t::description));
            JsonNode params =
                    metadataCallback(
                            () -> {
                                JsonNode schema = t.parametersSchema();
                                if (scope != null) scope.check().run();
                                return schema == null ? null : schema.deepCopy();
                            });
            if (params != null && !params.isNull()) {
                fn.set("parameters", params);
            } else {
                fn.putObject("parameters").put("type", "object");
            }
        }
        if (scope != null) {
            scope.check().run();
            synchronized (membershipLock) {
                if (generation != version)
                    throw new IllegalStateException(
                            "Tool registry changed while preparing metadata; retry the request");
            }
        }
        return arr;
    }

    /**
     * Execute a tool by name with the given arguments JSON. Logs structured audit info: tool name,
     * args size, result size, and latency.
     */
    public String execute(String toolName, JsonNode arguments) throws Exception {
        ToolDefinition tool = tools.get(toolName);
        if (tool == null) {
            throw new IllegalArgumentException("Unknown tool: " + toolName);
        }
        long start = System.currentTimeMillis();
        try {
            String result = tool.execute(arguments);
            long elapsed = System.currentTimeMillis() - start;
            log.info(
                    "tool.call name={} argsSize={} resultSize={} latencyMs={} status=ok",
                    toolName,
                    arguments != null ? arguments.toString().length() : 0,
                    result != null ? result.length() : 0,
                    elapsed);
            return result;
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - start;
            log.warn(
                    "tool.call name={} argsSize={} latencyMs={} status=error",
                    toolName,
                    arguments != null ? arguments.toString().length() : 0,
                    elapsed);
            throw e;
        }
    }
}
