package com.aiassistant.knowledge;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

/**
 * Extra rejection check for single-expense questions after exact quote validation. It checks
 * explicit yuan amounts, never computes a reimbursement or treats a match as a substitute for claim
 * review. All offsets stay in the original source text.
 */
final class KnowledgeTravelClaims {
    private static final Pattern AMOUNT =
            Pattern.compile(
                    "(?<![0-9０-９.．+＋−－-])([+＋−－-]?[0-9０-９]{1,16}(?:[,，][0-9０-９]{3}){0,4}"
                            + "(?:[.．][0-9０-９]{1,8})?)\\h*(万元|元)");
    private static final Pattern SEPARATOR =
            Pattern.compile("[。！？；;\\r\\n]|(?<![0-9０-９])[,，]|[,，](?![0-9０-９]{3}(?![0-9０-９]))");

    private KnowledgeTravelClaims() {}

    static boolean supported(
            String question,
            List<KnowledgeModels.Evidence> evidence,
            List<KnowledgeModels.Claim> claims) {
        var expense = KnowledgeTravelExpense.forQuestion(question);
        if (expense == KnowledgeTravelExpense.ANY) return true;
        Map<String, KnowledgeModels.Evidence> sources = new HashMap<>();
        for (int index = 0; index < evidence.size(); index++) {
            sources.put("来源" + (index + 1), evidence.get(index));
        }
        boolean covered = false;
        for (var claim : claims) {
            if (expense.incompatible(claim.text())) return false;
            var amounts = new HashSet<String>();
            for (var citation : claim.citations()) {
                KnowledgeService.checkContextCancellation();
                var source = sources.get(citation.source());
                if (source == null || expense.incompatible(citation.quote())) return false;
                covered |= collect(expense, source, citation, amounts);
            }
            var asserted = AMOUNT.matcher(claim.text());
            while (asserted.find()) {
                if (!amounts.contains(value(asserted))) return false;
            }
        }
        return covered;
    }

    private static boolean collect(
            KnowledgeTravelExpense expense,
            KnowledgeModels.Evidence source,
            KnowledgeModels.ClaimCitation citation,
            Set<String> supported) {
        String text = source.text();
        int from = citation.quoteCharStart() - source.charStart();
        int to = citation.quoteCharEnd() - source.charStart();
        if (from < 0 || to <= from || to > text.length()) return false;
        boolean single = expense.unambiguous(text, source.heading());
        boolean covered = false;
        var separators = SEPARATOR.matcher(text);
        int start = 0;
        while (start < to) {
            int end = separators.find() ? separators.start() : text.length();
            if (end > from && (single || expense.unambiguous(text.substring(start, end), null))) {
                covered = true;
                // Match the whole source token. The substring "70元" of "170元" is not support.
                var amounts = AMOUNT.matcher(text).region(start, end);
                while (amounts.find()) {
                    if (amounts.start() >= from && amounts.end() <= to) {
                        supported.add(value(amounts));
                    }
                }
            }
            start = end + 1;
        }
        return covered;
    }

    private static String value(MatchResult match) {
        String digits =
                KnowledgeService.canonical(match.group(1)).replace(",", "").replace('−', '-');
        return new BigDecimal(digits).stripTrailingZeros().toPlainString() + match.group(2);
    }
}
