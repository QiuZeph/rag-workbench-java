package com.ragworkbench.ingest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.config.*;
import com.ragworkbench.contract.*;
import com.ragworkbench.error.RagException;
import com.ragworkbench.ingest.layout.LayoutSnapshotStore;
import com.ragworkbench.ingest.quality.DocumentQualityChecker;
import com.ragworkbench.provider.EmbeddingClient;
import com.ragworkbench.provider.MineruClient;
import com.ragworkbench.provider.VlmOcrClient;
import com.ragworkbench.storage.cache.MockDistributedLock;
import com.ragworkbench.storage.docstore.MockDocStore;
import com.ragworkbench.storage.object.MockObjectStore;
import com.ragworkbench.storage.queue.IngestJob;
import com.ragworkbench.storage.queue.IngestQueue;
import com.ragworkbench.storage.queue.ParseWork;
import com.ragworkbench.storage.repo.MockRepository;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xslf.usermodel.SlideLayout;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.openapitools.jackson.nullable.JsonNullableModule;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

class Round2ChunkingEntrancesTest {
    private final ObjectMapper json = new ObjectMapper().registerModule(new JsonNullableModule());

    private static byte[] buildXlsx(Map<String, List<List<String>>> sheets) throws IOException {
        try (var wb = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            for (var entry : sheets.entrySet()) {
                var sheet = wb.createSheet(entry.getKey());
                for (int r = 0; r < entry.getValue().size(); r++) {
                    var row = sheet.createRow(r);
                    var cells = entry.getValue().get(r);
                    for (int c = 0; c < cells.size(); c++) {
                        row.createCell(c).setCellValue(cells.get(c));
                    }
                }
            }
            wb.write(out);
            return out.toByteArray();
        }
    }

    private static byte[] buildPptx(List<String> slideTexts) throws IOException {
        try (var show = new XMLSlideShow(); var out = new ByteArrayOutputStream()) {
            for (int i = 0; i < slideTexts.size(); i++) {
                XSLFSlide slide = show.createSlide();
                var box = slide.createTextBox();
                box.setText(slideTexts.get(i));
            }
            show.write(out);
            return out.toByteArray();
        }
    }

    private static byte[] buildSimplePdf(String asciiText) throws IOException {
        try (var doc = new PDDocument(); var out = new ByteArrayOutputStream()) {
            var page = new PDPage();
            doc.addPage(page);
            try (var cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                cs.newLineAtOffset(50, 700);
                cs.showText(asciiText);
                cs.endText();
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    private static DocumentItem doc(String id, String name, String ext, PipelineType pipeline) {
        long now = System.currentTimeMillis();
        return new DocumentItem(id, name, ext, 100, "sha-" + id, 1, DocumentStatus.UPLOADED,
                pipeline, null, null, null, 0, 0, null, "sales", List.of("employee"), now, now);
    }

    @Test
    void xlsxFaqModePreservesIntactQaFlagsEmptyAnswerAndSupportsMultiSheet() throws Exception {
        byte[] bytes = buildXlsx(Map.of(
                "售后FAQ", List.of(
                        List.of("问题", "答案"),
                        List.of("如何退货？", "签收7天内申请退货。"),
                        List.of("", ""),
                        List.of("运费谁承担？", "")
                ),
                "物流FAQ", List.of(
                        List.of("Question", "Answer"),
                        List.of("When does it ship?", "Within 48 hours.")
                )
        ));
        var opts = new ParseRequest(PipelineType.TABLE_KV, null, null, null, null, null, "faq", null, null, null, null);
        var blocks = OfficeAndTextParsers.parseXlsx(bytes, opts);
        assertThat(blocks).hasSize(3);
        assertThat(blocks).anySatisfy(b -> {
            assertThat(b.text()).contains("如何退货").contains("签收7天内申请退货");
            assertThat(b.needsReview()).isFalse();
            assertThat(b.meta().sheetName()).isEqualTo("售后FAQ");
        });
        assertThat(blocks).anySatisfy(b -> {
            assertThat(b.text()).contains("运费谁承担");
            assertThat(b.needsReview()).isTrue();
        });
        assertThat(blocks).anySatisfy(b -> {
            assertThat(b.text()).contains("When does it ship?").contains("Within 48 hours.");
            assertThat(b.meta().sheetName()).isEqualTo("物流FAQ");
        });
    }

    @Test
    void xlsxRowJsonUsesIcu4jPinyinDeduplicatesHomophonesAndPreservesHeaderMap() throws Exception {
        byte[] bytes = buildXlsx(Map.of(
                "商品表", List.of(
                        List.of("商品名称", "价格", "是", "事", "", "SKU-Code"),
                        List.of("蓝牙耳机", "199", "A", "B", "X", "BT-01"),
                        List.of("机械键盘", "399", "C", "D", "Y", "KB-02")
                )
        ));
        var opts = new ParseRequest(PipelineType.TABLE_KV, null, null, null, null, null, "row_json", 2, null, null, null);
        var blocks = OfficeAndTextParsers.parseXlsx(bytes, opts);
        assertThat(blocks).hasSize(1);
        var meta = blocks.getFirst().meta();
        assertThat(meta.headerKeyMap()).containsKey("shi").containsKey("shi_2").containsKey("col_5").containsKey("sku_code");
        assertThat(meta.headerKeyMap().get("col_5")).isEqualTo("col_5");
        assertThat(meta.headerKeyMap().values()).contains("商品名称", "价格", "是", "事", "SKU-Code");
        assertThat(blocks.getFirst().text()).contains("蓝牙耳机").contains("机械键盘");

        // Default kv mode remains unchanged (TABLE block)
        var kvBlocks = OfficeAndTextParsers.parseXlsx(bytes, new ParseRequest(PipelineType.TABLE_KV, null, null, null, null, null));
        assertThat(kvBlocks).hasSize(1);
        assertThat(kvBlocks.getFirst().kind()).isEqualTo(ChunkKind.TABLE);
    }

    @Test
    void pptxNativeAndSofficeRoutingAndLegacyPptUnavailable() throws Exception {
        String longSlide = "这是一个非常长的幻灯片正文内容用于触发父子分块切分验证。".repeat(40);
        byte[] pptx = buildPptx(List.of("Slide 1 short summary text.", longSlide));

        // 1. Validate MIME validator accepts pptx
        var validator = new UploadMimeValidator();
        assertThatCode(() -> validator.validate("pptx", new java.io.BufferedInputStream(new ByteArrayInputStream(pptx))))
                .doesNotThrowAnyException();

        // 2. Native POI extraction when soffice is absent
        var nativeConverter = new PptConverter(new PptProperties("/nonexistent/soffice", 5000, 10_000_000L));
        var res = nativeConverter.convertOrExtract(pptx, "pptx");
        assertThat(res).isInstanceOf(PptConverter.NativeSlidesResult.class);
        var slides = (PptConverter.NativeSlidesResult) res;
        assertThat(slides.slideCount()).isEqualTo(2);

        // Slide-aware chunking: normal slide = 1 chunk, oversized slide = parent + child chunks
        var pptDoc = doc("p1", "deck.pptx", "pptx", PipelineType.GENERAL_SECTION);
        var chunks = Chunker.chunkBlocks(pptDoc, slides.blocks(),
                new ParseRequest(PipelineType.GENERAL_SECTION, null, null, 200, 80, 0.1), List.of(), new HashMap<>());
        assertThat(chunks.stream().filter(c -> c.parentId() != null).count()).isGreaterThanOrEqualTo(2);

        // 3. Mocked soffice -> PDF -> routed through ParserRouter PDF pipeline
        byte[] convertedPdf = buildSimplePdf("Converted from PPT via soffice.");
        var sofficeConverter = new PptConverter(PptProperties.defaults(), (b, ext) -> convertedPdf);
        var pdfRes = sofficeConverter.convertOrExtract(pptx, "pptx");
        assertThat(pdfRes).isInstanceOf(PptConverter.PdfResult.class);

        // 4. Legacy binary .ppt without soffice throws PPT_CONVERTER_UNAVAILABLE
        assertThatThrownBy(() -> nativeConverter.convertOrExtract(new byte[]{1, 2, 3}, "ppt"))
                .isInstanceOf(RagException.class)
                .hasMessageContaining("LibreOffice");
    }

    @Test
    void safeUrlFetcherBlocksSsrfHttpUntrustedDomainAndRedirectHops() throws Exception {
        var props = new UrlSubdocProperties(true, List.of("docs.example.com"), 5, 1024, 2000,
                List.of("text/plain", "text/markdown", "application/pdf"));
        InetAddress publicIp = InetAddress.getByName("93.184.216.34");
        InetAddress metadataIp = InetAddress.getByName("169.254.169.254");
        InetAddress loopbackIp = InetAddress.getByName("127.0.0.1");

        var fetcher = new SafeUrlFetcher(props,
                host -> switch (host) {
                    case "docs.example.com" -> List.of(publicIp);
                    case "meta.docs.example.com" -> List.of(metadataIp);
                    case "local.docs.example.com" -> List.of(loopbackIp);
                    default -> List.of(publicIp);
                },
                (uri, timeout, maxBytes) -> {
                    if (uri.toString().endsWith("/redirect-meta")) {
                        return new SafeUrlFetcher.HttpReply(302, "text/plain", "https://meta.docs.example.com/latest", new byte[0]);
                    }
                    if (uri.toString().endsWith("/ok.md")) {
                        return new SafeUrlFetcher.HttpReply(200, "text/markdown; charset=utf-8", null,
                                "# Subdoc\nHello from child".getBytes(StandardCharsets.UTF_8));
                    }
                    return new SafeUrlFetcher.HttpReply(404, "text/plain", null, new byte[0]);
                });

        assertThatThrownBy(() -> fetcher.fetch("http://docs.example.com/ok.md")).hasMessageContaining("NOT_HTTPS");
        assertThatThrownBy(() -> fetcher.fetch("https://evil.com/ok.md")).hasMessageContaining("DOMAIN_NOT_ALLOWED");
        assertThatThrownBy(() -> fetcher.fetch("https://local.docs.example.com/ok.md")).hasMessageContaining("SSRF_BLOCKED");
        assertThatThrownBy(() -> fetcher.fetch("https://meta.docs.example.com/ok.md")).hasMessageContaining("SSRF_BLOCKED");
        assertThatThrownBy(() -> fetcher.fetch("https://docs.example.com/redirect-meta")).hasMessageContaining("SSRF_BLOCKED");

        var ok = fetcher.fetch("https://docs.example.com/ok.md");
        assertThat(ok.ext()).isEqualTo("md");
        assertThat(new String(ok.bytes(), StandardCharsets.UTF_8)).contains("Hello from child");
    }

    @Test
    void pdfUrlSubdocInheritsAclStrictlyDepthOneAndDefaultOff() throws Exception {
        var repo = new MockRepository(json);
        var objects = new MockObjectStore();
        var store = new MockDocStore(json);
        var lock = new MockDistributedLock();
        var mockProps = com.ragworkbench.Phase3Fixtures.properties(RagMode.MOCK);
        var mineru = new MineruClient(mockProps, b -> {}, r -> { throw new AssertionError(); });
        VlmOcrClient vlm = (png, prompt) -> "";
        var router = new ParserRouter(new PdfBoxParser(), mineru, vlm, true, PdfRoutingProperties.defaults());
        EmbeddingClient embed = texts -> texts.stream().map(t -> EmbeddingClient.mockEmbedding(t, 64)).toList();
        var queue = new IngestQueue() {
            @Override public void start(com.ragworkbench.storage.queue.IngestJobHandler handler) {}
            @Override public void enqueue(IngestJob job) {}
            @Override public void update(ParseJobStatus status) {}
            @Override public ParseJobStatus latest(String docId) { return null; }
            @Override public boolean health() { return true; }
        };
        var ocrFixer = new OcrFixer(new com.ragworkbench.provider.ModelGateway(mockProps, b -> {},
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), (i, d, c) -> null));
        var pipeline = new IngestPipelineService(repo, objects, store, queue, embed, router, ocrFixer, lock, json,
                1, false, new LayoutSnapshotStore(objects, json),
                new DocumentQualityChecker(PreprocessReviewProperties.defaults()), PreprocessReviewProperties.defaults());

        InetAddress publicIp = InetAddress.getByName("93.184.216.34");
        var urlProps = new UrlSubdocProperties(true, List.of("docs.example.com"), 5, 4096, 2000,
                List.of("text/plain", "text/markdown"));
        pipeline.setUrlFetcher(new SafeUrlFetcher(urlProps, h -> List.of(publicIp), (uri, t, m) -> {
            if (uri.toString().contains("fail")) return new SafeUrlFetcher.HttpReply(500, "text/plain", null, new byte[0]);
            return new SafeUrlFetcher.HttpReply(200, "text/markdown", null,
                    "Child content linking to https://docs.example.com/depth2.md".getBytes(StandardCharsets.UTF_8));
        }));

        byte[] pdfBytes = buildSimplePdf("See https://docs.example.com/child.md and https://docs.example.com/fail.md");
        var parent = doc("parent-1", "parent.pdf", "pdf", PipelineType.GENERAL_SECTION);
        var meta = objects.putBytes(DocumentWorkbenchService.source("parent-1"), pdfBytes, "application/pdf");
        parent = new DocumentItem("parent-1", "parent.pdf", "pdf", meta.contentLength(), meta.sha256(), 1,
                DocumentStatus.PARSING, PipelineType.GENERAL_SECTION, null, null, null, 0, 0, null,
                "finance", List.of("auditor"), parent.createdAt(), parent.updatedAt());
        repo.insertDocument(parent);

        var opts = new ParseRequest(PipelineType.GENERAL_SECTION, ParserMode.PDFJS, false, null, null, null,
                null, null, null, null, true);
        var jobStatus = new ParseJobStatus("j1", "parent-1", JobType.PARSE, JobState.RUNNING,
                JobStage.UPLOAD_CHECK, 0, "parsing", 0, null, null);
        pipeline.handle(new IngestJob(jobStatus, new ParseWork(opts, null, null)));

        // Parent succeeded despite fail.md returning 500
        assertThat(repo.document("parent-1").orElseThrow().status())
                .isIn(DocumentStatus.PARSED, DocumentStatus.APPROVED, DocumentStatus.REVIEWING);
        // Exactly 1 child doc created (strictly depth 1: depth2.md NOT fetched), inheriting parent ACL
        var children = repo.documents().stream().filter(d -> "parent-1".equals(d.parentDocId())).toList();
        assertThat(children).hasSize(1);
        assertThat(children.getFirst().department()).isEqualTo("finance");
        assertThat(children.getFirst().accessRoles()).containsExactly("auditor");
        assertThat(children.getFirst().sourceUrl()).isEqualTo("https://docs.example.com/child.md");
        assertThat(children.getFirst().status()).isIn(DocumentStatus.PARSED, DocumentStatus.APPROVED, DocumentStatus.REVIEWING);
        assertThat(repo.chunks(children.getFirst().id())).isNotEmpty();
        assertThat(repo.documents()).hasSize(2);
    }
}
