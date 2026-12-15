package com.aiassistant.service.llm;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.audit.AttemptReceipt;
import com.aiassistant.audit.ProviderTransportAttribution.ModelEvidence;
import java.net.URI;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ProviderAttemptTrackerTest {
    @Test
    void noExchangeMeansNoAttributionAndCredentialQueryDoesNotAffectEndpointIdentity() {
        var first = tracker();
        assertNull(first.snapshot());
        first.dispatched(
                URI.create(
                        "https://alice:secret@EXAMPLE.com:443/v1/chat/completions?api_key=secret#token"));
        var second = tracker();
        second.dispatched(URI.create("https://example.com:443/v1/chat/completions?api_key=other"));
        assertEquals(first.snapshot().endpointHash(), second.snapshot().endpointHash());
        assertNotEquals(first.snapshot().attemptId(), second.snapshot().attemptId());
        assertFalse(first.snapshot().toString().contains("secret"));
        assertFalse(first.snapshot().toString().contains("EXAMPLE"));
        var encoded = tracker();
        encoded.dispatched(URI.create("https://example.com:443/v1%2Fchat/completions"));
        assertNotEquals(first.snapshot().endpointHash(), encoded.snapshot().endpointHash());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{}",
                "{\"model\":null}",
                "{\"model\":42}",
                "{\"model\":{}}",
                "invalid-json",
                "{\"model\":\"raw prompt with spaces\"}",
                "{\"model\":\"bad\\ncontrol\"}"
            })
    void absentOrInvalidModelNeverFallsBackToRequestOrConfiguration(String json) {
        var tracker = tracker();
        tracker.dispatched(URI.create("https://example.com/v1/chat/completions"));
        tracker.response(json);
        assertEquals("requested-alias", tracker.snapshot().requestedModel());
        assertNull(tracker.snapshot().responseReportedModel());
        assertEquals(ModelEvidence.MISSING, tracker.snapshot().modelEvidence());
    }

    @ParameterizedTest
    @CsvSource({
        "OPENAI_CHAT,model",
        "OPENAI_RESPONSES,model",
        "ANTHROPIC_MESSAGES,model",
        "GEMINI_GENERATE_CONTENT,modelVersion"
    })
    void readsOnlyTheProtocolResponseDeclaration(AttemptReceipt.Protocol protocol, String field) {
        var tracker = new ProviderAttemptTracker("byok", protocol, "asked");
        tracker.dispatched(URI.create("https://example.com/endpoint"));
        tracker.response(
                "{\"" + field + "\":\"reported/snapshot-v2\",\"content\":\"PRIVATE-ANSWER\"}");
        assertEquals("reported/snapshot-v2", tracker.snapshot().responseReportedModel());
        assertEquals(ModelEvidence.REPORTED, tracker.snapshot().modelEvidence());
        assertFalse(tracker.snapshot().toString().contains("PRIVATE-ANSWER"));
    }

    @Test
    void nestedAnthropicModelIsAcceptedAndConflictRemainsAfterLaterAgreement() {
        var tracker =
                new ProviderAttemptTracker(
                        "byok", AttemptReceipt.Protocol.ANTHROPIC_MESSAGES, "asked");
        tracker.dispatched(URI.create("https://example.com/v1/messages"));
        tracker.response("{\"type\":\"message_start\",\"message\":{\"model\":\"snapshot-a\"}}");
        tracker.response("{\"model\":\"snapshot-a\"}");
        assertEquals("snapshot-a", tracker.snapshot().responseReportedModel());
        tracker.response("{\"message\":{\"model\":\"snapshot-b\"}}");
        tracker.response("{\"message\":{\"model\":\"snapshot-a\"}}");
        assertNull(tracker.snapshot().responseReportedModel());
        assertEquals(ModelEvidence.CONFLICTING, tracker.snapshot().modelEvidence());
    }

    @Test
    void oversizedMetadataIsOmittedWithoutTruncationOrBlockingAnswerParsing() {
        var tracker =
                new ProviderAttemptTracker(
                        "x".repeat(65), AttemptReceipt.Protocol.OPENAI_CHAT, "m".repeat(161));
        tracker.dispatched(URI.create("https://example.com/"));
        tracker.response("{\"model\":\"" + "m".repeat(161) + "\"}");
        assertNull(tracker.snapshot().providerRoute());
        assertNull(tracker.snapshot().requestedModel());
        assertNull(tracker.snapshot().responseReportedModel());
    }

    private static ProviderAttemptTracker tracker() {
        return new ProviderAttemptTracker(
                "openai", AttemptReceipt.Protocol.OPENAI_CHAT, "requested-alias");
    }

    @ParameterizedTest
    @ValueSource(strings = {"OPENAI_RESPONSES", "ANTHROPIC_MESSAGES"})
    void conflictingDeclarationsInOneFrameNeverSelectAnArbitraryModel(
            AttemptReceipt.Protocol protocol) {
        var tracker = new ProviderAttemptTracker("byok", protocol, "asked");
        tracker.dispatched(URI.create("https://example.com/endpoint"));
        tracker.response(
                "{\"model\":\"outer-model\",\"response\":{\"model\":\"inner-model\"},\"message\":{\"model\":\"inner-model\"}}");
        assertEquals(ModelEvidence.CONFLICTING, tracker.snapshot().modelEvidence());
        assertNull(tracker.snapshot().responseReportedModel());
    }
}
