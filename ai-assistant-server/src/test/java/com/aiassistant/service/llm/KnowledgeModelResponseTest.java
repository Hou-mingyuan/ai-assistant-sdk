package com.aiassistant.service.llm;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class KnowledgeModelResponseTest {
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "openai|{\"choices\":[{\"message\":{\"reasoning_content\":\"private\",\"content\":\"AB\",\"refusal\":null}}]}",
                "openai|{\"choices\":[{\"message\":{\"reasoning\":\"private\",\"content\":[{\"type\":\"text\",\"text\":\"A\"},{\"type\":\"text\",\"text\":\"B\"}]}}]}",
                "openai-responses|{\"output\":[{\"type\":\"reasoning\",\"summary\":[{\"text\":\"private\"}]},{\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"A\"},{\"type\":\"output_text\",\"text\":\"B\"}]}]}",
                "anthropic|{\"content\":[{\"type\":\"thinking\",\"thinking\":\"private\"},{\"type\":\"redacted_thinking\",\"data\":\"private\"},{\"type\":\"text\",\"text\":\"A\"},{\"type\":\"text\",\"text\":\"B\"}]}",
                "gemini|{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"thought\":true,\"text\":\"private\"},{\"thought\":false,\"text\":\"A\"},{\"text\":\"B\"}]}}]}"
            })
    void onlyReturnsVisibleAssistantText(String protocol, String raw) {
        assertEquals("AB", KnowledgeModelResponse.answerText(protocol, raw));
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "openai|{\"choices\":[{\"message\":{\"reasoning_content\":\"private\",\"content\":\" \"}}]}",
                "openai|{\"choices\":[{\"message\":{\"refusal\":\"private\",\"content\":\"A\"}}]}",
                "openai|{\"choices\":[{\"message\":{\"role\":\"user\",\"content\":\"private\"}}]}",
                "openai|{\"choices\":[{\"message\":{\"content\":[{\"type\":\"text\",\"text\":\"A\"},{\"type\":\"text\",\"text\":42}]}}]}",
                "openai-responses|{\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"A\"},{\"type\":\"refusal\",\"refusal\":\"private\"}]}]}",
                "openai-responses|{\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":true}]}]}",
                "openai-responses|{\"output\":[{\"type\":\"reasoning\",\"content\":[{\"type\":\"output_text\",\"text\":\"private\"}]}]}",
                "anthropic|{\"content\":[{\"type\":\"thinking\",\"thinking\":\"private\"}]}",
                "anthropic|{\"content\":[{\"type\":\"text\",\"text\":\"A\"},{\"type\":\"text\",\"text\":true}]}",
                "gemini|{\"candidates\":[{\"content\":{\"parts\":[{\"thought\":true,\"text\":\"private\"}]}}]}",
                "gemini|{\"candidates\":[{\"content\":{\"parts\":[{\"thought\":\"true\",\"text\":\"private\"}]}}]}",
                "gemini|{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"A\"},{\"text\":true}]}}]}"
            })
    void rejectsMissingRefusedOrDamagedTextWithoutPublishingAPrefix(String protocol, String raw) {
        var failure =
                assertThrows(
                        IllegalStateException.class,
                        () -> KnowledgeModelResponse.answerText(protocol, raw));
        assertFalse(failure.toString().contains("private"));
        assertNull(failure.getCause());
    }

    @Test
    void usesOnlyFirstChoiceMetadataAndDoesNotGuessFromContentOrUsage() {
        String raw =
                """
            {"choices":[{"message":{"content":"length max_tokens"}},
             {"finish_reason":"length","message":{"content":"other"}}],"usage":{"completion_tokens":220}}
            """;
        assertEquals("length max_tokens", KnowledgeModelResponse.chatContent(raw));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "private partial",
                "{\"choices\":[]} private partial",
                "{\"error\":{\"message\":\"private partial\"}}",
                "{\"choices\":[{\"finish_reason\":\"length\",\"finish_reason\":\"stop\",\"message\":{\"content\":\"private partial\"}}]}",
                "{\"choices\":[{\"finish_reason\":\"content_filter\",\"message\":{\"content\":\"private partial\"}}]}",
                "{\"choices\":[{\"message\":{\"content\":true}}]}"
            })
    void malformedOrFilteredResponsesNeverFallBackToProviderPayload(String raw) {
        var failure =
                assertThrows(
                        IllegalStateException.class, () -> KnowledgeModelResponse.chatContent(raw));
        assertFalse(failure.toString().contains("private partial"));
        assertNull(failure.getCause());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"status\":\"incomplete\"}",
                "{\"status\":\"completed\",\"output\":[{\"status\":\"incomplete\"}]}",
                "{\"incomplete_details\":{\"reason\":\"content_filter\"}}"
            })
    void incompleteResponsesWithoutLengthEvidenceDoNotSuggestLengthRetry(String raw) {
        assertThrows(
                IllegalStateException.class,
                () -> KnowledgeModelResponse.parse("openai-responses", raw));
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "openai|{\"choices\":[{\"finish_reason\":null}]}",
                "openai|{\"choices\":[{\"finish_reason\":\"incomplete\"}]}",
                "anthropic|{\"stop_reason\":\"pause_turn\"}",
                "anthropic|{\"stop_reason\":\"tool_use\"}",
                "gemini|{\"candidates\":[{\"finishReason\":\"SAFETY\"}]}",
                "openai-responses|{\"status\":\"in_progress\"}"
            })
    void aNonterminalOrFilteredResultIsNotACompletedAnswer(String protocol, String raw) {
        assertThrows(
                IllegalStateException.class, () -> KnowledgeModelResponse.parse(protocol, raw));
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "openai|{\"choices\":[{\"finish_reason\":\"stop\"}]}",
                "anthropic|{\"stop_reason\":\"end_turn\"}",
                "anthropic|{\"stop_reason\":\"stop_sequence\"}",
                "gemini|{\"candidates\":[{\"finishReason\":\"STOP\"},{\"finishReason\":\"MAX_TOKENS\"}]}",
                "openai-responses|{\"status\":\"completed\",\"output\":[{\"status\":\"completed\"}]}"
            })
    void normalTerminationIsAccepted(String protocol, String raw) {
        assertDoesNotThrow(() -> KnowledgeModelResponse.parse(protocol, raw));
    }

    @Test
    void anthropicContextLimitUsesTheSameSafeFailure() {
        assertThrows(
                KnowledgeOutputLimitException.class,
                () ->
                        KnowledgeModelResponse.parse(
                                "anthropic",
                                "{\"stop_reason\":\"model_context_window_exceeded\"}"));
    }
}
