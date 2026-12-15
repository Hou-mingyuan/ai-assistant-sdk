package com.aiassistant.knowledge.grounding;

import lombok.Getter;
import lombok.Setter;

/** Resource and model settings for the optional proposal/review answer contract. */
@Getter
@Setter
public class GroundingProperties {
    private boolean enabled;
    private int maxClaims = 12;
    private int maxClaimChars = 2000;
    private int maxQuotesPerClaim = 4;
    private int maxQuoteChars = 2000;
    private int maxProposalChars = 24000;
    private int maxVerifierContextChars = 48000;
    private int maxReviewChars = 8000;
    private String reviewModel = "";

    public void validate() {
        if (maxClaims < 1
                || maxClaims > 32
                || maxClaimChars < 100
                || maxClaimChars > 8000
                || maxQuotesPerClaim < 1
                || maxQuotesPerClaim > 8
                || maxQuoteChars < 20
                || maxQuoteChars > 8000
                || maxProposalChars < 1000
                || maxProposalChars > 100000
                || maxVerifierContextChars < 2000
                || maxVerifierContextChars > 128000
                || maxReviewChars < 1000
                || maxReviewChars > 32000
                || reviewModel == null
                || reviewModel.length() > 160
                || reviewModel.chars().anyMatch(Character::isISOControl)
                || reviewModel.indexOf('\u2028') >= 0
                || reviewModel.indexOf('\u2029') >= 0
                || !wellFormed(reviewModel)) {
            throw new IllegalArgumentException("Invalid knowledge grounding settings");
        }
    }

    private static boolean wellFormed(String value) {
        for (int index = 0; index < value.length(); index++) {
            char unit = value.charAt(index);
            if (Character.isHighSurrogate(unit)) {
                if (++index >= value.length() || !Character.isLowSurrogate(value.charAt(index))) {
                    return false;
                }
            } else if (Character.isLowSurrogate(unit)) {
                return false;
            }
        }
        return true;
    }
}
