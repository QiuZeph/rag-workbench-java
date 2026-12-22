package com.ragworkbench.ingest;

import com.ragworkbench.config.PreprocessReviewProperties;
import com.ragworkbench.contract.ChunkKind;
import com.ragworkbench.contract.PipelineType;
import com.ragworkbench.ingest.pdf.PdfNativeTableExtractor;
import com.ragworkbench.ingest.quality.DocumentQualityChecker;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.util.HashMap;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class PdfNativeTableExtractorTest {
    private final PdfBoxParser parser = new PdfBoxParser();

    @Test
    void extractsStrokedRegularTableWithEmptyCellsAndPreservesSurroundingTextOrder() throws Exception {
        byte[] bytes;
        try (var doc = new PDDocument()) {
            var page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            var font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            try (var cs = new PDPageContentStream(doc, page)) {
                drawText(cs, font, 12, 60, 760, "Intro paragraph before table.");

                // 3x3 stroked grid: x = [60, 180, 320, 460], pdf-y = [700, 675, 650, 625]
                float[] xs = {60, 180, 320, 460};
                float[] ys = {700, 675, 650, 625};
                cs.setLineWidth(1f);
                for (float y : ys) {
                    cs.moveTo(xs[0], y);
                    cs.lineTo(xs[3], y);
                    cs.stroke();
                }
                for (float x : xs) {
                    cs.moveTo(x, ys[3]);
                    cs.lineTo(x, ys[0]);
                    cs.stroke();
                }
                drawText(cs, font, 10, 68, 684, "Item");
                drawText(cs, font, 10, 188, 684, "Qty");
                drawText(cs, font, 10, 328, 684, "Note");

                drawText(cs, font, 10, 68, 659, "Widget A");
                drawText(cs, font, 10, 188, 659, "10");
                // cell (1, 2) intentionally empty

                drawText(cs, font, 10, 68, 634, "Widget B");
                drawText(cs, font, 10, 188, 634, "25");
                drawText(cs, font, 10, 328, 634, "Priority");

                drawText(cs, font, 12, 60, 580, "Closing note after table.");
            }
            bytes = save(doc);
        }

        var parsed = parser.parse(bytes, null);
        assertThat(parsed.blocks()).hasSize(3);
        assertThat(parsed.blocks().get(0).kind()).isEqualTo(ChunkKind.TEXT);
        assertThat(parsed.blocks().get(0).text()).contains("Intro paragraph");
        assertThat(parsed.blocks().get(1).kind()).isEqualTo(ChunkKind.TABLE);
        assertThat(parsed.blocks().get(1).needsReview()).isFalse();
        assertThat(parsed.blocks().get(1).rows()).containsExactly(
                List.of("Item", "Qty", "Note"),
                List.of("Widget A", "10", ""),
                List.of("Widget B", "25", "Priority")
        );
        assertThat(parsed.blocks().get(2).kind()).isEqualTo(ChunkKind.TEXT);
        assertThat(parsed.blocks().get(2).text()).contains("Closing note");

        // End-to-end check through Chunker + DocumentQualityChecker.
        var docItem = Phase2Fixtures.document(PipelineType.GENERAL_SECTION);
        var chunks = Chunker.chunkBlocks(docItem, parsed.blocks(), null, List.of(), new HashMap<>());
        assertThat(chunks.stream().filter(c -> c.kind() == ChunkKind.TABLE)).singleElement().satisfies(chunk -> {
            assertThat(chunk.content()).contains("| Item | Qty | Note |");
            assertThat(chunk.positions()).isNotEmpty();
            assertThat(PositionUtils.valid(chunk.positions().getFirst())).isTrue();
        });
        var quality = new DocumentQualityChecker(PreprocessReviewProperties.defaults())
                .check(docItem, null, parsed.blocks(), chunks, false, false);
        assertThat(quality.report().hasErrors()).isFalse();
        assertThat(quality.report().hasOpenReviewIssues()).isFalse();
    }

    @Test
    void extractsThinFilledBarGridWithShadedHeaderBackground() throws Exception {
        byte[] bytes;
        try (var doc = new PDDocument()) {
            var page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            var font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            try (var cs = new PDPageContentStream(doc, page)) {
                // Shaded blue header fill (wide box must NOT confuse grid detector).
                cs.setNonStrokingColor(new Color(135, 206, 250));
                cs.addRect(50, 680, 400, 20);
                cs.fill();

                // Thin filled black rule bars (common in Word/WPS/ReportLab exports).
                cs.setNonStrokingColor(Color.BLACK);
                float[] ys = {700, 680, 660, 640};
                float[] xs = {50, 220, 450};
                for (float y : ys) {
                    cs.addRect(50, y - 0.5f, 400, 1.0f);
                    cs.fill();
                }
                for (float x : xs) {
                    cs.addRect(x - 0.5f, 640, 1.0f, 60);
                    cs.fill();
                }

                drawText(cs, font, 10, 58, 686, "Site");
                drawText(cs, font, 10, 228, 686, "URL");
                drawText(cs, font, 10, 58, 666, "GitHub");
                drawText(cs, font, 10, 228, 666, "https://github.com");
                drawText(cs, font, 10, 58, 646, "arXiv");
                drawText(cs, font, 10, 228, 646, "https://arxiv.org");
            }
            bytes = save(doc);
        }

        var parsed = parser.parse(bytes, null);
        assertThat(parsed.blocks()).singleElement().satisfies(table -> {
            assertThat(table.kind()).isEqualTo(ChunkKind.TABLE);
            assertThat(table.rows()).containsExactly(
                    List.of("Site", "URL"),
                    List.of("GitHub", "https://github.com"),
                    List.of("arXiv", "https://arxiv.org")
            );
        });
    }

    @Test
    void reconstructsRowSpanAndColSpanInRowsAndHtml() throws Exception {
        byte[] bytes;
        try (var doc = new PDDocument()) {
            var page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            var font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            try (var cs = new PDPageContentStream(doc, page)) {
                // 3x3 grid with colspan on (0,1..2) and rowspan on (1..2, 0).
                float[] xs = {60, 180, 300, 420};
                float[] ys = {700, 675, 650, 625};
                cs.setLineWidth(1f);
                // Top and bottom full lines, middle horizontal lines skipping col 0 between rows 1 and 2.
                drawLine(cs, xs[0], ys[0], xs[3], ys[0]);
                drawLine(cs, xs[0], ys[1], xs[3], ys[1]);
                drawLine(cs, xs[1], ys[2], xs[3], ys[2]); // col 0 merged vertically across rows 1..2
                drawLine(cs, xs[0], ys[3], xs[3], ys[3]);
                // Vertical lines: x=300 skips row 0 (colspan across cols 1..2).
                drawLine(cs, xs[0], ys[3], xs[0], ys[0]);
                drawLine(cs, xs[1], ys[3], xs[1], ys[0]);
                drawLine(cs, xs[2], ys[3], xs[2], ys[1]);
                drawLine(cs, xs[3], ys[3], xs[3], ys[0]);

                drawText(cs, font, 10, 68, 684, "Group");
                drawText(cs, font, 10, 210, 684, "Metrics");
                drawText(cs, font, 10, 68, 646, "Alpha");
                drawText(cs, font, 10, 188, 659, "Q1");
                drawText(cs, font, 10, 308, 659, "100");
                drawText(cs, font, 10, 188, 634, "Q2");
                drawText(cs, font, 10, 308, 634, "120");
            }
            bytes = save(doc);
        }

        var parsed = parser.parse(bytes, null);
        assertThat(parsed.blocks()).singleElement().satisfies(table -> {
            assertThat(table.kind()).isEqualTo(ChunkKind.TABLE);
            assertThat(table.needsReview()).isTrue();
            assertThat(table.rows()).containsExactly(
                    List.of("Group", "Metrics", ""),
                    List.of("Alpha", "Q1", "100"),
                    List.of("", "Q2", "120")
            );
            assertThat(table.meta().tableHtml()).contains("colspan=\"2\"").contains("rowspan=\"2\"");
        });
    }

    @Test
    void rejectsCalloutBoxHeaderDividerAndEmptyFormGrid() throws Exception {
        byte[] bytes;
        try (var doc = new PDDocument()) {
            var page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            var font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            try (var cs = new PDPageContentStream(doc, page)) {
                // 1. Isolated header divider line.
                drawLine(cs, 50, 790, 540, 790);
                drawText(cs, font, 10, 50, 796, "Running header");

                // 2. Single boxed callout (1x1 rectangle).
                cs.addRect(50, 710, 300, 40);
                cs.stroke();
                drawText(cs, font, 10, 60, 728, "Important callout inside one box");

                // 3. Open L-shaped chart axes.
                drawLine(cs, 60, 580, 60, 660);
                drawLine(cs, 60, 580, 260, 580);
                drawText(cs, font, 10, 70, 600, "Chart axis label");

                // 4. Empty 2x2 form input boxes (labels outside, only 1 cell filled -> fails occupancy gate).
                float[] xs = {180, 280, 380};
                float[] ys = {520, 500, 480};
                for (float y : ys) drawLine(cs, xs[0], y, xs[2], y);
                for (float x : xs) drawLine(cs, x, ys[2], x, ys[0]);
                drawText(cs, font, 10, 60, 506, "First Name:");
                drawText(cs, font, 10, 188, 506, "Alice");
            }
            bytes = save(doc);
        }

        var parsed = parser.parse(bytes, null);
        assertThat(parsed.blocks()).isNotEmpty();
        assertThat(parsed.blocks()).allSatisfy(b -> assertThat(b.kind()).isEqualTo(ChunkKind.TEXT));
    }

    @Test
    void respectsCropBoxAndRotationForBorderedTables() throws Exception {
        byte[] bytes;
        try (var doc = new PDDocument()) {
            var page = new PDPage(new PDRectangle(600, 800));
            page.setCropBox(new PDRectangle(50, 50, 500, 700));
            page.setRotation(90);
            doc.addPage(page);
            var font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            try (var cs = new PDPageContentStream(doc, page)) {
                float[] xs = {100, 220, 340};
                float[] ys = {500, 470, 440};
                for (float y : ys) drawLine(cs, xs[0], y, xs[2], y);
                for (float x : xs) drawLine(cs, x, ys[2], x, ys[0]);
                drawText(cs, font, 10, 108, 482, "Col1");
                drawText(cs, font, 10, 228, 482, "Col2");
                drawText(cs, font, 10, 108, 452, "Val1");
                drawText(cs, font, 10, 228, 452, "Val2");
            }
            bytes = save(doc);
        }

        var parsed = parser.parse(bytes, null);
        assertThat(parsed.blocks()).singleElement().satisfies(table -> {
            assertThat(table.kind()).isEqualTo(ChunkKind.TABLE);
            assertThat(table.positions()).singleElement().satisfies(pos ->
                    assertThat(PositionUtils.valid(pos)).isTrue());
            assertThat(table.rows().stream().flatMap(List::stream).toList())
                    .containsExactlyInAnyOrder("Col1", "Col2", "Val1", "Val2");
        });
    }

    @Test
    void doesNotFabricateTableStructureForThreeLineBorderlessTable() throws Exception {
        // Explicit documented boundary: native bordered extractor requires vertical + horizontal grid borders;
        // three-line tables (horizontal rules only, no vertical dividers) remain TEXT rather than risking false alignment.
        byte[] bytes;
        try (var doc = new PDDocument()) {
            var page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            var font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            try (var cs = new PDPageContentStream(doc, page)) {
                drawLine(cs, 60, 720, 460, 720);
                drawLine(cs, 60, 695, 460, 695);
                drawLine(cs, 60, 645, 460, 645);
                drawText(cs, font, 10, 70, 704, "Metric");
                drawText(cs, font, 10, 260, 704, "Score");
                drawText(cs, font, 10, 70, 675, "Precision");
                drawText(cs, font, 10, 260, 675, "0.95");
                drawText(cs, font, 10, 70, 655, "Recall");
                drawText(cs, font, 10, 260, 655, "0.92");
            }
            bytes = save(doc);
        }

        var parsed = parser.parse(bytes, null);
        assertThat(parsed.blocks()).isNotEmpty();
        assertThat(parsed.blocks()).allSatisfy(b -> assertThat(b.kind()).isEqualTo(ChunkKind.TEXT));
    }

    @Test
    void fallsBackLosslesslyToNativeTextWhenRawSegmentsExceedPageBudget() throws Exception {
        // Exceeds PdfNativeTableExtractor.ComplexityLimits.DEFAULT.maxRawSegmentsPerPage() (16,000).
        byte[] bytes;
        try (var doc = new PDDocument()) {
            var page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            var font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            try (var cs = new PDPageContentStream(doc, page)) {
                drawText(cs, font, 10, 60, 780, "Header before dense CAD strokes");
                // Draw a normal 3x3 table first, then flood the page with >16,000 tiny stroked segments.
                float[] xs = {60, 180, 300, 420};
                float[] ys = {740, 715, 690, 665};
                for (float y : ys) drawLine(cs, xs[0], y, xs[3], y);
                for (float x : xs) drawLine(cs, x, ys[3], x, ys[0]);
                drawText(cs, font, 10, 68, 724, "KeepCellA1");
                drawText(cs, font, 10, 188, 724, "KeepCellB1");
                drawText(cs, font, 10, 308, 724, "KeepCellC1");
                drawText(cs, font, 10, 68, 699, "KeepCellA2");
                drawText(cs, font, 10, 188, 699, "KeepCellB2");
                drawText(cs, font, 10, 308, 699, "KeepCellC2");
                drawText(cs, font, 10, 68, 674, "KeepCellA3");
                drawText(cs, font, 10, 188, 674, "KeepCellB3");
                drawText(cs, font, 10, 308, 674, "KeepCellC3");

                int targetSegments = PdfNativeTableExtractor.ComplexityLimits.DEFAULT.maxRawSegmentsPerPage() + 250;
                for (int i = 0; i < targetSegments; i++) {
                    float y = 100f + (i % 500) * 1.0f;
                    float x = 50f + (i / 500) * 12f;
                    cs.moveTo(x, y);
                    cs.lineTo(x + 8f, y);
                    if ((i + 1) % 256 == 0) {
                        cs.stroke();
                    }
                }
                cs.stroke();
                drawText(cs, font, 10, 60, 60, "Footer after dense CAD strokes");
            }
            bytes = save(doc);
        }

        var parsed = parser.parse(bytes, null);
        assertThat(parsed.blocks()).isNotEmpty();
        assertThat(parsed.blocks()).allSatisfy(b -> assertThat(b.kind()).isEqualTo(ChunkKind.TEXT));
        String allText = parsed.blocks().stream().map(ParsedBlock::text).collect(Collectors.joining("\n"));
        assertThat(allText)
                .contains("Header before dense CAD strokes")
                .contains("KeepCellA1", "KeepCellB1", "KeepCellC1")
                .contains("KeepCellA2", "KeepCellB2", "KeepCellC2")
                .contains("KeepCellA3", "KeepCellB3", "KeepCellC3")
                .contains("Footer after dense CAD strokes");
    }

    @Test
    void fallsBackLosslesslyWhenIntersectionsExceedBudgetWithoutSwallowingGlyphs() throws Exception {
        // 210 H x 210 V intersecting lines => 44,100 intersections > 40,000 default edge budget, with only 420 lines.
        byte[] bytes;
        try (var doc = new PDDocument()) {
            var page = new PDPage(new PDRectangle(1200, 1200));
            doc.addPage(page);
            var font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            try (var cs = new PDPageContentStream(doc, page)) {
                drawText(cs, font, 12, 40, 1160, "Dense intersection banner");
                int lines = 210;
                float start = 60f;
                float step = 5f;
                float end = start + (lines - 1) * step;
                for (int i = 0; i < lines; i++) {
                    float pos = start + i * step;
                    drawLine(cs, start, pos, end, pos);
                    drawLine(cs, pos, start, pos, end);
                }
                drawText(cs, font, 10, 100, 600, "InteriorGlyphAlpha");
                drawText(cs, font, 10, 500, 600, "InteriorGlyphBeta");
                drawText(cs, font, 12, 40, 20, "Dense intersection footer");
            }
            bytes = save(doc);
        }

        var parsed = parser.parse(bytes, null);
        assertThat(parsed.blocks()).isNotEmpty();
        assertThat(parsed.blocks()).allSatisfy(b -> assertThat(b.kind()).isEqualTo(ChunkKind.TEXT));
        String allText = parsed.blocks().stream().map(ParsedBlock::text).collect(Collectors.joining("\n"));
        assertThat(allText)
                .contains("Dense intersection banner")
                .contains("InteriorGlyphAlpha")
                .contains("InteriorGlyphBeta")
                .contains("Dense intersection footer");
    }

    @Test
    void fallsBackLosslesslyWhenGridDimensionsExceedBudgetAndIsolatesNormalPages() throws Exception {
        // Page 1: 68x68 grid => 4,624 intersections (< 40,000 edge limit), but 67x67 = 4,489 cells (> 4,000) & 67 cols (> 64).
        // Page 2: normal 3x2 bordered table that must still be extracted cleanly.
        byte[] bytes;
        try (var doc = new PDDocument()) {
            var font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);

            var complexPage = new PDPage(new PDRectangle(1000, 1000));
            doc.addPage(complexPage);
            try (var cs = new PDPageContentStream(doc, complexPage)) {
                int lines = 68;
                float start = 60f;
                float step = 10f;
                float end = start + (lines - 1) * step;
                for (int i = 0; i < lines; i++) {
                    float pos = start + i * step;
                    drawLine(cs, start, pos, end, pos);
                    drawLine(cs, pos, start, pos, end);
                }
                drawText(cs, font, 10, 72, 700, "OversizedGridToken1");
                drawText(cs, font, 10, 300, 400, "OversizedGridToken2");
                drawText(cs, font, 10, 60, 20, "OversizedGridFooter");
            }

            var normalPage = new PDPage(PDRectangle.A4);
            doc.addPage(normalPage);
            try (var cs = new PDPageContentStream(doc, normalPage)) {
                float[] xs = {60, 200, 360};
                float[] ys = {700, 675, 650, 625};
                for (float y : ys) drawLine(cs, xs[0], y, xs[2], y);
                for (float x : xs) drawLine(cs, x, ys[3], x, ys[0]);
                drawText(cs, font, 10, 68, 684, "Key");
                drawText(cs, font, 10, 208, 684, "Value");
                drawText(cs, font, 10, 68, 659, "Mode");
                drawText(cs, font, 10, 208, 659, "Strict");
                drawText(cs, font, 10, 68, 634, "Status");
                drawText(cs, font, 10, 208, 634, "OK");
            }
            bytes = save(doc);
        }

        var parsed = parser.parse(bytes, null);
        List<ParsedBlock> page1Blocks = parsed.blocks().stream().filter(b -> Integer.valueOf(1).equals(b.page())).toList();
        List<ParsedBlock> page2Blocks = parsed.blocks().stream().filter(b -> Integer.valueOf(2).equals(b.page())).toList();

        assertThat(page1Blocks).isNotEmpty();
        assertThat(page1Blocks).allSatisfy(b -> assertThat(b.kind()).isEqualTo(ChunkKind.TEXT));
        String p1Text = page1Blocks.stream().map(ParsedBlock::text).collect(Collectors.joining("\n"));
        assertThat(p1Text).contains("OversizedGridToken1", "OversizedGridToken2", "OversizedGridFooter");

        assertThat(page2Blocks).singleElement().satisfies(table -> {
            assertThat(table.kind()).isEqualTo(ChunkKind.TABLE);
            assertThat(table.rows()).containsExactly(
                    List.of("Key", "Value"),
                    List.of("Mode", "Strict"),
                    List.of("Status", "OK")
            );
        });
    }

    private static void drawLine(PDPageContentStream cs, float x1, float y1, float x2, float y2) throws Exception {
        cs.moveTo(x1, y1);
        cs.lineTo(x2, y2);
        cs.stroke();
    }

    private static void drawText(PDPageContentStream cs, PDType1Font font, float size, float x, float y, String text)
            throws Exception {
        cs.beginText();
        cs.setFont(font, size);
        cs.newLineAtOffset(x, y);
        cs.showText(text);
        cs.endText();
    }

    private static byte[] save(PDDocument doc) throws Exception {
        var out = new ByteArrayOutputStream();
        doc.save(out);
        return out.toByteArray();
    }
}
