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
        @DefaultValue("480") @Min(64) @Max(10000) int snippetFullLoadThreshold
) {
    @ConstructorBinding
    public AgenticProperties {}

    public static AgenticProperties defaults() {
        return new AgenticProperties(true, 6, 3, 3, 12, 60_000L, 32_000, 4_000, 1, 6, 5, 480);
    }

    @AssertTrue(message = "reservedAnswerTokens must be strictly less than maxTotalTokens")
    public boolean isTokenReservationValid() {
        return reservedAnswerTokens < maxTotalTokens;
    }
}
