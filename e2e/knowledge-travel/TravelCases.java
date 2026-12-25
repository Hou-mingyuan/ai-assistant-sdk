import com.aiassistant.knowledge.FileKnowledgeStore;
import com.aiassistant.knowledge.KnowledgeDateResolver;
import com.aiassistant.knowledge.KnowledgeEmployeeAudience;
import com.aiassistant.knowledge.KnowledgeModels;
import com.aiassistant.knowledge.KnowledgePolicy;
import com.aiassistant.knowledge.KnowledgeProperties;
import com.aiassistant.knowledge.KnowledgeService;
import com.aiassistant.knowledge.embedding.EmbeddingProvider;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** Offline retrieval regression using the compiled Starter. No Spring host or model required. */
public final class TravelCases {
    private static final String BOOK = "allowances";
    private static final KnowledgeModels.Scope OWNER = new KnowledgeModels.Scope("north", "lin");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final KnowledgeDateResolver DATES =
            new KnowledgeDateResolver(
                    Clock.fixed(Instant.parse("2026-08-12T02:00:00Z"), ZoneOffset.UTC),
                    ZoneId.of("Asia/Shanghai"));

    // Deliberate ties prevent an embedding stub from answering the question for the SDK.
    private static final EmbeddingProvider TIES =
            new EmbeddingProvider() {
                public Model model() {
                    return new Model("local", "constant", "1", 2);
                }

                public List<List<Double>> embed(List<String> inputs) {
                    return inputs.stream().map(ignored -> List.of(1.0, 0.0)).toList();
                }
            };

    private static class Score {
        public int answerable;
        public int absent;
        public int wrongSource;
        public int falseRefusal;
        public int falseHit;
        public int scopeChecks;
        public int outOfScope;
    }

    private static Score run(Path corpus, Path dir, boolean hybrid) throws Exception {
        var config = new KnowledgeProperties();
        config.setDirectory(dir.toString());
        config.setRetrievalMode(hybrid ? "hybrid" : "lexical");
        config.getEmbedding().setDimensions(2);
        var service =
                new KnowledgeService(
                        config, new FileKnowledgeStore(config, JSON), hybrid ? TIES : null);
        Map<String, String> ids = new HashMap<>();
        Map<String, String> facts = new HashMap<>();
        for (String row : Files.readAllLines(corpus.resolve("sources.tsv"))) {
            if (row.startsWith("#") || row.isBlank()) continue;
            var v = row.split("\t", -1);
            if (v.length != 6 || ids.containsKey(v[0])) throw new IllegalArgumentException(row);
            var policy =
                    new KnowledgePolicy(
                            v[1],
                            v[2],
                            v[3].isEmpty() ? null : v[3],
                            KnowledgePolicy.Audience.parse(v[4]));
            var document = service.ingest(OWNER, BOOK, v[0] + ".txt", v[5], null, policy);
            ids.put(v[0], document.id());
            facts.put(v[0], v[5]);
        }
        var outsiders =
                List.of(
                        new KnowledgeModels.Scope("south", "lin"),
                        new KnowledgeModels.Scope("north", "wang"));
        var score = new Score();
        var seen = new HashSet<String>();
        for (String row : Files.readAllLines(corpus.resolve("cases.tsv"))) {
            if (row.startsWith("#") || row.isBlank()) continue;
            var v = row.split("\t", -1);
            if (v.length != 3
                    || !seen.add(v[0] + "\t" + v[2])
                    || (!v[1].equals("-") && !ids.containsKey(v[1]))) {
                throw new IllegalArgumentException(row);
            }
            var resolution = DATES.resolve(v[2], v[0].equals("-") ? null : v[0], null);
            var audience = KnowledgeEmployeeAudience.resolve(resolution.query());
            if (resolution.needsClarification() || audience.needsClarification()) {
                throw new IllegalArgumentException("Ambiguous fixture " + row);
            }
            var applicable = audience.apply(resolution.applicability());
            for (var other : outsiders) {
                var denied =
                        service.searchWithContext(other, BOOK, resolution.query(), 6, applicable);
                score.scopeChecks++;
                if (!denied.evidence().isEmpty()) score.outOfScope++;
            }
            for (int limit : List.of(1, 6)) {
                var selected =
                        service.searchWithContext(
                                OWNER, BOOK, resolution.query(), limit, applicable);
                selected.validation().run();
                var hits = selected.evidence();
                for (var hit : hits) {
                    if (!ids.containsValue(hit.documentId())) score.outOfScope++;
                }
                if (v[1].equals("-")) {
                    score.absent++;
                    if (!hits.isEmpty()) score.falseHit++;
                } else {
                    score.answerable++;
                    if (hits.isEmpty()) score.falseRefusal++;
                    else if (hits.size() != 1
                            || !hits.getFirst().documentId().equals(ids.get(v[1]))
                            || !hits.getFirst().text().equals(facts.get(v[1]))
                            || hits.getFirst().version() != 1) score.wrongSource++;
                    else continue;
                }
                if (v[1].equals("-") && hits.isEmpty()) continue;
                System.err.println(
                        (hybrid ? "hybrid" : "lexical")
                                + " line="
                                + seen.size()
                                + " limit="
                                + limit
                                + " expected="
                                + v[1]
                                + " got="
                                + hits.stream().map(KnowledgeModels.Evidence::sourceName).toList());
            }
        }
        if (score.answerable == 0 || score.absent == 0)
            throw new IllegalStateException("Empty group");
        return score;
    }

    public static void main(String[] args) throws Exception {
        Path corpus = Path.of(args[0]);
        Path scratch = Path.of(args[1]);
        Map<String, Score> scores = new java.util.LinkedHashMap<>();
        for (String mode : List.of("lexical", "hybrid")) {
            scores.put(
                    mode,
                    run(
                            corpus,
                            Files.createDirectory(scratch.resolve(mode)),
                            mode.equals("hybrid")));
        }
        System.out.println("TRAVEL_RESULT " + JSON.writeValueAsString(scores));
    }
}
