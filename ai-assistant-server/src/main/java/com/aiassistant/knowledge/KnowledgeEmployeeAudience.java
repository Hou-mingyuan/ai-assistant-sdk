package com.aiassistant.knowledge;

import java.util.List;
import java.util.regex.Pattern;

/** Finite employee-cohort selection from the already projected current knowledge question. */
public final class KnowledgeEmployeeAudience {
    public static final String CLARIFICATION =
            "请确认要查询试用期员工、正式员工，还是比较这两类员工的制度；其他人群或否定条件暂不能自动确定适用范围。";
    public static final String UNDECLARED_LIMITATION =
            "Some selected sources do not declare an employee audience; audience applicability has not been verified";
    public static final String UNDECLARED_QUALIFICATION =
            "\n\n部分来源尚未声明适用人群，以下资料不能据此确认适用于当前员工人群，请核对制度范围。";
    private static final Pattern PROBATION = Pattern.compile("试用期|未转正|没(?:有)?转正|转正前");
    private static final Pattern PERMANENT =
            Pattern.compile("正式员工|已转正|转正后|(?<!未)(?<!没)(?<!没有)转正员工");
    private static final Pattern UNCERTAIN =
            Pattern.compile(
                    "实习[生员工]|新员工|外包|派遣|兼职员工|临时员工|非正式|非试用|不在试用期|(?:不是|不属于|不算|并非|不适用|不包括|不包含).{0,8}(?:试用|正式|转正)|(?:试用期(?:员工)?|正式员工|转正员工).{0,4}(?:不适用|除外|以外|之外|不包括|不包含|不在.{0,4}范围)|除.{0,8}(?:试用|正式)|非转正|未正式");
    private static final String PROBATION_GROUP = "(?:试用期(?:员工)?|未转正(?:员工)?|转正前(?:员工)?)";
    private static final String PERMANENT_GROUP = "(?:正式员工|已转正(?:员工)?|转正后(?:员工)?|转正员工)";
    private static final Pattern LINKED_GROUPS =
            Pattern.compile(
                    PROBATION_GROUP
                            + "\\s*(?:和|与|以及|、)\\s*"
                            + PERMANENT_GROUP
                            + "|"
                            + PERMANENT_GROUP
                            + "\\s*(?:和|与|以及|、)\\s*"
                            + PROBATION_GROUP);
    private static final Pattern EXPLICIT_COMPARISON =
            Pattern.compile("(?:比较|对比).{0,12}(?:试用期|未转正|转正前|正式员工|已转正|转正后)");

    private KnowledgeEmployeeAudience() {}

    public record Selection(KnowledgePolicy.Audience audience, boolean needsClarification) {
        public KnowledgeApplicability apply(KnowledgeApplicability dates) {
            return new KnowledgeApplicability(
                    dates.asOf(), dates.effectiveYear(), audience, comparison(), dates.document());
        }

        public boolean comparison() {
            return audience == KnowledgePolicy.Audience.ALL;
        }

        public boolean covered(List<KnowledgeModels.Evidence> evidence) {
            return !comparison()
                    || (declared(evidence, KnowledgePolicy.Audience.PROBATION)
                            && declared(evidence, KnowledgePolicy.Audience.PERMANENT));
        }

        public boolean claimsCovered(
                List<KnowledgeModels.Evidence> evidence, List<KnowledgeModels.Claim> claims) {
            if (!comparison()) return true;
            var cited =
                    claims.stream()
                            .flatMap(claim -> claim.citations().stream())
                            .map(KnowledgeModels.ClaimCitation::source)
                            .collect(java.util.stream.Collectors.toSet());
            var selected = new java.util.ArrayList<KnowledgeModels.Evidence>();
            for (int i = 0; i < evidence.size(); i++) {
                if (cited.contains("来源" + (i + 1))) selected.add(evidence.get(i));
            }
            return covered(selected);
        }

        public String qualification(List<KnowledgeModels.Evidence> evidence) {
            return audience != null
                            && evidence.stream().anyMatch(KnowledgeEmployeeAudience::undeclared)
                    ? UNDECLARED_QUALIFICATION
                    : "";
        }

        public KnowledgeGrounding.Generation checkClaims(
                KnowledgeGrounding.Generation generated, List<KnowledgeModels.Evidence> evidence) {
            if (!generated.supported() || claimsCovered(evidence, generated.claims()))
                return generated;
            var limitations = new java.util.ArrayList<>(generated.limitations());
            limitations.add(
                    "The comparison's published citations did not cover both declared employee audiences");
            return new KnowledgeGrounding.Generation(
                    "当前主张未覆盖两类员工的制度依据，无法提供完整比较，请补充对应来源。",
                    "insufficient_support",
                    List.of(),
                    limitations);
        }
    }

    public static Selection resolve(String currentQuestion) {
        String question = currentQuestion == null ? "" : currentQuestion;
        if (UNCERTAIN.matcher(question).find()) return new Selection(null, true);
        boolean probation = PROBATION.matcher(question).find();
        boolean permanent = PERMANENT.matcher(question).find();
        if (probation && permanent) {
            boolean explicitComparison = EXPLICIT_COMPARISON.matcher(question).find();
            if ((question.contains("我是") || question.contains("我既是")) && !explicitComparison)
                return new Selection(null, true);
            return (explicitComparison || LINKED_GROUPS.matcher(question).find())
                    ? new Selection(KnowledgePolicy.Audience.ALL, false)
                    : new Selection(null, true);
        }
        return new Selection(
                probation
                        ? KnowledgePolicy.Audience.PROBATION
                        : permanent ? KnowledgePolicy.Audience.PERMANENT : null,
                false);
    }

    private static boolean undeclared(KnowledgeModels.Evidence source) {
        return source.policy() == null || source.policy().audience() == null;
    }

    private static boolean declared(
            List<KnowledgeModels.Evidence> evidence, KnowledgePolicy.Audience audience) {
        return evidence.stream()
                .anyMatch(
                        source ->
                                source.policy() != null
                                        && (source.policy().audience() == audience
                                                || source.policy().audience()
                                                        == KnowledgePolicy.Audience.ALL));
    }
}
