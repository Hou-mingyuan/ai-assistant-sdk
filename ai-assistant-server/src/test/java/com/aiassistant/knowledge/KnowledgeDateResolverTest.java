package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class KnowledgeDateResolverTest {
    private static final Instant YEAR_BOUNDARY = Instant.parse("2025-12-31T16:30:00Z");
    private static final ZoneId HONG_KONG = ZoneId.of("Asia/Hong_Kong");

    @Test
    void sameInstantUsesTheHostBusinessZoneInsteadOfClockOrMachineZone() {
        var clock = Clock.fixed(YEAR_BOUNDARY, ZoneId.of("America/Los_Angeles"));
        var hongKong = new KnowledgeDateResolver(clock, HONG_KONG).resolve("截至今天，住宿标准", null, null);
        var utc = new KnowledgeDateResolver(clock, ZoneOffset.UTC).resolve("截至今天，住宿标准", null, null);
        assertEquals("2026-01-01", hongKong.asOf());
        assertEquals("2025-12-31", utc.asOf());
        assertEquals("Asia/Hong_Kong", hongKong.zone());
        assertEquals(YEAR_BOUNDARY.toString(), hongKong.anchoredAt());
    }

    @ParameterizedTest
    @MethodSource("recognizedDays")
    void resolvesOnlyBoundedDateDirectivesAndRemovesTheirOwnClause(
            String question, String day, String query) {
        var selected = resolver().resolve(question, null, null);
        assertFalse(selected.needsClarification());
        assertEquals(day, selected.asOf());
        assertEquals(query, selected.query());
        assertEquals("TEXT", selected.basis());
        assertTrue(selected.sticky());
        assertNull(selected.effectiveYear());
    }

    private static Stream<Arguments> recognizedDays() {
        return Stream.of(
                Arguments.of("截至2025-07-01，住宿标准", "2025-07-01", "住宿标准"),
                Arguments.of("截止2025年7月1日：住宿标准", "2025-07-01", "住宿标准"),
                Arguments.of("按2025-07-01的住宿标准", "2025-07-01", "住宿标准"),
                Arguments.of("适用日期为2025-07-01；住宿标准", "2025-07-01", "住宿标准"),
                Arguments.of("改为昨天", "2025-12-31", ""),
                Arguments.of("改成前天，住宿标准", "2025-12-30", "住宿标准"),
                Arguments.of("换成明天：住宿标准", "2026-01-02", "住宿标准"),
                Arguments.of("那昨天呢？", "2025-12-31", ""),
                Arguments.of("那昨日呢？", "2025-12-31", ""),
                Arguments.of("截至昨日，住宿标准", "2025-12-31", "住宿标准"),
                Arguments.of("按今日的住宿标准", "2026-01-01", "住宿标准"),
                Arguments.of("明日，住宿标准", "2026-01-02", "住宿标准"),
                Arguments.of("那么今天呢", "2026-01-01", ""),
                Arguments.of("2025年 7月 1日", "2025-07-01", ""),
                Arguments.of("2025-07-01", "2025-07-01", ""),
                Arguments.of("今天住宿报销标准", "2026-01-01", "住宿报销标准"),
                Arguments.of("昨天住宿标准", "2025-12-31", "住宿标准"),
                Arguments.of("2025年7月1日住宿标准", "2025-07-01", "住宿标准"),
                Arguments.of("2025-07-01住宿标准", "2025-07-01", "住宿标准"),
                Arguments.of("请问昨天住宿标准", "2025-12-31", "住宿标准"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "截至2025-02-30，住宿标准",
                "截至2025-2-01，住宿标准",
                "截至2025年2月30日，住宿标准",
                "适用日期为7月1日，住宿标准",
                "截至2025年2月，住宿标准",
                "截至2025，住宿标准",
                "去年",
                "那去年呢",
                "2024年",
                "去年住宿标准",
                "按去年新制度，住宿标准",
                "2024年制度，住宿标准",
                "截至2025-01-01至2025-07-01，住宿标准",
                "截至昨天和今天，住宿标准",
                "截至昨日到今日，住宿标准",
                "2025-01-01至2025-07-01",
                "截至2025-01-01，改为2025-01-01，住宿标准",
                "2025-01-01T00:00:00Z",
                "截至２０２５-０７-０１，住宿标准",
                "截至0000-01-01，住宿标准"
            })
    void ambiguousInvalidOrMultipleTextDatesClarifyInsteadOfFallingBackToToday(String question) {
        var selected = resolver().resolve(question, null, null);
        assertTrue(selected.needsClarification(), question);
        assertNull(selected.asOf());
        assertNull(selected.effectiveYear());
        assertThrows(IllegalStateException.class, selected::applicability);
    }

    @Test
    void explicitResetClearsInheritedCohortAndDoesNotOverrideAStructuredDate() {
        var resolver = resolver();
        var inherited = resolver.resolve("按今年的新制度，住宿标准", null, null);
        for (String reset : new String[] {"恢复默认日期", " 改回默认日期。 "}) {
            var fresh = resolver.resolve(reset, null, inherited);
            assertEquals("DEFAULT", fresh.basis());
            assertEquals("2026-01-01", fresh.asOf());
            assertEquals("", fresh.query());
            assertNull(fresh.effectiveYear());
            assertFalse(fresh.sticky());
            assertTrue(resolver.resolve(reset, "2025-06-30", inherited).needsClarification());
            assertTrue(resolver.resolve(reset, fresh.asOf(), inherited).needsClarification());
        }
        var topic = "解释“恢复默认日期”的操作";
        assertEquals(topic, resolver.resolve(topic, null, null).query());
    }

    @Test
    void rejectedDateRangeIsRemovedWithoutDroppingTheActualBusinessQuestion() {
        var selected = resolver().resolve("截至2025-01-01至2025-07-01，住宿标准", null, null);
        assertTrue(selected.needsClarification());
        assertEquals("住宿标准", selected.query());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "昨天到今天的住宿标准",
                "请问昨日到今日的住宿标准",
                "前天至2025-12-31，住宿标准",
                "昨天/今天的住宿标准",
                "昨天-今天的住宿标准",
                "从昨天到今天的住宿标准",
                "请问从昨天到今天的住宿标准",
                "昨天至2的住宿标准",
                "2025-07-01至03，住宿标准",
                "2025-07-01-昨天的住宿标准",
                "从2025-07-01/2025-07-02的住宿标准",
                "截至2025-07-01-2025年7月2日的住宿标准",
                "截至2025-07-01，7月2日的住宿标准",
                "昨天与今天，住宿标准",
                "今天和明天的住宿标准"
            })
    void aLeadingRangeCannotSilentlyReuseAnOldPolicyDay(String question) {
        var resolver = resolver();
        var inherited = resolver.resolve("住宿标准", "2024-05-01", null);
        var selected = resolver.resolve(question, null, inherited);
        assertEquals("CLARIFY", selected.basis());
        assertTrue(selected.needsClarification());
        assertNull(selected.asOf());
        assertEquals("住宿标准", selected.query());
        assertThrows(IllegalStateException.class, selected::applicability);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "2人同行的住宿标准",
                "2名员工，3晚",
                "２人同行的住宿标准",
                "3晚的住宿报销标准",
                "1000人参会的住宿标准",
                "1000个人参会的住宿标准",
                "1000多人参会的住宿标准",
                "1000余人参会的住宿标准",
                "１０００ 个 人参会的住宿标准",
                "1500元的报销限额",
                "600.50元的住宿发票",
                "2-3人出差如何报销",
                "2天3晚的住宿标准",
                "2025-07-01.md中的住宿标准",
                "2至3人出差如何报销"
            })
    void aNumberInTheNextClauseRemainsPartOfTheBusinessQuestion(String query) {
        var selected = resolver().resolve("截至2025-07-01，" + query, null, null);
        assertEquals(query, selected.query());
        assertFalse(selected.needsClarification());
        assertEquals("2025-07-01", selected.asOf());
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026", "2026年", "2026-01-01"})
    void realSecondDatesStillClarifyWithoutConsumingASeparatedHeadcount(String secondDate) {
        var resolver = resolver();
        var inherited = resolver.resolve("住宿标准", "2024-05-01", null);
        var selected =
                resolver.resolve("截至2025-07-01，" + secondDate + "，1000余人参会的住宿标准", null, inherited);
        assertTrue(selected.needsClarification());
        assertNull(selected.asOf());
        assertEquals("1000余人参会的住宿标准", selected.query());
        assertThrows(IllegalStateException.class, selected::applicability);
    }

    @Test
    void clarificationOfTwoDatesKeepsTheFollowingHeadcount() {
        var selected = resolver().resolve("昨天至今天，2人同行的住宿标准", null, null);
        assertTrue(selected.needsClarification());
        assertEquals("2人同行的住宿标准", selected.query());
    }

    @ParameterizedTest
    @MethodSource("embeddedRanges")
    void aRangeWithinTheTopicAlsoBlocksDateInheritance(String question, String query) {
        var resolver = resolver();
        var inherited = resolver.resolve("住宿标准", "2024-05-01", null);
        var selected = resolver.resolve(question, null, inherited);
        assertTrue(selected.needsClarification());
        assertNull(selected.asOf());
        assertEquals(query, selected.query());
    }

    private static Stream<Arguments> embeddedRanges() {
        return Stream.of(
                Arguments.of("上海7月1日到7月3日的住宿标准", "上海住宿标准"),
                Arguments.of("7月1日到7月3日的住宿标准", "住宿标准"),
                Arguments.of("从7月1日到3日，2人同行的住宿标准", "2人同行的住宿标准"),
                Arguments.of("上海7月1号至3号的住宿标准", "上海住宿标准"),
                Arguments.of("昨天至今，2人住宿标准", "2人住宿标准"),
                Arguments.of("上海昨天到现在的住宿标准", "上海住宿标准"),
                Arguments.of("从2025年7月1日至今的住宿标准", "住宿标准"),
                Arguments.of("截至2025-07-01至今，3名员工", "3名员工"),
                Arguments.of("上周一到本周三的住宿标准", "住宿标准"),
                Arguments.of("上海本周一到周五的住宿标准", "上海住宿标准"),
                Arguments.of("最近三天的住宿标准", "住宿标准"),
                Arguments.of("按过去7天的标准", "标准"),
                Arguments.of("上海最近两周，2名员工的餐补", "上海，2名员工的餐补"),
                Arguments.of("住宿标准，近30天，3人同行", "住宿标准，3人同行"),
                Arguments.of("上海过去7天内的住宿标准", "上海住宿标准"),
                Arguments.of("最近3天2晚住宿标准", "3天2晚住宿标准"),
                Arguments.of("昨天至今住宿标准", "住宿标准"),
                Arguments.of("截至上周一至本周三的住宿标准", "住宿标准"),
                Arguments.of("按近两周以内的标准", "标准"),
                Arguments.of("上海昨天到今天的住宿标准", "上海住宿标准"),
                Arguments.of("住宿标准，昨天到今天", "住宿标准"),
                Arguments.of("住宿标准，昨天到今天，2名员工，3晚", "住宿标准，2名员工，3晚"),
                Arguments.of("上海从昨天到今天的住宿标准", "上海住宿标准"),
                Arguments.of("上海昨日到今日的住宿标准", "上海住宿标准"),
                Arguments.of("上海昨天到2025-07-01的住宿标准", "上海住宿标准"),
                Arguments.of("上海2025-07-01到今天的住宿标准", "上海住宿标准"),
                Arguments.of("上海2025年7月1日至2025年7月2日的住宿标准", "上海住宿标准"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "2025-07-01至今.txt",
                "上海2到3人的住宿标准",
                "接近3天的报销额度",
                "附近3天住宿",
                "出差2天3晚怎么报销",
                "《最近三天》的报销标准",
                "7月1日到3日.pdf 的住宿标准",
                "查询最近三天.md",
                "每周一至周五的考勤规定",
                "上海7月1日签署的协议"
            })
    void preserveNonRangeBusinessConditionsAndTitles(String question) {
        var resolver = resolver();
        var old = resolver.resolve("前一轮", "2024-05-01", null);
        var selected = resolver.resolve(question, null, old);
        assertEquals("INHERITED", selected.basis());
        assertEquals(question, selected.query());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"今日头条的报销制度", "按明日方舟项目查看住宿标准", "昨日重现.pdf 的住宿标准", "按昨日.md的住宿标准", "《昨日》的报销制度"})
    void formalDayInsideANameOrFilenameKeepsTheOriginalQuery(String question) {
        var selected = resolver().resolve(question, null, null);
        assertEquals("DEFAULT", selected.basis());
        assertEquals(question, selected.query());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "2025-7-01", "2025-02-29", "0000-01-01", "2025-01-01 "})
    void invalidStructuredDatesRetainTheStrictBadRequestContract(String day) {
        assertThrows(IllegalArgumentException.class, () -> resolver().resolve("住宿标准", day, null));
    }

    @Test
    void agreeingStructuredAndTextDaysAreAcceptedButDifferentDaysClarify() {
        var equal = resolver().resolve("截至2025-07-01，住宿标准", "2025-07-01", null);
        assertFalse(equal.needsClarification());
        assertEquals("EXPLICIT", equal.basis());
        var conflict = resolver().resolve("截至2025-07-01，住宿标准", "2025-07-02", null);
        assertTrue(conflict.needsClarification());
        assertEquals("住宿标准", conflict.query());
    }

    @ParameterizedTest
    @ValueSource(strings = {"按今年的新制度，住宿标准", "今年新制度住宿标准", "那今年的新制度呢"})
    void thisYearsNewPolicyRequiresAnActiveDeclaredPolicyThatStartedThisBusinessYear(
            String question) {
        var selected = resolver().resolve(question, null, null);
        assertFalse(selected.needsClarification());
        assertEquals("2026-01-01", selected.asOf());
        assertEquals(2026, selected.effectiveYear());
        assertEquals("COHORT", selected.basis());
        assertFalse(
                selected.applicability().applies(new KnowledgePolicy("old", "2025-01-01", null)));
        assertFalse(
                selected.applicability()
                        .applies(new KnowledgePolicy("future", "2026-01-02", null)));
        assertFalse(selected.applicability().applies(null));
        assertTrue(
                selected.applicability().applies(new KnowledgePolicy("new", "2026-01-01", null)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"今年现行制度，住宿标准", "按现行制度，住宿标准"})
    void currentPolicyMeansBusinessTodayWithoutInventingAnEffectiveStartYear(String question) {
        var selected = resolver().resolve(question, null, null);
        assertFalse(selected.needsClarification());
        assertEquals("2026-01-01", selected.asOf());
        assertNull(selected.effectiveYear());
        assertTrue(
                selected.applicability().applies(new KnowledgePolicy("old", "2025-01-01", null)));
    }

    @Test
    void aNewExplicitOrTextDayOverridesInheritedDayAndDropsItsOldCohort() {
        var previous = resolver().resolve("按今年新制度，住宿标准", null, null);
        var explicit = resolver().resolve("那餐补呢", "2025-07-01", previous);
        assertEquals("2025-07-01", explicit.asOf());
        assertNull(explicit.effectiveYear());
        var text = resolver().resolve("改成2025-08-01，餐补标准", null, previous);
        assertEquals("2025-08-01", text.asOf());
        assertNull(text.effectiveYear());
        assertEquals("餐补标准", text.query());
    }

    @Test
    void datelessContinuationInheritsOnlyAStickyConcreteSelectionAndNeverItsOldQuery() {
        var selected = resolver().resolve("截至昨天，住宿标准", null, null);
        var inherited = resolver().resolve("那餐补呢", null, selected);
        assertEquals("2025-12-31", inherited.asOf());
        assertEquals("那餐补呢", inherited.query());
        assertEquals("INHERITED", inherited.basis());
        var cohort = resolver().resolve("按今年新制度，住宿标准", null, null);
        assertEquals(
                cohort.effectiveYear(), resolver().resolve("那餐补呢", null, cohort).effectiveYear());
    }

    @Test
    void defaultTodayDoesNotBecomeStickyWhenTheNextTurnCrossesMidnight() {
        var clock = new MutableClock(Instant.parse("2025-12-31T15:59:59Z"));
        var resolver = new KnowledgeDateResolver(clock, HONG_KONG);
        var first = resolver.resolve("住宿标准", null, null);
        assertEquals("2025-12-31", first.asOf());
        assertFalse(first.sticky());
        clock.now = clock.now.plusSeconds(2);
        var second = resolver.resolve("那餐补呢", null, first);
        assertEquals("2026-01-01", second.asOf());
        assertEquals("DEFAULT", second.basis());
        assertEquals("2025-12-31", first.applicability().asOf());
    }

    @Test
    void unresolvedInheritedDatesCannotSelectSourcesForAnotherTurn() {
        var invalid = resolver().resolve("去年", null, null);
        var next = resolver().resolve("住宿标准", null, invalid);
        assertFalse(next.needsClarification());
        assertEquals("DEFAULT", next.basis());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "请查文件2025-07-01.md中的住宿标准？",
                "按2025-07-01.md中的住宿标准",
                "2025-07-01.md",
                "按2024年制度.md中的住宿标准",
                "订单日期2025-07-01，住宿标准是什么？",
                "合同在2024年签订，住宿标准",
                "2025年7月1日住宿标准.md",
                "2025-07-01版住宿制度",
                "按2025-07-01版住宿制度",
                "昨天版住宿制度",
                "昨天住宿标准.md",
                "按600元标准报销",
                "按1234元标准报销",
                "按1000人参会标准报销",
                "按2.5天标准报销",
                "从昨天开始出差，住宿标准",
                "上海昨天到今天.md的住宿标准",
                "昨天到今天版的住宿标准",
                "上海昨天到今天的住宿标准.md",
                "上海《昨天到今天》的住宿标准",
                "《昨日到今日》的住宿标准",
                "上海昨日与今日头条的住宿标准",
                "上海今天和明日方舟的住宿标准",
                "上海今天，2人同行的住宿标准",
                "500",
                "发票编号20250701，住宿标准"
            })
    void filenamesUnrelatedBusinessDatesAndAmountsAreNeverReinterpretedAsApplicability(
            String question) {
        var selected = resolver().resolve(question, null, null);
        assertEquals("DEFAULT", selected.basis(), question);
        assertFalse(selected.needsClarification(), question);
        assertEquals(question, selected.query());
        assertEquals("2026-01-01", selected.asOf());
    }

    @Test
    void relativeDayUsesLocalCalendarArithmeticAcrossDaylightSavingRatherThanTwentyFourHours() {
        var clock = Clock.fixed(Instant.parse("2025-03-10T04:30:00Z"), ZoneOffset.UTC);
        var selected =
                new KnowledgeDateResolver(clock, ZoneId.of("America/New_York"))
                        .resolve("截至昨天，住宿标准", null, null);
        assertEquals("2025-03-09", selected.asOf());
    }

    @Test
    void capturesExactlyOneInstantEvenWhenItAlsoResolvesInheritedState() {
        var clock = new MutableClock(YEAR_BOUNDARY);
        var resolver = new KnowledgeDateResolver(clock, HONG_KONG);
        var first = resolver.resolve("截至昨天，住宿标准", null, null);
        assertEquals(1, clock.calls);
        clock.now = clock.now.plusSeconds(10);
        var second = resolver.resolve("那餐补呢", null, first);
        assertEquals(2, clock.calls);
        assertEquals(first.asOf(), second.asOf());
        assertEquals(clock.now.toString(), second.anchoredAt());
    }

    @ParameterizedTest
    @ValueSource(strings = {" 昨天住宿标准 ", "\t昨天住宿标准\n", " 请问昨天住宿标准 ", " 截至昨天，住宿标准 "})
    void leadingWhitespaceCannotTurnAnExplicitYesterdayIntoDefaultToday(String question) {
        var selected = resolver().resolve(question, null, null);
        assertFalse(selected.needsClarification());
        assertEquals("2025-12-31", selected.asOf());
        assertEquals("TEXT", selected.basis());
        assertEquals("住宿标准", selected.query());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"与", " 与 ", "及", "以及", "并且", "而且", "还有", "且", "和", "或", "、", "，", "到", "至"})
    void joinedDatesClarifyInsteadOfSelectingOnlyTheFirstDay(String connector) {
        var selected =
                resolver().resolve("截至2025-06-30" + connector + "2025-07-01，住宿标准", null, null);
        assertTrue(selected.needsClarification());
        assertNull(selected.asOf());
        assertEquals("住宿标准", selected.query());
        assertThrows(IllegalStateException.class, selected::applicability);
    }

    @Test
    void aRepeatedDayJoinedByAndAlsoRequiresClarification() {
        var selected = resolver().resolve("截至2025-06-30与2025-06-30，住宿标准", null, null);
        assertTrue(selected.needsClarification());
        assertEquals("住宿标准", selected.query());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                " 2025年6月30日住宿标准.md ",
                "\t2025-06-30与2025-07-01住宿标准.md\n",
                " 2025年6月30日与2025年7月1日住宿标准.md ",
                " 按2025-06-30住宿标准.md中的住宿标准 ",
                " 2025-06-30版住宿制度 "
            })
    void trimmingWhitespaceAndRecognizingConjunctionsDoNotReinterpretDocumentNames(
            String question) {
        var selected = resolver().resolve(question, null, null);
        assertFalse(selected.needsClarification());
        assertEquals("DEFAULT", selected.basis());
        assertEquals("2026-01-01", selected.asOf());
        assertEquals(question.strip(), selected.query());
    }

    private static KnowledgeDateResolver resolver() {
        return new KnowledgeDateResolver(Clock.fixed(YEAR_BOUNDARY, ZoneOffset.UTC), HONG_KONG);
    }

    private static final class MutableClock extends Clock {
        private Instant now;
        private int calls;

        private MutableClock(Instant now) {
            this.now = now;
        }

        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        public Clock withZone(ZoneId selected) {
            return this;
        }

        public Instant instant() {
            calls++;
            return now;
        }
    }
}
