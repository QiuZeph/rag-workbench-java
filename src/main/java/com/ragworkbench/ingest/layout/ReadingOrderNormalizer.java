package com.ragworkbench.ingest.layout;

import com.ragworkbench.contract.ChunkPosition;
import com.ragworkbench.ingest.ParsedBlock;
import com.ragworkbench.ingest.ParserRouter;

import java.util.*;

/**
 * Reading-order normalizer:
 * - Preserves parser-trusted order for formats without physical coordinates or parsers that already provide
 *   layout-aware reading order (e.g. MinerU / VLM / DOCX / XLSX / Markdown).
 * - For coordinate-bearing pages (e.g. PDFBox native), detects genuine two-column layouts while keeping
 *   full-width cross-column headers/titles in their vertical bands and reading left column before right column.
 */
public final class ReadingOrderNormalizer {
    private ReadingOrderNormalizer() {}

    public static List<ParsedBlock> normalize(String parser, List<ParsedBlock> blocks) {
        if (blocks == null || blocks.size() <= 1) return blocks == null ? List.of() : List.copyOf(blocks);
        // Non-PDF parsers always preserve parser-trusted order.
        if (ParserRouter.DOCX.equals(parser) || ParserRouter.EXCEL.equals(parser)
                || ParserRouter.MARKDOWN.equals(parser)) {
            return List.copyOf(blocks);
        }
        // Only reorder when at least one block has reliable physical coordinates.
        if (blocks.stream().noneMatch(ReadingOrderNormalizer::hasReliableCoords)) {
            return List.copyOf(blocks);
        }

        // Group blocks by page while preserving relative page order.
        var byPage = new LinkedHashMap<Integer, List<ParsedBlock>>();
        var unpaginated = new ArrayList<ParsedBlock>();
        for (var block : blocks) {
            Integer page = pageOf(block);
            if (page == null) unpaginated.add(block);
            else byPage.computeIfAbsent(page, k -> new ArrayList<>()).add(block);
        }

        var result = new ArrayList<ParsedBlock>(blocks.size());
        for (var entry : byPage.entrySet()) {
            var pageBlocks = entry.getValue();
            // Respect per-page parser provenance: MinerU/VLM pages already provide layout-aware reading order,
            // while PDFBox native pages (including inside hybrid PDF parses) benefit from two-column ordering.
            if (isLayoutTrustedPage(parser, pageBlocks)) {
                result.addAll(pageBlocks);
            } else {
                result.addAll(orderPage(pageBlocks));
            }
        }
        result.addAll(unpaginated);
        return List.copyOf(result);
    }

    private static boolean isLayoutTrustedPage(String docParser, List<ParsedBlock> pageBlocks) {
        boolean hasExplicitBlockParser = pageBlocks.stream()
                .anyMatch(b -> b.meta() != null && b.meta().parser() != null && !b.meta().parser().isBlank());
        if (hasExplicitBlockParser) {
            return pageBlocks.stream().allMatch(b -> {
                String p = b.meta() == null ? null : b.meta().parser();
                return ParserRouter.MINERU.equals(p) || ParserRouter.VLM.equals(p);
            });
        }
        return ParserRouter.MINERU.equals(docParser) || ParserRouter.VLM.equals(docParser);
    }

    private static List<ParsedBlock> orderPage(List<ParsedBlock> pageBlocks) {
        if (pageBlocks.size() <= 2) return pageBlocks;
        if (pageBlocks.stream().anyMatch(b -> !hasReliableCoords(b))) {
            return pageBlocks;
        }
        double pageWidth = pageBlocks.getFirst().positions().getFirst().pageSize().get(0);
        if (pageWidth <= 0) return pageBlocks;

        double mid = pageWidth * 0.5;
        var fullWidth = new ArrayList<ParsedBlock>();
        var leftCol = new ArrayList<ParsedBlock>();
        var rightCol = new ArrayList<ParsedBlock>();

        for (var block : pageBlocks) {
            var rect = unionRect(block.positions());
            double left = rect[0], right = rect[1];
            double width = right - left;
            // Full-width / cross-column header or banner spanning across the page center.
            if (width >= pageWidth * 0.55 || (left < mid * 0.85 && right > mid * 1.15)) {
                fullWidth.add(block);
            } else if (right <= mid * 1.05) {
                leftCol.add(block);
            } else if (left >= mid * 0.95) {
                rightCol.add(block);
            } else {
                fullWidth.add(block);
            }
        }

        // Only treat as two-column when BOTH columns have multiple non-trivial blocks with vertical overlap.
        if (leftCol.size() < 2 || rightCol.size() < 2 || !columnsVerticallyOverlap(leftCol, rightCol)) {
            return pageBlocks.stream()
                    .sorted(Comparator.comparingDouble(ReadingOrderNormalizer::top).thenComparingDouble(ReadingOrderNormalizer::left))
                    .toList();
        }

        // Partition by full-width horizontal bands (e.g. top title banner, mid section divider, bottom footer).
        fullWidth.sort(Comparator.comparingDouble(ReadingOrderNormalizer::top).thenComparingDouble(ReadingOrderNormalizer::left));
        leftCol.sort(Comparator.comparingDouble(ReadingOrderNormalizer::top).thenComparingDouble(ReadingOrderNormalizer::left));
        rightCol.sort(Comparator.comparingDouble(ReadingOrderNormalizer::top).thenComparingDouble(ReadingOrderNormalizer::left));

        var ordered = new ArrayList<ParsedBlock>(pageBlocks.size());
        double bandTop = Double.NEGATIVE_INFINITY;
        for (var banner : fullWidth) {
            double bannerTop = top(banner);
            appendBand(ordered, leftCol, rightCol, bandTop, bannerTop);
            ordered.add(banner);
            bandTop = bannerTop;
        }
        appendBand(ordered, leftCol, rightCol, bandTop, Double.POSITIVE_INFINITY);
        return ordered;
    }

    private static void appendBand(List<ParsedBlock> target, List<ParsedBlock> leftCol, List<ParsedBlock> rightCol,
                                   double fromTop, double toTop) {
        for (var b : leftCol) {
            double t = top(b);
            if (t >= fromTop && t < toTop) target.add(b);
        }
        for (var b : rightCol) {
            double t = top(b);
            if (t >= fromTop && t < toTop) target.add(b);
        }
    }

    private static boolean columnsVerticallyOverlap(List<ParsedBlock> leftCol, List<ParsedBlock> rightCol) {
        double leftMin = leftCol.stream().mapToDouble(ReadingOrderNormalizer::top).min().orElse(0);
        double leftMax = leftCol.stream().mapToDouble(ReadingOrderNormalizer::bottom).max().orElse(0);
        double rightMin = rightCol.stream().mapToDouble(ReadingOrderNormalizer::top).min().orElse(0);
        double rightMax = rightCol.stream().mapToDouble(ReadingOrderNormalizer::bottom).max().orElse(0);
        return Math.min(leftMax, rightMax) > Math.max(leftMin, rightMin);
    }

    private static boolean hasReliableCoords(ParsedBlock b) {
        if (b.positions() == null || b.positions().isEmpty()) return false;
        var pos = b.positions().getFirst();
        return pos.pageSize() != null && pos.pageSize().size() == 2
                && pos.pageSize().get(0) > 0 && pos.pageSize().get(1) > 0
                && pos.rect() != null && pos.rect().size() == 4;
    }

    private static Integer pageOf(ParsedBlock b) {
        if (b.page() != null && b.page() > 0) return b.page();
        return b.positions().isEmpty() ? null : b.positions().getFirst().page();
    }

    private static double[] unionRect(List<ChunkPosition> positions) {
        double left = Double.MAX_VALUE, right = -Double.MAX_VALUE, top = Double.MAX_VALUE, bottom = -Double.MAX_VALUE;
        for (var p : positions) {
            var r = p.rect();
            left = Math.min(left, r.get(0));
            right = Math.max(right, r.get(1));
            top = Math.min(top, r.get(2));
            bottom = Math.max(bottom, r.get(3));
        }
        return new double[]{left, right, top, bottom};
    }

    private static double top(ParsedBlock b) {
        return unionRect(b.positions())[2];
    }

    private static double bottom(ParsedBlock b) {
        return unionRect(b.positions())[3];
    }

    private static double left(ParsedBlock b) {
        return unionRect(b.positions())[0];
    }
}
