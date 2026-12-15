package com.aiassistant.service.llm;

import com.aiassistant.audit.ProviderAttemptObservation;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.function.Consumer;
import reactor.core.publisher.Flux;

/**
 * Optional provider HTTP-attempt observation capability; ordinary clients need not implement it.
 */
public interface ObservedChatCompletionClient extends ChatCompletionClient {

    /**
     * Execute the blocking raw completion and report each actual HTTP attempt to the callback.
     *
     * <p>The callback must be non-blocking and must not contain secrets or raw provider payloads.
     * This method covers the non-streaming raw path, including tool-loop follow-ups when the caller
     * explicitly forwards the observer. Streaming uses the corresponding method below.
     */
    String completeRawObserved(
            ObjectNode requestBody, String apiKey, Consumer<ProviderAttemptObservation> observer);

    /**
     * Execute a streaming completion and report each actual HTTP attempt to the callback.
     *
     * <p>Clients that do not expose streaming transport metadata retain their existing behavior and
     * report no synthetic observation.
     */
    default Flux<String> completeStreamObserved(
            ObjectNode requestBody, String apiKey, Consumer<ProviderAttemptObservation> observer) {
        return completeStream(requestBody, apiKey);
    }
}
