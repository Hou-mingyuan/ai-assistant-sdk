package com.aiassistant.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Java client SDK for AI Assistant.
 *
 * <pre>{@code
 * var client = AiAssistantClient.builder()
 *     .baseUrl("http://localhost:8080/ai-assistant")
 *     .token("your-token")
 *     .build();
 *
 * String reply = client.chat("Hello!");
 * client.chatStream("Tell me a joke", chunk -> System.out.print(chunk));
 * }</pre>
 */
public class AiAssistantClient {

    private static final Pattern SAFE_TENANT_ID = Pattern.compile("[a-zA-Z0-9_.:-]{1,64}");
    private static final Pattern DATABASE_COMMAND =
            Pattern.compile("(?iuU)^\\s*(?:/db(?=\\s|$)|查(?:测试库|数据库|库))");
    private static final Pattern STREAM_ERROR =
            Pattern.compile("\\[([A-Z_]*ERROR|RATE_LIMITED|TIMEOUT|QUOTA_EXCEEDED)]");
    private static final int MAX_QUERY_CHARS = 3_000_000;

    private final String baseUrl;
    private final String token;
    private final String tenantId;
    private final HttpClient httpClient;
    private final ObjectMapper mapper;
    private final Duration timeout;

    private AiAssistantClient(Builder builder) {
        this.baseUrl = normalizeBaseUrl(builder.baseUrl);
        this.token = normalizeToken(builder.token);
        this.tenantId = normalizeTenantId(builder.tenantId);
        this.timeout = validateTimeout(builder.timeout);
        this.mapper = new ObjectMapper();
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * Create an in-memory conversation for one user and one task. The client itself stays
     * stateless.
     */
    public ChatConversation newConversation() {
        return new ChatConversation(this, ChatConversation.MAX_CHARS);
    }

    /** Lower the retained text budget for a host with a smaller context limit. */
    public ChatConversation newConversation(int maxHistoryChars) {
        return new ChatConversation(this, maxHistoryChars);
    }

    static boolean isDatabaseQuestion(String text) {
        return text != null && DATABASE_COMMAND.matcher(text).find();
    }

    public String chat(String text) throws Exception {
        return chat(text, null, null);
    }

    public String chat(String text, String systemPrompt, String model) throws Exception {
        return readResult(post("/chat", chatBody(text, systemPrompt, model)));
    }

    static Map<String, Object> chatBody(String text, String systemPrompt, String model) {
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("text", text);
        body.put("action", "chat");
        if (systemPrompt != null) body.put("systemPrompt", systemPrompt);
        if (model != null) body.put("model", model);

        return body;
    }

    String completeTurn(Map<String, Object> body, ConversationRequest call) throws Exception {
        return readResult(post("/chat", body, call));
    }

    public String translate(String text, String targetLang) throws Exception {
        JsonNode resp =
                post(
                        "/chat",
                        Map.of("text", text, "action", "translate", "targetLang", targetLang));
        return readResult(resp);
    }

    public String summarize(String text) throws Exception {
        JsonNode resp = post("/chat", Map.of("text", text, "action", "summarize"));
        return readResult(resp);
    }

    /**
     * Delivers complete SSE events as they arrive. If the stream ends inside a data event, earlier
     * chunks may already be visible, but the call fails with {@code STREAM_INCOMPLETE}. Database
     * queries hold all rows until the stream ends successfully.
     */
    public void chatStream(String text, Consumer<String> onChunk) throws Exception {
        chatStream(text, null, null, onChunk);
    }

    public void chatStream(String text, String systemPrompt, String model, Consumer<String> onChunk)
            throws Exception {
        streamTurn(chatBody(text, systemPrompt, model), onChunk, null);
    }

    void streamTurn(Map<String, Object> body, Consumer<String> onChunk, ConversationRequest call)
            throws Exception {
        if (onChunk == null) {
            throw new IllegalArgumentException("onChunk is required");
        }

        HttpRequest request =
                buildRequest("/stream", body).header("Accept", "text/event-stream").build();

        var response = send(request, HttpResponse.BodyHandlers.ofInputStream(), call);
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            String errorBody;
            try (BufferedReader reader =
                    new BufferedReader(
                            new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                errorBody = reader.lines().collect(java.util.stream.Collectors.joining("\n"));
            }
            throw apiException(response.statusCode(), errorBody, response.headers());
        }

        String id = requestId(response.headers());
        // A database response is one result. A later error invalidates every earlier frame.
        boolean query = isDatabaseQuestion((String) body.get("text"));
        StringBuilder result = new StringBuilder();
        Consumer<String> deliver = query ? result::append : onChunk;
        try (BufferedReader reader =
                new BufferedReader(
                        new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            StringBuilder eventData = new StringBuilder();
            boolean partialDataField = false;
            String line;
            while ((line = reader.readLine()) != null) {
                if (call != null) call.check();
                if (line.isEmpty()) {
                    partialDataField = false;
                    String data = takeSseData(eventData, id);
                    if (data == null) continue;
                    if ("[DONE]".equals(data)) {
                        if (!query) break;
                    } else {
                        deliver.accept(data);
                    }
                } else if (line.equals("data") || line.startsWith("data:")) {
                    // A blank data line still contributes a newline, even at the start.
                    eventData.append(parseSseDataLine(line)).append('\n');
                    if (query && (long) result.length() + eventData.length() > MAX_QUERY_CHARS + 1L)
                        throw new ApiException(
                                200, "DATABASE_TOO_LARGE", "Query result too large.", "", id);
                } else if ("data".startsWith(line)) {
                    // An unfinished event can end in the middle of the next data field name.
                    partialDataField = true;
                }
            }
            // Preserve a typed error or an exact [DONE] marker, but never publish a partial event.
            String tail = takeSseData(eventData, id);
            if (partialDataField || (tail != null && !"[DONE]".equals(tail))) {
                throw new ApiException(
                        200,
                        query ? "DATABASE_INCOMPLETE" : "STREAM_INCOMPLETE",
                        query ? "Incomplete query result." : "Incomplete chat stream.",
                        "",
                        id);
            }
        }
        if (query && !result.isEmpty()) onChunk.accept(result.toString());
    }

    public List<Map<String, Object>> listCapabilities() throws Exception {
        HttpRequest request = buildGet("/capabilities");
        HttpResponse<String> response =
                httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() >= 400) {
            throw apiException(response.statusCode(), response.body(), response.headers());
        }
        return mapper.readValue(
                response.body(),
                mapper.getTypeFactory().constructCollectionType(List.class, Map.class));
    }

    private JsonNode post(String path, Object body) throws Exception {
        return post(path, body, null);
    }

    private <T> HttpResponse<T> send(
            HttpRequest request, HttpResponse.BodyHandler<T> handler, ConversationRequest call)
            throws Exception {
        return call == null
                ? httpClient.send(request, handler)
                : call.send(httpClient, request, handler);
    }

    private JsonNode post(String path, Object body, ConversationRequest call) throws Exception {
        HttpRequest request = buildRequest(path, body).build();
        HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString(), call);
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw apiException(response.statusCode(), response.body(), response.headers());
        }
        JsonNode root = mapper.readTree(response.body());
        if (root.has("success") && !root.path("success").asBoolean()) {
            throw apiException(response.statusCode(), response.body(), root, response.headers());
        }
        return root;
    }

    private String readResult(JsonNode resp) {
        return resp.path("result").asText();
    }

    private ApiException apiException(int statusCode, String body) {
        return apiException(statusCode, body, (java.net.http.HttpHeaders) null);
    }

    private ApiException apiException(
            int statusCode, String body, java.net.http.HttpHeaders headers) {
        try {
            return apiException(statusCode, body, mapper.readTree(body), headers);
        } catch (Exception ignored) {
            return new ApiException(
                    statusCode,
                    null,
                    "AI Assistant API error " + statusCode + ": " + body,
                    body,
                    requestId(headers));
        }
    }

    private ApiException apiException(int statusCode, String body, JsonNode root) {
        return apiException(statusCode, body, root, null);
    }

    private ApiException apiException(
            int statusCode, String body, JsonNode root, java.net.http.HttpHeaders headers) {
        String errorCode = root.path("errorCode").asText(null);
        String error = root.path("error").asText(null);
        if (error == null || error.isBlank()) {
            error = "AI Assistant API error " + statusCode;
        }
        return new ApiException(statusCode, errorCode, error, body, requestId(headers));
    }

    private static String requestId(java.net.http.HttpHeaders headers) {
        return headers == null ? null : headers.firstValue("X-Request-Id").orElse(null);
    }

    private static String takeSseData(StringBuilder eventData, String requestId) {
        if (eventData.isEmpty()) {
            return null;
        }
        String data = eventData.substring(0, eventData.length() - 1);
        eventData.setLength(0);
        if (data.startsWith("[")) {
            var marker = STREAM_ERROR.matcher(data);
            if (marker.lookingAt()) {
                String code = marker.group(1);
                String message = data.substring(marker.end()).trim();
                throw new ApiException(
                        200, code, message.isEmpty() ? code : message, data, requestId);
            }
        }
        return data;
    }

    private static String parseSseDataLine(String line) {
        if (line.equals("data")) return "";
        String data = line.substring(5);
        return data.startsWith(" ") ? data.substring(1) : data;
    }

    private static String normalizeBaseUrl(String baseUrl) {
        if (baseUrl == null) {
            throw new IllegalArgumentException("baseUrl is required");
        }
        String trimmed = baseUrl.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("baseUrl is required");
        }

        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("baseUrl must be a valid URI", ex);
        }

        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("baseUrl must use http or https");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("baseUrl must include a host");
        }

        return trimmed.replaceAll("/+$", "");
    }

    private static String normalizeToken(String token) {
        if (token == null) {
            return null;
        }
        String trimmed = token.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String normalizeTenantId(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            return null;
        }
        String normalized = tenantId.trim();
        if (!SAFE_TENANT_ID.matcher(normalized).matches()) {
            throw new IllegalArgumentException(
                    "tenantId must be 1-64 characters using letters, digits, _, ., :, or -");
        }
        return normalized;
    }

    private static Duration validateTimeout(Duration timeout) {
        if (timeout == null) {
            throw new IllegalArgumentException("timeout is required");
        }
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        return timeout;
    }

    private HttpRequest.Builder buildRequest(String path, Object body) throws Exception {
        HttpRequest.Builder builder =
                HttpRequest.newBuilder()
                        .uri(URI.create(baseUrl + path))
                        .header("Content-Type", "application/json")
                        .timeout(timeout)
                        .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        if (token != null) {
            builder.header("X-AI-Token", token);
        }
        if (tenantId != null) {
            builder.header("X-Tenant-Id", tenantId);
        }
        return builder;
    }

    private HttpRequest buildGet(String path) {
        HttpRequest.Builder builder =
                HttpRequest.newBuilder().uri(URI.create(baseUrl + path)).timeout(timeout).GET();
        if (token != null) {
            builder.header("X-AI-Token", token);
        }
        if (tenantId != null) {
            builder.header("X-Tenant-Id", tenantId);
        }
        return builder.build();
    }

    public static class Builder {
        private String baseUrl = "http://localhost:8080/ai-assistant";
        private String token;
        private String tenantId;
        private Duration timeout = Duration.ofSeconds(60);

        public Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        public Builder token(String token) {
            this.token = token;
            return this;
        }

        public Builder tenantId(String tenantId) {
            this.tenantId = tenantId;
            return this;
        }

        public Builder timeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        public AiAssistantClient build() {
            return new AiAssistantClient(this);
        }
    }

    public static class ApiException extends RuntimeException {
        private final int statusCode;
        private final String errorCode;
        private final String responseBody;
        private final String requestId;

        public ApiException(int statusCode, String errorCode, String message, String responseBody) {
            this(statusCode, errorCode, message, responseBody, null);
        }

        public ApiException(
                int statusCode,
                String errorCode,
                String message,
                String responseBody,
                String requestId) {
            super(message);
            this.statusCode = statusCode;
            this.errorCode = errorCode;
            this.responseBody = responseBody;
            this.requestId = requestId;
        }

        public int statusCode() {
            return statusCode;
        }

        public String errorCode() {
            return errorCode;
        }

        public String responseBody() {
            return responseBody;
        }

        public String requestId() {
            return requestId;
        }
    }
}
