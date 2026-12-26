package com.aiassistant.service.llm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;

/** Validate a tool-free answer or review before extracting any text from the response. */
final class KnowledgeModelResponse {
    private static final ObjectReader READER =
            new ObjectMapper()
                    .readerFor(JsonNode.class)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);

    private KnowledgeModelResponse() {}

    static String chatContent(String raw) {
        return answerText("openai", raw);
    }

    // Keep reasoning and refusals out of the evidence-backed answer and review JSON.
    // One invalid block invalidates the whole reply, even after a valid prefix.
    static String answerText(String protocol, String raw) {
        JsonNode root = parse(protocol, raw);
        StringBuilder text = new StringBuilder();
        switch (protocol) {
            case "openai-responses" -> {
                for (var item : array(root.path("output"))) {
                    if ("reasoning".equals(item.path("type").textValue())) continue;
                    requireIfPresent(item, "type", "message");
                    requireIfPresent(item, "role", "assistant");
                    appendTextBlocks(text, item.path("content"), "output_text");
                }
            }
            case "anthropic" -> {
                for (var part : array(root.path("content"))) {
                    switch (part.path("type").asText("")) {
                        case "thinking", "redacted_thinking" -> {}
                        case "text" -> appendText(text, part.path("text"));
                        default -> throw invalid();
                    }
                }
            }
            case "gemini" -> {
                JsonNode content = root.at("/candidates/0/content");
                requireIfPresent(content, "role", "model");
                for (var part : array(content.path("parts"))) {
                    if (part.has("thought") && !part.path("thought").isBoolean()) throw invalid();
                    if (!part.path("thought").asBoolean(false)) appendText(text, part.path("text"));
                }
            }
            default -> {
                JsonNode message = root.at("/choices/0/message");
                requireIfPresent(message, "role", "assistant");
                if (message.hasNonNull("refusal")) throw invalid();
                JsonNode content = message.path("content");
                if (content.isArray()) appendTextBlocks(text, content, "text");
                else appendText(text, content);
            }
        }
        String result = text.toString();
        if (result.isBlank()) throw invalid();
        return result;
    }

    private static JsonNode array(JsonNode node) {
        if (!node.isArray() || node.isEmpty()) throw invalid();
        return node;
    }

    private static void appendTextBlocks(StringBuilder text, JsonNode content, String type) {
        for (var part : array(content)) {
            if (!type.equals(part.path("type").textValue())) throw invalid();
            appendText(text, part.path("text"));
        }
    }

    private static void appendText(StringBuilder text, JsonNode node) {
        if (!node.isTextual()) throw invalid();
        text.append(node.textValue());
    }

    static JsonNode parse(String protocol, String raw) {
        if (raw == null || raw.isBlank()) throw invalid();
        JsonNode root;
        try {
            root = READER.readValue(raw);
        } catch (JsonProcessingException malformed) {
            throw invalid();
        }
        if (root == null || !root.isObject() || root.hasNonNull("error")) throw invalid();
        // Some compatible services omit optional finish metadata. Never infer a length
        // stop from text, punctuation, or token counts. Check only the output we consume.
        switch (protocol) {
            case "openai-responses" -> {
                if ("max_output_tokens".equals(root.at("/incomplete_details/reason").asText())) {
                    throw new KnowledgeOutputLimitException();
                }
                if (root.hasNonNull("incomplete_details")) throw invalid();
                requireIfPresent(root, "status", "completed");
                for (var item : root.path("output")) requireIfPresent(item, "status", "completed");
            }
            case "anthropic" -> {
                String stop = root.path("stop_reason").asText();
                if ("max_tokens".equals(stop) || "model_context_window_exceeded".equals(stop)) {
                    throw new KnowledgeOutputLimitException();
                }
                if (!"stop_sequence".equals(stop))
                    requireIfPresent(root, "stop_reason", "end_turn");
            }
            case "gemini" -> {
                JsonNode candidate = first(root, "candidates");
                if ("MAX_TOKENS".equals(candidate.path("finishReason").asText())) {
                    throw new KnowledgeOutputLimitException();
                }
                requireIfPresent(candidate, "finishReason", "STOP");
            }
            default -> {
                JsonNode choice = first(root, "choices");
                String finish = choice.path("finish_reason").asText();
                if ("length".equals(finish)) throw new KnowledgeOutputLimitException();
                // Knowledge endpoints use only the text accompanying unsolicited tool calls.
                // Preserve that contract without running the chat tool loop.
                if (!"tool_calls".equals(finish)) requireIfPresent(choice, "finish_reason", "stop");
            }
        }
        return root;
    }

    private static JsonNode first(JsonNode root, String field) {
        JsonNode items = root.path(field);
        if (!items.isArray() || !items.path(0).isObject()) throw invalid();
        return items.get(0);
    }

    private static void requireIfPresent(JsonNode object, String field, String completed) {
        if (object.has(field) && !completed.equals(object.path(field).asText())) throw invalid();
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("Invalid or incomplete knowledge model response");
    }
}
