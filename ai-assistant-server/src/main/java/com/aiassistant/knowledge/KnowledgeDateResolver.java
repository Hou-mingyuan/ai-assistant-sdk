package com.aiassistant.knowledge;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/** Local, bounded date directives only; never extracts dates from source text or old questions. */
public final class KnowledgeDateResolver {
    private static final String CLARIFY = "请明确要查询制度适用的具体日期（YYYY-MM-DD）；年份、日期范围或矛盾的日期不能确定单一适用日。";
    private static final Pattern DIRECTIVE = Pattern.compile("截至|截止|适用日期[为是:：\\s]*|改为|改成|换成|按照|按");
    private static final List<String> RELATIVE_DAYS =
            List.of("今天", "昨天", "前天", "明天", "今日", "昨日", "明日");
    private static final Pattern DEFAULT_DAY_REPLY = Pattern.compile("(?:恢复|改回)默认日期[。.!！]?");
    private static final Pattern NUMERIC_DATE =
            Pattern.compile("[0-9０-９]{1,5}(?:[-/.年月][0-9０-９]{1,4})*(?:[年月日号-])?");
    private static final String COUNT = "[0-9０-９]+(?:[.．][0-9０-９]+)?";
    private static final Pattern QUANTITY =
            Pattern.compile(
                    COUNT
                            + "(?:\\s*[-—–~～至到]\\s*"
                            + COUNT
                            + ")?\\s*"
                            + "(?:[个多余]\\s*[人名位]|[人名位晚天间元万亿%％家张笔件个份]|公里)");
    private static final Pattern CHINESE_DATE =
            Pattern.compile("([0-9]{4})\\s*年\\s*([0-9]{1,2})\\s*月\\s*([0-9]{1,2})\\s*日");
    private static final String WEEKDAY = "(?:上|本|这|下)(?:周|星期)[一二三四五六日天]";
    // These endpoints identify an interval, never a date to select silently. A standalone
    // month/day inside a topic might still be a contract date or part of a document title.
    private static final String DAY_NUMBER = "(?:[0-9０-９]{1,2}|[一二三四五六七八九十]{1,3})";
    private static final String DAY_PART = DAY_NUMBER + "\\s*[日号]";
    private static final String CALENDAR_YEAR = "(?:[0-9０-９]{4}\\s*年|今年|去年|前年|明年)";
    private static final String MONTH_POSITION = "(?:初|底|末|上旬|中旬|下旬|第一天|最后一天)";
    // In "七月1–3日" only the last day has a unit. Require that unit to avoid
    // consuming a quantity in "7月1-3人出差".
    private static final String DAY_IN_MONTH =
            "(?:\\s*(?:"
                    + DAY_PART
                    + "|"
                    + DAY_NUMBER
                    + "(?=\\s*[-—–~～至到]\\s*"
                    + DAY_PART
                    + "))|"
                    + MONTH_POSITION
                    + ")?";
    private static final String MONTH_PART =
            "(?:" + CALENDAR_YEAR + "\\s*)?" + DAY_NUMBER + "\\s*月" + DAY_IN_MONTH;
    private static final String PERIOD =
            "(?:[上下]半年|(?:[上这下]个?|本)(?:季度|星期|周|月)" + DAY_IN_MONTH + ")";
    private static final Pattern CALENDAR_END =
            Pattern.compile(
                    "(?:"
                            + MONTH_PART
                            + "|"
                            + DAY_PART
                            + "|"
                            + PERIOD
                            + "|"
                            + CALENDAR_YEAR
                            + "|月?"
                            + MONTH_POSITION
                            + "|周末)");
    private static final Pattern PERIOD_BOUNDARY =
            Pattern.compile("(?=$|[的，,；;。？?！!\\s]|住宿|餐补|报销(?!单)|出差|差旅|适用|执行)");
    private static final Pattern RANGE_SUFFIX = Pattern.compile("(?:为止|止|结束|之间)");
    private static final String TIME_OF_DAY = "(?:[T\\s]+[0-2]?[0-9]:[0-5][0-9](?::[0-5][0-9])?)";
    private static final Pattern END_TIME = Pattern.compile(TIME_OF_DAY);
    private static final Pattern RANGE_START =
            Pattern.compile(
                    "(?<![A-Za-z0-9_])(?:(?:从|自|按照|按|截至|截止)\\s*)?(?:"
                            + String.join("|", RELATIVE_DAYS)
                            + "|[0-9０-９]{4}[-/.][0-9０-９]{1,2}[-/.][0-9０-９]{1,2}|"
                            + CHINESE_DATE.pattern()
                            + "|"
                            + MONTH_PART
                            + "|"
                            + CALENDAR_YEAR
                            + "|"
                            + WEEKDAY
                            + "|(?<period>"
                            + PERIOD
                            + ")"
                            + "|(?<window>(?:最近|过去|未来|(?<![附接靠邻临])近)\\s*"
                            + "(?:(?=[0-9０-９]{1,4}\\s*天\\s*[0-9０-９]{1,4}\\s*晚)"
                            + "|(?:[0-9０-９]{1,4}|[一二两三四五六七八九十百]{1,5})"
                            + "\\s*(?:天|周|个月)(?:以内|内)?))"
                            + ")");
    private static final Pattern WEEKDAY_END =
            Pattern.compile("(?:" + WEEKDAY + "|(?:周|星期)[一二三四五六日天])");
    private static final Pattern PRESENT_END =
            Pattern.compile("(?:现在|今)(?=$|[的，,；;。？?！!\\s]|住宿|餐补|报销|出差|差旅|适用|执行)");
    private static final Pattern COHORT = Pattern.compile("今年的?新制度");
    private static final Pattern CURRENT_YEAR = Pattern.compile("今年的?现行制度");
    private static final Pattern YEAR_POLICY =
            Pattern.compile("(?:今年|去年|前年|明年|[0-9]{4}年)(?=的?(?:新制度|制度|政策|规定|标准))");
    private static final Pattern LEADING_YEAR =
            Pattern.compile("^(?:(?:请问|请|根据|依据)\\s*)?(今年|去年|前年|明年|[0-9]{4}\\s*年)");
    private static final Pattern PREAMBLE =
            Pattern.compile("^(?:(?:请问|请|查询|查看)\\s*)?(?:(从|自)\\s*)?");
    private static final Pattern FILE_SUFFIX =
            Pattern.compile("(?i)\\.(?:md|pdf|docx?|xlsx?|txt|csv|html?|json)(?:$|[^A-Za-z])");
    private static final Pattern RANGE =
            Pattern.compile(
                    "^(?:"
                            + TIME_OF_DAY
                            + ")?(?:的)?\\s*(?:(?<span>(?:(?:开始|起)\\s*)?(?:一直\\s*)?(?:至|到|—|–|-|~|～|/))"
                            + "|以及|并且|而且|或者|还有|与|及|且|和|或|、|,|，)\\s*"
                            + "(?=[0-9０-９一二三四五六七八九十]|今|昨|前|明|去|现在|周|星期|上|本|这|下|月|中旬)");
    private static final Pattern SHORT_DAY =
            Pattern.compile("[0-9０-９]{1,2}(?=$|的|[\\s，,、；;：:。?？!！])");
    private final Clock clock;
    private final ZoneId zone;

    public KnowledgeDateResolver(Clock clock, ZoneId zone) {
        this.clock = Objects.requireNonNull(clock);
        this.zone = Objects.requireNonNull(zone);
    }

    public record Resolution(
            String query,
            String asOf,
            Integer effectiveYear,
            String basis,
            String zone,
            String anchoredAt,
            String clarification) {
        public boolean needsClarification() {
            return clarification != null && !clarification.isBlank();
        }

        public boolean sticky() {
            return !"DEFAULT".equals(basis);
        }

        public KnowledgeApplicability applicability() {
            if (needsClarification()) {
                throw new IllegalStateException("Unresolved knowledge date cannot select evidence");
            }
            return new KnowledgeApplicability(asOf, effectiveYear);
        }
    }

    private record Directive(int start, int end, String day, Integer year, boolean invalid) {}

    /** Resolves only this turn. Admission owns inherited questions and pending clarification. */
    public Resolution resolve(String currentTurn, String explicitAsOf, Resolution inherited) {
        return resolve(currentTurn, explicitAsOf, inherited, anchor());
    }

    /** Capture on admission before queueing; the client cannot supply this business clock. */
    public Instant anchor() {
        return clock.instant();
    }

    /** An entire follow-up turn can release a previously fixed policy date. */
    public static boolean isDefaultDayReply(String text) {
        return text != null && DEFAULT_DAY_REPLY.matcher(text.strip()).matches();
    }

    public Resolution resolve(
            String currentTurn, String explicitAsOf, Resolution inherited, Instant anchored) {
        Objects.requireNonNull(anchored);
        LocalDate today = LocalDate.ofInstant(anchored, zone);
        String question = currentTurn == null ? "" : currentTurn.strip();
        if (explicitAsOf != null) {
            new KnowledgeApplicability(explicitAsOf, null);
        }
        if (isDefaultDayReply(question)) {
            // A default day advances across turns; an explicit day stays fixed, even
            // when both happen to name the same calendar day on this request.
            return explicitAsOf == null
                    ? result("", today.toString(), null, "DEFAULT", anchored, null)
                    : result("", null, null, "CLARIFY", anchored, "请确认要恢复默认业务日期，还是使用指定的固定日期。");
        }
        List<Directive> directives = new ArrayList<>();
        var only = dateOnly(question, today);
        if (only != null) {
            directives.add(only);
        } else {
            var matcher = DIRECTIVE.matcher(question);
            while (matcher.find()) {
                int valueStart = skipSpace(question, matcher.end());
                var value = value(question, valueStart, today);
                if (value != null) {
                    directives.add(
                            new Directive(
                                    matcher.start(),
                                    value.end(),
                                    value.day(),
                                    value.year(),
                                    value.invalid()));
                }
            }
            collectLeadingDay(question, today, directives);
            collectEmbeddedRanges(question, directives);
            collectPhrase(question, COHORT, today, today.getYear(), directives);
            collectPhrase(question, CURRENT_YEAR, today, null, directives);
            collectUnresolvedYears(question, directives);
        }
        String query = clean(question, directives);
        if (directives.size() > 1
                || directives.stream().anyMatch(Directive::invalid)
                || (!directives.isEmpty()
                        && explicitAsOf != null
                        && !explicitAsOf.equals(directives.getFirst().day()))) {
            return result(query, null, null, "CLARIFY", anchored, CLARIFY);
        }
        if (!directives.isEmpty()) {
            var selected = directives.getFirst();
            return result(
                    query,
                    selected.day(),
                    selected.year(),
                    explicitAsOf != null ? "EXPLICIT" : selected.year() != null ? "COHORT" : "TEXT",
                    anchored,
                    null);
        }
        if (explicitAsOf != null) {
            return result(query, explicitAsOf, null, "EXPLICIT", anchored, null);
        }
        if (inherited != null && inherited.sticky() && !inherited.needsClarification()) {
            var selected = inherited.applicability();
            return result(
                    query, selected.asOf(), selected.effectiveYear(), "INHERITED", anchored, null);
        }
        return result(query, today.toString(), null, "DEFAULT", anchored, null);
    }

    private Resolution result(
            String query,
            String day,
            Integer year,
            String basis,
            Instant anchored,
            String clarification) {
        if (clarification == null) {
            new KnowledgeApplicability(day, year);
        }
        return new Resolution(
                query, day, year, basis, zone.getId(), anchored.toString(), clarification);
    }

    private static Directive value(String question, int start, LocalDate today) {
        String tail = question.substring(start);
        for (String phrase : List.of("今年的新制度", "今年新制度", "今年的现行制度", "今年现行制度", "现行制度")) {
            if (tail.startsWith(phrase) && !filename(question, start, start + phrase.length())) {
                return new Directive(
                        start,
                        start + phrase.length(),
                        today.toString(),
                        phrase.contains("新制度") ? today.getYear() : null,
                        false);
            }
        }
        for (String relative : RELATIVE_DAYS) {
            if (tail.startsWith(relative)
                    && boundedEnd(question, start + relative.length())
                    && relativeDayBoundary(question, start, relative)
                    && !filename(question, start, start + relative.length())) {
                try {
                    int days =
                            switch (relative) {
                                case "昨天", "昨日" -> -1;
                                case "前天" -> -2;
                                case "明天", "明日" -> 1;
                                default -> 0;
                            };
                    String day = today.plusDays(days).toString();
                    new KnowledgeApplicability(day, null);
                    return finish(question, start, start + relative.length(), day);
                } catch (DateTimeException | IllegalArgumentException invalid) {
                    return new Directive(start, start + relative.length(), null, null, true);
                }
            }
        }
        var chinese = CHINESE_DATE.matcher(tail);
        var numeric = NUMERIC_DATE.matcher(tail);
        if (chinese.lookingAt()) {
            int end = start + chinese.end();
            if (filename(question, start, end)) {
                return null;
            }
            try {
                String day =
                        LocalDate.of(
                                        Integer.parseInt(chinese.group(1)),
                                        Integer.parseInt(chinese.group(2)),
                                        Integer.parseInt(chinese.group(3)))
                                .toString();
                new KnowledgeApplicability(day, null);
                return finish(question, start, end, day);
            } catch (DateTimeException | IllegalArgumentException invalid) {
                return new Directive(start, end, null, null, true);
            }
        }
        if (numeric.lookingAt()) {
            String token = numeric.group();
            int end = start + numeric.end();
            if (!numericDateCandidate(tail, token) || filename(question, start, end)) {
                return null;
            }
            try {
                new KnowledgeApplicability(token, null);
                return finish(question, start, end, token);
            } catch (IllegalArgumentException invalid) {
                return new Directive(start, end, null, null, true);
            }
        }
        for (String year : List.of("今年", "去年", "前年", "明年")) {
            if (tail.startsWith(year)) {
                return new Directive(start, start + year.length(), null, null, true);
            }
        }
        return null;
    }

    // A comma can introduce a second date or a business condition such as “2人同行”.
    // Use the same token rules at both ends, including the ambiguous bare four-digit year.
    private static boolean numericDateCandidate(String tail, String token) {
        return !QUANTITY.matcher(tail).lookingAt()
                && (token.length() == 4 || !token.chars().allMatch(Character::isDigit));
    }

    private static Directive finish(String question, int start, int end, String day) {
        int last = joinedDateEnd(question, end);
        if (last > end && filename(question, start, last)) {
            return null;
        }
        boolean invalid = last > end || !boundedEnd(question, end);
        if (last < question.length() && question.charAt(last) == '的') {
            last++;
        }
        return new Directive(start, last, invalid ? null : day, null, invalid);
    }

    private static int joinedDateEnd(String question, int end) {
        int tokenEnd;
        while ((tokenEnd = rangeEnd(question, end)) > end) {
            end = tokenEnd;
        }
        return end;
    }

    private static int rangeEnd(String question, int end) {
        var range = RANGE.matcher(question).region(end, question.length());
        if (!range.lookingAt()) {
            return end;
        }
        int next = range.end();
        boolean span = range.group("span") != null;
        int tokenEnd = temporalEnd(question, next, span);
        if (tokenEnd <= next || (!span && filename(question, next, tokenEnd))) return end;
        var time = END_TIME.matcher(question).region(tokenEnd, question.length());
        if (span && time.lookingAt()) tokenEnd = time.end();
        var suffix = RANGE_SUFFIX.matcher(question).region(tokenEnd, question.length());
        return span && suffix.lookingAt() ? suffix.end() : tokenEnd;
    }

    private static int temporalEnd(String question, int start, boolean span) {
        String tail = question.substring(start);
        if (span) {
            var present = PRESENT_END.matcher(tail);
            if (present.lookingAt()) return start + present.end();
            var weekday = WEEKDAY_END.matcher(tail);
            if (weekday.lookingAt()) return start + weekday.end();
        }
        var calendar = CALENDAR_END.matcher(tail);
        if (calendar.lookingAt()
                && (span
                        || PERIOD_BOUNDARY
                                .matcher(tail)
                                .region(calendar.end(), tail.length())
                                .lookingAt())) return start + calendar.end();
        var chinese = CHINESE_DATE.matcher(tail);
        if (chinese.lookingAt()) {
            return start + chinese.end();
        }
        var numeric = NUMERIC_DATE.matcher(tail);
        if (numeric.lookingAt() && numericDateCandidate(tail, numeric.group())) {
            return start + numeric.end();
        }
        // A date range may abbreviate its end (2025-07-01至03), unlike a comma clause.
        var shortDay = SHORT_DAY.matcher(tail);
        if (span && shortDay.lookingAt() && !QUANTITY.matcher(tail).lookingAt()) {
            return start + shortDay.end();
        }
        for (String relative : RELATIVE_DAYS) {
            if (tail.startsWith(relative) && relativeDayBoundary(question, start, relative)) {
                return start + relative.length();
            }
        }
        for (String relative : List.of("今年", "去年", "前年", "明年")) {
            if (tail.startsWith(relative)) {
                return start + relative.length();
            }
        }
        return start;
    }

    private static boolean relativeDayBoundary(String question, int start, String relative) {
        // 今日 and 明日 also prefix names. Keep such names intact in search text.
        int end = start + relative.length();
        if (!relative.endsWith("日") || end == question.length()) return true;
        char next = question.charAt(end);
        return Character.isWhitespace(next)
                || "的，,、；;：:。?？!！".indexOf(next) >= 0
                || RANGE.matcher(question).region(end, question.length()).lookingAt();
    }

    private static int skipSpace(String text, int start) {
        while (start < text.length()
                && (Character.isWhitespace(text.charAt(start))
                        || text.charAt(start) == '：'
                        || text.charAt(start) == ':')) {
            start++;
        }
        return start;
    }

    private static boolean boundedEnd(String text, int end) {
        return end == text.length()
                || !String.valueOf(text.charAt(end)).matches("[A-Za-z0-9_./\\\\-]")
                || rangeEnd(text, end) > end;
    }

    private static boolean filename(String question, int start, int end) {
        if (question.lastIndexOf('《', start) > question.lastIndexOf('》', start)
                && question.indexOf('》', end) >= 0) return true;
        String token = question.substring(start).split("[\\s，,；;：:。?？!！]", 2)[0];
        return FILE_SUFFIX.matcher(question.substring(end)).lookingAt()
                || FILE_SUFFIX.matcher(token).find()
                || question.substring(end).startsWith("版")
                || (start > 0
                        && "《\"“".indexOf(question.charAt(start - 1)) >= 0
                        && end < question.length()
                        && "》\"”".indexOf(question.charAt(end)) >= 0);
    }

    private static boolean covered(List<Directive> directives, int start, int end) {
        return directives.stream().anyMatch(value -> value.start() <= start && value.end() >= end);
    }

    // A single embedded date may be a business fact. Only joined dates or a
    // bounded relative window block inheritance here. Preserve quantities and titles.
    private static void collectEmbeddedRanges(String question, List<Directive> directives) {
        var matcher = RANGE_START.matcher(question);
        int from = 0;
        while (matcher.find(from)) {
            int start = matcher.start();
            int end = joinedDateEnd(question, matcher.end());
            from = end;
            if (start >= 2 && question.startsWith("每年", start - 2)) continue;
            boolean period =
                    matcher.group("period") != null
                            && PERIOD_BOUNDARY
                                    .matcher(question)
                                    .region(end, question.length())
                                    .lookingAt();
            if ((end == matcher.end() && matcher.group("window") == null && !period)
                    || filename(question, start, end)) {
                continue;
            }
            if (end < question.length() && question.charAt(end) == '的') {
                end++;
            }
            if (start > 0 && question.substring(0, start).matches("(?:请问|请|查询|查看)\\s*")) start = 0;
            // A partial numeric directive may have consumed just the first day and separator.
            if (covered(directives, start, end)) {
                continue;
            }
            if (start > 0
                    && end < question.length()
                    && "，,；;".indexOf(question.charAt(start - 1)) >= 0
                    && "，,；;".indexOf(question.charAt(end)) >= 0) {
                start--;
            }
            directives.add(new Directive(start, end, null, null, true));
        }
    }

    private static void collectLeadingDay(
            String question, LocalDate today, List<Directive> directives) {
        var preamble = PREAMBLE.matcher(question);
        if (!preamble.find()) {
            return;
        }
        int start = preamble.end();
        var selected = value(question, start, today);
        if (selected == null
                || (preamble.group(1) != null && !selected.invalid())
                || covered(directives, start, selected.end())) {
            return;
        }
        String token = question.substring(start, selected.end());
        boolean completeOrPartialDay = token.matches("[0-9０-９].*[-/.月日].*");
        // A recognized relative range has no single day. Keep it so resolution must clarify.
        if (selected.day() != null
                || completeOrPartialDay
                || RELATIVE_DAYS.stream().anyMatch(token::startsWith)) {
            directives.add(
                    new Directive(
                            0,
                            selected.end(),
                            selected.day(),
                            selected.year(),
                            selected.invalid()));
        }
    }

    private static void collectPhrase(
            String question,
            Pattern pattern,
            LocalDate today,
            Integer year,
            List<Directive> directives) {
        var matcher = pattern.matcher(question);
        while (matcher.find()) {
            if (!covered(directives, matcher.start(), matcher.end())
                    && !filename(question, matcher.start(), matcher.end())) {
                directives.add(
                        new Directive(
                                matcher.start(), matcher.end(), today.toString(), year, false));
            }
        }
    }

    private static void collectUnresolvedYears(String question, List<Directive> directives) {
        var matcher = YEAR_POLICY.matcher(question);
        while (matcher.find()) {
            if (!covered(directives, matcher.start(), matcher.end())) {
                int end = matcher.end();
                var file =
                        Pattern.compile("的?(?:新制度|制度|政策|规定|标准)").matcher(question.substring(end));
                if (file.lookingAt() && filename(question, matcher.start(), end + file.end())) {
                    continue;
                }
                directives.add(new Directive(matcher.start(), matcher.end(), null, null, true));
            }
        }
        var leading = LEADING_YEAR.matcher(question);
        if (leading.find() && !covered(directives, leading.start(1), leading.end(1))) {
            int end = leading.end(1);
            if (!filename(question, leading.start(1), end)) {
                directives.add(new Directive(leading.start(), end, null, null, true));
            }
        }
    }

    private static Directive dateOnly(String question, LocalDate today) {
        String candidate =
                question.strip()
                        .replaceFirst("^那(?:么)?[，,\\s]*", "")
                        .replaceFirst("[呢?？。!！]+$", "")
                        .strip();
        if (candidate.isEmpty() || candidate.length() > 64) {
            return null;
        }
        if (candidate.matches("[0-9０-９]+") && candidate.length() != 4) {
            return null;
        }
        var found = value(candidate, 0, today);
        if (found != null && found.end() == candidate.length()) {
            return new Directive(0, question.length(), found.day(), found.year(), found.invalid());
        }
        if (found != null
                && found.invalid()
                && candidate.substring(found.end()).matches("[A-Za-z0-9_:+.\\-]+")) {
            return new Directive(0, question.length(), null, null, true);
        }
        return null;
    }

    private static String clean(String question, List<Directive> directives) {
        if (directives.isEmpty()) {
            return question.strip();
        }
        var ordered =
                directives.stream().sorted(Comparator.comparingInt(Directive::start)).toList();
        var result = new StringBuilder();
        int from = 0;
        for (var directive : ordered) {
            if (directive.start() >= from) {
                result.append(question, from, directive.start());
            }
            from = Math.max(from, directive.end());
        }
        result.append(question, from, question.length());
        return result.toString()
                .replaceFirst("^[\\s，,；;：:。?？!！]+", "")
                .replaceFirst("[\\s，,；;：:。]+$", "")
                .strip();
    }
}
