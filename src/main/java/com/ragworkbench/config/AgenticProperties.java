package com.ragworkbench.config;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@ConfigurationProperties("rag.agentic")
@Validated
public record AgenticProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("6") @Min(1) @Max(12) int maxSubQuestions,
        @DefaultValue("3") @Min(1) @Max(8) int maxRounds,
        @DefaultValue("3") @Min(1) @Max(8) int maxConcurrency,
        @DefaultValue("12") @Min(1) @Max(50) int maxRetrievals,
        @DefaultValue("60000") @Min(1000) @Max(300000) long timeoutMs,
        @DefaultValue("32000") @Min(1000) @Max(200000) int maxTotalTokens,
        @DefaultValue("4000") @Min(200) @Max(64000) int reservedAnswerTokens,
        @DefaultValue("1") @Min(0) @Max(3) int maxTransientRetries,
        @DefaultValue("6") @Min(1) @Max(20) int prefetchTopK,
        @DefaultValue("5") @Min(1) @Max(20) int researchTopK,
        @DefaultValue("480") @Min(64) @Max(10000) int snippetFullLoadThreshold,
        @DefaultValue("48") @Min(4) @Max(200) int maxEvidencePoolSize,
        @DefaultValue("16") @Min(2) @Max(100) int draftViewCap,
        @DefaultValue("20") @Min(2) @Max(100) int scaViewCap,
        @DefaultValue("12") @Min(2) @Max(50) int answerCiteCap,
        @DefaultValue("4") @Min(0) @Max(20) int answerTableCap,
        @DefaultValue("true") boolean compressionEnabled,
        @DefaultValue("500") @Min(100) @Max(10000) int compressionMinChars,
        @DefaultValue("2") @Min(0) @Max(5) int compressionWindowRadius,
        @DefaultValue("900") @Min(160) @Max(10000) int compressionMaxCharsPerEntry,
        @DefaultValue("2") @Min(1) @Max(5) int maxNoProgressRounds,
        @DefaultValue("20000") @Min(1000) @Max(120000) int jsonCallTimeoutMs,
        @DefaultValue("35000") @Min(1000) @Max(180000) int answerTimeoutMs,
        @DefaultValue("12000") @Min(0) @Max(60000) int answerReserveMs,
        @DefaultValue("strict") VerificationProfile verificationProfile,
        @DefaultValue("false") boolean evalTraceEnabled
) {
    public enum VerificationProfile {
        /** Group A (default): full deterministic lexical + numeric + entity + ACL checks. */
        STRICT,
        /** Group B (ablation): keep ACL, evidenceId validity, numeric/unit/entity & table-header checks; drop forced lexical/keyword rejection. */
        LEAN
    }

    @ConstructorBinding
    public AgenticProperties {
        if (verificationProfile == null) {
            verificationProfile = VerificationProfile.STRICT;
        }
    }

    public AgenticProperties(
            boolean enabled, int maxSubQuestions, int maxRounds, int maxConcurrency,
            int maxRetrievals, long timeoutMs, int maxTotalTokens, int reservedAnswerTokens,
            int maxTransientRetries, int prefetchTopK, int researchTopK, int snippetFullLoadThreshold) {
        this(enabled, maxSubQuestions, maxRounds, maxConcurrency, maxRetrievals, timeoutMs,
                maxTotalTokens, reservedAnswerTokens, maxTransientRetries, prefetchTopK, researchTopK,
                snippetFullLoadThreshold, 48, 16, 20, 12, 4, true, 500, 2, 900, 2,
                20_000, 35_000, 12_000, VerificationProfile.STRICT, false);
    }

    public AgenticProperties(
            boolean enabled, int maxSubQuestions, int maxRounds, int maxConcurrency,
            int maxRetrievals, long timeoutMs, int maxTotalTokens, int reservedAnswerTokens,
            int maxTransientRetries, int prefetchTopK, int researchTopK, int snippetFullLoadThreshold,
            int maxEvidencePoolSize, int draftViewCap, int scaViewCap, int answerCiteCap,
            int answerTableCap, boolean compressionEnabled, int compressionMinChars,
            int compressionWindowRadius, int compressionMaxCharsPerEntry, int maxNoProgressRounds) {
        this(enabled, maxSubQuestions, maxRounds, maxConcurrency, maxRetrievals, timeoutMs,
                maxTotalTokens, reservedAnswerTokens, maxTransientRetries, prefetchTopK, researchTopK,
                snippetFullLoadThreshold, maxEvidencePoolSize, draftViewCap, scaViewCap, answerCiteCap,
                answerTableCap, compressionEnabled, compressionMinChars, compressionWindowRadius,
                compressionMaxCharsPerEntry, maxNoProgressRounds, 20_000, 35_000, 12_000,
                VerificationProfile.STRICT, false);
    }

    public AgenticProperties(
            boolean enabled, int maxSubQuestions, int maxRounds, int maxConcurrency,
            int maxRetrievals, long timeoutMs, int maxTotalTokens, int reservedAnswerTokens,
            int maxTransientRetries, int prefetchTopK, int researchTopK, int snippetFullLoadThreshold,
            int maxEvidencePoolSize, int draftViewCap, int scaViewCap, int answerCiteCap,
            int answerTableCap, boolean compressionEnabled, int compressionMinChars,
            int compressionWindowRadius, int compressionMaxCharsPerEntry, int maxNoProgressRounds,
            int jsonCallTimeoutMs, int answerTimeoutMs, int answerReserveMs) {
        this(enabled, maxSubQuestions, maxRounds, maxConcurrency, maxRetrievals, timeoutMs,
                maxTotalTokens, reservedAnswerTokens, maxTransientRetries, prefetchTopK, researchTopK,
                snippetFullLoadThreshold, maxEvidencePoolSize, draftViewCap, scaViewCap, answerCiteCap,
                answerTableCap, compressionEnabled, compressionMinChars, compressionWindowRadius,
                compressionMaxCharsPerEntry, maxNoProgressRounds, jsonCallTimeoutMs, answerTimeoutMs,
                answerReserveMs, VerificationProfile.STRICT, false);
    }

    public AgenticProperties withVerificationOptions(VerificationProfile profile, boolean evalTrace) {
        return new AgenticProperties(enabled, maxSubQuestions, maxRounds, maxConcurrency,
                maxRetrievals, timeoutMs, maxTotalTokens, reservedAnswerTokens,
                maxTransientRetries, prefetchTopK, researchTopK, snippetFullLoadThreshold,
                maxEvidencePoolSize, draftViewCap, scaViewCap, answerCiteCap,
                answerTableCap, compressionEnabled, compressionMinChars, compressionWindowRadius,
                compressionMaxCharsPerEntry, maxNoProgressRounds, jsonCallTimeoutMs, answerTimeoutMs,
                answerReserveMs, profile == null ? VerificationProfile.STRICT : profile, evalTrace);
    }

    public static AgenticProperties defaults() {
        return new AgenticProperties(true, 6, 3, 3, 12, 60_000L, 32_000, 4_000, 1, 6, 5, 480);
    }

    @AssertTrue(message = "reservedAnswerTokens must be strictly less than maxTotalTokens")
    public boolean isTokenReservationValid() {
        return reservedAnswerTokens < maxTotalTokens;
    }

    @AssertTrue(message = "answerReserveMs must be strictly less than timeoutMs")
    public boolean isTimeoutReservationValid() {
        return answerReserveMs < timeoutMs;
    }
}
