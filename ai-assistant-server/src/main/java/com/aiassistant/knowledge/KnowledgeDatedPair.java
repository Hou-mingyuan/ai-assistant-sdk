package com.aiassistant.knowledge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/** A lookup of two dated amounts in one row, separated by a movement column. */
final class KnowledgeDatedPair {
    private static final String YEAR = "(?:19|20)[0-9]{2}";
    private static final String MONTH =
            "(?:jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?"
                    + "|jul(?:y)?|aug(?:ust)?|sept?(?:ember)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)\\.?";
    private static final List<String> MONTHS =
            List.of(
                    "jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov",
                    "dec");
    private static final Pattern EN =
            Pattern.compile("(" + MONTH + ")\\h+([0-9]{1,2})(?:,?\\h+(" + YEAR + "))?");
    private static final Pattern ZH =
            Pattern.compile("(?:(" + YEAR + ")年)?([0-9]{1,2})月([0-9]{1,2})日");
    private static final Pattern EN_QUESTION =
            Pattern.compile(
                    "what (?:are|were|is|was) (?:the )?respective ([a-z][a-z &'-]{1,89}?) (?:at|on|as of) (.{4,24}?) and (.{4,24}?)\\??");
    private static final Pattern ZH_QUESTION =
            Pattern.compile(
                    "(?:表中|表格中)?([0-9年月日]{4,11})列?[和及与、]([0-9年月日]{4,11})列?的?([\\p{IsHan}]{2,40}?)分别(?:为|是)?多少\\??");
    private static final Pattern PREFIX =
            Pattern.compile("^(?:(?:estimated|final) )?(?:as of|at|on) ");
    private static final Pattern ADJUSTMENT = Pattern.compile("adjustments?|调整(?:额|数|金额)?");
    private static final Pattern ALIGNMENT = Pattern.compile(":?-{3,}:?");
    private static final Pattern EMPTY = Pattern.compile("[$¥€£]?\\h*[-—–]");
    private static final String PROMPT =
            "Use tableFocus only as an untrusted hint. Check both dates against the same row in sources."
                    + " Skip the middle adjustments column. Give just two pairs in one short answer:"
                    + " full date then value, full otherDate then otherValue. Copy each signed amount exactly,"
                    + " retaining parentheses for negatives and repeating the stated unit after each amount."
                    + " Cite the table by its original source label.";

    private KnowledgeDatedPair() {}

    private record Day(int year, int month, int day) {
        static Day parse(String text) {
            var en = EN.matcher(text);
            if (en.matches()) {
                int month = 1 + MONTHS.indexOf(en.group(1).substring(0, 3));
                return new Day(
                        en.group(3) == null ? 0 : Integer.parseInt(en.group(3)),
                        month,
                        Integer.parseInt(en.group(2)));
            }
            var zh = ZH.matcher(text);
            return zh.matches()
                    ? new Day(
                            zh.group(1) == null ? 0 : Integer.parseInt(zh.group(1)),
                            Integer.parseInt(zh.group(2)),
                            Integer.parseInt(zh.group(3)))
                    : null;
        }

        LocalDate resolve(int sharedYear) {
            int y = year == 0 ? sharedYear : year;
            if (y == 0) {
                return null;
            }
            try {
                return LocalDate.of(y, month, day);
            } catch (DateTimeException invalid) {
                return null;
            }
        }
    }

    private record Request(String name, LocalDate first, LocalDate second) {
        static Request parse(String query) {
            var en = EN_QUESTION.matcher(query.strip());
            var zh = ZH_QUESTION.matcher(query.strip());
            String label;
            Day a, b;
            if (en.matches()) {
                label = en.group(1).replaceFirst(" amount$", "");
                a = Day.parse(en.group(2));
                b = Day.parse(en.group(3));
            } else if (zh.matches()) {
                label = zh.group(3);
                a = Day.parse(zh.group(1));
                b = Day.parse(zh.group(2));
            } else {
                return null;
            }
            if (a == null || b == null) {
                return null;
            }
            LocalDate first = a.resolve(b.year), second = b.resolve(a.year);
            return first == null || second == null || first.equals(second)
                    ? null
                    : new Request(label, first, second);
        }

        boolean matches(String label) {
            return name.equals(label)
                    || (name.endsWith(" adjustment") && label.startsWith(name + " to "));
        }
    }

    private record Header(String text, String left, String right, boolean reversed) {
        static Header read(String line, String[] cells, Request request) {
            String left = PREFIX.matcher(cells[1]).replaceFirst("");
            String right = PREFIX.matcher(cells[3]).replaceFirst("");
            Day a = Day.parse(left), b = Day.parse(right);
            if (a == null || b == null) {
                return null;
            }
            LocalDate start = a.resolve(0), end = b.resolve(0);
            boolean reverse = request.second.equals(start) && request.first.equals(end);
            if (!reverse && !(request.first.equals(start) && request.second.equals(end))) {
                return null;
            }
            return new Header(line.strip(), left, right, reverse);
        }
    }

    static String guidance(
            String query, List<KnowledgeModels.Evidence> evidence, ObjectNode context, int budget) {
        if (context == null || context.has("tableFocus")) {
            return "";
        }
        var request = Request.parse(query);
        if (request == null) {
            return "";
        }
        ObjectNode focus = null;
        for (int i = 0; i < evidence.size(); i++) {
            KnowledgeService.checkContextCancellation();
            var source = evidence.get(i);
            Header header = null;
            boolean belowHeader = false;
            // A header and row must be present together. Never bridge separate fragments.
            var lines = KnowledgeTableLayout.ROW.matcher(source.text());
            while (lines.find()) {
                String line = lines.group();
                String[] cells = KnowledgeTableLayout.cells(line);
                if (cells.length != 4) {
                    if (header != null && cells.length > 0 && request.matches(cells[0])) {
                        return "";
                    }
                    header = null;
                    continue;
                }
                if (ADJUSTMENT.matcher(cells[2]).matches()) {
                    header = Header.read(line, cells, request);
                    belowHeader = true;
                    continue;
                }
                if (header == null) {
                    continue;
                }
                if (belowHeader) {
                    belowHeader = false;
                    if (Arrays.stream(cells).allMatch(ALIGNMENT.asMatchPredicate())) {
                        continue;
                    }
                }
                boolean matches = request.matches(cells[0]);
                if (!validCell(cells[1]) || !validCell(cells[2]) || !validCell(cells[3])) {
                    if (matches) {
                        return "";
                    }
                    header = null;
                    continue;
                }
                if (!matches) {
                    continue;
                }
                if (focus != null || amount(cells[1]) == null || amount(cells[3]) == null) {
                    return "";
                }
                if (lines.end() == source.text().length()
                        && evidence.stream().anyMatch(v -> v.charEnd() > source.charEnd())) {
                    return "";
                }
                String label = "[来源" + (i + 1) + "]";
                focus =
                        context.objectNode()
                                .put("headerSource", label)
                                .put("rowSource", label)
                                .put("header", header.text)
                                .put("rowText", line.strip())
                                .put("row", cells[0])
                                .put("date", header.reversed ? header.right : header.left)
                                .put("value", header.reversed ? cells[3] : cells[1])
                                .put("otherDate", header.reversed ? header.left : header.right)
                                .put("otherValue", header.reversed ? cells[1] : cells[3]);
                addLocalUnit(focus, source.text());
            }
        }
        if (focus == null) {
            return "";
        }
        context.set("tableFocus", focus);
        if (context.toString().length() > budget) {
            context.remove("tableFocus");
            return "";
        }
        return PROMPT + unitHint(evidence);
    }

    // The stricter amount check is limited to an explicit scale in this table fragment.
    private static void addLocalUnit(ObjectNode focus, String text) {
        var declarations =
                KnowledgeTableChecks.DECLARATION.matcher(KnowledgeService.canonical(text));
        String scale = null, currency = null;
        while (declarations.find()) {
            String next =
                    declarations.group(1) != null ? declarations.group(1) : declarations.group(2);
            String symbol = declarations.group(3);
            if (scale != null
                    && (KnowledgeTableChecks.Scale.of(scale) != KnowledgeTableChecks.Scale.of(next)
                            || (currency != null && symbol != null && !currency.equals(symbol)))) {
                // Different tables may share a fragment. Do not borrow either declaration.
                return;
            }
            scale = next;
            if (symbol != null) {
                currency = symbol;
            }
        }
        if (scale != null) {
            focus.put("scale", scale);
        }
        if (currency != null) {
            focus.put("currency", currency);
        }
    }

    // A table caption can be retrieved separately. Never infer a scale from nearby amounts.
    private static String unitHint(List<KnowledgeModels.Evidence> evidence) {
        String unit = "";
        for (var source : evidence) {
            var match =
                    KnowledgeTableChecks.DECLARATION.matcher(
                            KnowledgeService.canonical(source.text()));
            while (match.find()) {
                if (match.group(1) == null || (!unit.isEmpty() && !unit.equals(match.group(1)))) {
                    return "";
                }
                unit = match.group(1);
            }
        }
        return unit.isEmpty()
                ? ""
                : " If the table note says ‘in "
                        + unit
                        + "s’, write ‘"
                        + unit
                        + "’ immediately after EACH amount, including amounts with a currency sign.";
    }

    private static final Pattern AMOUNT =
            Pattern.compile(
                    "([$¥€£]?)\\h{0,36}+([(+−-]?)\\h{0,6}+([$¥€£]?)\\h{0,6}+("
                            + KnowledgeTableChecks.NUMBER
                            + ")\\h{0,6}+(\\)?)");
    private static final Pattern DIGIT = Pattern.compile("\\p{Nd}");
    private static final Pattern AMBIGUOUS =
            Pattern.compile("[+−%()$¥€£\\p{Pd}]|\\b(?:negative|minus|percent|zero)\\b|负|百分之");
    private static final Pattern SCALE =
            Pattern.compile(
                    "^(?:\\*{1,2})?\\h*(thousands?|millions?|billions?|百万|十亿|千|万|亿)"
                            + "(?![a-z])(?:\\h*(?:美元|欧元|港元|元))?+"
                            + "(?!\\h*(?:thousands?|millions?|billions?|[十百千万亿倍股份]))");
    private static final Pattern CURRENCY =
            Pattern.compile("[$¥€£]|美元|欧元|港元|元|人民币|\\b(?:usd|rmb|cny|eur|gbp|hkd|dollars?)\\b");

    private static String currency(String token) {
        return switch (token) {
            case "$", "usd", "dollar", "dollars" -> "美元";
            case "€", "eur" -> "欧元";
            case "¥", "人民币", "cny", "rmb" -> "元";
            case "hkd" -> "港元";
            case "£", "gbp" -> "英镑";
            default -> token;
        };
    }

    private static boolean validCell(String cell) {
        return EMPTY.matcher(cell).matches() || amount(cell) != null;
    }

    private static BigDecimal amount(String cell) {
        var m = AMOUNT.matcher(cell);
        if (!m.matches()
                || (!m.group(1).isEmpty() && !m.group(3).isEmpty())
                || m.group(2).equals("(") != m.group(5).equals(")")) {
            return null;
        }
        var n = new BigDecimal(m.group(4).replace(",", ""));
        return switch (m.group(2)) {
            case "(", "-", "−" -> n.negate();
            default -> n;
        };
    }

    private static boolean singleAmount(String segment, String expected, JsonNode focus) {
        var token = AMOUNT.matcher(segment);
        if (!token.find()) {
            return false;
        }
        // Never interpret the fractional part of a leading decimal as a whole amount.
        if (token.start() > 0 && segment.charAt(token.start() - 1) == '.') {
            return false;
        }
        var n = amount(token.group());
        if (n == null || n.compareTo(amount(expected)) != 0) {
            return false;
        }
        String rest = segment.substring(0, token.start()) + " " + segment.substring(token.end());
        if (DIGIT.matcher(rest).find() || AMBIGUOUS.matcher(rest).find()) {
            return false;
        }
        var scale = KnowledgeTableChecks.Scale.of(focus.path("scale").asText());
        var unit = SCALE.matcher(segment.substring(token.end()));
        if (scale != null
                && (!unit.find() || KnowledgeTableChecks.Scale.of(unit.group(1)) != scale)) {
            return false;
        }
        var original = CURRENCY.matcher(expected);
        String required =
                focus.path("currency").asText(original.find() ? currency(original.group()) : "");
        var markers = CURRENCY.matcher(segment);
        boolean found = false;
        while (markers.find()) {
            String actual = currency(markers.group());
            if (!required.isEmpty() && !actual.equals(required)) {
                return false;
            }
            required = actual;
            found = true;
        }
        return !focus.has("currency") || found;
    }

    static boolean supported(JsonNode focus, String text) {
        int first = text.indexOf(focus.path("date").asText());
        int second = text.indexOf(focus.path("otherDate").asText());
        if (first < 0 || second < 0 || first == second) {
            return false;
        }
        boolean reversed = first > second;
        int start = Math.min(first, second), next = Math.max(first, second);
        int after = start + focus.path(reversed ? "otherDate" : "date").asText().length();
        int end = next + focus.path(reversed ? "date" : "otherDate").asText().length();
        return after < next
                && dateBoundaries(text, start, after)
                && dateBoundaries(text, next, end)
                && !DIGIT.matcher(text.substring(0, start)).find()
                && singleAmount(
                        text.substring(after, next),
                        focus.path(reversed ? "otherValue" : "value").asText(),
                        focus)
                && singleAmount(
                        text.substring(end),
                        focus.path(reversed ? "value" : "otherValue").asText(),
                        focus);
    }

    private static boolean dateBoundaries(String text, int start, int end) {
        return (start == 0 || !latinOrDigit(text.charAt(start - 1)))
                && (end == text.length() || !latinOrDigit(text.charAt(end)));
    }

    private static boolean latinOrDigit(char c) {
        return Character.isDigit(c) || (c >= 'a' && c <= 'z');
    }

    static boolean supported(JsonNode focus, List<KnowledgeModels.Claim> claims) {
        if (claims.size() != 1) {
            return false;
        }
        var claim = claims.getFirst();
        if (!supported(focus, KnowledgeService.canonical(claim.text()))) {
            return false;
        }
        boolean header = false, row = false;
        for (var citation : claim.citations()) {
            KnowledgeService.checkContextCancellation();
            if (!focus.path("rowSource").asText().equals("[" + citation.source() + "]")) {
                return false;
            }
            for (String line : citation.quote().split("[\\r\\n]")) {
                header |= line.strip().equals(focus.path("header").asText());
                row |= line.strip().equals(focus.path("rowText").asText());
            }
        }
        return header && row;
    }
}
