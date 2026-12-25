package com.aiassistant.knowledge;

import static com.aiassistant.knowledge.KnowledgeTravelExpense.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class KnowledgeTravelExpenseTest {
    @ParameterizedTest
    @CsvSource({
        "试用期员工去上海出差，2人同行3晚，住宿费能报多少？,LODGING",
        "员工出差，4人同行，伙食补助费标准,MEAL_ALLOWANCE",
        "正式员工的上海出差餐费标准,MEAL_COST",
        "3人同行的市内交通费标准 TRIP-404,LOCAL_TRANSIT",
        "正式员工出差交通费补贴标准,TRANSIT_ALLOWANCE",
        "正式员工去无锡出差，按1.5倍核算，3人同行，餐费补贴标准,MEAL_ALLOWANCE",
        "去外地出差的交通费能报多少,TRANSIT",
        "上海出差，住宿标准、餐补标准,ANY",
        "试用期员工出差，住宿费和市内交通费各是多少,ANY",
        "试用期员工出差，比较住宿和餐补,ANY",
        "查看《上海出差住宿》,ANY",
        "出差住宿登记,ANY",
        "申请出差餐补,ANY",
        "查询员工餐补申请进度,ANY",
        "翻译一下正式员工出差餐补标准,ANY",
        "这张发票是住宿费,ANY",
        "问一下采购合同中的餐补,ANY",
        "题目是住宿标准,ANY",
        "出差餐补标准.pdf,ANY"
    })
    void onlyConstrainsAnExplicitSingleExpense(String question, KnowledgeTravelExpense expected) {
        assertEquals(expected, forQuestion(question));
    }

    @Test
    void keepsAllowancesSeparateFromReceiptsAndTransitTypes() {
        assertTrue(MEAL_ALLOWANCE.matches("每天的伙食补助为60元。", ""));
        assertTrue(MEAL_ALLOWANCE.matches("每人每天60元。", "餐补"));
        assertFalse(MEAL_ALLOWANCE.matches("住宿费每晚为450元。", "餐补"));
        assertFalse(MEAL_COST.matches("餐费补贴每人每天60元。", ""));
        assertFalse(MEAL_ALLOWANCE.matches("餐费据实报销。", ""));
        assertFalse(TRANSIT.matches("市内交通费每人每天40元。", ""));
        assertFalse(LOCAL_TRANSIT.matches("城际交通费每人每天80元。", ""));
        assertFalse(TRANSIT.matches("交通费补助每人每天20元。", ""));
        assertTrue(ANY.matches("普通文档", ""));
    }

    @ParameterizedTest
    @ValueSource(strings = {"每人70元", "餐补每人70.00元", "每日 ７０．００ 元", "餐补70元。"})
    void recognizesExplicitEqualAmountsInOriginalCodeUnitCoordinates(String claim) {
        assertTrue(accepted("✈️ 住宿 800 元；伙食补助每人每日70元。", "70元", claim));
    }

    @Test
    void recognizesGroupedValuesWithoutSplittingTheNumberAtItsComma() {
        assertTrue(accepted("餐补为1,270.00元，住宿费为500元。", "1,270.00元", "餐补为1270元。"));
        assertFalse(accepted("餐补为1,270.00元，住宿费为500元。", "270.00元", "餐补为270元。"));
    }

    @Test
    void aSubstringADifferentSignOrADifferentScaleCannotLicenseAnAmount() {
        assertFalse(accepted("餐补170元。", "70元", "餐补70元。"));
        assertFalse(accepted("餐补为-70元。", "70元", "餐补70元。"));
        assertFalse(accepted("餐补70元。", "70元", "餐补-70元。"));
        assertFalse(accepted("餐补70万元。", "70万元", "餐补70元。"));
        assertFalse(accepted("餐补70元。", "70元", "餐补70万元。"));
        assertFalse(accepted("餐补70元。", "70元", "住宿70元。"));
        assertFalse(accepted("住宿70元。餐补60元。", "70元", "餐补70元。"));
        assertFalse(accepted("住宿70元。餐补60元。", "住宿70元。餐补60元。", "住宿费可报。"));
    }

    private boolean accepted(String text, String quote, String claim) {
        int start = 17;
        int offset = start + text.indexOf(quote);
        assertTrue(offset >= start);
        var citation =
                new KnowledgeModels.ClaimCitation("来源1", quote, offset, offset + quote.length());
        var source =
                new KnowledgeModels.Evidence(
                        "doc", "d.txt", 1, "chunk", "", start, start + text.length(), text, 1);
        return KnowledgeTravelClaims.supported(
                "员工出差的餐补标准",
                List.of(source),
                List.of(new KnowledgeModels.Claim("c1", claim, List.of(citation))));
    }
}
