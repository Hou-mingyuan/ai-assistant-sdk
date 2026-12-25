import com.aiassistant.knowledge.KnowledgeDateResolver;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;

/** A source-file program for comparing two local Starter JARs. No data store, network or model. */
public class CalendarCases {
    private static final String FIXED = "2025-07-01";
    private static final String OLD = "2024-03-05";
    private static final String DETAIL = "2人同行的住宿标准";
    private final KnowledgeDateResolver dates = new KnowledgeDateResolver(
            Clock.fixed(Instant.parse("2026-12-31T16:00:00Z"), ZoneOffset.UTC),
            ZoneId.of("Asia/Shanghai"));
    private final KnowledgeDateResolver.Resolution old = dates.resolve("旧问题", OLD, null);
    private final LinkedHashMap<String, Counts> counts = new LinkedHashMap<>();
    private final HashSet<String> unique = new HashSet<>();

    static final class Counts {
        int seeds;
        int checks;
        int mismatches;
    }

    void check(boolean passed, String kind, int line, String variant) {
        Counts group = counts.get(kind);
        group.checks++;
        if (!passed) {
            group.mismatches++;
            // Report line numbers instead of original user text.
            System.err.printf("line=%d group=%s variant=%s%n", line, kind, variant);
        }
    }

    void window(int line, String raw, String expected, String position) {
        for (String mode : List.of("none", "explicit", "inherited")) {
            var value = dates.resolve(raw, mode.equals("explicit") ? OLD : null,
                    mode.equals("inherited") ? old : null);
            var corrected = dates.resolve(value.query(), FIXED, value);
            check(value.needsClarification() && value.asOf() == null
                            && value.effectiveYear() == null && "CLARIFY".equals(value.basis())
                            && expected.equals(value.query()) && FIXED.equals(corrected.asOf())
                            && expected.equals(corrected.query()) && !corrected.needsClarification(),
                    "window", line, position + "-" + mode);
        }
    }

    void run(int line, String row) {
        String[] fields = row.split("\t", -1);
        if (fields.length < 2 || fields.length > 3 || fields[1].isBlank()
                || !unique.add(fields[1]) || (fields.length == 3 && !fields[0].equals("window"))) {
            throw new IllegalArgumentException("Malformed or duplicate case " + line);
        }
        String expression = fields[1];
        counts.computeIfAbsent(fields[0], ignored -> new Counts()).seeds++;
        switch (fields[0]) {
            case "window" -> {
                String residual = fields.length == 3 ? fields[2] : "";
                window(line, expression + "，" + DETAIL,
                        residual.isEmpty() ? DETAIL : residual + "，" + DETAIL, "leading");
                window(line, "上海出差" + expression + "的住宿标准，2人同行",
                        "上海出差" + (residual.isEmpty() ? "" : residual + "的")
                        + "住宿标准，2人同行", "middle");
                window(line, DETAIL + "，" + expression,
                        DETAIL + (residual.isEmpty() ? "" : "，" + residual), "trailing");
            }
            case "quantity" -> {
                String topic = expression + "的住宿标准";
                for (String lead : List.of("截至2025-07-01，", "按2025年7月1日，", "截至昨天，")) {
                    var value = dates.resolve(lead + topic, null, old);
                    String day = lead.contains("昨天") ? "2026-12-31" : FIXED;
                    check(!value.needsClarification() && day.equals(value.asOf())
                                    && topic.equals(value.query()), "quantity", line, lead);
                }
            }
            case "topic" -> {
                var value = dates.resolve(expression, null, old);
                check(!value.needsClarification() && OLD.equals(value.asOf())
                                && "INHERITED".equals(value.basis()) && expression.equals(value.query()),
                        "topic", line, "unchanged");
            }
            default -> throw new IllegalArgumentException("Unknown group " + line);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Pass the UTF-8 cases.tsv path");
        var cases = new CalendarCases();
        int line = 0;
        for (String row : Files.readAllLines(Path.of(args[0]))) cases.run(++line, row);
        if (cases.counts.size() != 3) throw new IllegalArgumentException("Missing group");
        int failures = 0;
        for (var entry : cases.counts.entrySet()) {
            var c = entry.getValue();
            System.out.printf("%s seeds=%d checks=%d mismatches=%d%n",
                    entry.getKey(), c.seeds, c.checks, c.mismatches);
            failures += c.mismatches;
        }
        if (failures != 0) System.exit(1);
    }
}
