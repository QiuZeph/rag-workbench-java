package com.ragworkbench.ingest.pdf;

import com.ragworkbench.config.PdfRoutingProperties;
import com.ragworkbench.error.RagException;
import com.ragworkbench.ingest.ParsedBlock;
import com.ragworkbench.ingest.pdf.PdfPageInspection.SmallRegionCandidate;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.contentstream.PDFGraphicsStreamEngine;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.util.Matrix;

import java.awt.geom.Point2D;
import java.io.IOException;
import java.util.*;

/**
 * Lightweight PDFBox-based page prechecker:
 * Inspects actual drawn images (via PDFGraphicsStreamEngine + CTM, including Form XObjects & inline images)
 * combined with native text & garbled character statistics.
 *
 * Key refinement for small critical images:
 * - Preserves every drawn image region and its exact top-left bbox before decorative filtering.
 * - Filters genuine header/footer logos, semi-transparent watermarks, and micro-icons/rules.
 * - NEVER discards opaque body-area small images (even if repeated across pages, e.g. repeated important notices)
 *   purely because their area is below the full-page mixed threshold; preserves them as SmallRegionCandidates
 *   for cropped region VLM OCR!
 */
public final class PdfPagePrechecker {
    private static final int COVERAGE_GRID = 50;

    private PdfPagePrechecker() {}

    public static List<PdfPageInspection> inspect(byte[] pdfBytes, List<Integer> selectedPages,
                                                  List<ParsedBlock> nativeBlocks, PdfRoutingProperties config) {
        PdfRoutingProperties props = config == null ? PdfRoutingProperties.defaults() : config;
        var blocksByPage = new HashMap<Integer, List<ParsedBlock>>();
        if (nativeBlocks != null) {
            for (var block : nativeBlocks) {
                Integer page = block.page();
                if (page == null && !block.positions().isEmpty()) {
                    page = block.positions().getFirst().page();
                }
                if (page != null) {
                    blocksByPage.computeIfAbsent(page, k -> new ArrayList<>()).add(block);
                }
            }
        }

        try (var pdf = Loader.loadPDF(pdfBytes)) {
            int totalPages = pdf.getNumberOfPages();
            List<Integer> pages = (selectedPages == null || selectedPages.isEmpty())
                    ? java.util.stream.IntStream.rangeClosed(1, totalPages).boxed().toList()
                    : selectedPages.stream().distinct().sorted().toList();

            // Pass 1: collect actual drawn image geometry per page.
            var rawByPage = new LinkedHashMap<Integer, PageDrawSummary>();
            var fingerprintPagePresence = new HashMap<String, Set<Integer>>();
            for (int pageNo : pages) {
                if (pageNo < 1 || pageNo > totalPages) continue;
                PDPage page = pdf.getPage(pageNo - 1);
                var collector = new DrawnImageCollector(page, props.decorativeEdgeBandRatio());
                collector.collect();
                rawByPage.put(pageNo, new PageDrawSummary(collector.pageWidth, collector.pageHeight, collector.images));
                for (var img : collector.images) {
                    fingerprintPagePresence.computeIfAbsent(img.fingerprint, k -> new HashSet<>()).add(pageNo);
                }
            }

            // Identify cross-page repeated edge-band header/footer logos on multi-page PDFs (>= 3 pages).
            // NOTE: Repeated images in the BODY area (e.g. important restriction banners) are NOT filtered here!
            var repeatedEdgeFingerprints = new HashSet<String>();
            if (pages.size() >= 3) {
                for (var entry : fingerprintPagePresence.entrySet()) {
                    double ratio = (double) entry.getValue().size() / pages.size();
                    if (ratio >= props.repeatedDecorativeMinPageRatio()) {
                        repeatedEdgeFingerprints.add(entry.getKey());
                    }
                }
            }

            // Pass 2: classify decorative vs large content images vs suspicious small body regions.
            var inspections = new ArrayList<PdfPageInspection>(pages.size());
            for (var entry : rawByPage.entrySet()) {
                int pageNo = entry.getKey();
                var summary = entry.getValue();
                var textStats = textStats(blocksByPage.getOrDefault(pageNo, List.of()));
                inspections.add(classifyPage(pageNo, summary, textStats, repeatedEdgeFingerprints, props));
            }
            return List.copyOf(inspections);
        } catch (IOException e) {
            throw new RagException("INVALID_PDF", "无法读取 PDF 文档。");
        }
    }

    private static PdfPageInspection classifyPage(int pageNo, PageDrawSummary summary, TextStats text,
                                                  Set<String> repeatedEdgeFingerprints, PdfRoutingProperties props) {
        double pageW = summary.width;
        double pageH = summary.height;
        var contentImages = new ArrayList<DrawnImage>();
        var smallRegions = new ArrayList<SmallRegionCandidate>();
        int decorativeCount = 0;
        var decorativeReasons = new LinkedHashSet<String>();

        for (var img : summary.images) {
            String decReason = decorativeReason(img, repeatedEdgeFingerprints, props);
            if (decReason != null) {
                decorativeCount++;
                decorativeReasons.add(decReason);
            } else if (isSmallBodyRegion(img, props)) {
                smallRegions.add(new SmallRegionCandidate(
                        List.of(round2(img.left), round2(img.right), round2(img.top), round2(img.bottom)),
                        round4(img.areaRatio), img.pixelWidth, img.pixelHeight, round2(img.alpha),
                        img.inEdgeBand, img.fingerprint,
                        String.format(Locale.ROOT, "正文区小面积非装饰图（%.1f%%，%dx%d px），纳入区域 OCR 候选",
                                img.areaRatio * 100.0, img.pixelWidth, img.pixelHeight)));
            } else {
                contentImages.add(img);
            }
        }

        double unionCoverage = computeUnionCoverage(contentImages, pageW, pageH);
        double maxSingleCoverage = contentImages.stream().mapToDouble(i -> i.areaRatio).max().orElse(0.0);
        List<Double> unionBbox = unionBbox(contentImages);

        double garbledRatio = text.nonWhitespace == 0 ? 0.0 : (double) text.garbled / text.nonWhitespace;
        var reasons = new ArrayList<String>();
        PdfPageType pageType;

        if (text.nonWhitespace > 0 && (garbledRatio > props.garbledRatioThreshold() || text.meaningful == 0)) {
            pageType = PdfPageType.GARBLED_TEXT;
            reasons.add(String.format(Locale.ROOT, "原生文本乱码比例 %.1f%%（有效字数 %d），疑似字体/CMap 映射异常",
                    garbledRatio * 100.0, text.meaningful));
        } else if ((unionCoverage >= props.fullPageImageCoverageRatio() && text.meaningful < props.minTextCharsForPureText())
                || unionCoverage >= props.dominantScanImageCoverageRatio()) {
            pageType = PdfPageType.SCANNED;
            reasons.add(String.format(Locale.ROOT, "页面主体为大幅扫描图（内容图覆盖 %.1f%%，原生有效字数 %d）",
                    unionCoverage * 100.0, text.meaningful));
        } else if (text.meaningful < props.minTextCharsForPureText()) {
            if (!contentImages.isEmpty() && (unionCoverage >= props.mixedImageMinCoverageRatio()
                    || maxSingleCoverage >= props.singleContentImageMinCoverageRatio())) {
                pageType = PdfPageType.SCANNED;
                reasons.add(String.format(Locale.ROOT, "原生有效字数不足（%d < %d）且存在 %d 张非装饰内容图（覆盖 %.1f%%）",
                        text.meaningful, props.minTextCharsForPureText(), contentImages.size(), unionCoverage * 100.0));
            } else {
                pageType = PdfPageType.BLANK_OR_LOW_TEXT;
                reasons.add(String.format(Locale.ROOT, "页面有效字数极少（%d）且无明显内容图片", text.meaningful));
            }
        } else if (!contentImages.isEmpty() && (unionCoverage >= props.mixedImageMinCoverageRatio()
                || maxSingleCoverage >= props.singleContentImageMinCoverageRatio())) {
            pageType = PdfPageType.MIXED_TEXT_IMAGE;
            reasons.add(String.format(Locale.ROOT,
                    "页面包含正常正文（%d 字）同时检测到 %d 张非装饰内容图片（合计覆盖 %.1f%%，单图最大 %.1f%%），存在图内表格/规则漏识别风险",
                    text.meaningful, contentImages.size(), unionCoverage * 100.0, maxSingleCoverage * 100.0));
        } else {
            pageType = PdfPageType.PURE_TEXT;
            if (!smallRegions.isEmpty()) {
                reasons.add(String.format(Locale.ROOT, "纯文本正文（%d 字）包含 %d 处小面积可疑业务图区域，触发局部裁剪 OCR 核查",
                        text.meaningful, smallRegions.size()));
            } else if (decorativeCount > 0) {
                reasons.add(String.format(Locale.ROOT, "原生有效字数 %d，已过滤 %d 张装饰性图片（%s）",
                        text.meaningful, decorativeCount, String.join("/", decorativeReasons)));
            } else {
                reasons.add(String.format(Locale.ROOT, "纯文本页面（有效字数 %d，无非装饰内容图片）", text.meaningful));
            }
        }

        return new PdfPageInspection(
                pageNo, round2(pageW), round2(pageH), pageType,
                text.meaningful, text.nonWhitespace, text.garbled, round4(garbledRatio),
                summary.images.size(), contentImages.size(), decorativeCount,
                round4(unionCoverage), round4(maxSingleCoverage), unionBbox, reasons,
                null, null, false, null, smallRegions, 0, List.of());
    }

    private static boolean isSmallBodyRegion(DrawnImage img, PdfRoutingProperties props) {
        if (img.inEdgeBand) return false;
        double w = img.right - img.left;
        double h = img.bottom - img.top;
        return img.areaRatio >= props.regionMinAreaRatio()
                && img.areaRatio < props.singleContentImageMinCoverageRatio()
                && Math.min(w, h) >= props.regionMinDimensionPt();
    }

    private static String decorativeReason(DrawnImage img, Set<String> repeatedEdgeFingerprints,
                                           PdfRoutingProperties props) {
        // 1. Semi-transparent watermark
        if (img.alpha <= props.watermarkMaxAlpha()) {
            return "半透明水印";
        }
        double w = img.right - img.left;
        double h = img.bottom - img.top;
        // 2. Thin decorative divider line
        if (img.aspectRatio >= props.decorativeMaxAspectRatio() && img.areaRatio <= props.decorativeEdgeMaxAreaRatio()) {
            return "细长装饰线";
        }
        // 3. Repeated header/footer logo strictly in the edge band (NEVER drop repeated body notices!)
        if (img.inEdgeBand && repeatedEdgeFingerprints.contains(img.fingerprint)
                && img.areaRatio <= props.repeatedDecorativeMaxAreaRatio()) {
            return "跨页重复页眉页脚Logo";
        }
        // 4. Small logo in top/bottom header-footer band
        if (img.inEdgeBand && img.areaRatio <= props.decorativeEdgeMaxAreaRatio()) {
            return "页眉页脚Logo";
        }
        // 5. Micro-icon below both small-region dimension and area thresholds
        if (Math.min(w, h) < props.regionMinDimensionPt() && img.areaRatio <= props.decorativeEdgeMaxAreaRatio()) {
            return "小图标/分隔线";
        }
        if (img.areaRatio < props.regionMinAreaRatio()) {
            return "极小装饰图";
        }
        return null;
    }

    private static double computeUnionCoverage(List<DrawnImage> images, double pageW, double pageH) {
        if (images.isEmpty() || pageW <= 0 || pageH <= 0) return 0.0;
        if (images.size() == 1) {
            return Math.min(1.0, Math.max(0.0, images.getFirst().areaRatio));
        }
        boolean[][] grid = new boolean[COVERAGE_GRID][COVERAGE_GRID];
        int covered = 0;
        for (var img : images) {
            int x0 = Math.max(0, Math.min(COVERAGE_GRID - 1, (int) Math.floor(img.left / pageW * COVERAGE_GRID)));
            int x1 = Math.max(0, Math.min(COVERAGE_GRID - 1, (int) Math.ceil(img.right / pageW * COVERAGE_GRID) - 1));
            int y0 = Math.max(0, Math.min(COVERAGE_GRID - 1, (int) Math.floor(img.top / pageH * COVERAGE_GRID)));
            int y1 = Math.max(0, Math.min(COVERAGE_GRID - 1, (int) Math.ceil(img.bottom / pageH * COVERAGE_GRID) - 1));
            for (int y = y0; y <= y1; y++) {
                for (int x = x0; x <= x1; x++) {
                    if (!grid[y][x]) {
                        grid[y][x] = true;
                        covered++;
                    }
                }
            }
        }
        return (double) covered / (COVERAGE_GRID * COVERAGE_GRID);
    }

    private static List<Double> unionBbox(List<DrawnImage> images) {
        if (images.isEmpty()) return List.of();
        double l = Double.MAX_VALUE, r = -Double.MAX_VALUE, t = Double.MAX_VALUE, b = -Double.MAX_VALUE;
        for (var img : images) {
            l = Math.min(l, img.left);
            r = Math.max(r, img.right);
            t = Math.min(t, img.top);
            b = Math.max(b, img.bottom);
        }
        return l < r && t < b ? List.of(round2(l), round2(r), round2(t), round2(b)) : List.of();
    }

    private record TextStats(long nonWhitespace, long garbled, long meaningful) {}

    private static TextStats textStats(List<ParsedBlock> blocks) {
        long nonWs = 0, garbled = 0, meaningful = 0;
        for (var block : blocks) {
            String text = block.text();
            if (text == null) continue;
            for (int i = 0; i < text.length(); ) {
                int cp = text.codePointAt(i);
                i += Character.charCount(cp);
                boolean bad = cp == 0xFFFD || cp == '□' || cp <= 8 || (cp >= 0xE000 && cp <= 0xF8FF);
                if (Character.isWhitespace(cp) && !bad) continue;
                nonWs++;
                if (bad) garbled++;
                else if (Character.isLetterOrDigit(cp)) meaningful++;
            }
        }
        return new TextStats(nonWs, garbled, meaningful);
    }

    private record PageDrawSummary(double width, double height, List<DrawnImage> images) {}

    private record DrawnImage(double left, double right, double top, double bottom,
                              double areaRatio, double aspectRatio, double alpha,
                              boolean inEdgeBand, int pixelWidth, int pixelHeight, String fingerprint) {}

    private static final class DrawnImageCollector extends PDFGraphicsStreamEngine {
        private final double cropX;
        private final double cropY;
        private final double cropW;
        private final double cropH;
        private final int rotation;
        private final double edgeBandRatio;
        final double pageWidth;
        final double pageHeight;
        final List<DrawnImage> images = new ArrayList<>();

        DrawnImageCollector(PDPage page, double edgeBandRatio) {
            super(page);
            var crop = page.getCropBox();
            this.cropX = crop.getLowerLeftX();
            this.cropY = crop.getLowerLeftY();
            this.cropW = crop.getWidth();
            this.cropH = crop.getHeight();
            this.rotation = page.getRotation();
            this.edgeBandRatio = edgeBandRatio;
            this.pageWidth = rotation % 180 == 0 ? cropW : cropH;
            this.pageHeight = rotation % 180 == 0 ? cropH : cropW;
        }

        void collect() throws IOException {
            processPage(getPage());
        }

        @Override
        public void drawImage(PDImage pdImage) {
            if (pdImage == null || pageWidth <= 0 || pageHeight <= 0) return;
            Matrix ctm = getGraphicsState().getCurrentTransformationMatrix();
            Point2D p00 = ctm.transformPoint(0, 0);
            Point2D p10 = ctm.transformPoint(1, 0);
            Point2D p01 = ctm.transformPoint(0, 1);
            Point2D p11 = ctm.transformPoint(1, 1);

            double minX = Double.MAX_VALUE, maxX = -Double.MAX_VALUE;
            double minY = Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
            for (var pt : new Point2D[]{p00, p10, p01, p11}) {
                double[] vp = toViewport(pt.getX() - cropX, pt.getY() - cropY);
                minX = Math.min(minX, vp[0]);
                maxX = Math.max(maxX, vp[0]);
                minY = Math.min(minY, vp[1]);
                maxY = Math.max(maxY, vp[1]);
            }
            double left = Math.max(0.0, minX);
            double right = Math.min(pageWidth, maxX);
            double top = Math.max(0.0, minY);
            double bottom = Math.min(pageHeight, maxY);
            double w = right - left;
            double h = bottom - top;
            if (w <= 0.5 || h <= 0.5) return;

            double areaRatio = (w * h) / (pageWidth * pageHeight);
            double aspectRatio = Math.max(w / h, h / w);
            double alpha = getGraphicsState().getNonStrokeAlphaConstant();
            boolean inEdgeBand = bottom <= pageHeight * edgeBandRatio || top >= pageHeight * (1.0 - edgeBandRatio);
            int pw = pdImage.getWidth();
            int ph = pdImage.getHeight();
            long posBucketX = Math.round(left / Math.max(1.0, pageWidth) * 20.0);
            long posBucketY = Math.round(top / Math.max(1.0, pageHeight) * 20.0);
            String objectKey = pdImage instanceof PDImageXObject xobj
                    ? "xobj:" + pw + "x" + ph + ":" + xobj.getSuffix()
                    : "inline:" + pw + "x" + ph;
            String fingerprint = objectKey + "@" + posBucketX + "," + posBucketY;

            images.add(new DrawnImage(left, right, top, bottom, areaRatio, aspectRatio, alpha,
                    inEdgeBand, pw, ph, fingerprint));
        }

        private double[] toViewport(double x, double y) {
            return switch (rotation) {
                case 90 -> new double[]{y, x};
                case 180 -> new double[]{cropW - x, y};
                case 270 -> new double[]{cropH - y, cropW - x};
                default -> new double[]{x, cropH - y};
            };
        }

        @Override public void appendRectangle(Point2D p0, Point2D p1, Point2D p2, Point2D p3) {}
        @Override public void clip(int windingRule) {}
        @Override public void moveTo(float x, float y) {}
        @Override public void lineTo(float x, float y) {}
        @Override public void curveTo(float x1, float y1, float x2, float y2, float x3, float y3) {}
        @Override public Point2D getCurrentPoint() { return new Point2D.Float(0, 0); }
        @Override public void closePath() {}
        @Override public void endPath() {}
        @Override public void strokePath() {}
        @Override public void fillPath(int windingRule) {}
        @Override public void fillAndStrokePath(int windingRule) {}
        @Override public void shadingFill(COSName shadingName) {}
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
