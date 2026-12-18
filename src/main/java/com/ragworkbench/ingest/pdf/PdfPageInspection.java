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
        @JsonInclude(JsonInclude.Include.NON_NULL) String degradeReason,
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<SmallRegionCandidate> smallRegions,
        int regionOcrCount,
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<List<Double>> unparsedRegionBboxes
) {
    public record SmallRegionCandidate(
            List<Double> rect,
            double areaRatio,
            int pixelWidth,
            int pixelHeight,
            double alpha,
            boolean inEdgeBand,
            String fingerprint,
            String reason
    ) {
        public SmallRegionCandidate {
            rect = rect == null ? List.of() : List.copyOf(rect);
        }
    }

    public PdfPageInspection(
            int page, double pageWidth, double pageHeight, PdfPageType pageType,
            long meaningfulChars, long totalNonWhitespaceChars, long garbledChars, double garbledRatio,
            int rawImageCount, int contentImageCount, int decorativeImageCount,
            double contentImageCoverage, double maxSingleImageCoverage,
            List<Double> contentImageUnionBbox, List<String> reasons,
            String targetParser, String actualParser, boolean degraded, String degradeReason) {
        this(page, pageWidth, pageHeight, pageType, meaningfulChars, totalNonWhitespaceChars, garbledChars,
                garbledRatio, rawImageCount, contentImageCount, decorativeImageCount, contentImageCoverage,
                maxSingleImageCoverage, contentImageUnionBbox, reasons, targetParser, actualParser,
                degraded, degradeReason, List.of(), 0, List.of());
    }

    public PdfPageInspection {
        contentImageUnionBbox = contentImageUnionBbox == null ? List.of() : List.copyOf(contentImageUnionBbox);
        reasons = reasons == null ? List.of() : List.copyOf(reasons);
        smallRegions = smallRegions == null ? List.of() : List.copyOf(smallRegions);
        unparsedRegionBboxes = unparsedRegionBboxes == null ? List.of() : unparsedRegionBboxes.stream().map(List::copyOf).toList();
    }

    public PdfPageInspection withRouting(String targetParser, String actualParser, boolean degraded, String degradeReason) {
        return new PdfPageInspection(page, pageWidth, pageHeight, pageType, meaningfulChars,
                totalNonWhitespaceChars, garbledChars, garbledRatio, rawImageCount, contentImageCount,
                decorativeImageCount, contentImageCoverage, maxSingleImageCoverage, contentImageUnionBbox,
                reasons, targetParser, actualParser, degraded, degradeReason,
                smallRegions, regionOcrCount, unparsedRegionBboxes);
    }

    public PdfPageInspection withRegionOutcome(int completedRegionOcrs, List<List<Double>> failedRegionBboxes,
                                               boolean degraded, String degradeReason) {
        return new PdfPageInspection(page, pageWidth, pageHeight, pageType, meaningfulChars,
                totalNonWhitespaceChars, garbledChars, garbledRatio, rawImageCount, contentImageCount,
                decorativeImageCount, contentImageCoverage, maxSingleImageCoverage, contentImageUnionBbox,
                reasons, targetParser, actualParser, degraded, degradeReason,
                smallRegions, completedRegionOcrs, failedRegionBboxes);
    }
}
