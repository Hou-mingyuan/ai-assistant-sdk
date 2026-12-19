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
}
