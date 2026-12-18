package com.ragworkbench.ingest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.Phase3Fixtures;
import com.ragworkbench.config.PdfRoutingProperties;
import com.ragworkbench.config.PreprocessReviewProperties;
import com.ragworkbench.contract.*;
import com.ragworkbench.error.RagException;
import com.ragworkbench.ingest.layout.LayoutSnapshotStore;
import com.ragworkbench.ingest.pdf.PdfPagePrechecker;
import com.ragworkbench.ingest.pdf.PdfPageType;
import com.ragworkbench.ingest.quality.DocumentQualityChecker;
import com.ragworkbench.provider.*;
import com.ragworkbench.shared.DocumentAccess;
import com.ragworkbench.storage.cache.MockCacheService;
import com.ragworkbench.storage.cache.MockDistributedLock;
import com.ragworkbench.storage.cache.RateLimiterService;
import com.ragworkbench.storage.docstore.MockDocStore;
import com.ragworkbench.storage.object.MockObjectStore;
import com.ragworkbench.storage.queue.IngestExecutionCoordinator;
import com.ragworkbench.storage.queue.MockIngestQueue;
import com.ragworkbench.storage.repo.MockRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState;
import org.junit.jupiter.api.Test;
import org.openapitools.jackson.nullable.JsonNullableModule;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.*;

/**
 * Offline end-to-end & unit verification for PDF page-level precheck, smart AUTO routing,
 * decorative image filtering, cross-page table merging, parser unavailability degradation,
 * and MIXED_PAGE_IMAGE_OMISSION_RISK quality detection.
 */
class PdfPrecheckAndRoutingTest {
    private final PdfBoxParser pdfBox = new PdfBoxParser();
    private final PdfRoutingProperties defaultRouting = PdfRoutingProperties.defaults();

    @Test
    void pureTextPdfStaysOnPdfBoxNativeWithZeroExternalCalls() throws Exception {
        byte[] pdf = buildPdf(doc -> {
            addTextPage(doc, "Standard operating procedure section 1: disconnect main breaker before maintenance and verify zero voltage.");
            addTextPage(doc, "Standard operating procedure section 2: inspect fan bearing noise, record temperature and sign inspection log.");
        });

        var mineruCalls = new AtomicInteger();
        var vlmCalls = new AtomicInteger();
        var router = new ParserRouter(pdfBox,
                stubMineru("token", req -> { mineruCalls.incrementAndGet(); throw new AssertionError("MinerU should not be called"); }),
                (png, fb) -> { vlmCalls.incrementAndGet(); throw new AssertionError("VLM should not be called"); },
                false, defaultRouting);

        var parsed = router.parse(Phase2Fixtures.document(PipelineType.GENERAL_SECTION), pdf, null);
        assertThat(parsed.parser()).isEqualTo(PdfBoxParser.ROUTE);
        assertThat(mineruCalls).hasValue(0);
        assertThat(vlmCalls).hasValue(0);
        assertThat(parsed.routeReport()).isNotNull();
        assertThat(parsed.routeReport().pages()).hasSize(2)
                .allSatisfy(p -> {
                    assertThat(p.pageType()).isEqualTo(PdfPageType.PURE_TEXT);
                    assertThat(p.actualParser()).isEqualTo(PdfBoxParser.ROUTE);
                    assertThat(p.degraded()).isFalse();
                });
        assertThat(parsed.blocks()).isNotEmpty()
                .allSatisfy(b -> {
                    assertThat(b.positions()).isNotEmpty();
                    assertThat(b.meta().parser()).isEqualTo(PdfBoxParser.ROUTE);
                });
    }

    @Test
    void pdfWithCornerLogoAndSemiTransparentWatermarkStaysPureText() throws Exception {
        byte[] pdf = buildPdf(doc -> {
            for (int p = 0; p < 3; p++) {
                PDPage page = new PDPage(PDRectangle.A4);
                doc.addPage(page);
                try (var cs = new PDPageContentStream(doc, page)) {
                    // 1. Small header corner logo (60x24 pt on 595x842 A4 -> ~0.29% area, top edge band)
                    var logo = LosslessFactory.createFromImage(doc, solidImage(60, 24, Color.BLUE));
                    cs.drawImage(logo, 36, 790, 60, 24);

                    // 2. Large semi-transparent watermark (alpha = 0.20, 320x320 pt center)
                    var gs = new PDExtendedGraphicsState();
                    gs.setNonStrokingAlphaConstant(0.20f);
                    cs.saveGraphicsState();
                    cs.setGraphicsStateParameters(gs);
                    var watermark = LosslessFactory.createFromImage(doc, solidImage(120, 120, Color.LIGHT_GRAY));
                    cs.drawImage(watermark, 140, 260, 320, 320);
                    cs.restoreGraphicsState();

                    // 3. Normal native body text
                    writeLines(cs, 60, 720, List.of(
                            "Page " + (p + 1) + " Enterprise Compliance Policy Document.",
                            "All routine hardware maintenance procedures must be documented within 24 hours.",
                            "Authorized personnel shall verify lock-out tag-out status before opening panels."));
                }
            }
        });

        var mineruCalls = new AtomicInteger();
        var vlmCalls = new AtomicInteger();
        var router = new ParserRouter(pdfBox,
                stubMineru("token", req -> { mineruCalls.incrementAndGet(); throw new AssertionError("MinerU must not run on logo/watermark PDF"); }),
                (png, fb) -> { vlmCalls.incrementAndGet(); throw new AssertionError("VLM must not run on logo/watermark PDF"); },
                false, defaultRouting);

        var parsed = router.parse(Phase2Fixtures.document(PipelineType.GENERAL_SECTION), pdf, null);
        assertThat(parsed.parser()).isEqualTo(PdfBoxParser.ROUTE);
        assertThat(mineruCalls).hasValue(0);
        assertThat(vlmCalls).hasValue(0);
        assertThat(parsed.routeReport().pages()).hasSize(3).allSatisfy(page -> {
            assertThat(page.pageType()).isEqualTo(PdfPageType.PURE_TEXT);
            assertThat(page.rawImageCount()).isEqualTo(2);
            assertThat(page.decorativeImageCount()).isEqualTo(2);
            assertThat(page.contentImageCount()).isZero();
        });
    }

    @Test
    void scannedFullPageImagePdfRoutesToMineruOnceAndFallsBackToVlmOnMineruError() throws Exception {
        byte[] scanPdf = buildPdf(doc -> {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            try (var cs = new PDPageContentStream(doc, page)) {
                var fullScan = LosslessFactory.createFromImage(doc, solidImage(200, 280, Color.DARK_GRAY));
                cs.drawImage(fullScan, 15, 20, 560, 800);
            }
        });

        // Precheck detects SCANNED
        var nativeDoc = pdfBox.parse(scanPdf, null);
        var precheck = PdfPagePrechecker.inspect(scanPdf, List.of(1), nativeDoc.blocks(), defaultRouting);
        assertThat(precheck).singleElement().satisfies(p -> {
            assertThat(p.pageType()).isEqualTo(PdfPageType.SCANNED);
            assertThat(p.contentImageCoverage()).isGreaterThan(0.75);
        });

        // Case 1: MinerU configured & succeeds -> 1 call, 0 VLM calls
        var submitCount = new AtomicInteger();
        var mineruOk = stubMineruSequence("token", submitCount,
                "[{\"type\":\"text\",\"page_idx\":0,\"bbox\":[50,50,900,200],\"text\":\"扫描件第1页正文识别结果完整。\"}]");
        var vlmCalls = new AtomicInteger();
        var routerOk = new ParserRouter(pdfBox, mineruOk, (png, fb) -> { vlmCalls.incrementAndGet(); return "vlm"; }, false, defaultRouting);
        var okParsed = routerOk.parse(Phase2Fixtures.document(PipelineType.GENERAL_SECTION), scanPdf, null);
        assertThat(okParsed.parser()).isEqualTo(ParserRouter.MINERU);
        assertThat(submitCount).hasValue(1);
        assertThat(vlmCalls).hasValue(0);
        assertThat(okParsed.routeReport().mineruCalls()).isEqualTo(1);
        assertThat(okParsed.routeReport().vlmPageCalls()).isZero();

        // Case 2: MinerU fails (502) -> automatic VLM fallback
        var mineruFail = stubMineru("token", req -> new ProviderHttp.Response(502, new byte[0]));
        var routerFallback = new ParserRouter(pdfBox, mineruFail,
                (png, fb) -> { vlmCalls.incrementAndGet(); return "扫描件 VLM 兜底转录正文"; }, false, defaultRouting);
        var fbParsed = routerFallback.parse(Phase2Fixtures.document(PipelineType.GENERAL_SECTION), scanPdf, null);
        assertThat(fbParsed.parser()).isEqualTo(ParserRouter.VLM);
        assertThat(vlmCalls).hasValue(1);
        assertThat(fbParsed.routeReport().fallbackApplied()).isTrue();
        assertThat(fbParsed.routeReport().vlmPageCalls()).isEqualTo(1);
        assertThat(fbParsed.blocks()).singleElement().satisfies(b -> {
            assertThat(b.text()).contains("扫描件 VLM 兜底转录正文");
            assertThat(b.meta().parser()).isEqualTo(ParserRouter.VLM);
        });
    }

    @Test
    void mixedTextAndTableScreenshotUsesSingleLocalizedMineruCallOrPageOnlyVlmWithoutWastingPurePages() throws Exception {
        byte[] mixed4PagePdf = buildPdf(doc -> {
            addTextPage(doc, "Page 1 pure text introduction: system overview and standard maintenance schedule for facility units.");
            addTextPage(doc, "Page 2 pure text safety rules: personal protective equipment is mandatory inside electrical rooms.");
            // Page 3: Normal text + opaque embedded table screenshot (440x200 pt on 595x842 A4 -> ~17.6% area)
            PDPage page3 = new PDPage(PDRectangle.A4);
            doc.addPage(page3);
            try (var cs = new PDPageContentStream(doc, page3)) {
                writeLines(cs, 60, 760, List.of(
                        "Page 3 Pricing & SLA Matrix: see embedded pricing table screenshot below for tier rules.",
                        "All service commitments in the screenshot are binding for annual contracts."));
                var tableScreenshot = LosslessFactory.createFromImage(doc, solidImage(220, 100, Color.GRAY));
                cs.drawImage(tableScreenshot, 70, 480, 440, 200);
            }
            addTextPage(doc, "Page 4 pure text appendix: contact escalation directory and quarterly audit checklist.");
        });

        // Case A: MinerU configured -> localized single call for page 3 ONLY, keeping PDFBox native on pages 1, 2, 4!
        var mineruSubmits = new AtomicInteger();
        var capturedSubmitBody = new ArrayList<String>();
        var mineru = stubMineruCapturing("token", mineruSubmits, capturedSubmitBody,
                "[{\"type\":\"table\",\"page_idx\":2,\"bbox\":[100,200,900,500],\"table_body\":\"<table><tr><th>Tier</th><th>SLA</th></tr><tr><td>Gold</td><td>99.95%</td></tr></table>\"}]");
        var routerMineru = new ParserRouter(pdfBox, mineru, (png, fb) -> { throw new AssertionError("VLM not needed"); },
                false, defaultRouting);
        var hybridMineru = routerMineru.parse(Phase2Fixtures.document(PipelineType.GENERAL_SECTION), mixed4PagePdf, null);

        assertThat(mineruSubmits).hasValue(1);
        assertThat(capturedSubmitBody).singleElement().asString().contains("\"page_ranges\":\"3-3\"");
        assertThat(hybridMineru.routeReport().mineruCalls()).isEqualTo(1);
        assertThat(hybridMineru.routeReport().vlmPageCalls()).isZero();
        assertThat(hybridMineru.routeReport().parsersUsed()).containsExactlyInAnyOrder(PdfBoxParser.ROUTE, ParserRouter.MINERU);
        assertThat(hybridMineru.blocks().stream().filter(b -> b.page() == 1).findFirst().orElseThrow().meta().parser())
                .isEqualTo(PdfBoxParser.ROUTE);
        assertThat(hybridMineru.blocks().stream().filter(b -> b.page() == 3 && b.kind() == ChunkKind.TABLE).findFirst())
                .isPresent()
                .get().satisfies(b -> {
                    assertThat(b.text()).contains("Gold", "99.95%");
                    assertThat(b.meta().parser()).isEqualTo(ParserRouter.MINERU);
                    assertThat(b.positions()).isNotEmpty();
                });

        // Case B: MinerU unconfigured -> VLM called ONLY on page 3 (1 call, NOT 4!), keeping exact bbox on pages 1, 2, 4!
        var vlmCalls = new AtomicInteger();
        var routerVlm = new ParserRouter(pdfBox, stubMineru("", req -> { throw new AssertionError(); }),
                (png, fb) -> {
                    vlmCalls.incrementAndGet();
                    return "| Tier | SLA |\n| --- | --- |\n| Gold | 99.95% |";
                }, false, defaultRouting);
        var hybridVlm = routerVlm.parse(Phase2Fixtures.document(PipelineType.GENERAL_SECTION), mixed4PagePdf, null);
        assertThat(vlmCalls).hasValue(1);
        assertThat(hybridVlm.routeReport().vlmPageCalls()).isEqualTo(1);
        assertThat(hybridVlm.routeReport().parsersUsed()).containsExactlyInAnyOrder(PdfBoxParser.ROUTE, ParserRouter.VLM);
        assertThat(hybridVlm.blocks().stream().filter(b -> b.page() == 1).toList())
                .isNotEmpty()
                .allSatisfy(b -> {
                    assertThat(b.meta().parser()).isEqualTo(PdfBoxParser.ROUTE);
                    assertThat(b.positions()).isNotEmpty();
                });
        assertThat(hybridVlm.blocks().stream().filter(b -> b.page() == 3).toList())
                .isNotEmpty()
                .allSatisfy(b -> assertThat(b.meta().parser()).isEqualTo(ParserRouter.VLM));
    }

    @Test
    void crossPageTablePdfUsesSingleWholeDocMineruCallAndPreservesTableMerger() throws Exception {
        byte[] twoPageTablePdf = buildPdf(doc -> {
            for (int p = 0; p < 2; p++) {
                PDPage page = new PDPage(PDRectangle.A4);
                doc.addPage(page);
                try (var cs = new PDPageContentStream(doc, page)) {
                    writeLines(cs, 60, 780, List.of("Equipment inspection table continued on page " + (p + 1) + " with full specs."));
                    var img = LosslessFactory.createFromImage(doc, solidImage(200, 140, Color.GRAY));
                    cs.drawImage(img, 60, 350, 460, 260);
                }
            }
        });

        var mineruSubmits = new AtomicInteger();
        var captured = new ArrayList<String>();
        var mineru = stubMineruCapturing("token", mineruSubmits, captured, """
                [
                  {"type":"table","page_idx":0,"bbox":[80,150,920,880],"table_body":"<table><tr><th>Model</th><th>Power</th></tr><tr><td>VX-100</td><td>5kW</td></tr></table>"},
                  {"type":"table","page_idx":1,"bbox":[80,60,920,450],"table_body":"<table><tr><th>Model</th><th>Power</th></tr><tr><td>VX-200</td><td>7.5kW</td></tr></table>"}
                ]
                """);
        var router = new ParserRouter(pdfBox, mineru, (png, fb) -> { throw new AssertionError(); }, false, defaultRouting);
        var parsed = router.parse(Phase2Fixtures.document(PipelineType.GENERAL_SECTION), twoPageTablePdf, null);

        assertThat(mineruSubmits).hasValue(1);
        // Whole-doc single upload (no page_ranges restriction since 2/2 pages need MinerU)
        assertThat(captured.getFirst()).doesNotContain("page_ranges");
        var merged = TableMerger.mergeTables(parsed.blocks());
        assertThat(merged).singleElement().satisfies(table -> {
            assertThat(table.kind()).isEqualTo(ChunkKind.TABLE);
            assertThat(table.meta().tableHeaderDeduped()).isTrue();
            assertThat(table.meta().tableSpanPages()).containsExactly(1, 2);
            assertThat(table.text()).contains("VX-100", "VX-200");
        });
    }

    @Test
    void mineruEmptyResultOnMixedPageTriggersPageLevelVlmFallbackWithoutSecondUpload() throws Exception {
        byte[] mixedPdf = buildPdf(doc -> {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            try (var cs = new PDPageContentStream(doc, page)) {
                writeLines(cs, 60, 760, List.of("Contract appendix with embedded fee schedule image requiring visual extraction."));
                var img = LosslessFactory.createFromImage(doc, solidImage(200, 120, Color.GRAY));
                cs.drawImage(img, 80, 420, 420, 220);
            }
        });

        var mineruSubmits = new AtomicInteger();
        var mineruEmpty = stubMineruSequence("token", mineruSubmits, "[]");
        var vlmCalls = new AtomicInteger();
        var router = new ParserRouter(pdfBox, mineruEmpty,
                (png, fb) -> { vlmCalls.incrementAndGet(); return "VLM 识别出的费用明细表：基础年费 12000 元。"; },
                false, defaultRouting);

        var parsed = router.parse(Phase2Fixtures.document(PipelineType.GENERAL_SECTION), mixedPdf, null);
        assertThat(mineruSubmits).hasValue(1);
        assertThat(vlmCalls).hasValue(1);
        assertThat(parsed.parser()).isEqualTo(ParserRouter.VLM);
        assertThat(parsed.routeReport().fallbackApplied()).isTrue();
        assertThat(parsed.blocks()).singleElement().satisfies(b -> assertThat(b.text()).contains("12000 元"));
    }

    @Test
    void unavailableParsersAndManualPdfjsFlagMixedPageImageOmissionRiskAndBlockAutoIngest() throws Exception {
        byte[] mixedPdf = buildPdf(doc -> {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            try (var cs = new PDPageContentStream(doc, page)) {
                writeLines(cs, 60, 760, List.of(
                        "Business Rule Document: standard shipping takes 24 hours across mainland regions.",
                        "Special freight surcharges are specified in the embedded table image below."));
                var img = LosslessFactory.createFromImage(doc, solidImage(220, 120, Color.DARK_GRAY));
                cs.drawImage(img, 70, 430, 440, 220);
            }
        });

        // Pipeline with MinerU failing (502) and VLM unavailable (throws VLM_KEY_MISSING)
        var env = new PipelineEnv(
                stubMineru("token", req -> new ProviderHttp.Response(502, new byte[0])),
                (png, fb) -> { throw new RagException("VLM_KEY_MISSING", "未配置视觉 OCR API Key。"); },
                defaultRouting);

        // 1. AUTO mode in ON_RISK: must degrade explicitly, emit MIXED_PAGE_IMAGE_OMISSION_RISK (REVIEW), and enter REVIEWING (NOT INDEXED!)
        String autoId = env.uploadPdf("mixed-degraded.pdf", mixedPdf, ReviewMode.ON_RISK);
        env.pipeline.parse(autoId, null);
        env.awaitSettled(autoId);

        var doc = env.repo.document(autoId).orElseThrow();
        assertThat(doc.status()).isEqualTo(DocumentStatus.REVIEWING);
        assertThat(doc.qualityStatus()).isEqualTo(DocumentQualityReport.STATUS_REVIEW_REQUIRED);
        assertThat(env.store.versionsByDoc(autoId)).isEmpty(); // NOT silently indexed!

        var quality = env.pipeline.qualityReport(autoId);
        assertThat(quality.issues()).anySatisfy(issue -> {
            assertThat(issue.code()).isEqualTo("MIXED_PAGE_IMAGE_OMISSION_RISK");
            assertThat(issue.severity()).isEqualTo(QualitySeverity.REVIEW);
            assertThat(issue.page()).isEqualTo(1);
            assertThat(issue.bbox()).hasSize(4);
        });
        var snapshot = env.pipeline.layoutSnapshot(autoId);
        assertThat(snapshot.routeReport()).isNotNull();
        assertThat(snapshot.routeReport().degradedPages()).hasSize(1);

        // 2. Manual PDFJS on mixed PDF ALSO triggers MIXED_PAGE_IMAGE_OMISSION_RISK (never claims full coverage)
        String manualId = env.uploadPdf("mixed-manual-pdfjs.pdf", mixedPdf, ReviewMode.ON_RISK);
        env.pipeline.parse(manualId, new ParseRequest(null, ParserMode.PDFJS, null, null, null, null));
        env.awaitSettled(manualId);
        assertThat(env.repo.document(manualId).orElseThrow().status()).isEqualTo(DocumentStatus.REVIEWING);
        assertThat(env.pipeline.qualityReport(manualId).issues())
                .extracting(QualityIssue::code)
                .contains("MIXED_PAGE_IMAGE_OMISSION_RISK");

        // 3. Pure scanned PDF when BOTH MinerU and VLM are unavailable -> fails loudly to PARSE_FAILED!
        byte[] pureScanPdf = buildPdf(doc2 -> {
            PDPage page = new PDPage(PDRectangle.A4);
            doc2.addPage(page);
            try (var cs = new PDPageContentStream(doc2, page)) {
                var fullScan = LosslessFactory.createFromImage(doc2, solidImage(200, 280, Color.BLACK));
                cs.drawImage(fullScan, 15, 20, 560, 800);
            }
        });
        String scanId = env.uploadPdf("unreadable-scan.pdf", pureScanPdf, ReviewMode.AUTO);
        env.pipeline.parse(scanId, null);
        env.awaitSettled(scanId);
        assertThat(env.repo.document(scanId).orElseThrow().status()).isEqualTo(DocumentStatus.PARSE_FAILED);
        assertThat(env.store.versionsByDoc(scanId)).isEmpty();

        // 4. Multi-page PDF (page 1 pure text + page 2 scanned) with both OCR parsers unavailable -> enters REVIEWING with SCANNED_PAGE_OCR_UNAVAILABLE
        byte[] partialScanPdf = buildPdf(doc3 -> {
            addTextPage(doc3, "Page 1 contains complete readable policy text describing standard approval rules and timelines.");
            PDPage page2 = new PDPage(PDRectangle.A4);
            doc3.addPage(page2);
            try (var cs = new PDPageContentStream(doc3, page2)) {
                var fullScan = LosslessFactory.createFromImage(doc3, solidImage(200, 280, Color.DARK_GRAY));
                cs.drawImage(fullScan, 15, 20, 560, 800);
            }
        });
        String partialScanId = env.uploadPdf("partial-scan-degraded.pdf", partialScanPdf, ReviewMode.ON_RISK);
        env.pipeline.parse(partialScanId, null);
        env.awaitSettled(partialScanId);
        assertThat(env.repo.document(partialScanId).orElseThrow().status()).isEqualTo(DocumentStatus.REVIEWING);
        assertThat(env.pipeline.qualityReport(partialScanId).issues())
                .anySatisfy(issue -> {
                    assertThat(issue.code()).isEqualTo("SCANNED_PAGE_OCR_UNAVAILABLE");
                    assertThat(issue.severity()).isEqualTo(QualitySeverity.REVIEW);
                    assertThat(issue.page()).isEqualTo(2);
                });
    }

    @Test
    void hybridAutoParseAndPartialReparsePreserveLayoutAndResolveMixedRisk() throws Exception {
        byte[] twoPageMixedPdf = buildPdf(doc -> {
            addTextPage(doc, "Page 1 pure text policy section: standard warranty lasts 24 months from installation date.");
            PDPage page2 = new PDPage(PDRectangle.A4);
            doc.addPage(page2);
            try (var cs = new PDPageContentStream(doc, page2)) {
                writeLines(cs, 60, 760, List.of("Page 2 Warranty Fee Schedule: refer to the table image below for extended plans."));
                var img = LosslessFactory.createFromImage(doc, solidImage(220, 120, Color.GRAY));
                cs.drawImage(img, 70, 440, 440, 210);
            }
        });

        // 1. Hybrid AUTO parse (MinerU unconfigured -> page 1 PDFBox native with bbox, page 2 VLM without bbox)
        // Must auto-ingest cleanly in ON_RISK with ZERO false BBOX_MISSING on page 2!
        var vlmPageCount = new AtomicInteger();
        var envHybrid = new PipelineEnv(
                stubMineru("", req -> { throw new AssertionError(); }),
                (png, fb) -> {
                    vlmPageCount.incrementAndGet();
                    return "| Plan | Price |\n| --- | --- |\n| Extended 3Y | 800 RMB |";
                },
                defaultRouting);
        String hybridId = envHybrid.uploadPdf("hybrid-warranty.pdf", twoPageMixedPdf, ReviewMode.ON_RISK);
        envHybrid.pipeline.parse(hybridId, null);
        envHybrid.awaitSettled(hybridId);

        assertThat(vlmPageCount).hasValue(1);
        var hybridDoc = envHybrid.repo.document(hybridId).orElseThrow();
        assertThat(hybridDoc.status()).isEqualTo(DocumentStatus.INDEXED);
        assertThat(envHybrid.pipeline.qualityReport(hybridId).openReviewCount()).isZero();
        var hybridSnapshot = envHybrid.pipeline.layoutSnapshot(hybridId);
        assertThat(hybridSnapshot.routeReport().parsersUsed())
                .containsExactlyInAnyOrder(PdfBoxParser.ROUTE, ParserRouter.VLM);
        assertThat(envHybrid.repo.chunks(hybridId)).anySatisfy(c -> {
            assertThat(c.meta().parser()).isEqualTo(PdfBoxParser.ROUTE);
            assertThat(c.positions()).isNotEmpty();
        });
        assertThat(envHybrid.repo.chunks(hybridId)).anySatisfy(c -> {
            assertThat(c.meta().parser()).isEqualTo(ParserRouter.VLM);
            assertThat(c.content()).contains("Extended 3Y");
        });

        // 2. Initially degraded mixed page -> partial reparse with VLM resolves MIXED_PAGE_IMAGE_OMISSION_RISK
        var allowVlm = new java.util.concurrent.atomic.AtomicBoolean(false);
        var envRecover = new PipelineEnv(
                stubMineru("", req -> { throw new AssertionError(); }),
                (png, fb) -> {
                    if (!allowVlm.get()) throw new RagException("VLM_TEMP_DOWN", "视觉模型暂时不可用");
                    return "| Plan | Price |\n| --- | --- |\n| Extended 3Y | 800 RMB |";
                },
                defaultRouting);
        String recId = envRecover.uploadPdf("recover-mixed.pdf", twoPageMixedPdf, ReviewMode.ON_RISK);
        envRecover.pipeline.parse(recId, null);
        envRecover.awaitSettled(recId);
        assertThat(envRecover.repo.document(recId).orElseThrow().status()).isEqualTo(DocumentStatus.REVIEWING);
        assertThat(envRecover.pipeline.qualityReport(recId).issues())
                .extracting(QualityIssue::code).contains("MIXED_PAGE_IMAGE_OMISSION_RISK");

        var page2Chunk = envRecover.repo.chunks(recId).stream()
                .filter(c -> c.positions().stream().anyMatch(p -> p.page() == 2))
                .findFirst().orElseThrow();
        allowVlm.set(true);
        envRecover.pipeline.reparse(page2Chunk.id(), new ParseRequest(null, ParserMode.VLM_OCR, null, null, null, null), 144);
        envRecover.awaitSettled(recId);

        assertThat(envRecover.pipeline.qualityReport(recId).issues())
                .extracting(QualityIssue::code).doesNotContain("MIXED_PAGE_IMAGE_OMISSION_RISK");
        envRecover.pipeline.approve(recId, true, 1, "reviewer");
        envRecover.awaitSettled(recId);
        assertThat(envRecover.repo.document(recId).orElseThrow().status()).isEqualTo(DocumentStatus.INDEXED);
    }

    // --- Helpers ---

    private static final class PipelineEnv {
        final ObjectMapper json = new ObjectMapper().registerModule(new JsonNullableModule());
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final MockRepository repo = new MockRepository(json);
        final MockObjectStore objects = new MockObjectStore();
        final MockDocStore store = new MockDocStore(json);
        final MockCacheService cache = new MockCacheService(meters);
        final MockDistributedLock lock = new MockDistributedLock();
        final PreprocessReviewProperties reviewProps = PreprocessReviewProperties.defaults();
        final LayoutSnapshotStore layoutStore = new LayoutSnapshotStore(objects, json);
        final DocumentQualityChecker checker = new DocumentQualityChecker(reviewProps);
        final IngestExecutionCoordinator coordinator;
        final MockIngestQueue queue;
        final IngestPipelineService pipeline;
        final DocumentWorkbenchService workbench;

        PipelineEnv(MineruClient mineru, VlmOcrClient vlm, PdfRoutingProperties routing) {
            var ragProps = Phase3Fixtures.properties(RagMode.MOCK);
            org.mockito.Mockito.when(ragProps.mineru()).thenReturn(new com.ragworkbench.config.RagProperties.Mineru("", "https://mineru.example"));
            org.mockito.Mockito.when(ragProps.rocketmq()).thenReturn(new com.ragworkbench.config.RagProperties.Rocketmq("127.0.0.1:19876", 0));
            RateLimiterService limiter = bucket -> {};
            EmbeddingClient embed = texts -> texts.stream().map(t -> EmbeddingClient.mockEmbedding(t, 128)).toList();
            var gateway = new ModelGateway(ragProps, limiter, meters, (inv, sink, cancel) -> new ModelBackend.Result("", 10, 10));
            var router = new ParserRouter(new PdfBoxParser(), mineru, vlm, false, routing);
            this.coordinator = new IngestExecutionCoordinator(repo, cache, lock, ragProps);
            this.queue = new MockIngestQueue(coordinator);
            this.pipeline = new IngestPipelineService(repo, objects, store, queue, embed, router, new OcrFixer(gateway),
                    lock, json, 0, true, layoutStore, checker, reviewProps);
            this.workbench = new DocumentWorkbenchService(repo, objects, store, lock, new UploadMimeValidator(), json, queue, reviewProps);
        }

        String uploadPdf(String name, byte[] bytes, ReviewMode mode) throws Exception {
            return workbench.upload(name, new ByteArrayInputStream(bytes), bytes.length,
                    PipelineType.GENERAL_SECTION, new DocumentAccess("ops", List.of("ops")), mode).document().id();
        }

        void awaitSettled(String docId) throws InterruptedException {
            long deadline = System.nanoTime() + 6_000_000_000L;
            while (System.nanoTime() < deadline) {
                var doc = repo.document(docId).orElse(null);
                var job = queue.latest(docId);
                boolean jobIdle = job == null || job.state() == JobState.DONE || job.state() == JobState.FAILED;
                boolean docIdle = doc == null || (doc.status() != DocumentStatus.PARSING && doc.status() != DocumentStatus.INDEXING
                        && !(doc.status() == DocumentStatus.APPROVED && "auto".equals(doc.approvalSource())));
                if (jobIdle && docIdle) return;
                Thread.sleep(15);
            }
            fail("Document did not settle: " + repo.document(docId) + " job=" + queue.latest(docId));
        }
    }

    private static MineruClient stubMineru(String token, ProviderHttp.Transport transport) {
        return new MineruClient(Phase2Fixtures.providers(RagMode.LIVE, token), bucket -> {}, transport, pause -> {});
    }

    private static MineruClient stubMineruSequence(String token, AtomicInteger submits, String contentListJson) throws IOException {
        return stubMineruCapturing(token, submits, new ArrayList<>(), contentListJson);
    }

    private static MineruClient stubMineruCapturing(String token, AtomicInteger submits, List<String> submitBodies,
                                                    String contentListJson) throws IOException {
        byte[] zipBytes = zip(Map.of("result/doc_content_list.json", contentListJson, "result/full.md", ""));
        var step = new AtomicInteger();
        return stubMineru(token, req -> {
            int n = step.incrementAndGet();
            return switch (n) {
                case 1 -> {
                    submits.incrementAndGet();
                    submitBodies.add(readRequestBody(req));
                    yield jsonResponse("{\"code\":0,\"data\":{\"batch_id\":\"b1\",\"file_urls\":[\"https://upload.example/doc\"]}}");
                }
                case 2 -> new ProviderHttp.Response(200, new byte[0]);
                case 3 -> jsonResponse("{\"code\":0,\"data\":{\"extract_result\":[{\"state\":\"done\",\"full_zip_url\":\"https://download.example/out.zip\"}]}}");
                case 4 -> new ProviderHttp.Response(200, zipBytes);
                default -> throw new AssertionError("Unexpected extra MinerU HTTP call #" + n + ": " + req.uri());
            };
        });
    }

    private static ProviderHttp.Response jsonResponse(String json) {
        return new ProviderHttp.Response(200, json.getBytes(StandardCharsets.UTF_8));
    }

    private static String readRequestBody(java.net.http.HttpRequest req) {
        var out = new ByteArrayOutputStream();
        req.bodyPublisher().orElseThrow().subscribe(new java.util.concurrent.Flow.Subscriber<>() {
            @Override public void onSubscribe(java.util.concurrent.Flow.Subscription s) { s.request(Long.MAX_VALUE); }
            @Override public void onNext(java.nio.ByteBuffer item) {
                byte[] b = new byte[item.remaining()];
                item.get(b);
                out.writeBytes(b);
            }
            @Override public void onError(Throwable t) {}
            @Override public void onComplete() {}
        });
        return out.toString(StandardCharsets.UTF_8);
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

    private interface PdfBuilder {
        void build(PDDocument doc) throws IOException;
    }

    private static byte[] buildPdf(PdfBuilder builder) throws IOException {
        try (var doc = new PDDocument(); var out = new ByteArrayOutputStream()) {
            builder.build(doc);
            doc.save(out);
            return out.toByteArray();
        }
    }

    private static void addTextPage(PDDocument doc, String text) throws IOException {
        PDPage page = new PDPage(PDRectangle.A4);
        doc.addPage(page);
        try (var cs = new PDPageContentStream(doc, page)) {
            writeLines(cs, 60, 740, List.of(text));
        }
    }

    private static void writeLines(PDPageContentStream cs, float x, float y, List<String> lines) throws IOException {
        cs.beginText();
        cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 11);
        cs.newLineAtOffset(x, y);
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) cs.newLineAtOffset(0, -16);
            cs.showText(lines.get(i));
        }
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
}
