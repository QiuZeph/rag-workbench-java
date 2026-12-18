package com.ragworkbench.config;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@ConfigurationProperties("rag.pdf-routing")
@Validated
public record PdfRoutingProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("true") boolean vlmFallbackEnabled,
        @DefaultValue("25") @Min(1) int minTextCharsForPureText,
        @DefaultValue("0.30") @DecimalMin("0.01") @DecimalMax("1.0") double garbledRatioThreshold,
        @DefaultValue("0.60") @DecimalMin("0.10") @DecimalMax("1.0") double fullPageImageCoverageRatio,
        @DefaultValue("0.75") @DecimalMin("0.20") @DecimalMax("1.0") double dominantScanImageCoverageRatio,
        @DefaultValue("0.06") @DecimalMin("0.005") @DecimalMax("1.0") double mixedImageMinCoverageRatio,
        @DefaultValue("0.04") @DecimalMin("0.005") @DecimalMax("1.0") double singleContentImageMinCoverageRatio,
        @DefaultValue("0.025") @DecimalMin("0.001") @DecimalMax("0.5") double decorativeMaxAreaRatio,
        @DefaultValue("0.14") @DecimalMin("0.01") @DecimalMax("0.4") double decorativeEdgeBandRatio,
        @DefaultValue("0.035") @DecimalMin("0.001") @DecimalMax("0.5") double decorativeEdgeMaxAreaRatio,
        @DefaultValue("36.0") @DecimalMin("1.0") double decorativeMinDimensionPt,
        @DefaultValue("12.0") @DecimalMin("2.0") double decorativeMaxAspectRatio,
        @DefaultValue("0.35") @DecimalMin("0.0") @DecimalMax("1.0") double watermarkMaxAlpha,
        @DefaultValue("0.50") @DecimalMin("0.10") @DecimalMax("1.0") double repeatedDecorativeMinPageRatio,
        @DefaultValue("0.08") @DecimalMin("0.01") @DecimalMax("0.5") double repeatedDecorativeMaxAreaRatio,
        @DefaultValue("0.50") @DecimalMin("0.05") @DecimalMax("1.0") double mineruWholeDocPageRatio,
        @DefaultValue("20") @Min(1) int vlmMaxFallbackPages
) {
    @ConstructorBinding
    public PdfRoutingProperties {}

    public static PdfRoutingProperties defaults() {
        return new PdfRoutingProperties(
                true, true, 25, 0.30, 0.60, 0.75, 0.06, 0.04,
                0.025, 0.14, 0.035, 36.0, 12.0, 0.35, 0.50, 0.08, 0.50, 20);
    }
}
