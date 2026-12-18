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
        @DefaultValue("20") @Min(1) int vlmMaxFallbackPages,
        @DefaultValue("true") boolean regionOcrEnabled,
        @DefaultValue("0.008") @DecimalMin("0.001") @DecimalMax("0.2") double regionMinAreaRatio,
        @DefaultValue("28.0") @DecimalMin("8.0") double regionMinDimensionPt,
        @DefaultValue("4") @Min(1) int regionMaxPerPage,
        @DefaultValue("2000000") @Min(10000) long regionMaxPixels,
        @DefaultValue("15000") @Min(500) long regionOcrTimeoutMs,
        @DefaultValue("2") @Min(1) int regionOcrConcurrency,
        @DefaultValue("180") @Min(72) int regionOcrDpi,
        @DefaultValue("true") boolean paginationEnabled,
        @DefaultValue("10") @Min(2) int pageBatchSize,
        @DefaultValue("3") @Min(1) int pageBatchConcurrency,
        @DefaultValue("30000") @Min(1000) long pageBatchTimeoutMs,
        @DefaultValue("1") @Min(0) int pageBatchMaxRetries
) {
    @ConstructorBinding
    public PdfRoutingProperties {}

    public PdfRoutingProperties(
            boolean enabled, boolean vlmFallbackEnabled, int minTextCharsForPureText, double garbledRatioThreshold,
            double fullPageImageCoverageRatio, double dominantScanImageCoverageRatio, double mixedImageMinCoverageRatio,
            double singleContentImageMinCoverageRatio, double decorativeMaxAreaRatio, double decorativeEdgeBandRatio,
            double decorativeEdgeMaxAreaRatio, double decorativeMinDimensionPt, double decorativeMaxAspectRatio,
            double watermarkMaxAlpha, double repeatedDecorativeMinPageRatio, double repeatedDecorativeMaxAreaRatio,
            double mineruWholeDocPageRatio, int vlmMaxFallbackPages) {
        this(enabled, vlmFallbackEnabled, minTextCharsForPureText, garbledRatioThreshold,
                fullPageImageCoverageRatio, dominantScanImageCoverageRatio, mixedImageMinCoverageRatio,
                singleContentImageMinCoverageRatio, decorativeMaxAreaRatio, decorativeEdgeBandRatio,
                decorativeEdgeMaxAreaRatio, decorativeMinDimensionPt, decorativeMaxAspectRatio,
                watermarkMaxAlpha, repeatedDecorativeMinPageRatio, repeatedDecorativeMaxAreaRatio,
                mineruWholeDocPageRatio, vlmMaxFallbackPages,
                true, 0.008, 28.0, 4, 2_000_000L, 15_000L, 2, 180,
                true, 10, 3, 30_000L, 1);
    }

    public static PdfRoutingProperties defaults() {
        return new PdfRoutingProperties(
                true, true, 25, 0.30, 0.60, 0.75, 0.06, 0.04,
                0.025, 0.14, 0.035, 36.0, 12.0, 0.35, 0.50, 0.08, 0.50, 20);
    }
}
