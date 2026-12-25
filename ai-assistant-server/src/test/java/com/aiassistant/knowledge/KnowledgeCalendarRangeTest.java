package com.aiassistant.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Fixed clock, with no previous day, an explicit stale day or an inherited stale day. */
class KnowledgeCalendarRangeTest {
    private final KnowledgeDateResolver resolver =
            new KnowledgeDateResolver(
                    Clock.fixed(Instant.parse("2026-01-01T16:15:00Z"), ZoneOffset.UTC),
                    ZoneId.of("Asia/Hong_Kong"));
    private final KnowledgeDateResolver.Resolution previous =
            resolver.resolve("其他制度", "2024-05-01", null);

    @ParameterizedTest
    @ValueSource(
            strings = {
                "周一到周五",
                "这周周一至周日",
                "上周周五到本周周二",
                "上个星期五到这个星期一",
                "本月月初到月底",
                "上个月月初到这个月月底",
                "7月份到9月份",
                "7月1号到当月10号",
                "本年度年初至今",
                "去年上半年到今年上半年",
                "最近半年",
                "近半年",
                "周一、周五",
                "周一和周三",
                "昨天下午到今天上午",
                "昨日上午至今日下午",
                "昨天上午至明天下午",
                "明早到明晚",
                "昨天到今天下午",
                "2025年1月1日至次年1月1日",
                "今年元旦至今",
                "2025年春节到国庆",
                "７／１～７／３",
                "去年底到今年初",
                "星期一到星期五",
                "礼拜一至礼拜六",
                "周二～周三",
                "周末到下周一",
                "1号至15号",
                "1日到15日",
                "二号至十五号",
                "本周末到下周三",
                "昨晚到今晚",
                "7月1日至次月3日",
                "2025年7月1日至同月3日",
                "7月1日至翌月3日",
                "今年年初到今天",
                "去年年底到今年年初",
                "今年一季度至三季度",
                "2025年第一季度到第二季度",
                "二〇二五年七月一日至七月三日",
                "7.1至7.3",
                "7/1~7/3",
                "7/1 到 8/3",
                "未来两个星期",
                "最近两个季度",
                "近两年",
                "过去3年",
                "今天到明晚",
                "从周一一直到周四为止"
            })
    void lessFormalWindowsOverrideEvenAnExplicitOldDate(String period) {
        clarify(period + "，2人同行的住宿标准", "2人同行的住宿标准");
        clarify("上海出差" + period + "的住宿标准，2人同行", "上海出差住宿标准，2人同行");
        clarify("2人同行的住宿标准，" + period, "2人同行的住宿标准");
        clarify("住宿标准，" + period + "，2人3晚", "住宿标准，2人3晚");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "14日内报销",
                "3.5吨货物",
                "1.5平方米",
                "2.5英里",
                "2.5千米",
                "2号航站楼",
                "15日之内报销",
                "3号房",
                "2号楼",
                "1号线",
                "3号床",
                "1.5倍",
                "2.5至3.5倍",
                "1.2~2.3折",
                "2.5到3.5成",
                "3.5小时",
                "1.5公里",
                "3.5分钟",
                "2000台设备",
                "2000个工作日",
                "2人同行，3晚，预算1,200.00元",
                "2.5到3.5 万元",
                "3个自然日内",
                "2.5-3.5天",
                "4名试用期员工"
            })
    void aQuantityAfterASingleDayIsNotASecondDate(String condition) {
        var expected = condition + "的住宿标准";
        for (String prefix : List.of("截至2025-07-01，", "按2025年7月1日，", "截至昨天，")) {
            var value = resolver.resolve(prefix + expected, null, previous);
            assertFalse(value.needsClarification(), prefix + condition);
            assertEquals(prefix.contains("昨天") ? "2026-01-01" : "2025-07-01", value.asOf());
            assertEquals(expected, value.query());
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "那上个月呢？",
                "那么，7/1至7/3呢？",
                "上个季度呢",
                "那周一到周五呢",
                "那7月1号到3号呢？",
                "那前两天呢？",
                "今年上半年呢？",
                "昨天到今天",
                "那星期三和星期四呢？",
                "那周末呢？",
                "7月份呢",
                "第三季度呢",
                "按上个月呢",
                "那昨天下午至今天上午呢？"
            })
    void dateOnlyFollowUpHasNeitherAnInheritedDayNorAFillerTopic(String question) {
        for (var value :
                List.of(
                        resolver.resolve(question, null, previous),
                        resolver.resolve(question, "2025-07-01", null),
                        resolver.resolve(question, null, null))) {
            assertTrue(value.needsClarification(), question);
            assertNull(value.asOf(), question);
            assertEquals("", value.query(), question);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"7月1-3人出差", "2025年7月1-3人出差", "7月 1-3人出差"})
    void ambiguousMonthKeepsTheCompleteHeadcount(String question) {
        var value = resolver.resolve(question, null, previous);
        assertTrue(value.needsClarification(), question);
        assertEquals("1-3人出差", value.query());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "上周到这周",
                "上周至本周",
                "上周至下周",
                "上星期到这星期",
                "上个月到这个月",
                "上月到本月",
                "上季度到本季度",
                "上季度至今",
                "本季度",
                "上个月",
                "上周",
                "本月",
                "本月1日到15日",
                "这个月1号到5号",
                "本月初到今天",
                "上个月底到现在",
                "本月第一天至今天",
                "上个月初至本月末",
                "本月1号至今",
                "从上周五一直到今天",
                "从昨天起到今天为止",
                "从昨天开始到今天结束",
                "昨天起至今天止",
                "2025年7月1日起至7月3日止",
                "2025年7月1日到3日",
                "去年12月至今年1月",
                "今年5月到7月",
                "2025年7月到2025年9月",
                "从2025年7月到2025年9月",
                "2025/07/01 至 2025/07/03",
                "2025.07.01到2025.07.03",
                "2025-07-01 至 2025-07-03",
                "七月一日到七月三日",
                "七月一日至三日",
                "七月一号到三号",
                "7月1日至3日",
                "昨日到今日",
                "昨天至今",
                "最近三天",
                "上周二至周五",
                "本月初至月末",
                "本月上旬到下旬",
                "本月5-12号",
                "7月1-3日",
                "7月1–3日",
                "7 月 1 日 到 7 月 3 日",
                "去年到今年",
                "本周一到周末",
                "7月1日到3日之间",
                "按过去 7 天",
                "上半年到下半年",
                "今年到现在",
                "这个月和上个月",
                "上个星期至今",
                "2025-07-01 10:00 到 2025-07-03 10:00"
            })
    void blocksAWindowAndRetainsTheOtherConditions(String window) {
        clarify(window + "的住宿标准", "住宿标准");
        clarify(window + "，2人同行的住宿标准", "2人同行的住宿标准");
        clarify("上海" + window + "的住宿标准，3名员工", "上海住宿标准，3名员工");
        clarify("住宿标准，" + window + "，1000余人参会", "住宿标准，1000余人参会");
    }

    private void clarify(String raw, String expected) {
        for (var result :
                List.of(
                        resolver.resolve(raw, null, null),
                        resolver.resolve(raw, "2025-07-01", null),
                        resolver.resolve(raw, null, previous))) {
            assertTrue(result.needsClarification(), raw);
            assertEquals("CLARIFY", result.basis(), raw);
            assertEquals(expected, result.query(), raw);
            assertNull(result.asOf());
            assertNull(result.effectiveYear());
            assertThrows(IllegalStateException.class, result::applicability);
            var corrected = resolver.resolve(result.query(), "2026-01-01", result);
            assertFalse(corrected.needsClarification(), raw);
            assertEquals(expected, corrected.query(), raw);
            assertEquals("2026-01-01", corrected.asOf());
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "两人出差报销",
                "3天2晚的住宿标准",
                "本月报表的文件名",
                "上周报的提交入口",
                "季度报告的截止要求",
                "文件 report_2025-07-01_2025-07-03.pdf",
                "上海2025.07.01到2025.07.03.pdf 中的条款",
                "《上周至本周》的条款",
                "《最近三天》的报销标准",
                "《七月一日至三日》的出差标准",
                "《上周》的报销记录",
                "上海每周一至周五的考勤标准",
                "每个星期一到星期五的考勤",
                "3.5吨-4.5吨的运输",
                "房型2.5~3.5的比较",
                "评分为7.1至7.3的方案",
                "《春节到国庆》的文件",
                "《周一和周三》的班次说明",
                "合同在2025年7月签订",
                "每月1日至15日的对账安排",
                "每个月 1 号到 5 号的报销规定",
                "星期一至星期五的上下班时间",
                "周一至周五的营业时间",
                "周一到周五的排班制度",
                "7.1至7.3版的标准",
                "版本 7.1 至 7.3 的升级",
                "设备型号 A-7.1~7.3 的要求",
                "7.1-7.3.pdf里的标准",
                "《周一至周五》的规定",
                "《近两年》的说明",
                "1号到3号楼怎么走",
                "会议室2号到3号的预约",
                "预订1号至3号房的酒店",
                "近两年期定期存款",
                "2.5 到 3.5 万元的房型标准",
                "2.5至3.5成的餐费",
                "依据《7/1至7/3的工作安排》答复",
                "每周一至周五的考勤规定",
                "星期一至星期五的班次调整制度",
                "2人到3人同行的住宿标准",
                "每个月1号到5号发票规定",
                "七月一日签署的协议",
                "隐私政策 2025.07.01 版本",
                "2.5-3.5天的出差补贴",
                "3至5人住宿标准",
                "3000元的住宿标准",
                "上海7月1日签署的协议",
                "采购2025年7月签订的订单",
                "工作日9:00-17:00考勤规定",
                "发票编号20250701，住宿标准",
                "上海今天和明日方舟的住宿标准",
                "按600元标准报销",
                "上海昨日与今日头条的住宿标准",
                "上周会的纪要模板",
                "明日方舟的充值记录",
                "合同编号 WORK-2025-07-01-2025-07-02.pdf",
                "查看《上周到本周的住宿标准》里的例子",
                "《上海七月一日至三日的报销办法》规定了什么",
                "每年7月1日到7月3日的开放时间",
                "每年七月一日至三日的高温补助",
                "本月报销单的审批流程",
                "上个月度总结会",
                "按2.5至3.5天的差旅费计算",
                "2晚至3晚的补贴"
            })
    void ordinaryQuantitiesSchedulesAndDocumentNamesAreNotWindows(String question) {
        var result = resolver.resolve(question, null, previous);
        assertEquals("INHERITED", result.basis(), question);
        assertEquals(previous.asOf(), result.asOf());
        assertEquals(question, result.query());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "1000多名员工报销",
                "1000余位同事出差",
                "1000家门店的差旅补贴",
                "2025张住宿发票",
                "1200笔付款",
                "2400件行李",
                "2.5-3.5天的出差补贴",
                "5000公里里程补助",
                "2000个订单",
                "2025份申请"
            })
    void aFourDigitQuantityIsNotASecondYear(String condition) {
        var result = resolver.resolve("截至2025-07-01，" + condition, null, previous);
        assertEquals("2025-07-01", result.asOf());
        assertEquals(condition, result.query());
    }

    @ParameterizedTest
    @ValueSource(strings = {"3天2晚", "３天２夜", "三天两晚", "4天3夜", "四天三晚"})
    void theTripLengthRemainsInAQuestionNeedingASingleDay(String duration) {
        clarify("最近" + duration + "的差旅政策，2人同行", duration + "的差旅政策，2人同行");
    }
}
