package com.ragworkbench.ingest;

import com.ragworkbench.error.RagException;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.util.List;
import static org.assertj.core.api.Assertions.*;

class OfficeAndTextParsersTest {
    @Test void markdownPreservesCodeAndEscapedTableCells() {
        String fence = "\u0060".repeat(3);
        var blocks = OfficeAndTextParsers.parseMarkdown("\uFEFF# 指南\n\n" + fence + "java\n# literal\n" + fence
                + "\n\n| A | B |\n| --- | --- |\n| p\\|q | y |", "md");
        assertThat(blocks).hasSize(2);
        assertThat(blocks.getFirst().text()).contains("# literal");
        assertThat(blocks.getLast().headingPath()).containsExactly("指南");
        assertThat(blocks.getLast().rows().getLast()).containsExactly("p|q", "y");
    }

    @Test void csvSupportsEscapesAndRejectsUnclosedQuotes() {
        assertThat(OfficeAndTextParsers.parseCsv("\uFEFF类型,描述\r\n社保,\"A,\"\"B\"\"\"").getLast())
                .containsExactly("社保", "A,\"B\"");
        assertThatThrownBy(() -> OfficeAndTextParsers.parseCsv("\"unterminated"))
                .isInstanceOfSatisfying(RagException.class, e -> assertThat(e.detail().code()).isEqualTo("INVALID_CSV"));
    }

    @Test void realOfficeSamplesExposeStructure() throws Exception {
        var samples = PdfBoxBboxRegressionTest.BASELINE.resolve("eval/samples");
        var docx = OfficeAndTextParsers.parseDocx(Files.readAllBytes(samples.resolve("policy-service-rules.docx")));
        var xlsx = OfficeAndTextParsers.parseXlsx(Files.readAllBytes(samples.resolve("category-rates-matrix.xlsx")));
        assertThat(docx).isNotEmpty().anySatisfy(b -> assertThat(b.headingPath()).isNotEmpty());
        assertThat(xlsx).isNotEmpty().allSatisfy(b -> assertThat(b.headingPath()).hasSize(1));
    }

    @Test void docxPreservesBodyOrderAndRecognizesHeadingStylesAndOutlineLevels() throws Exception {
        try (var doc = new org.apache.poi.xwpf.usermodel.XWPFDocument()) {
            var title = doc.createParagraph();
            title.setStyle("标题 1");
            title.createRun().setText("服务");
            doc.createParagraph().createRun().setText("第一段");
            var table = doc.createTable(2, 2);
            table.getRow(0).getCell(0).setText("类别");
            table.getRow(0).getCell(1).setText("比率");
            table.getRow(1).getCell(0).setText("A");
            table.getRow(1).getCell(1).setText("5%");
            var subtitle = doc.createParagraph();
            subtitle.getCTP().addNewPPr().addNewOutlineLvl().setVal(java.math.BigInteger.ONE);
            subtitle.createRun().setText("资格");
            doc.createParagraph().createRun().setText("第二段");
            var bytes = new ByteArrayOutputStream();
            doc.write(bytes);
            var parsed = OfficeAndTextParsers.parseDocx(bytes.toByteArray());
            assertThat(parsed).extracting(ParsedBlock::kind).containsExactly(
                    com.ragworkbench.contract.ChunkKind.TEXT, com.ragworkbench.contract.ChunkKind.TABLE,
                    com.ragworkbench.contract.ChunkKind.TEXT);
            assertThat(parsed.getFirst().headingPath()).containsExactly("服务");
            assertThat(parsed.get(1).meta().tableHtml()).contains("<td>5%</td>");
            assertThat(parsed.getLast().headingPath()).containsExactly("服务", "资格");
        }
        assertThatThrownBy(() -> OfficeAndTextParsers.parseDocx(new byte[] {1, 2, 3}))
                .isInstanceOfSatisfying(RagException.class, e -> assertThat(e.detail().code()).isEqualTo("INVALID_DOCX"));
    }

    @Test void spreadsheetsFillRectangularMergesAndEvaluateFormulas() throws Exception {
        try (var workbook = new XSSFWorkbook()) {
            var sheet = workbook.createSheet("额定值");
            sheet.createRow(0).createCell(0).setCellValue("区域");
            sheet.getRow(0).createCell(1).setCellValue("额定功率");
            sheet.createRow(1).createCell(0).setCellValue("华东");
            sheet.getRow(1).createCell(1).setCellFormula("CONCATENATE(500,\" W\")");
            sheet.createRow(2).createCell(1).setCellValue("520 W");
            sheet.addMergedRegion(new CellRangeAddress(1, 2, 0, 0));
            var output = new ByteArrayOutputStream();
            workbook.write(output);
            var block = OfficeAndTextParsers.parseXlsx(output.toByteArray()).getFirst();
            assertThat(block.rows()).containsExactly(List.of("区域", "额定功率"), List.of("华东", "500 W"), List.of("华东", "520 W"));
            var chunks = Chunker.chunkBlocks(Phase2Fixtures.document(com.ragworkbench.contract.PipelineType.TABLE_KV),
                    List.of(block), null, List.of(), null);
            assertThat(chunks.getLast().contentForEmbed()).contains("区域：华东；额定功率：520 W");
            assertThat(chunks.getLast().meta().tableHtml()).doesNotContain("500 W");
        }
    }
}
