package com.ragworkbench.ingest;

import com.ragworkbench.contract.ChunkKind;
import com.ragworkbench.contract.ChunkPosition;
import com.ragworkbench.error.RagException;
import com.ragworkbench.ingest.pdf.PdfNativeTableExtractor;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.apache.pdfbox.util.Matrix;
import org.apache.pdfbox.util.Vector;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.IntStream;

@Component
public class PdfBoxParser {
    public static final String ROUTE = "pdfbox-native";
    private static final long MAX_PIXELS = 20_000_000;

    public ParsedDocument parse(byte[] bytes, List<Integer> pages) {
        try (var pdf = Loader.loadPDF(bytes)) {
            var selected = Set.copyOf(selectedPages(pdf.getNumberOfPages(), pages));
            var blocks = new GlyphStripper(selected).extract(pdf);
            return new ParsedDocument(ROUTE, pdf.getNumberOfPages(), blocks);
        } catch (IOException e) {
            throw invalidPdf();
        }
    }

    public List<List<Double>> pageSizes(byte[] bytes) {
        try (var pdf = Loader.loadPDF(bytes)) {
            var sizes = new ArrayList<List<Double>>(pdf.getNumberOfPages());
            for (var page : pdf.getPages()) sizes.add(Viewport.of(page).size());
            return List.copyOf(sizes);
        } catch (IOException e) {
            throw invalidPdf();
        }
    }

    static List<Integer> selectedPages(int count, List<Integer> pages) {
        if (pages == null) return IntStream.rangeClosed(1, count).boxed().toList();
        if (pages.stream().anyMatch(p -> p == null || p < 1 || p > count)) {
            throw new RagException("INVALID_PDF_PAGE", "PDF 页码超出范围。");
        }
        return pages.stream().distinct().sorted().toList();
    }

    public byte[] renderPage(byte[] pdfBytes, int pageNumber, int dpi) {
        if (dpi <= 0) throw new RagException("INVALID_DPI", "渲染 DPI 必须为正数。");
        try (var pdf = Loader.loadPDF(pdfBytes)) {
            selectedPages(pdf.getNumberOfPages(), List.of(pageNumber));
            var size = Viewport.of(pdf.getPage(pageNumber - 1)).size();
            double scale = dpi / 72.0;
            if (Math.ceil(size.get(0) * scale) * Math.ceil(size.get(1) * scale) > MAX_PIXELS) {
                throw new RagException("PDF_RENDER_TOO_LARGE", "PDF 页面超过渲染大小限制。");
            }
            var image = new PDFRenderer(pdf).renderImageWithDPI(pageNumber - 1, dpi);
            try (var out = new ByteArrayOutputStream()) {
                ImageIO.write(image, "png", out);
                return out.toByteArray();
            } finally {
                image.flush();
            }
        } catch (IOException e) {
            throw invalidPdf();
        }
    }

    /**
     * Render a single PDF page and crop strictly to the requested top-left pdf_points rect [left, right, top, bottom].
     * Honors page CropBox and rotation via PDFBox PDFRenderer so cropped PNG matches exact page coordinates.
     */
    public byte[] renderRegion(byte[] pdfBytes, int pageNumber, List<Double> rectTopLeftPt, int dpi, long maxRegionPixels) {
        if (dpi <= 0) throw new RagException("INVALID_DPI", "渲染 DPI 必须为正数。");
        if (rectTopLeftPt == null || rectTopLeftPt.size() != 4) {
            throw new RagException("INVALID_REGION_BBOX", "裁剪区域坐标无效。");
        }
        try (var pdf = Loader.loadPDF(pdfBytes)) {
            selectedPages(pdf.getNumberOfPages(), List.of(pageNumber));
            var size = Viewport.of(pdf.getPage(pageNumber - 1)).size();
            double pageW = size.get(0), pageH = size.get(1);
            double scale = dpi / 72.0;
            if (Math.ceil(pageW * scale) * Math.ceil(pageH * scale) > MAX_PIXELS) {
                throw new RagException("PDF_RENDER_TOO_LARGE", "PDF 页面超过渲染大小限制。");
            }
            var fullImage = new PDFRenderer(pdf).renderImageWithDPI(pageNumber - 1, dpi);
            try {
                double sx = fullImage.getWidth() / Math.max(1.0, pageW);
                double sy = fullImage.getHeight() / Math.max(1.0, pageH);
                int pad = 2;
                int x1 = Math.max(0, (int) Math.floor(rectTopLeftPt.get(0) * sx) - pad);
                int x2 = Math.min(fullImage.getWidth(), (int) Math.ceil(rectTopLeftPt.get(1) * sx) + pad);
                int y1 = Math.max(0, (int) Math.floor(rectTopLeftPt.get(2) * sy) - pad);
                int y2 = Math.min(fullImage.getHeight(), (int) Math.ceil(rectTopLeftPt.get(3) * sy) + pad);
                int w = Math.max(1, x2 - x1);
                int h = Math.max(1, y2 - y1);
                if (maxRegionPixels > 0 && (long) w * h > maxRegionPixels) {
                    throw new RagException("PDF_REGION_TOO_LARGE", "裁剪区域像素量超过限制。");
                }
                var sub = fullImage.getSubimage(x1, y1, w, h);
                try (var out = new ByteArrayOutputStream()) {
                    ImageIO.write(sub, "png", out);
                    return out.toByteArray();
                }
            } finally {
                fullImage.flush();
            }
        } catch (IOException e) {
            throw invalidPdf();
        }
    }

    public static boolean isCmapGarbled(List<ParsedBlock> blocks) {
        long total = 0, garbled = 0, meaningful = 0;
        for (var block : blocks) {
            for (int i = 0; i < block.text().length(); ) {
                int code = block.text().codePointAt(i);
                i += Character.charCount(code);
                if (Character.isWhitespace(code) && !badGlyph(code)) continue;
                total++;
                if (badGlyph(code)) garbled++;
                else if (Character.isLetterOrDigit(code)) meaningful++;
            }
        }
        return meaningful == 0 || garbled > total * .30;
    }

    private static boolean badGlyph(int code) {
        return code == 0xfffd || code == '□' || code <= 8 || code >= 0xe000 && code <= 0xf8ff;
    }

    private static RagException invalidPdf() {
        return new RagException("INVALID_PDF", "无法读取 PDF 文档。");
    }

    private record Point(double x, double y) {}

    private record Viewport(double width, double height, int rotation) {
        static Viewport of(PDPage page) {
            // PDFBox clips the inherited CropBox to the MediaBox in getCropBox().
            var crop = page.getCropBox();
            return new Viewport(crop.getWidth(), crop.getHeight(), page.getRotation());
        }

        List<Double> size() { return rotation % 180 == 0 ? List.of(width, height) : List.of(height, width); }

        Point point(double x, double y) {
            return switch (rotation) {
                case 90 -> new Point(y, x);
                case 180 -> new Point(width - x, y);
                case 270 -> new Point(height - y, width - x);
                default -> new Point(x, height - y);
            };
        }

        Box box(Point a, Point b, double nx, double ny, double ascent, double descent) {
            double left = Math.min(a.x, b.x) + Math.min(nx * ascent, nx * descent);
            double right = Math.max(a.x, b.x) + Math.max(nx * ascent, nx * descent);
            double top = Math.min(a.y, b.y) + Math.min(ny * ascent, ny * descent);
            double bottom = Math.max(a.y, b.y) + Math.max(ny * ascent, ny * descent);
            var size = size();
            var result = new Box(Math.max(0, left), Math.min(size.get(0), right),
                    Math.max(0, top), Math.min(size.get(1), bottom));
            return result.left < result.right && result.top < result.bottom ? result : null;
        }
    }

    private record Box(double left, double right, double top, double bottom) {
        Box union(Box other) {
            if (other == null) return this;
            return new Box(Math.min(left, other.left), Math.max(right, other.right),
                    Math.min(top, other.top), Math.max(bottom, other.bottom));
        }

        ChunkPosition position(int page, List<Double> size) {
            return new ChunkPosition(page, List.of(left, right, top, bottom), size);
        }
    }

    private record Glyph(String text, Box box, int orientation, double baseline, double start, double end, double height) {}

    private static final class GlyphStripper extends PDFTextStripper {
        private final List<Glyph> glyphs = new ArrayList<>();
        private final List<ParsedBlock> blocks = new ArrayList<>();
        private final Set<Integer> selected;
        private Viewport viewport;
        private double displacementX;
        private double displacementY;

        GlyphStripper(Set<Integer> selected) {
            this.selected = selected;
            setShouldSeparateByBeads(false);
        }

        List<ParsedBlock> extract(PDDocument pdf) throws IOException {
            writeText(pdf, java.io.Writer.nullWriter());
            return List.copyOf(blocks);
        }

        @Override
        public void processPage(PDPage page) throws IOException {
            if (selected.contains(getCurrentPageNo())) super.processPage(page);
        }

        @Override
        protected void startPage(PDPage page) {
            viewport = Viewport.of(page);
            glyphs.clear();
        }

        @Override
        protected void endPage(PDPage page) {
            int number = getCurrentPageNo();
            var size = viewport.size();
            glyphs.removeIf(glyph -> {
                if (glyph.end > glyph.start) return glyph.box == null;
                double along = (glyph.orientation & 1) == 0 ? glyph.start : -glyph.start;
                boolean vertical = glyph.orientation >= 2;
                return along < 0 || along > size.get(vertical ? 1 : 0)
                        || glyph.baseline < 0 || glyph.baseline > size.get(vertical ? 0 : 1);
            });
            var positioned = new ArrayList<PdfNativeTableExtractor.PositionedGlyph>(glyphs.size());
            for (int i = 0; i < glyphs.size(); i++) {
                var g = glyphs.get(i);
                double l, r, t, b;
                if (g.box != null) {
                    l = g.box.left;
                    r = g.box.right;
                    t = g.box.top;
                    b = g.box.bottom;
                } else {
                    double along = (g.orientation & 1) == 0 ? g.start : -g.start;
                    boolean vertical = g.orientation >= 2;
                    l = r = vertical ? g.baseline : along;
                    t = b = vertical ? along : g.baseline;
                }
                positioned.add(new PdfNativeTableExtractor.PositionedGlyph(
                        i, g.text, l, r, t, b, g.orientation, g.baseline, g.start, g.end, g.height));
            }
            var tableResult = PdfNativeTableExtractor.extract(page, number, size, positioned);
            var consumed = tableResult.consumedGlyphIndices();

            List<Glyph> textGlyphs;
            if (consumed.isEmpty()) {
                textGlyphs = glyphs;
            } else {
                textGlyphs = new ArrayList<>(Math.max(0, glyphs.size() - consumed.size()));
                for (int i = 0; i < glyphs.size(); i++) {
                    if (!consumed.contains(i)) textGlyphs.add(glyphs.get(i));
                }
            }

            List<List<Glyph>> lines = new ArrayList<>();
            textGlyphs.sort(Comparator.comparingInt(Glyph::orientation).thenComparingDouble(Glyph::baseline)
                    .thenComparingDouble(Glyph::start));
            List<Glyph> line = null;
            Glyph anchor = null;
            for (var glyph : textGlyphs) {
                if (anchor == null || glyph.orientation != anchor.orientation
                        || Math.abs(glyph.baseline - anchor.baseline) > .65 * Math.max(anchor.height, glyph.height)) {
                    line = new ArrayList<>();
                    lines.add(line);
                    anchor = glyph;
                }
                line.add(glyph);
            }
            var orderedLines = lines.stream().map(run -> line(run, number, size)).filter(Objects::nonNull)
                    .sorted(Comparator.comparingDouble(GlyphStripper::top).thenComparingDouble(GlyphStripper::left)).toList();
            var pageBlocks = new ArrayList<ParsedBlock>(orderedLines.size() + tableResult.tableBlocks().size());
            for (int i = 0; i < orderedLines.size(); i++) {
                var block = orderedLines.get(i);
                pageBlocks.add(new ParsedBlock("p" + number + "-line" + i, ChunkKind.TEXT, block.text(),
                        block.positions(), List.of(), number, block.charHeight(), null, null, false, null));
            }
            if (!tableResult.tableBlocks().isEmpty()) {
                pageBlocks.addAll(tableResult.tableBlocks());
                pageBlocks.sort(Comparator.comparingDouble(GlyphStripper::top).thenComparingDouble(GlyphStripper::left));
            }
            blocks.addAll(pageBlocks);
        }

        @Override
        protected void showGlyph(Matrix matrix, PDFont font, int code, Vector displacement) throws IOException {
            displacementX = displacement.getX();
            displacementY = displacement.getY();
            int before = glyphs.size();
            super.showGlyph(matrix, font, code, displacement);
            if (glyphs.size() == before) {
                // The legacy stripper drops unmapped CID glyphs. Retain their geometric presence.
                var crop = getCurrentPage().getCropBox();
                var relative = matrix.clone();
                relative.setValue(2, 0, matrix.getTranslateX() - crop.getLowerLeftX());
                relative.setValue(2, 1, matrix.getTranslateY() - crop.getLowerLeftY());
                collect(relative, font, "�");
            }
        }

        @Override
        protected void processTextPosition(TextPosition position) {
            collect(position.getTextMatrix(), position.getFont(), position.getUnicode());
        }

        private void collect(Matrix m, PDFont font, String text) {
            double x = m.getTranslateX(), y = m.getTranslateY();
            boolean vertical = font.isVertical();
            double alongX = vertical ? -m.getShearX() : m.getScaleX();
            double alongY = vertical ? -m.getScaleY() : m.getShearY();
            double normalX = vertical ? m.getScaleX() : m.getShearX();
            double normalY = vertical ? m.getShearY() : m.getScaleY();
            double advance = Math.abs(vertical ? displacementY : displacementX);
            var start = viewport.point(x, y);
            var direction = viewport.point(x + alongX, y + alongY);
            var end = viewport.point(x + alongX * advance, y + alongY * advance);
            var normal = viewport.point(x + normalX, y + normalY);
            double height = Math.max(1, Math.hypot(normalX, normalY));
            var descriptor = font.getFontDescriptor();
            double ascent = descriptor == null ? .8 : descriptor.getAscent() / 1000d;
            double descent = descriptor == null ? -.2 : descriptor.getDescent() / 1000d;
            if (!(ascent > 0 && ascent <= 1.7 && descent <= 0 && descent >= -.8 && ascent - descent >= .5)) {
                ascent = .8;
                descent = -.2;
            }
            var box = viewport.box(start, end, normal.x - start.x, normal.y - start.y, ascent, descent);
            double dx = direction.x - start.x, dy = direction.y - start.y;
            boolean viewportVertical = Math.abs(dy) > Math.abs(dx);
            int sign = (viewportVertical ? dy : dx) < 0 ? -1 : 1;
            int orientation = (viewportVertical ? 2 : 0) + (sign < 0 ? 1 : 0);
            glyphs.add(new Glyph(text, box, orientation, viewportVertical ? start.x : start.y,
                    sign * (viewportVertical ? start.y : start.x), sign * (viewportVertical ? end.y : end.x), height));
        }

        private static ParsedBlock line(List<Glyph> line, int page, List<Double> size) {
            line.sort(Comparator.comparingDouble(Glyph::start));
            var positions = new ArrayList<ChunkPosition>();
            var text = new StringBuilder();
            Glyph previous = null;
            Box segment = null;
            for (var glyph : line) {
                if (glyph.text.isBlank() && glyph.text.codePoints().noneMatch(PdfBoxParser::badGlyph)) {
                    if (!text.isEmpty() && !Character.isWhitespace(text.charAt(text.length() - 1))) text.append(' ');
                    continue;
                }
                if (previous != null && glyph.text.equals(previous.text) && glyph.start == previous.start
                        && glyph.baseline == previous.baseline) continue;
                double gap = previous == null ? 0 : glyph.start - previous.end;
                if (gap > 1.5 * glyph.height && segment != null) {
                    positions.add(segment.position(page, size));
                    segment = null;
                }
                if (gap > .2 * glyph.height && !text.isEmpty() && !Character.isWhitespace(text.charAt(text.length() - 1))) {
                    text.append(' ');
                }
                text.append(glyph.text);
                segment = segment == null ? glyph.box : segment.union(glyph.box);
                previous = glyph;
            }
            if (segment != null) positions.add(segment.position(page, size));
            if (text.toString().isBlank() || previous == null) return null;
            return new ParsedBlock("", ChunkKind.TEXT, text.toString().strip(), PositionUtils.mergePositions(positions),
                    List.of(), page, previous.height, null, null, false, null);
        }

        private static double top(ParsedBlock b) {
            return b.positions().isEmpty() ? Double.MAX_VALUE : b.positions().getFirst().rect().get(2);
        }

        private static double left(ParsedBlock b) {
            return b.positions().isEmpty() ? Double.MAX_VALUE : b.positions().getFirst().rect().get(0);
        }
    }
}
