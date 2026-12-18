package com.ragworkbench.ingest.pdf;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * Lightweight per-page PDF precheck and routing outcome record.
 */
public record PdfPageInspection(
        int page,
        double pageWidth,
        double pageHeight,
        PdfPageType pageType,
        long meaningfulChars,
        long totalNonWhitespaceChars,
        long garbledChars,
        double garbledRatio,
        int rawImageCount,
        int contentImageCount,
        int decorativeImageCount,
        double contentImageCoverage,
        double maxSingleImageCoverage,
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Double> contentImageUnionBbox,
        List<String> reasons,
        @JsonInclude(JsonInclude.Include.NON_NULL) String targetParser,
        @JsonInclude(JsonInclude.Include.NON_NULL) String actualParser,
        boolean degraded,
        @JsonInclude(JsonInclude.Include.NON_NULL) String degradeReason
) {
    public PdfPageInspection {
        contentImageUnionBbox = contentImageUnionBbox == null ? List.of() : List.copyOf(contentImageUnionBbox);
        reasons = reasons == null ? List.of() : List.copyOf(reasons);
    }

    public PdfPageInspection withRouting(String targetParser, String actualParser, boolean degraded, String degradeReason) {
        return new PdfPageInspection(page, pageWidth, pageHeight, pageType, meaningfulChars,
                totalNonWhitespaceChars, garbledChars, garbledRatio, rawImageCount, contentImageCount,
                decorativeImageCount, contentImageCoverage, maxSingleImageCoverage, contentImageUnionBbox,
                reasons, targetParser, actualParser, degraded, degradeReason);
    }
}
