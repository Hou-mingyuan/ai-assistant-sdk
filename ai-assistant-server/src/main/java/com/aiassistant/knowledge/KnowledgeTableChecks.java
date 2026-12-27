package com.aiassistant.knowledge;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Hints and a rejection check for explicit table scales. Never edits amounts or source text. A
 * scale match alone is not evidence of the right row, currency, sign or accounting period.
 */
final class KnowledgeTableChecks {
    static final String MESSAGE = "回答中的金额单位与表格不一致，已隐藏本次回答。请展开原文核对表头和单位，或指定要查的行和年份。";
    static final String LIMITATION =
            "A table amount omitted or contradicted the stated scale. No generated claims were published.";

    private static final Pattern TABLE_QUESTION = Pattern.compile("\\btable\\b|表格|表中|表头");
    private static final Pattern PERIOD_QUESTION =
            Pattern.compile("\\b(?:which|what)\\s+(?:years|periods)\\b|哪些年份|哪些年度|哪几年");
    private static final Pattern RATE_QUESTION = Pattern.compile("percent|%|百分比|占比");
    private static final Pattern AMOUNT_QUESTION =
            Pattern.compile(
                    "amount|values?|how much|(?:19|20)[0-9]{2}|respectively|金额|多少|几万|分别|合计");
    private static final Pattern QUARTER =
            Pattern.compile("\\b(?:quarters?|quarterly|q[1-4])\\b|季度|第[一二三四1-4]季");
    private static final Pattern SHARE_COUNT = Pattern.compile("\\bshares\\b|股数|股份数量|多少股");
    private static final Pattern SHARE_PRICE =
            Pattern.compile("\\b(?:price|value|cost|paid|proceeds)\\b|股价|市值|价值|成本");
    private static final Pattern YEAR = Pattern.compile("(?:19|20)[0-9]{2}年?");
    private static final Pattern COLUMNS = Pattern.compile("[|\\t]");
    // Match declarations, not ordinary amounts in prose or units such as thousands of shares.
    static final Pattern DECLARATION =
            Pattern.compile(
                    "\\(\\h*(?:(?:dollars?|amounts?)\\h+|\\$\\h*)?in\\h+(thousand|million|billion)s"
                            + "(?:\\h+of\\h+(?:u\\.s\\.\\h+)?dollars?)?\\h*(?=[),])"
                            + "|(?:单位\\h*:|(?:金额|收入|支出|余额|成本|利润)\\h*\\()\\h*(?:人民币)?(百万|十亿|千|万|亿)(美元|欧元|港元|元)");
    private static final Pattern MONEY_CONTEXT =
            Pattern.compile("[$¥€£]|美元|人民币|万元|亿元|千元|港元|欧元|dollars?|\\b(?:usd|cny|rmb|eur|gbp)\\b");
    private static final Pattern SPECIAL_ROW = Pattern.compile("per[- ]share|每股|每份|单价|每单位");
    static final String NUMBER = "(?:[0-9]{1,3}(?:,[0-9]{3}){1,6}|[0-9]{1,21})(?:\\.[0-9]{1,9})?";
    private static final String CURRENCY = "[$¥€£]|usd|cny|rmb|eur|gbp|人民币";
    private static final Pattern CELL =
            Pattern.compile("(?:" + CURRENCY + ")?\\h*[-+−(]?\\h*(" + NUMBER + ")\\h*\\)?");
    private static final Pattern MONEY =
            Pattern.compile(
                    "(?<![0-9])(?<![0-9][.,])("
                            + CURRENCY
                            + ")?\\h{0,6}[-+−(]?\\h{0,6}("
                            + NUMBER
                            + ")(?![0-9]|[.,][0-9])"
                            + "\\)?(?:\\*{1,2})?\\h{0,6}(?:\\(in\\h+)?(thousands?\\b|millions?\\b|billions?\\b|百万|十亿|千|万|亿)?"
                            + "\\h{0,6}(美元|欧元|港元|元|dollars?\\b|usd\\b|cny\\b|rmb\\b)?");
    private static final Pattern REFERENCE = Pattern.compile("\\[\\h*来源([1-9][0-9]?)\\h*]");

    enum Scale {
        THOUSAND("thousand", "千"),
        TEN_THOUSAND(null, "万"),
        MILLION("million", "百万"),
        HUNDRED_MILLION(null, "亿"),
        BILLION("billion", "十亿");

        final String english;
        final String chinese;

        Scale(String english, String chinese) {
            this.english = english;
            this.chinese = chinese;
        }

        static Scale of(String unit) {
            if (unit == null) {
                return null;
            }
            for (Scale scale : values()) {
                if (scale.chinese.equals(unit)
                        || unit.equals(scale.english)
                        || (scale.english != null && unit.equals(scale.english + "s"))) {
                    return scale;
                }
            }
            return null;
        }
    }

    private record Table(String label, Scale scale, Set<BigDecimal> amounts) {}

    private final List<Table> tables = new ArrayList<>();
    private final Set<Scale> scales = EnumSet.noneOf(Scale.class);
    private final Set<Integer> yearSources = new HashSet<>();
    private final List<KnowledgeModels.Evidence> evidence;
    private boolean pairedPercent;
    private boolean chineseUnit;

    KnowledgeTableChecks(List<KnowledgeModels.Evidence> evidence) {
        this.evidence = List.copyOf(evidence);
        for (int i = 0; i < evidence.size(); i++) {
            KnowledgeService.checkContextCancellation();
            String raw = evidence.get(i).text();
            if (raw.indexOf('|') < 0
                    && raw.indexOf('｜') < 0
                    && raw.indexOf('\t') < 0
                    && raw.indexOf('%') < 0
                    && raw.indexOf('％') < 0) {
                continue;
            }
            String text = KnowledgeService.canonical(raw);
            pairedPercent |=
                    text.contains("%") && (text.contains("respectively") || text.contains("分别"));
            if (!COLUMNS.matcher(text).find()) {
                continue;
            }
            inspect(i + 1, text);
        }
    }

    private void inspect(int ordinal, String text) {
        var units = EnumSet.noneOf(Scale.class);
        var header = DECLARATION.matcher(text);
        while (header.find()) {
            chineseUnit |= header.group(2) != null;
            units.add(Scale.of(header.group(1) == null ? header.group(2) : header.group(1)));
        }
        boolean money = units.size() == 1 && MONEY_CONTEXT.matcher(text).find();
        if (!units.isEmpty()) {
            scales.addAll(units);
        }
        Set<BigDecimal> amounts = new HashSet<>();
        for (String row : text.split("[\\r\\n]")) {
            if (!COLUMNS.matcher(row).find()) {
                continue;
            }
            String[] cells = COLUMNS.split(row);
            if (hasYearColumns(cells)) {
                yearSources.add(ordinal);
                continue;
            }
            if (!money || SPECIAL_ROW.matcher(row).find()) {
                continue;
            }
            for (String cell : cells) {
                var numeric = CELL.matcher(cell.strip());
                if (numeric.matches()) {
                    amounts.add(value(numeric.group(1)));
                }
            }
        }
        if (!amounts.isEmpty()) {
            tables.add(new Table("来源" + ordinal, units.iterator().next(), amounts));
        }
    }

    private static boolean hasYearColumns(String[] cells) {
        int dates = 0;
        for (String cell : cells) {
            String field = cell.strip();
            if (YEAR.matcher(field).matches()) {
                dates++;
            } else if (CELL.matcher(field).matches()) {
                return false;
            }
        }
        return dates >= 2;
    }

    // Only fixed instructions, enums and the server-assigned ordinal enter the system message.
    String guidance(String question) {
        return guidance(question, null, 0);
    }

    String guidance(String question, ObjectNode context, int budget) {
        String query = KnowledgeService.canonical(question);
        if (!yearSources.isEmpty()
                && TABLE_QUESTION.matcher(query).find()
                && PERIOD_QUESTION.matcher(query).find()) {
            String rule = "问题询问表格年份时，只列目标表列头上的年份并引用该表，不能从相邻叙述补充年份。";
            return yearSources.size() == 1
                    ? rule + "优先核对[来源" + yearSources.iterator().next() + "]中的年份列头。"
                    : rule;
        }
        if (pairedPercent && RATE_QUESTION.matcher(query).find()) {
            return "原文有 respectively 或“分别”时，先按原句顺序将每个数值与对应年份配成一对。即使提问顺序不同，也要保持每一对的对应关系。";
        }
        if (SPECIAL_ROW.matcher(query).find()) {
            return "";
        }
        String structure = KnowledgeTableLayout.guidance(query, evidence, context, budget);
        String scale = scaleGuidance(query);
        if (structure.isEmpty()) {
            return scale;
        }
        return scale.isEmpty() ? structure : structure + " " + scale;
    }

    private String scaleGuidance(String query) {
        if (tables.isEmpty()) {
            return "";
        }
        if (SHARE_COUNT.matcher(query).find() && !SHARE_PRICE.matcher(query).find()) {
            if (chineseUnit || scales.size() != 1) {
                return "股数须沿用股数列的单位、倍率、正负号和括号，不要套用股价或金额的单位。";
            }
            return "For share counts explicitly reported in "
                    + scales.iterator().next().english
                    + "s, repeat “"
                    + scales.iterator().next().english
                    + " shares” after each number. Preserve parentheses and signs from the share count column."
                    + " Do not use the currency or the price per share.";
        }
        if (!AMOUNT_QUESTION.matcher(query).find() && !QUARTER.matcher(query).find()) {
            return "";
        }
        if (chineseUnit || scales.size() != 1) {
            return "每笔表格金额都要写明所在表头或表注的原始单位，不能省略倍率。不要换算数字。";
        }
        String unit = scales.iterator().next().english;
        return "注意表头与表注！For monetary cells marked “in "
                + unit
                + "s”, repeat “"
                + unit
                + "” immediately after EACH number, even with a currency symbol. Keep the digits unchanged. Cite both value and unit if separate.";
    }

    static final String POSITION_MESSAGE =
            "回答中的数值或引用与表格位置未能对上，已隐藏本次回答。请展开原表核对行名、日期列和单位。问余额时请注明期初、期末或本期净变动。";

    static String positionMessage(ObjectNode context) {
        return context.path("tableFocus").has("otherDate")
                ? "两个日期的金额或引用没能和原表对上，这次回答已隐藏。请展开原表，核对同一行两端的日期、金额和单位。中间一列是调整额。"
                : POSITION_MESSAGE;
    }

    static final String POSITION_LIMITATION =
            "The selected table value or its source references could not be confirmed. No generated claims were published.";

    static boolean mismatchedCell(ObjectNode context, String answer) {
        var focus = context.get("tableFocus");
        if (focus == null) {
            return false;
        }
        String text = KnowledgeService.canonical(answer);
        var refs = REFERENCE.matcher(text);
        Set<String> sources = new HashSet<>();
        while (refs.find()) {
            sources.add("[来源" + refs.group(1) + "]");
        }
        if (focus.has("otherDate")) {
            return !sources.equals(Set.of(focus.path("rowSource").asText()))
                    || !KnowledgeDatedPair.supported(focus, refs.replaceAll(" "));
        }
        return !sources.contains(focus.path("rowSource").asText())
                || !sources.contains(focus.path("headerSource").asText())
                || !includesValue(refs.replaceAll(" "), focus.path("value").asText(), false);
    }

    static boolean mismatchedCell(ObjectNode context, List<KnowledgeModels.Claim> claims) {
        var focus = context.get("tableFocus");
        if (focus == null) {
            return false;
        }
        if (focus.has("otherDate")) {
            return !KnowledgeDatedPair.supported(focus, claims);
        }
        String expected = focus.path("value").asText();
        for (var claim : claims) {
            KnowledgeService.checkContextCancellation();
            if (!includesValue(KnowledgeService.canonical(claim.text()), expected, false)) {
                return true;
            }
            boolean header = false;
            boolean row = false;
            for (var citation : claim.citations()) {
                String label = "[" + citation.source() + "]";
                String quote = KnowledgeService.canonical(citation.quote());
                header |=
                        label.equals(focus.path("headerSource").asText())
                                && (label.equals(focus.path("rowSource").asText())
                                        || quote.contains(focus.path("date").asText()));
                row |=
                        label.equals(focus.path("rowSource").asText())
                                && includesValue(quote, expected, true);
            }
            if (!header || !row) {
                return true;
            }
        }
        return claims.isEmpty();
    }

    private static boolean includesValue(String text, String expected, boolean quotedRow) {
        var cell = MONEY.matcher(expected);
        if (!cell.matches()) {
            return false;
        }
        BigDecimal amount = value(cell.group(2));
        String prefix = expected.substring(0, cell.start(2));
        boolean negative = negative(prefix);
        boolean found = false;
        var amounts = MONEY.matcher(text);
        while (amounts.find()) {
            boolean priced =
                    amounts.group(1) != null
                            || amounts.group(3) != null
                            || amounts.group(4) != null;
            if (!quotedRow && !priced && cell.group(1) != null) {
                continue;
            }
            String before = text.substring(Math.max(0, amounts.start() - 1), amounts.start(2));
            boolean matches =
                    negative(before) == negative && amount.equals(value(amounts.group(2)));
            // Quoted rows may include the values under the other dates.
            if (matches) {
                found = true;
            } else if (priced && !quotedRow) {
                return false;
            }
        }
        return found;
    }

    private static boolean negative(String prefix) {
        return prefix.indexOf('-') >= 0 || prefix.indexOf('−') >= 0 || prefix.indexOf('(') >= 0;
    }

    boolean conflicts(String answer) {
        if (tables.isEmpty()) {
            return false;
        }
        String text = KnowledgeService.canonical(answer);
        var refs = REFERENCE.matcher(text);
        Set<String> labels = new HashSet<>();
        while (refs.find()) {
            if (Integer.parseInt(refs.group(1)) <= evidence.size()) {
                labels.add("来源" + refs.group(1));
            }
        }
        return conflicts(text, labels);
    }

    boolean conflicts(List<KnowledgeModels.Claim> claims) {
        if (tables.isEmpty()) {
            return false;
        }
        for (var claim : claims) {
            KnowledgeService.checkContextCancellation();
            Set<String> labels = new HashSet<>();
            for (var citation : claim.citations()) {
                labels.add(citation.source());
            }
            if (!labels.contains("database")
                    && conflicts(KnowledgeService.canonical(claim.text()), labels)) {
                return true;
            }
        }
        return false;
    }

    // With no usable marker, consider the supplied evidence. Never fetch another document.
    private boolean conflicts(String text, Set<String> labels) {
        var tokens = MONEY.matcher(text);
        while (tokens.find()) {
            if (tokens.group(1) == null && tokens.group(4) == null) {
                continue;
            }
            KnowledgeService.checkContextCancellation();
            BigDecimal value = value(tokens.group(2));
            if (value.signum() == 0) {
                continue;
            }
            Scale stated = Scale.of(tokens.group(3));
            boolean mismatch = false;
            for (var table : tables) {
                if (!labels.isEmpty() && !labels.contains(table.label())) {
                    continue;
                }
                if (!table.amounts().contains(value)) {
                    continue;
                }
                if (table.scale() == stated) {
                    mismatch = false;
                    break;
                }
                mismatch = true;
            }
            if (mismatch) {
                return true;
            }
        }
        return false;
    }

    private static BigDecimal value(String digits) {
        return new BigDecimal(digits.replace(",", "")).stripTrailingZeros();
    }
}
