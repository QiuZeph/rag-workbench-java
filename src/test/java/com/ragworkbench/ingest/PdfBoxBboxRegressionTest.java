package com.ragworkbench.ingest;

import com.ragworkbench.contract.ChunkPosition;
import com.ragworkbench.contract.ParseRequest;
import com.ragworkbench.contract.ParserMode;
import com.ragworkbench.contract.PipelineType;
import com.ragworkbench.contract.RagMode;
import com.ragworkbench.provider.MineruClient;
import com.ragworkbench.provider.VlmOcrClient;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.ArrayList;
import java.util.Locale;
import java.util.function.Consumer;
import static org.assertj.core.api.Assertions.*;
import static org.assertj.core.data.Offset.offset;

class PdfBoxBboxRegressionTest {
    static final Path BASELINE = Path.of("..", "rag-workbench");
    private static final Path GREE = BASELINE.resolve(Path.of("data", "corpus", "gree", "格力"));
    private final PdfBoxParser parser = new PdfBoxParser();

    @Test void demoPagesKeepTheirOwnDimensionsAndLeftEdges() throws Exception {
        var result = parser.parse(demoPdf(), null);
        assertThat(result.pageCount()).isEqualTo(2);
        var first = result.blocks().getFirst().positions().getFirst();
        var second = result.blocks().stream().filter(b -> b.page() == 2).findFirst().orElseThrow().positions().getFirst();
        near(first.pageSize().get(0), 595.28, .001);
        near(first.pageSize().get(1), 841.89, .001);
        near(second.pageSize().get(0), 841.89, .001);
        near(second.pageSize().get(1), 595.28, .001);
        near(first.rect().getFirst(), 48.5, .001);
        near(second.rect().getFirst(), 52.25, .001);
        assertThat(first.rect().get(2)).isGreaterThan(second.rect().get(2));
        valid(result);
    }

    @Test void realGreeResignationNoticeHasSegmentBoxesAndTopLeftReadingOrder() throws Exception {
        var result = parser.parse(Files.readAllBytes(GREE.resolve("格力电器：关于董事辞任的公告.pdf")), null);
        assertThat(result.pageCount()).isEqualTo(1);
        valid(result);
        assertThat(parser.isCmapGarbled(result.blocks())).isFalse();
        var header = find(result, "股票代码");
        var title = find(result, "珠海格力电器股份有限公司");
        var closing = find(result, "二〇二六年六月十八日");
        var headerPos = header.positions().getFirst();
        var titlePos = title.positions().getFirst();
        near(headerPos.pageSize().getFirst(), 595.3, .2);
        near(headerPos.pageSize().getLast(), 841.9, .2);
        near(headerPos.rect().getFirst(), 90, 1);
        near(headerPos.rect().get(2), 81.7, 3);
        near(titlePos.rect().getFirst(), 207.2, 2);
        near(titlePos.rect().get(1), 387.8, 2);
        assertThat(titlePos.rect().get(2)).isGreaterThan(headerPos.rect().get(2));
        assertThat(closing.positions().getFirst().rect().get(2)).isGreaterThan(350);
        assertThat(header.positions().size()).isBetween(2, 4);
        assertThat(result.blocks().stream().map(b -> b.positions().getFirst().rect().get(2)).toList()).isSorted();
        verifyChunks(result);
        System.out.printf("Gree resignation size=%s header=%s title=%s closing=%s%n", headerPos.pageSize(),
                header.positions().stream().map(ChunkPosition::rect).toList(), titlePos.rect(), closing.positions().getFirst().rect());
    }

    @Test void realGreeDividendNoticeHasValidPositionsAcrossPages() throws Exception {
        var result = parser.parse(Files.readAllBytes(GREE.resolve("格力电器：2025年年度权益分派实施公告.pdf")), null);
        assertThat(result.pageCount()).isGreaterThan(1);
        assertThat(result.blocks().stream().map(ParsedBlock::page).distinct().count()).isGreaterThan(1);
        valid(result);
        verifyChunks(result);
        System.out.printf("Gree dividend pageCount=%d pageSizes=%s first=%s last=%s%n", result.pageCount(),
                result.blocks().stream().flatMap(b -> b.positions().stream()).map(ChunkPosition::pageSize).distinct().toList(),
                result.blocks().getFirst().positions().getFirst(), result.blocks().getLast().positions().getFirst());
    }

    @Test void cropAndRotationUseTheSameViewportForBoundingBoxesAndRendering() throws Exception {
        for (int rotation : List.of(0, 90, 180, 270)) {
            try (var doc = new PDDocument()) {
                addPage(doc, 600, 800, 70, 130, "Hello", p -> {
                    p.setCropBox(new PDRectangle(50, 100, 450, 600));
                    p.setRotation(rotation);
                });
                byte[] bytes = save(doc);
                var position = parser.parse(bytes, null).blocks().getFirst().positions().getFirst();
                assertThat(position.pageSize()).containsExactlyElementsOf(rotation % 180 == 0
                        ? List.of(450d, 600d) : List.of(600d, 450d));
                var rect = position.rect();
                switch (rotation) {
                    case 0 -> { near(rect.get(0), 20, .01); near(rect.get(2), 561, 2); }
                    case 90 -> { near(rect.get(0), 27.5, 2); near(rect.get(2), 20, .01); }
                    case 180 -> { near(rect.get(1), 430, .01); near(rect.get(2), 27.5, 2); }
                    case 270 -> { near(rect.get(1), 573, 2); near(rect.get(3), 430, .01); }
                    default -> throw new AssertionError();
                }
                assertThat(PositionUtils.valid(position)).isTrue();
                assertThat(parser.renderPage(bytes, 1, 72)).startsWith((byte) 137, (byte) 80, (byte) 78,
                        (byte) 71, (byte) 13, (byte) 10, (byte) 26, (byte) 10);
                assertThatThrownBy(() -> parser.renderPage(bytes, 1, 2000))
                        .isInstanceOf(com.ragworkbench.error.RagException.class);
            }
        }
    }

    @Test void cropBoxOmitsHiddenTextAndKeepsZeroAdvanceCombiningMarks() {
        var bytes = rawPdf(List.of("<< /Type /Catalog /Pages 2 0 R >>",
                "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 300] /CropBox [50 50 200 200]"
                        + " /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>",
                "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /FirstChar 65 /LastChar 66"
                        + " /Widths [667 0] /ToUnicode 6 0 R >>",
                stream("""
                        BT /F1 12 Tf
                        1 0 0 1 60 120 Tm (AB) Tj
                        1 0 0 1 68.004 115 Tm (A) Tj
                        1 0 0 1 210 126 Tm (AAA) Tj
                        1 0 0 1 210 120 Tm (B) Tj
                        1 0 -0.5 1 201 120 Tm (B) Tj
                        1 0 0 1 60 230 Tm (AA) Tj
                        ET
                        """),
                stream("""
                        /CIDInit /ProcSet findresource begin
                        12 dict begin
                        begincmap
                        /CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def
                        /CMapName /CombiningMark def
                        /CMapType 2 def
                        1 begincodespacerange
                        <00> <FF>
                        endcodespacerange
                        2 beginbfchar
                        <41> <0041>
                        <42> <0301>
                        endbfchar
                        endcmap
                        CMapName currentdict /CMap defineresource pop
                        end end
                        """)));

        assertThat(parser.parse(bytes, null).blocks()).singleElement().satisfies(block -> {
            assertThat(block.text()).isEqualTo("A\u0301A");
            assertThat(block.positions()).singleElement().satisfies(position -> {
                assertThat(PositionUtils.valid(position)).isTrue();
                near(position.rect().get(0), 10, .01);
                near(position.rect().get(1), 26.008, .01);
            });
        });
    }

    @Test void usesThePackagedChineseCmapWithoutMisclassifyingChineseAsGarbled() {
        var result = parser.parse(cmapPdf(false), null);
        assertThat(result.blocks()).extracting(ParsedBlock::text).containsExactly("中文");
        assertThat(result.blocks().getFirst().positions().getFirst().pageSize()).containsExactly(100d, 120d);
        assertThat(PdfBoxParser.isCmapGarbled(result.blocks())).isFalse();
    }

    @Test void autoRoutesGarbledAndEmptyTextToOcrWhileExplicitPdfjsStaysNative() throws Exception {
        var props = Phase2Fixtures.providers(RagMode.MOCK, "");
        var mineru = new MineruClient(props, bucket -> { throw new AssertionError(bucket); }, request -> {
            throw new AssertionError(request.uri());
        });
        var router = new ParserRouter(parser, mineru, VlmOcrClient.create(props, request -> {
            throw new AssertionError(request.uri());
        }), true);
        var doc = Phase2Fixtures.document(PipelineType.GENERAL_SECTION);
        var nativeOnly = new ParseRequest(null, ParserMode.PDFJS, null, null, null, null);
        byte[] empty;
        try (var pdf = new PDDocument()) {
            pdf.addPage(new PDPage(new PDRectangle(100, 120)));
            empty = save(pdf);
        }
        for (byte[] bytes : List.of(cmapPdf(true), empty)) {
            var nativeResult = router.parse(doc, bytes, nativeOnly);
            assertThat(nativeResult.parser()).isEqualTo(PdfBoxParser.ROUTE);
            assertThat(PdfBoxParser.isCmapGarbled(nativeResult.blocks())).isTrue();
            var automatic = router.parse(doc, bytes, null);
            assertThat(automatic.parser()).isEqualTo(ParserRouter.VLM);
            assertThat(automatic.blocks()).singleElement().satisfies(b -> {
                assertThat(b.needsReview()).isTrue();
                assertThat(b.page()).isEqualTo(1);
                assertThat(b.positions()).isEmpty();
            });
        }
    }

    private static void verifyChunks(ParsedDocument result) {
        var doc = Phase2Fixtures.document(com.ragworkbench.contract.PipelineType.GENERAL_SECTION);
        var pages = new java.util.HashMap<String, List<Integer>>();
        assertThat(Chunker.chunkBlocks(doc, result.blocks(), null, List.of(), pages)).isNotEmpty().allSatisfy(chunk ->
                assertThat(chunk.positions()).isNotEmpty().allSatisfy(pos -> {
                    assertThat(PositionUtils.valid(pos)).isTrue();
                    assertThat(pages.get(chunk.id())).contains(pos.page());
                    assertThat(pos.page()).isBetween(1, result.pageCount());
                }));
    }

    private static ParsedBlock find(ParsedDocument result, String text) {
        return result.blocks().stream().filter(b -> b.text().replace(" ", "").contains(text)).findFirst().orElseThrow();
    }

    private static void valid(ParsedDocument result) {
        assertThat(result.blocks()).isNotEmpty().allSatisfy(block ->
                assertThat(block.positions()).isNotEmpty().allSatisfy(p -> {
                    assertThat(PositionUtils.valid(p)).isTrue();
                    assertThat(p.page()).isBetween(1, result.pageCount()).isEqualTo(block.page());
                }));
    }

    private static void near(double value, double expected, double tolerance) {
        assertThat(value).isCloseTo(expected, offset(tolerance));
    }

    static byte[] demoPdf() {
        return rawPdf(List.of("<< /Type /Catalog /Pages 2 0 R >>",
                "<< /Type /Pages /Kids [3 0 R 4 0 R] /Count 2 >>",
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595.28 841.89] /Resources << /Font << /F1 5 0 R >> >> /Contents 6 0 R >>",
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 841.89 595.28] /Resources << /Font << /F1 5 0 R >> >> /Contents 7 0 R >>",
                "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
                stream("BT /F1 12 Tf 48.5 132.25 Td\n(VX-204 drive maintenance) Tj\n"
                        + "0 -24 Td (Model | Rated power | Inspection interval) Tj\n0 -18 Td (VX-204A | 5.5 kW | 90 days) Tj\nET\n"),
                stream("BT /F1 12 Tf 52.25 548.5 Td\n(Model | Rated power | Inspection interval) Tj\n"
                        + "0 -18 Td (VX-204B | 7.5 kW | 60 days) Tj\n0 -18 Td (VX-204C | 11 kW | 30 days) Tj\nET\n")));
    }

    private static byte[] cmapPdf(boolean garbled) {
        var objects = new ArrayList<>(List.of("<< /Type /Catalog /Pages 2 0 R >>",
                "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 120] /Resources << /Font << /F1 4 0 R >> >> /Contents 6 0 R >>",
                "<< /Type /Font /Subtype /Type0 /BaseFont /STSong-Light /Encoding /UniGB-UCS2-H /DescendantFonts [5 0 R]"
                        + (garbled ? " /ToUnicode 8 0 R" : "") + " >>",
                "<< /Type /Font /Subtype /CIDFontType0 /BaseFont /STSong-Light /CIDSystemInfo << /Registry (Adobe) "
                        + "/Ordering (GB1) /Supplement 4 >> /DW 1000 /FontDescriptor 7 0 R >>",
                stream("BT /F1 12 Tf 30 90 Td <4E2D6587> Tj ET\n"),
                "<< /Type /FontDescriptor /FontName /STSong-Light /FontBBox [-25 -254 1000 880] /Flags 6 "
                        + "/Ascent 880 /Descent -120 /CapHeight 880 /ItalicAngle 0 /StemV 80 >>"));
        if (garbled) objects.add(stream("""
                /CIDInit /ProcSet findresource begin
                12 dict begin
                begincmap
                /CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def
                /CMapName /Broken def
                /CMapType 2 def
                1 begincodespacerange
                <0000> <FFFF>
                endcodespacerange
                2 beginbfchar
                <4E2D> <FFFD>
                <6587> <E001>
                endbfchar
                endcmap
                CMapName currentdict /CMap defineresource pop
                end end
                """));
        return rawPdf(objects);
    }

    private static String stream(String body) {
        return "<< /Length " + body.length() + " >>\nstream\n" + body + "endstream";
    }

    private static byte[] rawPdf(List<String> objects) {
        var source = new StringBuilder("%PDF-1.4\n");
        var xref = new StringBuilder("0000000000 65535 f \n");
        for (int i = 0; i < objects.size(); i++) {
            xref.append(String.format(Locale.ROOT, "%010d 00000 n \n", source.length()));
            source.append(i + 1).append(" 0 obj\n").append(objects.get(i)).append("\nendobj\n");
        }
        int start = source.length(), size = objects.size() + 1;
        source.append("xref\n0 ").append(size).append('\n').append(xref)
                .append("trailer\n<< /Root 1 0 R /Size ").append(size).append(" >>\nstartxref\n")
                .append(start).append("\n%%EOF\n");
        return source.toString().getBytes(StandardCharsets.US_ASCII);
    }

    static PDPage addPage(PDDocument doc, float width, float height, float x, float y, String text,
                          Consumer<PDPage> configure) throws Exception {
        var page = new PDPage(new PDRectangle(width, height));
        configure.accept(page);
        doc.addPage(page);
        try (var stream = new PDPageContentStream(doc, page)) {
            stream.beginText();
            stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
            stream.newLineAtOffset(x, y);
            stream.showText(text);
            stream.endText();
        }
        return page;
    }

    static byte[] save(PDDocument doc) throws Exception {
        var output = new ByteArrayOutputStream();
        doc.save(output);
        return output.toByteArray();
    }
}
