package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class KnowledgeLexicalTopKTest {
    @Test
    void broadQueryBuildsSourceLocationsOnlyForTheReturnedEvidence() {
        var docs = new ArrayList<KnowledgeModels.Document>();
        for (int i = 63; i >= 0; i--) {
            docs.add(doc("policy-" + (100 + i), chunk("section", 0, "hotel", "")));
        }
        var index = new KnowledgeLexicalIndex(docs, "default");
        try (var locations = mockStatic(KnowledgeSourceStructure.class, CALLS_REAL_METHODS)) {
            var actual = index.search(Set.of("hotel"), 3, d -> !d.id().equals("policy-100"));
            assertEquals(
                    List.of("policy-101", "policy-102", "policy-103"),
                    actual.stream().map(KnowledgeModels.Evidence::documentId).toList());
            locations.verify(
                    () -> KnowledgeSourceStructure.location(any(), anyInt(), anyInt()), times(3));
        }
    }

    @Test
    void completeRankingTiesFollowQueryEncounterOrderEvenAtCutoff() {
        var index =
                new KnowledgeLexicalIndex(
                        List.of(
                                doc(
                                        "doc",
                                        chunk("alpha-hit", 0, "alpha", ""),
                                        chunk("bravo-hit", 0, "bravo", ""))),
                        "default");
        for (var query : List.of(List.of("alpha", "bravo"), List.of("bravo", "alpha"))) {
            var terms = new LinkedHashSet<>(query);
            assertEquals(query.getFirst() + "-hit", index.search(terms, 1).getFirst().chunkId());
            assertEquals(
                    query.stream().map(t -> t + "-hit").toList(),
                    index.search(terms, 20).stream()
                            .map(KnowledgeModels.Evidence::chunkId)
                            .toList());
        }
        assertTrue(index.search(Set.of("absent"), 3).isEmpty());
        assertTrue(index.search(Set.of("alpha"), 0).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> index.search(Set.of("alpha"), -1));
    }

    @Test
    void lateHigherScoreWinsAndThenDocumentIdAndOffsetBreakTies() {
        var ordinary = doc("z-doc", chunk("far", 10, "hotel", ""), chunk("near", 0, "hotel", ""));
        var boosted = doc("m-doc", chunk("boosted", 0, "hotel", "hotel"));
        var earlyId = doc("a-doc", chunk("early-id", 0, "hotel", ""));
        var docs = new ArrayList<>(List.of(ordinary, earlyId, boosted));
        for (int i = 0; i < 2; i++) {
            var index = new KnowledgeLexicalIndex(docs, "default");
            var expected = List.of("boosted", "early-id", "near", "far");
            for (int k = 1; k <= expected.size(); k++) {
                var found = index.search(Set.of("hotel"), k);
                assertEquals(
                        expected.subList(0, k),
                        found.stream().map(KnowledgeModels.Evidence::chunkId).toList());
                double idf = Math.log(1 + 0.5 / 4.5);
                assertEquals(idf * 2.2 / (1 + 1.2) + idf * 0.25, found.getFirst().score());
            }
            Collections.reverse(docs);
        }
    }

    private static KnowledgeModels.Chunk chunk(String id, int start, String text, String heading) {
        return new KnowledgeModels.Chunk(id, 0, heading, start, start + text.length(), text);
    }

    private static KnowledgeModels.Document doc(String id, KnowledgeModels.Chunk... chunks) {
        return new KnowledgeModels.Document(id, "default", id, 1, "", "", "", 16, List.of(chunks));
    }
}
