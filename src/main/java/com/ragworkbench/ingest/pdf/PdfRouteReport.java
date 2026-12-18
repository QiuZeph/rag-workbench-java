package com.ragworkbench.ingest.pdf;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * Document-level PDF precheck, pagination, region OCR, and parser routing audit summary.
 */
public record PdfRouteReport(
        String requestedMode,
        String effectiveParser,
        List<String> parsersUsed,
        String routeReason,
        boolean fallbackApplied,
        @JsonInclude(JsonInclude.Include.NON_NULL) String fallbackReason,
        int mineruCalls,
        int vlmPageCalls,
        List<PdfPageInspection> pages,
        int regionVlmCalls,
        boolean paginationApplied,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer pageBatchSize,
        int batchCount,
        @JsonInclude(JsonInclude.Include.NON_NULL) String paginationReason
) {
    public PdfRouteReport(
            String requestedMode, String effectiveParser, List<String> parsersUsed, String routeReason,
            boolean fallbackApplied, String fallbackReason, int mineruCalls, int vlmPageCalls,
            List<PdfPageInspection> pages) {
        this(requestedMode, effectiveParser, parsersUsed, routeReason, fallbackApplied, fallbackReason,
                mineruCalls, vlmPageCalls, pages, 0, false, null, 1, null);
    }

    public PdfRouteReport {
        parsersUsed = parsersUsed == null ? List.of() : List.copyOf(parsersUsed);
        pages = pages == null ? List.of() : List.copyOf(pages);
    }

    public List<PdfPageInspection> degradedPages() {
        return pages.stream().filter(PdfPageInspection::degraded).toList();
    }

    public boolean hasUnparsedMixedImageRisk() {
        return pages.stream().anyMatch(p -> p.pageType() == PdfPageType.MIXED_TEXT_IMAGE
                && com.ragworkbench.ingest.PdfBoxParser.ROUTE.equals(p.actualParser()));
    }

    public boolean hasUnparsedSmallRegionRisk() {
        return pages.stream().anyMatch(p -> !p.unparsedRegionBboxes().isEmpty());
    }
}
