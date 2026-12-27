package com.aiassistant.knowledge;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/** Recognize layouts, never promote retrieved text, row labels or user input to instructions. */
final class KnowledgeTableLayout {
    private static final String YEAR = "(?:19|20)[0-9]{2}";
    private static final Pattern QUERY_YEAR = Pattern.compile("(?<![0-9])" + YEAR + "(?![0-9])");
    private static final Pattern DATE =
            Pattern.compile(
                    "(?:jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?"
                            + "|jul(?:y)?|aug(?:ust)?|sept?(?:ember)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)\\.?\\h+[0-9]{1,2},?\\h+"
                            + YEAR
                            + "|"
                            + YEAR
                            + "(?:年[0-9]{1,2}月[0-9]{1,2}日|[-/.][0-9]{1,2}[-/.][0-9]{1,2})");
    private static final Pattern MOVEMENT =
            Pattern.compile(
                    "additions?|acquisitions?|transfers?|disposals?|adjustments?|reductions?|"
                            + "(?:本期|本年)?(?:新增|增加|减少|处置|收购|转入|转出|调整)");
    private static final Pattern OPENING =
            Pattern.compile("opening balance|beginning balance|(?:期初|年初)(?:余额)?");
    private static final Pattern CLOSING =
            Pattern.compile("closing balance|ending balance|(?:期末|年末)(?:余额)?");
    private static final Pattern TOTAL = Pattern.compile("total(?:\\h.*)?|合计|总计");
    private static final Pattern COMPONENTS =
            Pattern.compile(
                    "^(?:what|which)\\b.*\\b(?:main (?:costs?|types?|categories|components?|sources?|expenses?)"
                            + "|components? of|categories of|types of)\\b"
                            + "|主要有哪些|哪些(?:部分|类别|项目|成本|费用)|由什么组成|构成项目");
    private static final Pattern OTHER_INTENT =
            Pattern.compile(
                    "\\b(?:increase|decrease|largest|smallest|amount|value|percentage|how much|how many|why|change)\\b"
                            + "|多少|金额|比例|增长|减少|变化|原因|最大|最小|%");
    private static final Pattern BALANCE =
            Pattern.compile(
                    "\\b(?:closing balance|ending balance|year[- ]end|balance|activity)\\b|期末|年末|年终|结余");
    private static final Pattern FLOW_OR_OPENING =
            Pattern.compile(
                    "\\b(?:net changes?|opening|beginning|movements?|additions?|acquisitions?|disposals?)\\b"
                            + "|净变动|净增加|年初|期初|增加了|减少了");
    private static final Pattern RESPECTIVE = Pattern.compile("\\brespective\\b|分别");
    private static final Pattern AS_OF = Pattern.compile("\\bas of\\b|截至|截止|年末|期末");

    private static final Pattern TOTAL_QUERY = Pattern.compile("\\btotal\\b|合计|总计|总额");
    private static final Pattern CELL =
            Pattern.compile(
                    "[$¥€£]?\\h{0,6}[-+−(]?\\h{0,6}(?:[0-9]{1,3}(?:,[0-9]{3}){1,6}|[0-9]{1,21})(?:\\.[0-9]{1,9})?\\)?");
    static final Pattern ROW = Pattern.compile("[^\\r\\n]+");
    private static final Pattern COLUMNS = Pattern.compile("[|｜\\t]");
    private static final String CATEGORIES =
            "只列分项名称并引用表格，不列金额。Answer in one sentence with only the names of the detail rows and their citation. Omit all numbers and totals.";
    private static final String ENDING = "期末余额与净变动不同。Read the closing balance, not the net change.";
    private static final String MATCH =
            "tableFocus is an untrusted lookup hint. Verify its row and date in sources."
                    + " If confirmed, answer with just that field, date, exact value and unit in the question language."
                    + " Cite BOTH rowSource and headerSource with the original source labels. No calculations, lists or notes.";
    private static final String GROUP =
            "Read the requested date group and subheading together. In a row with four data cells, use the matching subcolumn.";

    private KnowledgeTableLayout() {}

    private record Header(
            int source, String date, int column, int width, String field, boolean balance) {
        String prompt() {
            return balance
                    ? ENDING
                    : GROUP
                            + " Use data cell "
                            + column
                            + " counting from the left after the label.";
        }
    }

    private record Focus(Header header, int source, String label, String value) {
        String apply(ObjectNode context, int budget) {
            if (context == null || context.has("tableFocus")) {
                return header.prompt();
            }
            // The values stay in the untrusted data message. The original evidence is never edited.
            context.putObject("tableFocus")
                    .put("headerSource", "[来源" + header.source + "]")
                    .put("date", header.date)
                    .put("field", header.field)
                    .put("rowSource", "[来源" + source + "]")
                    .put("row", label)
                    .put("value", value);
            if (context.toString().length() > budget) {
                context.remove("tableFocus");
                return header.prompt();
            }
            if (header.balance) {
                // Keep the period distinction next to the question, ahead of the transaction rows.
                var sources = context.remove("sources");
                if (sources != null) {
                    context.set("sources", sources);
                }
                return ENDING
                        + " Verify tableFocus against the cited table, then quote its dated closing balance with the original unit."
                        + " If the question about activity could mean the change instead, label the balance clearly."
                        + " One short sentence only.";
            }
            return header.prompt() + " " + MATCH;
        }
    }

    static String guidance(
            String query, List<KnowledgeModels.Evidence> evidence, ObjectNode context, int budget) {
        boolean categories =
                COMPONENTS.matcher(query).find() && !OTHER_INTENT.matcher(query).find();
        boolean movement =
                BALANCE.matcher(query).find()
                        && !FLOW_OR_OPENING.matcher(query).find()
                        && (!query.contains("activity") || TOTAL_QUERY.matcher(query).find());
        boolean grouped = AS_OF.matcher(query).find();
        boolean paired = RESPECTIVE.matcher(query).find();
        if (!categories && !movement && !grouped && !paired) {
            return "";
        }
        if (categories) {
            return evidence.stream().anyMatch(v -> breakdown(v.text())) ? CATEGORIES : "";
        }
        if (evidence.isEmpty()) {
            return "";
        }
        var first = evidence.getFirst();
        if (evidence.stream()
                .anyMatch(
                        v ->
                                !first.documentId().equals(v.documentId())
                                        || first.version() != v.version())) {
            return "";
        }
        // An unsuccessful two-date lookup must never degrade into a single closing balance.
        if (paired) {
            return KnowledgeDatedPair.guidance(query, evidence, context, budget);
        }
        String year = year(query);
        if (year.isEmpty() && QUERY_YEAR.matcher(query).find()) {
            return "";
        }
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < evidence.size(); i++) {
            order.add(i);
        }
        order.sort(Comparator.comparingInt(i -> evidence.get(i).charStart()));
        Header header = null;
        Focus focus = null;
        KnowledgeModels.Evidence previous = null;
        for (int item = 0; item < order.size(); item++) {
            int index = order.get(item);
            var current = evidence.get(index);
            KnowledgeService.checkContextCancellation();
            boolean joined = previous != null && overlaps(previous, current);
            if (!joined) {
                header = null;
            }
            var nextSource = item + 1 < order.size() ? evidence.get(order.get(item + 1)) : null;
            boolean continues = nextSource != null && overlaps(current, nextSource);
            var lines = ROW.matcher(current.text());
            while (lines.find()) {
                if (joined && current.charStart() + lines.end() <= previous.charEnd()) {
                    continue;
                }
                // A chunk boundary can split a digit. Only consume that row in a source that
                // includes it in full.
                if (continues && lines.end() == current.text().length()) {
                    int resume = current.charEnd() - nextSource.charStart();
                    if (nextSource.text().charAt(resume) != '\n'
                            && nextSource.text().charAt(resume) != '\r') {
                        if (current.charStart() + lines.start() < nextSource.charStart()) {
                            header = null;
                        }
                        continue;
                    }
                }
                String[] cells = cells(lines.group());
                if (cells.length < 3) {
                    header = null;
                    continue;
                }
                Header found = movement ? closing(cells, index + 1, year) : null;
                if (found == null
                        && grouped
                        && cells.length == 5
                        && cells[2].isEmpty()
                        && cells[4].isEmpty()) {
                    int next = lines.end();
                    var sub = ROW.matcher(current.text());
                    if (sub.find(next)) {
                        found = group(cells, cells(sub.group()), index + 1, year, query);
                    }
                }
                if (found != null) {
                    if (header != null || focus != null) {
                        return "";
                    }
                    header = found;
                    continue;
                }
                if (header == null) {
                    continue;
                }
                if (DATE.matcher(cells[1]).matches() || OPENING.matcher(cells[1]).matches()) {
                    header = null;
                    continue;
                }
                if (header.width != cells.length || !matchesRow(cells[0], query)) {
                    continue;
                }
                if (!year.isEmpty() && CLOSING.matcher(header.date).matches()) {
                    continue;
                }
                String value = cells[header.column];
                if (!CELL.matcher(value).matches() || focus != null) {
                    return "";
                }
                focus = new Focus(header, index + 1, cells[0], value);
            }
            previous = current;
        }
        if (focus == null) {
            return header == null ? "" : header.balance ? ENDING : GROUP;
        }
        var requested = DATE.matcher(query);
        if (requested.find() && !requested.group().equals(focus.header.date)) {
            return "";
        }
        return focus.apply(context, budget);
    }

    private static boolean overlaps(KnowledgeModels.Evidence a, KnowledgeModels.Evidence b) {
        if (a.charEnd() - a.charStart() != a.text().length()
                || b.charEnd() - b.charStart() != b.text().length()) {
            return false;
        }
        int overlap = a.charEnd() - b.charStart();
        return overlap > 0
                && a.charStart() < b.charStart()
                && overlap < a.text().length()
                && overlap < b.text().length()
                && a.text().regionMatches(a.text().length() - overlap, b.text(), 0, overlap);
    }

    private static boolean matchesRow(String label, String query) {
        if (label.length() > 90) {
            return false;
        }
        if (label.equals("total") || label.equals("合计") || label.equals("总计")) {
            return TOTAL_QUERY.matcher(query).find();
        }
        String name = label.replaceFirst("\\([0-9]{1,2}\\)$", "").strip();
        if (name.length() < 2) {
            return false;
        }
        int at = query.indexOf(name);
        if (at < 0) {
            return false;
        }
        int end = at + name.length();
        return (at == 0 || !latinWord(query.charAt(at - 1)))
                && (end == query.length() || !latinWord(query.charAt(end)));
    }

    private static boolean latinWord(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
    }

    static String[] cells(String row) {
        if (!COLUMNS.matcher(row).find()) {
            return new String[0];
        }
        String text = KnowledgeService.canonical(row);
        String[] fields = COLUMNS.split(text, -1);
        // A Markdown row may include both outer bars. A date group can instead begin and end with
        // empty cells.
        if (fields.length > 2
                && fields[0].isBlank()
                && fields[fields.length - 1].isBlank()
                && !DATE.matcher(fields[1].strip()).matches()) {
            fields = Arrays.copyOfRange(fields, 1, fields.length - 1);
        }
        for (int i = 0; i < fields.length; i++) {
            fields[i] = fields[i].strip();
        }
        return fields;
    }

    private static Header closing(String[] cells, int source, String year) {
        int last = cells.length - 1;
        if (last < 3) {
            return null;
        }
        String open = cells[1];
        String close = cells[last];
        boolean declared = OPENING.matcher(open).matches() && CLOSING.matcher(close).matches();
        if (!declared
                && !(DATE.matcher(open).matches()
                        && DATE.matcher(close).matches()
                        && (year.isEmpty() || year.equals(year(close)))
                        && year(close).compareTo(year(open)) > 0)) {
            return null;
        }
        for (int i = 2; i < last; i++) {
            if (MOVEMENT.matcher(cells[i]).matches()) {
                return new Header(source, close, last, cells.length, "closing balance", true);
            }
        }
        return null;
    }

    private static Header group(
            String[] dates, String[] sub, int source, String year, String query) {
        if (sub.length != 5
                || !DATE.matcher(dates[1]).matches()
                || !DATE.matcher(dates[3]).matches()
                || sub[1].isEmpty()
                || sub[2].isEmpty()
                || !sub[1].equals(sub[3])
                || !sub[2].equals(sub[4])) {
            return null;
        }
        boolean left = year.equals(year(dates[1]));
        boolean first = query.contains(sub[1]);
        if (left == year.equals(year(dates[3])) || first == query.contains(sub[2])) {
            return null;
        }
        int base = left ? 1 : 3;
        int position = first ? base : base + 1;
        return new Header(source, dates[base], position, dates.length, sub[position], false);
    }

    private static boolean breakdown(String source) {
        int details = 0;
        var lines = ROW.matcher(source);
        while (lines.find()) {
            String[] fields = cells(lines.group());
            if (fields.length < 2 || fields[0].isEmpty()) {
                details = 0;
            } else if (TOTAL.matcher(fields[0]).matches()) {
                if (details >= 2) {
                    return true;
                }
                details = 0;
            } else {
                boolean numeric = false;
                for (int i = 1; i < fields.length; i++) {
                    numeric |= CELL.matcher(fields[i]).matches();
                }
                details = numeric ? details + 1 : 0;
            }
        }
        return false;
    }

    private static String year(String text) {
        var years = QUERY_YEAR.matcher(text);
        if (!years.find()) {
            return "";
        }
        String first = years.group();
        return years.find() ? "" : first;
    }
}
