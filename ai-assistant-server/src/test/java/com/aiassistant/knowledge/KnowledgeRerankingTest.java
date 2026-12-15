package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import com.aiassistant.knowledge.rerank.KnowledgeReranker;
import com.aiassistant.knowledge.rerank.KnowledgeReranker.Candidate;
import com.aiassistant.knowledge.rerank.KnowledgeReranker.Ranking;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.server.ResponseStatusException;

class KnowledgeRerankingTest {
    private static final String PRIVATE_IDENTITY = "private-reranker-model-and-revision";
    private static final String SECRET = "credential https://private.invalid/path body=secret";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void appliesDescendingTransientScoresWithoutReplacingOriginalEvidenceObjects() {
        var first = evidence("first", 99);
        var second = evidence("second", 3);
        var provider = new Provider();
        provider.action =
                (question, input) ->
                        List.of(
                                new Ranking(input.get(0).id(), 0.1),
                                new Ranking(input.get(1).id(), 0.9));
        var result = rerank(provider, search(first, second), 2, 10000);
        assertSame(second, result.evidence().get(0));
        assertSame(first, result.evidence().get(1));
        assertEquals(3, result.evidence().get(0).score());
        assertEquals(99, result.evidence().get(1).score());
    }

    @Test
    void equalRankingScoresUseOriginalCandidateOrderRatherThanProviderResponseOrder() {
        var first = evidence("first", 99);
        var second = evidence("second", 3);
        var provider = new Provider();
        provider.action =
                (question, input) ->
                        List.of(
                                new Ranking(input.get(1).id(), 0.5),
                                new Ranking(input.get(0).id(), 0.5));
        assertEquals(
                List.of(first, second),
                rerank(provider, search(first, second), 2, 10000).evidence());
    }

    @Test
    void positiveAndNegativeZeroAreStableTies() {
        var first = evidence("first", 99);
        var second = evidence("second", 3);
        var provider = new Provider();
        provider.action =
                (question, input) ->
                        List.of(
                                new Ranking(input.get(1).id(), 0d),
                                new Ranking(input.get(0).id(), -0d));
        assertEquals(
                List.of(first, second),
                rerank(provider, search(first, second), 2, 10000).evidence());
    }

    @Test
    void finiteNegativeAndExtremeScoresAreOrderedWithoutArithmeticOverflow() {
        var first = evidence("first", 99);
        var second = evidence("second", 3);
        var provider = new Provider();
        provider.action =
                (question, input) ->
                        List.of(
                                new Ranking(input.get(0).id(), -Double.MAX_VALUE),
                                new Ranking(input.get(1).id(), Double.MAX_VALUE));
        assertEquals(
                List.of(second, first),
                rerank(provider, search(first, second), 2, 10000).evidence());
    }

    @Test
    void providerReceivesOnlyCompleteTextsAndOpaqueCallLocalIds() {
        var first = evidence("complete original body\namount 700🙂", 99);
        var second = evidence("other original body", 3);
        var provider = new Provider();
        var candidates =
                new KnowledgeModels.SearchResult(
                        "hybrid", "  原始问题\n请保留条件  ", List.of(first, second), List.of());
        rerank(provider, candidates, 2, 10000);
        assertEquals(candidates.query(), provider.question);
        assertOpaqueIds(provider.input);
        assertTrue(provider.input.get(0).id().endsWith("-r1"));
        assertTrue(provider.input.get(1).id().endsWith("-r2"));
        assertSame(first.text(), provider.input.get(0).text());
        assertSame(second.text(), provider.input.get(1).text());
        assertFalse(provider.input.toString().contains(first.documentId()));
        assertFalse(provider.input.toString().contains(first.sourceName()));
    }

    @Test
    void providerCannotMutateItsCandidateList() {
        var provider = new Provider();
        provider.action =
                (question, input) -> {
                    assertThrows(UnsupportedOperationException.class, input::clear);
                    return defaultRankings(input);
                };
        assertEquals(
                2,
                rerank(provider, search(evidence("a", 9), evidence("b", 8)), 2, 10000)
                        .evidence()
                        .size());
    }

    @Test
    void rerankingKeepsExactLocationsAndOriginalScoreBits() {
        var location =
                new KnowledgeSourceStructure.Location(
                        List.of(
                                new KnowledgeSourceStructure.Span(
                                        "PDF_PAGE", 0, 3, 4, null, null, null, null, null, null)),
                        false);
        var base = evidence("700", -0d);
        var first = copy(base, base.text(), base.score(), location);
        var result = rerank(new Provider(), search(first), 1, 10000);
        assertSame(first, result.evidence().getFirst());
        assertSame(location, result.evidence().getFirst().location());
        assertEquals(
                Double.doubleToRawLongBits(-0d),
                Double.doubleToRawLongBits(result.evidence().getFirst().score()));
    }

    @Test
    void queryRetrievalModeAndExistingLimitationsArePreservedWithoutPublishingProviderIdentity() {
        var candidates =
                new KnowledgeModels.SearchResult(
                        "hybrid",
                        "业务问题",
                        List.of(evidence("body", 7)),
                        List.of("existing source boundary"));
        var result = rerank(new Provider(), candidates, 1, 10000);
        assertEquals("hybrid", result.retrievalMode());
        assertEquals("业务问题", result.query());
        assertTrue(result.limitations().contains("existing source boundary"));
        assertTrue(
                result.limitations().stream()
                        .anyMatch(s -> s.contains("configured reranking model")));
        assertTrue(
                result.limitations().stream().anyMatch(s -> s.contains("Evidence.score retains")));
        assertTrue(result.limitations().stream().noneMatch(s -> s.contains(PRIVATE_IDENTITY)));
        assertTrue(result.limitations().stream().anyMatch(s -> s.contains("does not verify")));
    }

    @Test
    void candidatesAndFinalResultsAreCappedAtFifty() {
        var provider = new Provider();
        var result = rerank(provider, many(60), 500, 100000);
        assertEquals(50, provider.input.size());
        assertEquals(50, result.evidence().size());
        assertTrue(provider.input.getLast().id().endsWith("-r50"));
        assertOpaqueIds(provider.input);
        assertTrue(result.limitations().stream().anyMatch(s -> s.contains("first 50")));
    }

    @Test
    void finalLimitAppliesAfterTheWholeCandidateSetHasBeenRanked() {
        var first = evidence("first", 99);
        var second = evidence("second", 3);
        var provider = new Provider();
        provider.action =
                (question, input) ->
                        List.of(
                                new Ranking(input.get(1).id(), 8),
                                new Ranking(input.get(0).id(), 1));
        var result = rerank(provider, search(first, second), 1, 10000);
        assertEquals(2, provider.input.size());
        assertEquals(List.of(second), result.evidence());
        assertTrue(result.limitations().stream().anyMatch(s -> s.contains("final number")));
    }

    @Test
    void aTopOneRequestStillRequiresACompleteResponseForAllSuppliedCandidates() {
        var provider = new Provider();
        provider.action = (question, input) -> List.of(new Ranking(input.get(0).id(), 9));
        assertBadGateway(
                () -> rerank(provider, search(evidence("a", 2), evidence("b", 1)), 1, 10000));
    }

    @Test
    void exactLogicalJsonBudgetAdmitsTheWholeCandidate() {
        var first = evidence("quotes \"backslash\\\ncontrol " + (char) 1 + "🙂", 9);
        var provider = new Provider();
        int budget = requestChars("query", first.text());
        assertSame(first, rerank(provider, search(first), 1, budget).evidence().getFirst());
        assertEquals(first.text(), provider.input.getFirst().text());
    }

    @Test
    void oneCharacterBelowTheLogicalBudgetFailsWithoutCallingProviderOrTrustedHook() {
        var first = evidence("quotes \"backslash\\\ncontrol " + (char) 1 + "🙂", 9);
        var provider = new Provider();
        var hooks = new AtomicInteger();
        var failure =
                assertThrows(
                        ResponseStatusException.class,
                        () ->
                                KnowledgeReranking.rerank(
                                        provider,
                                        search(first),
                                        1,
                                        requestChars("query", first.text()) - 1,
                                        hooks::incrementAndGet));
        assertEquals(413, failure.getStatusCode().value());
        assertEquals(0, provider.calls);
        assertEquals(0, provider.identities);
        assertEquals(0, hooks.get());
    }

    @Test
    void escapedOversizedCandidatesAreOmittedWholeAndLaterSmallCandidatesFillTheBudget() {
        var large = evidence("\n\"\\".repeat(1000), 99);
        var firstSmall = evidence("a", 3);
        var secondSmall = evidence("b🙂", 2);
        var provider = new Provider();
        int budget = requestChars("query", firstSmall.text(), secondSmall.text());
        var result = rerank(provider, search(large, firstSmall, secondSmall), 3, budget);
        assertEquals(List.of(firstSmall, secondSmall), result.evidence());
        assertOpaqueIds(provider.input);
        assertTrue(provider.input.get(0).id().endsWith("-r1"));
        assertTrue(provider.input.get(1).id().endsWith("-r2"));
        assertEquals(
                List.of(firstSmall.text(), secondSmall.text()),
                provider.input.stream().map(Candidate::text).toList());
        assertTrue(
                result.limitations().stream()
                        .anyMatch(s -> s.contains("no candidate text was truncated")));
    }

    @Test
    void escapedQuestionAndCandidatePunctuationCountTowardTheBudget() {
        String question = "quoted \"question\"\n" + (char) 2;
        var first = evidence("answer\t700", 9);
        var provider = new Provider();
        var input =
                new KnowledgeModels.SearchResult("lexical", question, List.of(first), List.of());
        int budget = requestChars(question, first.text());
        assertEquals(List.of(first), rerank(provider, input, 1, budget).evidence());
        assertEquals(question, provider.question);
        assertEquals(
                413,
                assertThrows(
                                ResponseStatusException.class,
                                () -> rerank(provider, input, 1, budget - 1))
                        .getStatusCode()
                        .value());
    }

    @Test
    void doubleDigitOpaqueIdsAndCandidateCommasAreIncludedInTheExactBudget() {
        var candidates = many(12);
        String[] texts =
                candidates.evidence().stream()
                        .map(KnowledgeModels.Evidence::text)
                        .toArray(String[]::new);
        var provider = new Provider();
        int budget = requestChars("query", texts);
        assertEquals(12, rerank(provider, candidates, 12, budget).evidence().size());
        var shortProvider = new Provider();
        var shortened = rerank(shortProvider, candidates, 12, budget - 1);
        assertEquals(11, shortened.evidence().size());
        assertEquals(11, shortProvider.input.size());
    }

    @Test
    void aQuestionThatAloneExceedsTheBudgetIsNotTruncatedOrSent() {
        var provider = new Provider();
        var candidates =
                new KnowledgeModels.SearchResult(
                        "lexical", "question".repeat(1000), List.of(evidence("a", 1)), List.of());
        assertEquals(
                413,
                assertThrows(
                                ResponseStatusException.class,
                                () -> rerank(provider, candidates, 1, 100))
                        .getStatusCode()
                        .value());
        assertEquals(0, provider.calls);
        assertEquals(0, provider.identities);
    }

    @Test
    void anEmptyRetrievalDoesNotCallProviderIdentityOrRankingOrTrustedHook() {
        var provider = new Provider();
        var hooks = new AtomicInteger();
        var result =
                KnowledgeReranking.rerank(provider, search(), 5, 10000, hooks::incrementAndGet);
        assertTrue(result.evidence().isEmpty());
        assertEquals(0, provider.calls);
        assertEquals(0, provider.identities);
        assertEquals(0, hooks.get());
        assertTrue(result.limitations().stream().noneMatch(s -> s.contains("model reordered")));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void nonpositiveFinalLimitsReturnNoSourcesWithoutCallingTheProvider(int limit) {
        var provider = new Provider();
        var hooks = new AtomicInteger();
        var result =
                KnowledgeReranking.rerank(
                        provider, search(evidence("a", 9)), limit, 10000, hooks::incrementAndGet);
        assertTrue(result.evidence().isEmpty());
        assertEquals(0, provider.calls);
        assertEquals(0, provider.identities);
        assertEquals(0, hooks.get());
    }

    @Test
    void aNullProviderRetainsBoundedOriginalOrderAndExplicitlyReportsNoReranking() {
        var first = evidence("first", 3);
        var second = evidence("second", 99);
        var hooks = new AtomicInteger();
        var result =
                KnowledgeReranking.rerank(
                        null, search(first, second), 1, 0, hooks::incrementAndGet);
        assertEquals(List.of(first), result.evidence());
        assertSame(first, result.evidence().getFirst());
        assertEquals(0, hooks.get());
        assertTrue(
                result.limitations().stream().anyMatch(s -> s.contains("No reranking provider")));
        assertTrue(result.limitations().stream().noneMatch(s -> s.contains("model reordered")));
    }

    @Test
    void aNullProviderAlsoHonorsTheHardFiftySourceBound() {
        assertEquals(50, KnowledgeReranking.rerank(null, many(60), 1000, 0).evidence().size());
    }

    @Test
    void negativeInputBudgetsAreRejectedBeforeProviderOrHookCalls() {
        var provider = new Provider();
        var hooks = new AtomicInteger();
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        KnowledgeReranking.rerank(
                                provider, search(evidence("a", 9)), 1, -1, hooks::incrementAndGet));
        assertEquals(0, provider.calls);
        assertEquals(0, provider.identities);
        assertEquals(0, hooks.get());
    }

    @Test
    void aMissingQuestionIsRejectedBeforeProviderCalls() {
        var provider = new Provider();
        var candidates =
                new KnowledgeModels.SearchResult(
                        "lexical", null, List.of(evidence("a", 9)), List.of());
        assertThrows(IllegalArgumentException.class, () -> rerank(provider, candidates, 1, 10000));
        assertEquals(0, provider.calls);
        assertEquals(0, provider.identities);
    }

    static Stream<Arguments> invalidRankings() {
        return Stream.of(
                Arguments.of("null response", (Object) null),
                Arguments.of("empty response", List.of()),
                Arguments.of("missing candidate", List.of(new Ranking("r1", 1))),
                Arguments.of(
                        "extra candidate",
                        List.of(new Ranking("r1", 1), new Ranking("r2", 2), new Ranking("r3", 3))),
                Arguments.of("unknown ID", List.of(new Ranking("r1", 1), new Ranking("r3", 2))),
                Arguments.of("duplicate ID", List.of(new Ranking("r1", 1), new Ranking("r1", 2))),
                Arguments.of("null row", Arrays.asList(new Ranking("r1", 1), null)),
                Arguments.of("null ID", List.of(new Ranking("r1", 1), new Ranking(null, 2))),
                Arguments.of("blank ID", List.of(new Ranking("r1", 1), new Ranking("", 2))),
                Arguments.of("padded ID", List.of(new Ranking("r1", 1), new Ranking(" r2 ", 2))),
                Arguments.of(
                        "case changed ID", List.of(new Ranking("r1", 1), new Ranking("R2", 2))),
                Arguments.of(
                        "zero padded ID", List.of(new Ranking("r1", 1), new Ranking("r02", 2))),
                Arguments.of("NaN", List.of(new Ranking("r1", 1), new Ranking("r2", Double.NaN))),
                Arguments.of(
                        "positive infinity",
                        List.of(new Ranking("r1", 1), new Ranking("r2", Double.POSITIVE_INFINITY))),
                Arguments.of(
                        "negative infinity",
                        List.of(
                                new Ranking("r1", 1),
                                new Ranking("r2", Double.NEGATIVE_INFINITY))));
    }

    @ParameterizedTest(name = "invalid ranking: {0}")
    @MethodSource("invalidRankings")
    void rejectsEveryIncompleteAmbiguousOrNonfiniteProviderMapping(
            String label, List<Ranking> response) {
        var provider = new Provider();
        provider.action = (question, input) -> localResponse(response, input);
        assertBadGateway(
                () -> rerank(provider, search(evidence("a", 9), evidence("b", 8)), 2, 10000));
        assertEquals(1, provider.calls, label);
    }

    static Stream<Arguments> invalidIdentities() {
        return Stream.of(
                Arguments.of("null", (Object) null),
                Arguments.of("empty", ""),
                Arguments.of("blank", "  "),
                Arguments.of("control", "model\nrevision"),
                Arguments.of("line separator", "model" + (char) 0x2028),
                Arguments.of("paragraph separator", "model" + (char) 0x2029),
                Arguments.of("oversized", "x".repeat(513)));
    }

    @ParameterizedTest(name = "invalid identity: {0}")
    @MethodSource("invalidIdentities")
    void invalidProviderIdentityFailsBeforeAnyCandidateTextIsSupplied(
            String label, String identity) {
        var provider = new Provider();
        provider.identity = () -> identity;
        assertBadGateway(() -> rerank(provider, search(evidence("a", 9)), 1, 10000));
        assertEquals(0, provider.calls, label);
    }

    @Test
    void aChangedProviderIdentityFailsWithoutReturningPlausibleOldScores() {
        var provider = new Provider();
        provider.identity = () -> provider.identities == 1 ? "model-before" : "model-after";
        assertBadGateway(() -> rerank(provider, search(evidence("a", 9)), 1, 10000));
        assertEquals(2, provider.identities);
    }

    @Test
    void providerFailureMessagesAndCausesDoNotLeakIntoTheHttpError() {
        var provider = new Provider();
        provider.action =
                (question, input) -> {
                    throw new IllegalStateException(SECRET);
                };
        assertBadGateway(() -> rerank(provider, search(evidence("a", 9)), 1, 10000));
    }

    @Test
    void aProvidersOwnHttpExceptionIsSanitizedRatherThanConfusedWithTheTrustedHook() {
        var provider = new Provider();
        provider.action =
                (question, input) -> {
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN, SECRET);
                };
        assertBadGateway(() -> rerank(provider, search(evidence("a", 9)), 1, 10000));
    }

    @Test
    void identityGetterFailuresAreAlsoSanitized() {
        var provider = new Provider();
        provider.identity =
                () -> {
                    throw new IllegalStateException(SECRET);
                };
        assertBadGateway(() -> rerank(provider, search(evidence("a", 9)), 1, 10000));
        assertEquals(0, provider.calls);
    }

    @Test
    void identityGetterFailuresAfterRankingAreNotHiddenByTheValidRanking() {
        var provider = new Provider();
        provider.identity =
                () -> {
                    if (provider.identities > 1) throw new IllegalStateException(SECRET);
                    return "model";
                };
        assertBadGateway(() -> rerank(provider, search(evidence("a", 9)), 1, 10000));
        assertEquals(1, provider.calls);
    }

    @Test
    void trustedHookRunsAfterInitialIdentityAndImmediatelyBeforeRanking() {
        List<String> stages = new ArrayList<>();
        var provider = new Provider();
        provider.identity =
                () -> {
                    stages.add("identity");
                    return "model";
                };
        provider.action =
                (question, input) -> {
                    stages.add("ranking");
                    return defaultRankings(input);
                };
        KnowledgeReranking.rerank(
                provider, search(evidence("a", 9)), 1, 10000, () -> stages.add("trusted-check"));
        assertEquals(List.of("identity", "trusted-check", "ranking", "identity"), stages);
    }

    @ParameterizedTest
    @ValueSource(ints = {403, 409, 499})
    void trustedHookHttpFailuresPropagateUnchangedBeforeAnySourceTextIsSupplied(int status) {
        var provider = new Provider();
        var expected =
                new ResponseStatusException(
                        HttpStatusCode.valueOf(status), "Trusted source check failed");
        var actual =
                assertThrows(
                        ResponseStatusException.class,
                        () ->
                                KnowledgeReranking.rerank(
                                        provider,
                                        search(evidence("a", 9)),
                                        1,
                                        10000,
                                        () -> {
                                            throw expected;
                                        }));
        assertSame(expected, actual);
        assertEquals(0, provider.calls);
    }

    @Test
    void trustedHookCancellationPropagatesTheSameException() {
        var provider = new Provider();
        var expected = new CancellationException("trusted cancellation");
        assertSame(
                expected,
                assertThrows(
                        CancellationException.class,
                        () ->
                                KnowledgeReranking.rerank(
                                        provider,
                                        search(evidence("a", 9)),
                                        1,
                                        10000,
                                        () -> {
                                            throw expected;
                                        })));
        assertEquals(0, provider.calls);
    }

    @Test
    void interruptSetByTheTrustedHookStopsTheProviderCallWithoutClearingTheFlag() {
        var provider = new Provider();
        try {
            assertThrows(
                    CancellationException.class,
                    () ->
                            KnowledgeReranking.rerank(
                                    provider,
                                    search(evidence("a", 9)),
                                    1,
                                    10000,
                                    () -> Thread.currentThread().interrupt()));
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(0, provider.calls);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void anAlreadyInterruptedCallerMakesNoProviderOrTrustedHookCalls() {
        var provider = new Provider();
        var hooks = new AtomicInteger();
        try {
            Thread.currentThread().interrupt();
            assertThrows(
                    CancellationException.class,
                    () ->
                            KnowledgeReranking.rerank(
                                    provider,
                                    search(evidence("a", 9)),
                                    1,
                                    10000,
                                    hooks::incrementAndGet));
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(0, provider.calls);
            assertEquals(0, provider.identities);
            assertEquals(0, hooks.get());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void providerCancellationPropagatesTheSameException() {
        var provider = new Provider();
        var expected = new CancellationException("provider cancelled");
        provider.action =
                (question, input) -> {
                    throw expected;
                };
        assertSame(
                expected,
                assertThrows(
                        CancellationException.class,
                        () -> rerank(provider, search(evidence("a", 9)), 1, 10000)));
    }

    @Test
    void wrappedProviderCancellationIsNotTurnedIntoAnUpstreamHttpFailure() {
        var provider = new Provider();
        var expected = new CancellationException("provider cancelled");
        provider.action =
                (question, input) -> {
                    throw new CompletionException(expected);
                };
        assertSame(
                expected,
                assertThrows(
                        CancellationException.class,
                        () -> rerank(provider, search(evidence("a", 9)), 1, 10000)));
    }

    @Test
    void wrappedInterruptionRestoresTheInterruptFlagAndPropagatesCancellation() {
        var provider = new Provider();
        provider.action =
                (question, input) -> {
                    throw new CompletionException(new InterruptedException(SECRET));
                };
        try {
            var failure =
                    assertThrows(
                            CancellationException.class,
                            () -> rerank(provider, search(evidence("a", 9)), 1, 10000));
            assertTrue(Thread.currentThread().isInterrupted());
            assertFalse(failure.toString().contains(SECRET));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void interruptionRaisedDuringProviderExecutionCannotPublishItsValidResponse() {
        var provider = new Provider();
        provider.action =
                (question, input) -> {
                    Thread.currentThread().interrupt();
                    return defaultRankings(input);
                };
        try {
            assertThrows(
                    CancellationException.class,
                    () -> rerank(provider, search(evidence("a", 9)), 1, 10000));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void cancellationFromThePostRankingIdentityGetterStillWins() {
        var provider = new Provider();
        var expected = new CancellationException("identity cancelled");
        provider.identity =
                () -> {
                    if (provider.identities > 1) throw expected;
                    return "model";
                };
        assertSame(
                expected,
                assertThrows(
                        CancellationException.class,
                        () -> rerank(provider, search(evidence("a", 9)), 1, 10000)));
    }

    @Test
    void cancellationDuringReadingACustomRankingListIsPreserved() {
        var provider = new Provider();
        var expected = new CancellationException("ranking list cancelled");
        provider.action =
                (question, input) ->
                        new AbstractList<>() {
                            @Override
                            public Ranking get(int index) {
                                throw expected;
                            }

                            @Override
                            public int size() {
                                return input.size();
                            }
                        };
        assertSame(
                expected,
                assertThrows(
                        CancellationException.class,
                        () -> rerank(provider, search(evidence("a", 9)), 1, 10000)));
    }

    @Test
    void cyclicProviderExceptionCausesRemainBoundedAndSanitized() {
        var first = new IllegalStateException(SECRET);
        var second = new IllegalStateException(SECRET);
        first.initCause(second);
        second.initCause(first);
        var provider = new Provider();
        provider.action =
                (question, input) -> {
                    throw first;
                };
        assertBadGateway(() -> rerank(provider, search(evidence("a", 9)), 1, 10000));
    }

    @Test
    void exactDuplicateSourceChildrenAreSentAndReturnedOnlyOnce() {
        var first = evidence("first", 9);
        var equalCopy = copy(first, first.text(), first.score(), first.location());
        assertNotSame(first, equalCopy);
        var provider = new Provider();
        var result = rerank(provider, search(first, equalCopy, first), 10, 10000);
        assertEquals(1, provider.input.size());
        assertTrue(provider.input.getFirst().id().endsWith("-r1"));
        assertOpaqueIds(provider.input);
        assertEquals(1, result.evidence().size());
        assertSame(first, result.evidence().getFirst());
    }

    @ParameterizedTest
    @ValueSource(strings = {"text", "location", "score", "sourceName", "heading", "offset"})
    void conflictingSourceChildIdentitiesFailBeforeAnyProviderOrTrustedHookCall(String field) {
        var first = evidence("first", 9);
        var conflicting = conflicting(first, field);
        var provider = new Provider();
        var hooks = new AtomicInteger();
        assertBadGateway(
                () ->
                        KnowledgeReranking.rerank(
                                provider,
                                search(first, conflicting),
                                1,
                                10000,
                                hooks::incrementAndGet));
        assertEquals(0, provider.calls);
        assertEquals(0, provider.identities);
        assertEquals(0, hooks.get());
    }

    @Test
    void aNullProviderAlsoCollapsesExactDuplicates() {
        var first = evidence("first", 9);
        assertEquals(
                List.of(first),
                KnowledgeReranking.rerank(null, search(first, first), 10, 0).evidence());
    }

    @Test
    void aNullProviderDoesNotSilentlyChooseBetweenConflictingSourceChildren() {
        var first = evidence("first", 9);
        assertBadGateway(
                () ->
                        KnowledgeReranking.rerank(
                                null, search(first, conflicting(first, "score")), 10, 0));
    }

    @Test
    void identicalTextsFromDifferentDocumentsRemainIndependentCandidates() {
        var first = evidence("same original text", 9);
        var second = evidence("same original text", 8);
        var provider = new Provider();
        var result = rerank(provider, search(first, second), 2, 10000);
        assertEquals(2, provider.input.size());
        assertEquals(List.of(first, second), result.evidence());
    }

    @Test
    void differentDocumentVersionsDoNotCollapseIntoOneSourceIdentity() {
        var first = evidence("same original text", 9);
        var second =
                new KnowledgeModels.Evidence(
                        first.documentId(),
                        first.sourceName(),
                        2,
                        first.chunkId(),
                        first.heading(),
                        first.charStart(),
                        first.charEnd(),
                        first.text(),
                        first.score(),
                        first.location());
        var provider = new Provider();
        assertEquals(2, rerank(provider, search(first, second), 2, 10000).evidence().size());
        assertEquals(2, provider.input.size());
    }

    @Test
    void allCandidateIdsAndSourceMappingsAreLocalToOneInvocation() {
        var first = evidence("first private body", 9);
        var second = evidence("second private body", 8);
        var provider = new Provider();
        assertSame(first, rerank(provider, search(first), 1, 10000).evidence().getFirst());
        String firstId = provider.input.getFirst().id();
        assertSame(second, rerank(provider, search(second), 1, 10000).evidence().getFirst());
        assertOpaqueIds(provider.input);
        assertNotEquals(firstId, provider.input.getFirst().id());
        assertEquals(List.of(second.text()), provider.input.stream().map(Candidate::text).toList());
        assertEquals(2, provider.calls);
    }

    @Test
    void aCompleteRankingFromAPreviousInvocationIsRejectedEvenForTheSameSources() {
        var candidates = search(evidence("first", 9), evidence("second", 8));
        List<List<Ranking>> previous = new ArrayList<>();
        var provider = new Provider();
        provider.action =
                (question, input) -> {
                    if (previous.isEmpty()) previous.add(defaultRankings(input));
                    return previous.getFirst();
                };
        assertEquals(2, rerank(provider, candidates, 2, 10000).evidence().size());
        assertBadGateway(() -> rerank(provider, candidates, 2, 10000));
        assertEquals(2, provider.calls);
    }

    @Test
    void concurrentInvocationsRejectEachOthersCompleteRanking() throws Exception {
        var responses = new ConcurrentHashMap<String, List<Ranking>>();
        var ready = new CyclicBarrier(2);
        var exchanged = new AtomicInteger();
        KnowledgeReranker provider =
                new KnowledgeReranker() {
                    @Override
                    public String identity() {
                        return "stable model";
                    }

                    @Override
                    public List<Ranking> rerank(String question, List<Candidate> input) {
                        responses.put(question, defaultRankings(input));
                        try {
                            ready.await(10, TimeUnit.SECONDS);
                        } catch (Exception failure) {
                            throw new IllegalStateException(failure);
                        }
                        exchanged.incrementAndGet();
                        return responses.get(
                                question.equals("first request")
                                        ? "second request"
                                        : "first request");
                    }
                };
        var first =
                new KnowledgeModels.SearchResult(
                        "lexical", "first request", List.of(evidence("a", 9)), List.of());
        var second =
                new KnowledgeModels.SearchResult(
                        "lexical", "second request", List.of(evidence("b", 8)), List.of());
        try (var executor = Executors.newFixedThreadPool(2)) {
            var left = executor.submit(() -> KnowledgeReranking.rerank(provider, first, 1, 10000));
            var right =
                    executor.submit(() -> KnowledgeReranking.rerank(provider, second, 1, 10000));
            for (var future : List.of(left, right)) {
                var failure =
                        assertThrows(
                                ExecutionException.class, () -> future.get(15, TimeUnit.SECONDS));
                assertEquals(
                        502,
                        assertInstanceOf(ResponseStatusException.class, failure.getCause())
                                .getStatusCode()
                                .value());
            }
        }
        assertEquals(2, exchanged.get());
        assertNotEquals(
                responses.get("first request").getFirst().id(),
                responses.get("second request").getFirst().id());
    }

    @Test
    void returnedEvidenceAndLimitationsAreImmutableSnapshots() {
        var result = rerank(new Provider(), search(evidence("first", 9)), 1, 10000);
        assertThrows(UnsupportedOperationException.class, () -> result.evidence().clear());
        assertThrows(UnsupportedOperationException.class, () -> result.limitations().clear());
    }

    @Test
    void appliedAndScoreNoticesSurviveBoundedSourceLimitations() {
        List<String> limitations = new ArrayList<>();
        limitations.add("🙂".repeat(2000));
        for (int index = 0; index < 70; index++) limitations.add("source boundary " + index);
        var candidates =
                new KnowledgeModels.SearchResult(
                        "lexical", "query", List.of(evidence("body", 9)), limitations);
        var result = rerank(new Provider(), candidates, 1, 10000);
        assertTrue(result.limitations().size() <= 64);
        assertTrue(result.limitations().stream().allMatch(s -> s.length() <= 2048));
        assertTrue(
                result.limitations().stream()
                        .anyMatch(s -> s.contains("configured reranking model")));
        assertTrue(
                result.limitations().stream().anyMatch(s -> s.contains("Evidence.score retains")));
        assertTrue(result.limitations().stream().anyMatch(s -> s.contains("omitted or shortened")));
    }

    private static KnowledgeModels.SearchResult rerank(
            Provider provider, KnowledgeModels.SearchResult candidates, int limit, int budget) {
        return KnowledgeReranking.rerank(provider, candidates, limit, budget);
    }

    private static void assertBadGateway(Runnable action) {
        var failure = assertThrows(ResponseStatusException.class, action::run);
        assertEquals(502, failure.getStatusCode().value());
        assertFalse(failure.toString().contains(SECRET));
        assertFalse(failure.toString().contains(PRIVATE_IDENTITY));
        assertNull(failure.getCause());
    }

    private static KnowledgeModels.SearchResult search(KnowledgeModels.Evidence... evidence) {
        return new KnowledgeModels.SearchResult("lexical", "query", List.of(evidence), List.of());
    }

    private static KnowledgeModels.SearchResult many(int count) {
        return new KnowledgeModels.SearchResult(
                "lexical",
                "query",
                IntStream.range(0, count)
                        .mapToObj(index -> evidence("body " + index, count - index))
                        .toList(),
                List.of());
    }

    private static KnowledgeModels.Evidence evidence(String text, double score) {
        return new KnowledgeModels.Evidence(
                UUID.randomUUID().toString(),
                "sensitive-original-source-name",
                1,
                "child-1",
                "original heading",
                0,
                text.length(),
                text,
                score,
                null);
    }

    private static KnowledgeModels.Evidence copy(
            KnowledgeModels.Evidence source,
            String text,
            double score,
            KnowledgeSourceStructure.Location location) {
        return new KnowledgeModels.Evidence(
                source.documentId(),
                source.sourceName(),
                source.version(),
                source.chunkId(),
                source.heading(),
                source.charStart(),
                source.charEnd(),
                text,
                score,
                location);
    }

    private static KnowledgeModels.Evidence conflicting(
            KnowledgeModels.Evidence source, String field) {
        var location = new KnowledgeSourceStructure.Location(List.of(), false);
        return new KnowledgeModels.Evidence(
                source.documentId(),
                field.equals("sourceName") ? "different source" : source.sourceName(),
                source.version(),
                source.chunkId(),
                field.equals("heading") ? "different heading" : source.heading(),
                source.charStart(),
                field.equals("offset") ? source.charEnd() + 1 : source.charEnd(),
                field.equals("text") ? "different source text" : source.text(),
                field.equals("score") ? source.score() + 1 : source.score(),
                field.equals("location") ? location : source.location());
    }

    private static int requestChars(String question, String... texts) {
        var request = MAPPER.createObjectNode().put("question", question);
        var candidates = request.putArray("candidates");
        for (int index = 0; index < texts.length; index++)
            candidates
                    .addObject()
                    .put("id", "00000000-0000-0000-0000-000000000000-r" + (index + 1))
                    .put("text", texts[index]);
        return request.toString().length();
    }

    private static void assertOpaqueIds(List<Candidate> input) {
        assertFalse(input.isEmpty());
        String prefix = input.getFirst().id().substring(0, 37);
        for (int index = 0; index < input.size(); index++) {
            String id = input.get(index).id();
            assertTrue(
                    id.matches(
                            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}-r[1-9][0-9]?"));
            assertTrue(id.length() <= 128);
            assertEquals(prefix + "r" + (index + 1), id);
        }
    }

    private static List<Ranking> localResponse(List<Ranking> templates, List<Candidate> input) {
        if (templates == null) return null;
        return templates.stream()
                .map(
                        row -> {
                            if (row == null) return (Ranking) null;
                            String id = row.id();
                            if (id != null)
                                id =
                                        switch (id) {
                                            case "r1" -> input.get(0).id();
                                            case "r2" -> input.get(1).id();
                                            case "r3" -> input.get(0).id().substring(0, 37) + "r3";
                                            case " r2 " -> " " + input.get(1).id() + " ";
                                            case "R2" -> input.get(1).id().toUpperCase(Locale.ROOT);
                                            case "r02" ->
                                                    input.get(1).id().substring(0, 37) + "r02";
                                            default -> id;
                                        };
                            return new Ranking(id, row.score());
                        })
                .toList();
    }

    private static List<Ranking> defaultRankings(List<Candidate> input) {
        return IntStream.range(0, input.size())
                .mapToObj(index -> new Ranking(input.get(index).id(), input.size() - index))
                .toList();
    }

    private static final class Provider implements KnowledgeReranker {
        private Supplier<String> identity = () -> PRIVATE_IDENTITY;
        private BiFunction<String, List<Candidate>, List<Ranking>> action =
                (question, input) -> defaultRankings(input);
        private int identities;
        private int calls;
        private String question;
        private List<Candidate> input;

        @Override
        public String identity() {
            identities++;
            return identity.get();
        }

        @Override
        public List<Ranking> rerank(String question, List<Candidate> candidates) {
            calls++;
            this.question = question;
            input = candidates;
            return action.apply(question, candidates);
        }
    }
}
