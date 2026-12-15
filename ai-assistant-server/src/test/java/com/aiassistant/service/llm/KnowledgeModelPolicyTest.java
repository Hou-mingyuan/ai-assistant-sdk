package com.aiassistant.service.llm;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class KnowledgeModelPolicyTest {

    @Test
    void purposeAndOutputBudgetAreIndependentAndRestoreAfterFailure() {
        assertEquals(
                KnowledgeModelPolicy.Purpose.ANSWER,
                KnowledgeModelPolicy.currentPurpose().purpose());
        assertNull(KnowledgeModelPolicy.currentMaxOutputTokens());
        var failure = new IllegalStateException("host failure");

        assertSame(
                failure,
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                KnowledgeModelPolicy.withPurpose(
                                        KnowledgeModelPolicy.Purpose.REVIEW,
                                        "  server-review  ",
                                        () ->
                                                KnowledgeModelPolicy.withMaxOutputTokens(
                                                        301,
                                                        () -> {
                                                            assertEquals(
                                                                    "server-review",
                                                                    KnowledgeModelPolicy
                                                                            .currentPurpose()
                                                                            .trustedModelOverride());
                                                            assertEquals(
                                                                    301,
                                                                    KnowledgeModelPolicy
                                                                            .currentMaxOutputTokens());
                                                            throw failure;
                                                        }))));

        assertEquals(
                KnowledgeModelPolicy.Purpose.ANSWER,
                KnowledgeModelPolicy.currentPurpose().purpose());
        assertNull(KnowledgeModelPolicy.currentPurpose().trustedModelOverride());
        assertNull(KnowledgeModelPolicy.currentMaxOutputTokens());
    }

    @Test
    void capturedPolicyCanBeSuspendedForIndependentNestedCallsAndRestored() {
        KnowledgeModelPolicy.withPurpose(
                KnowledgeModelPolicy.Purpose.REVIEW,
                "review-model",
                () ->
                        KnowledgeModelPolicy.withMaxOutputTokens(
                                207,
                                () -> {
                                    var capturedPurpose = KnowledgeModelPolicy.currentPurpose();
                                    var capturedBudget =
                                            KnowledgeModelPolicy.currentMaxOutputTokens();
                                    try (var purpose = KnowledgeModelPolicy.suspendPurpose();
                                            var budget =
                                                    KnowledgeModelPolicy.suspendOutputBudget()) {
                                        assertEquals(
                                                KnowledgeModelPolicy.Purpose.ANSWER,
                                                KnowledgeModelPolicy.currentPurpose().purpose());
                                        assertNull(KnowledgeModelPolicy.currentMaxOutputTokens());
                                        KnowledgeModelPolicy.withPurpose(
                                                KnowledgeModelPolicy.Purpose.ANSWER,
                                                null,
                                                () ->
                                                        KnowledgeModelPolicy.withMaxOutputTokens(
                                                                409,
                                                                () -> {
                                                                    assertEquals(
                                                                            409,
                                                                            KnowledgeModelPolicy
                                                                                    .currentMaxOutputTokens());
                                                                    return null;
                                                                }));
                                        assertNull(KnowledgeModelPolicy.currentMaxOutputTokens());
                                        assertEquals(
                                                "review-model",
                                                capturedPurpose.trustedModelOverride());
                                        assertEquals(207, capturedBudget);
                                    }
                                    assertSame(
                                            capturedPurpose, KnowledgeModelPolicy.currentPurpose());
                                    assertEquals(
                                            207, KnowledgeModelPolicy.currentMaxOutputTokens());
                                    return null;
                                }));
        assertNull(KnowledgeModelPolicy.currentMaxOutputTokens());
    }

    @Test
    void bindingsDoNotPropagateToReusedWorkersOrReplaceTheirBaseline() throws Exception {
        try (var worker = Executors.newSingleThreadExecutor()) {
            KnowledgeModelPolicy.withPurpose(
                    KnowledgeModelPolicy.Purpose.REVIEW,
                    "caller-review",
                    () ->
                            KnowledgeModelPolicy.withMaxOutputTokens(
                                    203,
                                    () -> {
                                        CompletableFuture.runAsync(
                                                        () -> {
                                                            assertEquals(
                                                                    KnowledgeModelPolicy.Purpose
                                                                            .ANSWER,
                                                                    KnowledgeModelPolicy
                                                                            .currentPurpose()
                                                                            .purpose());
                                                            assertNull(
                                                                    KnowledgeModelPolicy
                                                                            .currentMaxOutputTokens());
                                                            KnowledgeModelPolicy.withPurpose(
                                                                    KnowledgeModelPolicy.Purpose
                                                                            .REVIEW,
                                                                    "worker-review",
                                                                    () ->
                                                                            KnowledgeModelPolicy
                                                                                    .withMaxOutputTokens(
                                                                                            501,
                                                                                            () -> {
                                                                                                assertEquals(
                                                                                                        501,
                                                                                                        KnowledgeModelPolicy
                                                                                                                .currentMaxOutputTokens());
                                                                                                return null;
                                                                                            }));
                                                            assertNull(
                                                                    KnowledgeModelPolicy
                                                                            .currentMaxOutputTokens());
                                                        },
                                                        worker)
                                                .orTimeout(3, TimeUnit.SECONDS)
                                                .join();
                                        assertEquals(
                                                "caller-review",
                                                KnowledgeModelPolicy.currentPurpose()
                                                        .trustedModelOverride());
                                        assertEquals(
                                                203, KnowledgeModelPolicy.currentMaxOutputTokens());
                                        return null;
                                    }));
            worker.submit(() -> assertNull(KnowledgeModelPolicy.currentMaxOutputTokens()))
                    .get(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void outputBudgetNeverRaisesGlobalLimitAndRejectsInvalidBindings() {
        assertEquals(2048, KnowledgeModelPolicy.effectiveMaxOutputTokens(2048, null));
        assertEquals(307, KnowledgeModelPolicy.effectiveMaxOutputTokens(2048, 307));
        assertEquals(2048, KnowledgeModelPolicy.effectiveMaxOutputTokens(2048, 5000));
        for (int invalid : new int[] {-1, 0, 128001}) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> KnowledgeModelPolicy.effectiveMaxOutputTokens(2048, invalid));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> KnowledgeModelPolicy.withMaxOutputTokens(invalid, () -> null));
        }
        assertNull(KnowledgeModelPolicy.currentMaxOutputTokens());
    }

    @Test
    void requestedAndEffectiveBudgetBindingsRestoreWithoutMixingTheirSemantics() {
        KnowledgeModelPolicy.withMaxOutputTokens(
                511,
                () -> {
                    assertNull(KnowledgeModelPolicy.currentEffectiveMaxOutputTokens());
                    KnowledgeModelPolicy.withEffectiveMaxOutputTokens(
                            123,
                            () -> {
                                assertEquals(123, KnowledgeModelPolicy.currentMaxOutputTokens());
                                assertEquals(
                                        123,
                                        KnowledgeModelPolicy.currentEffectiveMaxOutputTokens());
                                try (var ignored = KnowledgeModelPolicy.suspendOutputBudget()) {
                                    assertNull(KnowledgeModelPolicy.currentMaxOutputTokens());
                                    assertNull(
                                            KnowledgeModelPolicy.currentEffectiveMaxOutputTokens());
                                    KnowledgeModelPolicy.withMaxOutputTokens(
                                            777,
                                            () -> {
                                                assertEquals(
                                                        777,
                                                        KnowledgeModelPolicy
                                                                .currentMaxOutputTokens());
                                                assertNull(
                                                        KnowledgeModelPolicy
                                                                .currentEffectiveMaxOutputTokens());
                                                return null;
                                            });
                                }
                                assertEquals(
                                        123,
                                        KnowledgeModelPolicy.currentEffectiveMaxOutputTokens());
                                return null;
                            });
                    assertEquals(511, KnowledgeModelPolicy.currentMaxOutputTokens());
                    assertNull(KnowledgeModelPolicy.currentEffectiveMaxOutputTokens());
                    return null;
                });
        assertNull(KnowledgeModelPolicy.currentMaxOutputTokens());
        assertNull(KnowledgeModelPolicy.currentEffectiveMaxOutputTokens());
    }
}
