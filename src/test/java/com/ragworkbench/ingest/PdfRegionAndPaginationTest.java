package com.ragworkbench.ingest;

import com.ragworkbench.config.PdfRoutingProperties;
import com.ragworkbench.config.PreprocessReviewProperties;
import com.ragworkbench.contract.*;
import com.ragworkbench.error.RagException;
import com.ragworkbench.ingest.layout.CrossPageBoundaryMerger;
import com.ragworkbench.ingest.pdf.PdfPagePrechecker;
import com.ragworkbench.ingest.pdf.PdfPageType;
import com.ragworkbench.ingest.quality.DocumentQualityChecker;
import com.ragworkbench.provider.MineruClient;
import com.ragworkbench.provider.ProviderHttp;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.*;

/**
 * Stage 1 offline verification:
 * - Cropped Region VLM OCR on small body-area images (true cropped PNG bytes, not full page!)
 * - Filtering repeated header/footer logos while keeping repeated important body notices
 * - Rotated page (90 deg) crop & coordinate mapping
 * - Same image drawn at multiple distinct positions on the same page
 * - Region OCR failure / unavailability -> UNPARSED_SMALL_REGION_RISK (REVIEW), never silently dropped
 * - 23-page PDF split into 1-10, 11-20, 21-23 batches with out-of-order completion & middle-batch failure retry
 * - Cross-page boundary fusion (p10/p11 paragraph continuation, cross-page table merge, distinct chapter/independent tables NOT merged)
 * - MinerU single-upload unsplit policy preserved (never uploads whole PDF per 10 pages!)
 */
class PdfRegionAndPaginationTest {
    private final PdfBoxParser pdfBox = new PdfBoxParser();
    private final PdfRoutingProperties routing = PdfRoutingProperties.defaults();

    @Test
    void smallBodyImageTriggersTrueCroppedRegionVlmOcrAndPreservesOriginalBbox() throws Exception {
        // A4 = 595.28 x 841.89 (~501,160 pt^2). A 160x60 pt box = 9,600 pt^2 (~1.9% area, between 0.8% and 4.0%!)
        byte[] pdf = buildPdf(doc -> {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            try (var cs = new PDPageContentStream(doc, page)) {
                writeText(cs, 60, 740, "After-sales policy paragraph: standard items enjoy 7-day return window under normal conditions.");
                var noticeImg = LosslessFactory.createFromImage(doc, solidImage(160, 60, Color.ORANGE));
                cs.drawImage(noticeImg, 80, 500, 160, 60);
            }
        });

        // Full page at 180 DPI would be ~1488 x 2105 px; cropped 160x60 pt at 180 DPI should be ~404 x 154 px!
        var receivedPngs = new CopyOnWriteArrayList<BufferedImage>();
        var router = new ParserRouter(pdfBox, stubMineru("", req -> { throw new AssertionError(); }),
                (png, fb) -> {
                    try {
                        receivedPngs.add(ImageIO.read(new ByteArrayInputStream(png)));
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                    return "Special restriction: custom engraved items are non-refundable.";
                }, false, routing);

        var parsed = router.parse(Phase2Fixtures.document(PipelineType.GENERAL_SECTION), pdf, null);
        assertThat(receivedPngs).hasSize(1);
        BufferedImage cropped = receivedPngs.getFirst();
        assertThat(cropped.getWidth()).isBetween(380, 430);
        assertThat(cropped.getHeight()).isBetween(130, 180);

        assertThat(parsed.routeReport().regionVlmCalls()).isEqualTo(1);
        assertThat(parsed.routeReport().vlmPageCalls()).isZero(); // NOT a full-page VLM call!
        assertThat(parsed.routeReport().parsersUsed()).containsExactlyInAnyOrder(PdfBoxParser.ROUTE, ParserRouter.REGION_VLM);
        assertThat(parsed.blocks()).anySatisfy(b -> {
            assertThat(b.meta().parser()).isEqualTo(ParserRouter.REGION_VLM);
            assertThat(b.text()).contains("non-refundable");
            assertThat(b.positions()).singleElement().satisfies(pos -> {
                assertThat(pos.page()).isEqualTo(1);
                assertThat(pos.rect().get(0)).isCloseTo(80.0, within(2.0));
                assertThat(pos.rect().get(1)).isCloseTo(240.0, within(2.0));
                // y bottom in PDF user space = 500, height = 60 -> top-left y = 841.89 - 560 = 281.89
                assertThat(pos.rect().get(2)).isCloseTo(281.89, within(2.0));
                assertThat(pos.rect().get(3)).isCloseTo(341.89, within(2.0));
            });
        });
    }

    @Test
    void repeatedHeaderLogoIsFilteredWhileRepeatedBodyNoticeAndMultiplePositionsAreKept() throws Exception {
        byte[] pdf = buildPdf(doc -> {
            for (int p = 0; p < 3; p++) {
                PDPage page = new PDPage(PDRectangle.A4);
                doc.addPage(page);
                try (var cs = new PDPageContentStream(doc, page)) {
                    // Repeated corner header logo (in edge band -> MUST be filtered!)
                    var logo = LosslessFactory.createFromImage(doc, solidImage(60, 24, Color.BLUE));
                    cs.drawImage(logo, 30, 795, 60, 24);
                    // Repeated important body notice (NOT in edge band -> MUST NOT be dropped!)
                    var bodyNotice = LosslessFactory.createFromImage(doc, solidImage(150, 50, Color.RED));
                    cs.drawImage(bodyNotice, 80, 480, 150, 50);
                    if (p == 0) {
                        // Same image drawn at a SECOND distinct position on page 1!
                        cs.drawImage(bodyNotice, 80, 320, 150, 50);
                    }
                    writeText(cs, 60, 700, "Page " + (p + 1) + " body text with repeated header logo and repeated important body restriction box.");
                }
            }
        });

        var calls = new AtomicInteger();
        var router = new ParserRouter(pdfBox, stubMineru("", req -> { throw new AssertionError(); }),
                (png, fb) -> "Important notice #" + calls.incrementAndGet(), false, routing);
        var parsed = router.parse(Phase2Fixtures.document(PipelineType.GENERAL_SECTION), pdf, null);

        // Page 1 has 2 distinct body positions, page 2 has 1, page 3 has 1 -> 4 total region OCR calls; 0 logo calls!
        assertThat(calls.get()).isEqualTo(4);
        assertThat(parsed.routeReport().pages()).allSatisfy(p -> {
            assertThat(p.decorativeImageCount()).isEqualTo(1);
            assertThat(p.pageType()).isEqualTo(PdfPageType.PURE_TEXT);
        });
        assertThat(parsed.routeReport().pages().getFirst().smallRegions()).hasSize(2);
    }

    @Test
    void rotatedPageCropAndRegionOcrFailureEmitUnparsedSmallRegionRisk() throws Exception {
        byte[] pdf = buildPdf(doc -> {
            PDPage page = new PDPage(PDRectangle.A4);
            page.setRotation(90);
            doc.addPage(page);
            try (var cs = new PDPageContentStream(doc, page)) {
                writeText(cs, 100, 400, "Rotated page body text containing standard warehouse operation checklist and compliance details.");
                var stamp = LosslessFactory.createFromImage(doc, solidImage(160, 60, Color.MAGENTA));
                cs.drawImage(stamp, 200, 300, 160, 60);
            }
        });

        // Precheck finds 1 small region on rotated page
        var nativeDoc = pdfBox.parse(pdf, null);
        var inspected = PdfPagePrechecker.inspect(pdf, List.of(1), nativeDoc.blocks(), routing);
        assertThat(inspected.getFirst().smallRegions()).hasSize(1);
        var rect = inspected.getFirst().smallRegions().getFirst().rect();
        assertThat(rect.get(1) - rect.get(0)).isPositive();
        assertThat(rect.get(3) - rect.get(2)).isPositive();

        // Region VLM failure -> degraded=true & UNPARSED_SMALL_REGION_RISK (REVIEW)
        var routerFail = new ParserRouter(pdfBox, stubMineru("", req -> { throw new AssertionError(); }),
                (png, fb) -> { throw new RagException("VLM_DOWN", "VLM 服务不可用"); }, false, routing);
        var docItem = Phase2Fixtures.document(PipelineType.GENERAL_SECTION);
        var parsed = routerFail.parse(docItem, pdf, null);
        assertThat(parsed.routeReport().hasUnparsedSmallRegionRisk()).isTrue();

        var chunks = Chunker.chunkBlocks(docItem, parsed.blocks(), null, List.of(), new HashMap<>());
        var checker = new DocumentQualityChecker(PreprocessReviewProperties.defaults());
        var report = checker.check(docItem, null, parsed.blocks(), chunks, false, false, parsed.routeReport()).report();
        assertThat(report.issues()).anySatisfy(issue -> {
            assertThat(issue.code()).isEqualTo("UNPARSED_SMALL_REGION_RISK");
            assertThat(issue.severity()).isEqualTo(QualitySeverity.REVIEW);
            assertThat(issue.page()).isEqualTo(1);
            assertThat(issue.bbox()).hasSize(4);
        });
    }

    @Test
    void twentyThreePagePdfSplitsIntoThreeBatchesHandlesOutOfOrderAndRetriesMiddleBatch() throws Exception {
        byte[] pdf23 = buildPdf(doc -> {
            for (int p = 1; p <= 23; p++) {
                PDPage page = new PDPage(PDRectangle.A4);
                doc.addPage(page);
                try (var cs = new PDPageContentStream(doc, page)) {
                    writeText(cs, 60, 740, "Page " + p + " standard policy text verifying stable batch merge ordering across 23 pages.");
                }
            }
        });

        var seenBatches = new CopyOnWriteArrayList<String>();
        var middleBatchAttempts = new AtomicInteger();
        var instrumentedPdfBox = new PdfBoxParser() {
            @Override
            public ParsedDocument parse(byte[] bytes, List<Integer> pages) {
                if (pages != null) {
                    String key = pages.getFirst() + "-" + pages.getLast();
                    seenBatches.add(key);
                    // Force out-of-order completion: batch 1-10 sleeps slightly, batch 11-20 fails ONCE then succeeds!
                    if ("1-10".equals(key)) {
                        try { Thread.sleep(60); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    } else if ("11-20".equals(key) && middleBatchAttempts.incrementAndGet() == 1) {
                        throw new IllegalStateException("simulated transient batch 2 failure");
                    }
                }
                return super.parse(bytes, pages);
            }
        };

        var router = new ParserRouter(instrumentedPdfBox, stubMineru("", req -> { throw new AssertionError(); }),
                (png, fb) -> "", false, routing);
        var parsed = router.parse(Phase2Fixtures.document(PipelineType.GENERAL_SECTION), pdf23, null);

        assertThat(parsed.routeReport().paginationApplied()).isTrue();
        assertThat(parsed.routeReport().pageBatchSize()).isEqualTo(10);
        assertThat(parsed.routeReport().batchCount()).isEqualTo(3);
        assertThat(seenBatches).contains("1-10", "11-20", "21-23");
        assertThat(middleBatchAttempts.get()).isEqualTo(2); // ONLY middle batch retried!
        // Despite out-of-order completion, final blocks are strictly ordered from page 1 to page 23!
        var blockPages = parsed.blocks().stream().map(ParsedBlock::page).distinct().toList();
        assertThat(blockPages).containsExactlyElementsOf(java.util.stream.IntStream.rangeClosed(1, 23).boxed().toList());
    }

    @Test
    void mineruRemainsSingleUploadOnLargeMixedPdfWithoutRepeatingPerTenPages() throws Exception {
        byte[] pdf12 = buildPdf(doc -> {
            for (int p = 1; p <= 12; p++) {
                PDPage page = new PDPage(PDRectangle.A4);
                doc.addPage(page);
                try (var cs = new PDPageContentStream(doc, page)) {
                    var scan = LosslessFactory.createFromImage(doc, solidImage(200, 280, Color.GRAY));
                    cs.drawImage(scan, 20, 20, 550, 790);
                }
            }
        });

        var mineruSubmits = new AtomicInteger();
        var contentList = new StringBuilder("[");
        for (int p = 0; p < 12; p++) {
            if (p > 0) contentList.append(",");
            contentList.append("{\"type\":\"text\",\"page_idx\":").append(p)
                    .append(",\"bbox\":[50,50,900,150],\"text\":\"Page ").append(p + 1).append(" OCR text content.\"}");
        }
        contentList.append("]");
        byte[] zipBytes = zip(Map.of("res/doc_content_list.json", contentList.toString(), "res/full.md", ""));
        var step = new AtomicInteger();
        var mineru = stubMineru("token", req -> switch (step.incrementAndGet()) {
            case 1 -> {
                mineruSubmits.incrementAndGet();
                yield new ProviderHttp.Response(200, "{\"code\":0,\"data\":{\"batch_id\":\"b1\",\"file_urls\":[\"https://up.example/1\"]}}".getBytes(StandardCharsets.UTF_8));
            }
            case 2 -> new ProviderHttp.Response(200, new byte[0]);
            case 3 -> new ProviderHttp.Response(200, "{\"code\":0,\"data\":{\"extract_result\":[{\"state\":\"done\",\"full_zip_url\":\"https://dl.example/1.zip\"}]}}".getBytes(StandardCharsets.UTF_8));
            case 4 -> new ProviderHttp.Response(200, zipBytes);
            default -> throw new AssertionError("MinerU must not be uploaded more than once!");
        });

        var router = new ParserRouter(pdfBox, mineru, (png, fb) -> { throw new AssertionError(); }, false, routing);
        var parsed = router.parse(Phase2Fixtures.document(PipelineType.GENERAL_SECTION), pdf12, null);
        assertThat(mineruSubmits.get()).isEqualTo(1);
        assertThat(parsed.routeReport().mineruCalls()).isEqualTo(1);
        assertThat(parsed.routeReport().paginationReason()).contains("MinerU 云端维持单次上传策略");
    }

    @Test
    void crossPageBoundaryMergerAndTableMergerHandlePage10To11ContinuationsAndRejectDifferentChapters() {
        var pageSize = List.of(595.0, 842.0);
        // 1. Cross-page paragraph continuation across p10 -> p11
        var p10 = new ParsedBlock("b10", ChunkKind.TEXT, "若消费者在签收后发现商品存在质量问题且未超过七天",
                List.of(new ChunkPosition(10, List.of(60d, 520d, 740d, 780d), pageSize)),
                List.of("第三章 售后"), 10, 12d, null, null, false, null);
        var p11 = new ParsedBlock("b11", ChunkKind.TEXT, "则可以免费申请退换货服务。",
                List.of(new ChunkPosition(11, List.of(60d, 400d, 60d, 90d), pageSize)),
                List.of("第三章 售后"), 11, 12d, null, null, false, null);
        var mergedParas = CrossPageBoundaryMerger.mergeParagraphContinuations(List.of(p10, p11));
        assertThat(mergedParas).singleElement().satisfies(b -> {
            assertThat(b.text()).isEqualTo("若消费者在签收后发现商品存在质量问题且未超过七天则可以免费申请退换货服务。");
            assertThat(b.positions()).extracting(ChunkPosition::page).containsExactly(10, 11);
            assertThat(b.meta().sourceBlockIds()).containsExactly("b10", "b11");
        });

        // 2. Different chapter heading across p10 -> p11 MUST NOT merge!
        var p11DiffChapter = new ParsedBlock("b11c", ChunkKind.TEXT, "则按新章节标准执行。",
                List.of(new ChunkPosition(11, List.of(60d, 400d, 60d, 90d), pageSize)),
                List.of("第四章 物流"), 11, 12d, null, null, false, null);
        assertThat(CrossPageBoundaryMerger.mergeParagraphContinuations(List.of(p10, p11DiffChapter))).hasSize(2);

        // 3. Tables in different chapters MUST NOT merge in TableMerger!
        var t1 = new ParsedBlock("t1", ChunkKind.TABLE, TableMerger.markdownTable(List.of(List.of("A", "B"), List.of("1", "2"))),
                List.of(new ChunkPosition(10, List.of(60d, 520d, 760d, 810d), pageSize)),
                List.of("第一章"), 10, 12d, List.of(List.of("A", "B"), List.of("1", "2")), null, false, null);
        var t2 = new ParsedBlock("t2", ChunkKind.TABLE, TableMerger.markdownTable(List.of(List.of("A", "B"), List.of("3", "4"))),
                List.of(new ChunkPosition(11, List.of(60d, 520d, 40d, 90d), pageSize)),
                List.of("第二章"), 11, 12d, List.of(List.of("A", "B"), List.of("3", "4")), null, false, null);
        assertThat(TableMerger.mergeTables(List.of(t1, t2))).hasSize(2);
    }

    // --- Helpers ---

    private static MineruClient stubMineru(String token, ProviderHttp.Transport transport) {
        return new MineruClient(Phase2Fixtures.providers(RagMode.LIVE, token), bucket -> {}, transport, pause -> {});
    }

    private interface PdfBuilder { void build(PDDocument doc) throws IOException; }

    private static byte[] buildPdf(PdfBuilder builder) throws IOException {
        try (var doc = new PDDocument(); var out = new ByteArrayOutputStream()) {
            builder.build(doc);
            doc.save(out);
            return out.toByteArray();
        }
    }

    private static void writeText(PDPageContentStream cs, float x, float y, String text) throws IOException {
        cs.beginText();
        cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 11);
        cs.newLineAtOffset(x, y);
        cs.showText(text);
        cs.endText();
    }

    private static BufferedImage solidImage(int w, int h, Color color) {
        var img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        var g = img.createGraphics();
        g.setColor(color);
        g.fillRect(0, 0, w, h);
        g.dispose();
        return img;
    }

    private static byte[] zip(Map<String, String> entries) throws IOException {
        var out = new ByteArrayOutputStream();
        try (var z = new ZipOutputStream(out)) {
            for (var e : entries.entrySet()) {
                z.putNextEntry(new ZipEntry(e.getKey()));
                z.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
            }
        }
        return out.toByteArray();
    }
}
