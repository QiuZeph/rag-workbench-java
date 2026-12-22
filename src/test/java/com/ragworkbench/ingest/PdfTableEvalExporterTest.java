package com.ragworkbench.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.ragworkbench.contract.ChunkKind;
import com.ragworkbench.ingest.layout.ReadingOrderNormalizer;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Re-runnable real-PDF parser exporter for {@code evaluation/pdf-tables/eval_pdf_tables.py}.
 * Runs the project's actual {@link PdfBoxParser} -> {@link ReadingOrderNormalizer} -> {@link TableMerger}
 * chain on external real PDFs referenced by the manifest (no raw private PDFs stored in git).
 */
class PdfTableEvalExporterTest {
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    @Test
    void exportRealPdfParses() throws Exception {
        String manifestProp = System.getProperty("pdf.eval.manifest");
        String outProp = System.getProperty("pdf.eval.out");
        if (manifestProp == null || manifestProp.isBlank() || outProp == null || outProp.isBlank()) {
            // In default `mvn test`, keep execution clean without writing artifacts unless explicitly requested.
            Path defaultManifest = Path.of("evaluation", "pdf-tables", "gold_tables.json");
            assertThat(defaultManifest).exists();
            JsonNode root = JSON.readTree(Files.readString(defaultManifest));
            assertThat(root.path("documents").isArray()).isTrue();
            assertThat(root.path("documents").size()).isGreaterThanOrEqualTo(1);
            return;
        }

        Path manifestPath = Path.of(manifestProp).toAbsolutePath().normalize();
        Path outPath = Path.of(outProp).toAbsolutePath().normalize();
        Path repoRoot = Path.of("").toAbsolutePath().normalize();
        JsonNode manifest = JSON.readTree(Files.readString(manifestPath));

        var pdfParser = new PdfBoxParser();
        var docOutputs = new ArrayList<Map<String, Object>>();

        for (JsonNode docNode : manifest.path("documents")) {
            String docId = docNode.path("doc_id").asText();
            String defaultRelPath = docNode.path("default_path").asText();
            String overridePath = System.getProperty("pdf.eval.override." + docId);
            Path pdfPath = (overridePath != null && !overridePath.isBlank())
                    ? Path.of(overridePath).toAbsolutePath().normalize()
                    : repoRoot.resolve(defaultRelPath).normalize();

            var entry = new LinkedHashMap<String, Object>();
            entry.put("doc_id", docId);
            entry.put("resolved_path_exists", Files.exists(pdfPath));
            if (!Files.exists(pdfPath)) {
                entry.put("status", "missing_file");
                entry.put("error", "PDF file not found at configured path");
                docOutputs.add(entry);
                continue;
            }

            byte[] bytes = Files.readAllBytes(pdfPath);
            String sha256 = sha256Hex(bytes);
            var pages = new ArrayList<Integer>();
            for (JsonNode p : docNode.path("evaluated_pages")) {
                pages.add(p.asInt());
            }

            ParsedDocument parsed = pdfParser.parse(bytes, pages);
            List<ParsedBlock> tagged = parsed.blocks().stream().map(b -> b.withParser(PdfBoxParser.ROUTE)).toList();
            List<ParsedBlock> ordered = ReadingOrderNormalizer.normalize(parsed.parser(), tagged);
            List<ParsedBlock> merged = TableMerger.mergeTables(ordered);

            var tables = new ArrayList<Map<String, Object>>();
            var pageTextLines = new LinkedHashMap<String, List<String>>();
            int textCount = 0;
            for (ParsedBlock block : merged) {
                int page = block.page() != null ? block.page()
                        : (!block.positions().isEmpty() ? block.positions().getFirst().page() : 0);
                if (block.kind() == ChunkKind.TABLE) {
                    var t = new LinkedHashMap<String, Object>();
                    t.put("block_id", block.id());
                    t.put("page", page);
                    t.put("row_count", block.rows().size());
                    t.put("col_count", block.rows().isEmpty() ? 0 : block.rows().getFirst().size());
                    t.put("rows", block.rows());
                    t.put("markdown", block.text());
                    t.put("table_html", block.meta() == null ? null : block.meta().tableHtml());
                    t.put("needs_review", block.needsReview());
                    t.put("low_confidence", block.meta() == null ? null : block.meta().lowConfidence());
                    if (!block.positions().isEmpty()) {
                        var pos = block.positions().getFirst();
                        t.put("bbox", Map.of("rect", pos.rect(), "page_size", pos.pageSize()));
                    }
                    tables.add(t);
                } else if (block.kind() == ChunkKind.TEXT) {
                    textCount++;
                    pageTextLines.computeIfAbsent(String.valueOf(page), k -> new ArrayList<>()).add(block.text());
                }
            }

            entry.put("status", "ok");
            entry.put("sha256_actual", sha256);
            entry.put("file_size_bytes", bytes.length);
            entry.put("page_count", parsed.pageCount());
            entry.put("parser_route", parsed.parser());
            entry.put("total_blocks", merged.size());
            entry.put("text_block_count", textCount);
            entry.put("table_block_count", tables.size());
            entry.put("tables", tables);
            entry.put("page_text_lines", pageTextLines);
            docOutputs.add(entry);
        }

        var payload = new LinkedHashMap<String, Object>();
        payload.put("parser_mode", PdfBoxParser.ROUTE);
        payload.put("pipeline_stages", List.of("PdfBoxParser", "ReadingOrderNormalizer", "TableMerger"));
        payload.put("documents", docOutputs);

        Files.createDirectories(outPath.getParent());
        JSON.writeValue(outPath.toFile(), payload);
        assertThat(outPath).exists();
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(md.digest(bytes));
    }
}
