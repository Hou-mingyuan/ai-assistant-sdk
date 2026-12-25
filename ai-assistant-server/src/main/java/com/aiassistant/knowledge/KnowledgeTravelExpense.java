package com.aiassistant.knowledge;

import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A single, explicit travel allowance in the current question is an answer constraint. A shared
 * destination, employee, or document number cannot satisfy it on its own. Ordinary search,
 * comparisons and unrecognized tasks keep their original ranking.
 */
enum KnowledgeTravelExpense {
    LODGING("住宿", "房费", "酒店费用"),
    MEAL_ALLOWANCE("餐补", "伙食补助", "伙食补贴", "膳食补助", "餐费补贴", "餐费补助", "餐贴"),
    MEAL_COST("餐费", "餐饮费"),
    TRANSIT_ALLOWANCE("交通补助", "交通补贴", "交通费补贴", "交通费补助"),
    LOCAL_TRANSIT("市内交通费", "市内交通费用"),
    TRANSIT("交通费"),
    ANY();

    private static final Pattern TRIP = Pattern.compile("出差|差旅|同行|试用期员工|正式员工");
    private static final Pattern OTHER_TASK =
            Pattern.compile(
                    "[《》“”「」<>\\r"
                            + "\\n"
                            + "]|https?://|[.][a-zA-Z]|不含|不是|非|排除|除外|比较|对比|区别|哪些|申请|翻译|发票|文件|合同|登记|办理");
    private static final Pattern END =
            Pattern.compile(
                    "费?(?:的?(?:报销)?(?:标准|上限|限额|额度|补贴标准))?"
                            + "(?:(?:是|为)?多少(?:钱|元)?|(?:能|可以)?报(?:销)?多少(?:钱|元)?"
                            + "|怎么报(?:销)?|如何报(?:销)?|怎么算|如何计算|是什么)?"
                            + "(?:[ ，,]+[a-zA-Z][a-zA-Z0-9_-]{0,39})?[？?。！!]*");
    private static final Map<String, KnowledgeTravelExpense> LABELS = new LinkedHashMap<>();
    private static final Pattern EXPENSE;

    static {
        for (var expense : values()) {
            for (var name : expense.names) LABELS.put(name, expense);
        }
        // Prefer the full phrase, e.g. 餐费补贴 over 餐费, and 市内交通费 over 交通费.
        var longestFirst =
                LABELS.keySet().stream()
                        .sorted((a, b) -> Integer.compare(b.length(), a.length()))
                        .toList();
        EXPENSE = Pattern.compile(String.join("|", longestFirst));
    }

    private final List<String> names;

    KnowledgeTravelExpense(String... names) {
        this.names = List.of(names);
    }

    static KnowledgeTravelExpense forQuestion(String question) {
        if (question == null || question.length() > 512 || OTHER_TASK.matcher(question).find()) {
            return ANY;
        }
        var match = EXPENSE.matcher(question);
        if (!match.find()
                || !END.matcher(question).region(match.end(), question.length()).matches()) {
            return ANY;
        }
        String before = question.substring(0, match.start()).strip();
        if (!before.isEmpty()
                && !TRIP.matcher(before).find()
                && !before.equals("请问")
                && !before.equals("那")) return ANY;
        return LABELS.get(match.group());
    }

    void includeAliases(Set<String> terms) {
        for (var name : names) terms.addAll(KnowledgeService.terms(name));
    }

    boolean matches(String text, String heading) {
        if (this == ANY) return true;
        var match = EXPENSE.matcher(text);
        boolean named = false;
        while (match.find()) {
            named = true;
            if (LABELS.get(match.group()) == this) return true;
        }
        // A generic section title must never turn an explicitly different expense into a hit.
        return !named && heading != null && types(heading).contains(this);
    }

    boolean incompatible(String text) {
        var named = types(text);
        return !named.isEmpty() && !named.contains(this);
    }

    boolean unambiguous(String text, String heading) {
        var named = types(text);
        if (named.isEmpty() && heading != null) named = types(heading);
        return named.size() == 1 && named.contains(this);
    }

    private static Set<KnowledgeTravelExpense> types(String text) {
        var types = EnumSet.noneOf(KnowledgeTravelExpense.class);
        var match = EXPENSE.matcher(text);
        while (match.find()) types.add(LABELS.get(match.group()));
        return types;
    }
}
