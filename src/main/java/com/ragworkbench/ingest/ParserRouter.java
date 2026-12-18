package com.ragworkbench.ingest;

import com.ragworkbench.config.PdfRoutingProperties;
import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.ChunkKind;
import com.ragworkbench.contract.ChunkPosition;
import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.ParseRequest;
import com.ragworkbench.contract.ParserMode;
import com.ragworkbench.contract.PipelineType;
import com.ragworkbench.contract.RagMode;
import com.ragworkbench.error.RagException;
import com.ragworkbench.ingest.pdf.PdfPageInspection;
import com.ragworkbench.ingest.pdf.PdfPagePrechecker;
import com.ragworkbench.ingest.pdf.PdfPageType;
import com.ragworkbench.ingest.pdf.PdfRouteReport;
import com.ragworkbench.provider.MineruClient;
import com.ragworkbench.provider.ProviderHttp;
import com.ragworkbench.provider.VlmOcrClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

@Component
public class ParserRouter {
    private static final Logger LOG = LoggerFactory.getLogger(ParserRouter.class);

    public static final String MINERU = "mineru-cloud";
    public static final String VLM = "dashscope-vlm-ocr";
    public static final String REGION_VLM = "region-vlm-ocr";
    public static final String DOCX = "docx-struct";
    public static final String EXCEL = "excel-kv";
    public static final String MARKDOWN = "markdown-tree";
    public static final String PPT = "ppt-converter";

    private final PdfBoxParser pdf;
    private final MineruClient mineru;
    private final VlmOcrClient vlm;
    private final boolean mock;
    private final PdfRoutingProperties routingConfig;
    private PptConverter pptConverter = new PptConverter(com.ragworkbench.config.PptProperties.defaults());

    @Autowired(required = false)
    public void setPptConverter(PptConverter pptConverter) {
        if (pptConverter != null) this.pptConverter = pptConverter;
    }

    @Autowired
    public ParserRouter(PdfBoxParser pdf, MineruClient mineru, VlmOcrClient vlm,
                        RagProperties properties, PdfRoutingProperties routingConfig) {
        this(pdf, mineru, vlm, properties.mode() == RagMode.MOCK, routingConfig);
    }

    public ParserRouter(PdfBoxParser pdf, MineruClient mineru, VlmOcrClient vlm, boolean mock) {
        this(pdf, mineru, vlm, mock, PdfRoutingProperties.defaults());
    }

    public ParserRouter(PdfBoxParser pdf, MineruClient mineru, VlmOcrClient vlm, boolean mock,
                        PdfRoutingProperties routingConfig) {
        this.pdf = pdf;
        this.mineru = mineru;
        this.vlm = vlm;
        this.mock = mock;
        this.routingConfig = routingConfig == null ? PdfRoutingProperties.defaults() : routingConfig;
    }

    private ParsedDocument parsePpt(DocumentItem doc, byte[] bytes, ParseRequest options, List<Integer> pages, Integer dpi) {
        var result = pptConverter.convertOrExtract(bytes, doc.ext());
        if (result instanceof PptConverter.PdfResult pdfResult) {
            var asPdf = new DocumentItem(doc.id(), doc.name() + ".pdf", "pdf", pdfResult.pdfBytes().length,
                    doc.sha256(), doc.version(), doc.status(), doc.pipelineType(), doc.parser(), doc.chunker(),
                    doc.pageCount(), doc.chunkCount(), doc.needsReviewCount(), doc.errorMsg(),
                    doc.department(), doc.accessRoles(), doc.createdAt(), doc.updatedAt(),
                    doc.reviewMode(), doc.qualityStatus(), doc.qualityIssueCount(), doc.approvalSource(),
                    doc.approvedBy(), doc.approvedAt(), doc.layoutSnapshotKey(), doc.qualityReportKey(),
                    doc.docSummary(), doc.docKeywords(), doc.enrichmentStatus(), doc.enrichmentError(),
                    doc.parentDocId(), doc.sourceUrl());
            var routed = parse(asPdf, pdfResult.pdfBytes(), options, pages, dpi);
            return new ParsedDocument(PptConverter.PPT_SOFFICE_ROUTE + "->" + routed.parser(),
                    routed.pageCount(), routed.blocks(), routed.assets(), routed.reocr(), routed.routeReport());
        }
        var nativeSlides = (PptConverter.NativeSlidesResult) result;
        return new ParsedDocument(PptConverter.PPTX_NATIVE_ROUTE, nativeSlides.slideCount(), nativeSlides.blocks());
    }

    public static PipelineType defaultPipeline(String ext) {
        return ext.equals("xlsx") || ext.equals("csv") ? PipelineType.TABLE_KV : PipelineType.GENERAL_SECTION;
    }

    public static String parserRoute(String ext, ParseRequest options, PipelineType pipeline, boolean hasMineru) {
        if (ext.equals("pdf")) {
            var mode = mode(options);
            return switch (mode) {
                case MINERU -> MINERU;
                case VLM_OCR -> VLM;
                case PDFJS -> PdfBoxParser.ROUTE;
                case AUTO -> {
                    if (hasMineru && (pipeline == PipelineType.TABLE_KV || pipeline == PipelineType.SCAN_OCR)) yield MINERU;
                    yield pipeline == PipelineType.SCAN_OCR ? VLM : PdfBoxParser.ROUTE;
                }
            };
        }
        return switch (ext) {
            case "docx" -> DOCX;
            case "xlsx", "csv" -> EXCEL;
            case "ppt", "pptx" -> PPT;
            default -> MARKDOWN;
        };
    }

    public ParsedDocument parse(DocumentItem doc, byte[] bytes, ParseRequest options, List<Integer> pages, Integer dpi) {
        if (!"pdf".equalsIgnoreCase(doc.ext())) {
            String route = parserRoute(doc.ext(), options, doc.pipelineType(), false);
            return switch (route) {
                case MARKDOWN -> new ParsedDocument(route, null, OfficeAndTextParsers.parseMarkdown(
                        new String(bytes, StandardCharsets.UTF_8), "md"));
                case DOCX -> new ParsedDocument(route, null, OfficeAndTextParsers.parseDocx(bytes));
                case EXCEL -> new ParsedDocument(route, null, doc.ext().equals("csv")
                        ? List.of(OfficeAndTextParsers.tableBlock("csv-0",
                        OfficeAndTextParsers.parseCsv(new String(bytes, StandardCharsets.UTF_8)), List.of()))
                        : OfficeAndTextParsers.parseXlsx(bytes, options));
                case PPT -> parsePpt(doc, bytes, options, pages, dpi);
                default -> throw new IllegalStateException("Unexpected non-PDF route: " + route);
            };
        }

        int resolution = dpi == null ? 144 : dpi;
        var mode = mode(options);
        return switch (mode) {
            case PDFJS -> parseManualPdfBox(bytes, pages);
            case MINERU -> parseManualMineru(doc, bytes, pages);
            case VLM_OCR -> parseManualVlm(bytes, pages, resolution);
            case AUTO -> routingConfig.enabled()
                    ? parseAutoPdfWithPrecheck(doc, bytes, pages, resolution)
                    : parseLegacyAutoPdf(doc, bytes, options, pages, resolution);
        };
    }

    public ParsedDocument parse(DocumentItem doc, byte[] bytes, ParseRequest options) {
        return parse(doc, bytes, options, null, null);
    }

    private static ParserMode mode(ParseRequest options) {
        return options == null || options.parserMode() == null ? ParserMode.AUTO : options.parserMode();
    }

    // --- Manual parser modes (strictly honor user override while preserving risk telemetry) ---

    private ParsedDocument parseManualPdfBox(byte[] bytes, List<Integer> pages) {
        var nativePdf = pdf.parse(bytes, pages);
        var selectedPages = PdfBoxParser.selectedPages(nativePdf.pageCount(), pages);
        var tagged = nativePdf.blocks().stream().map(b -> b.withParser(PdfBoxParser.ROUTE)).toList();
        if (!routingConfig.enabled()) {
            return new ParsedDocument(PdfBoxParser.ROUTE, nativePdf.pageCount(), tagged);
        }
        var inspections = PdfPagePrechecker.inspect(bytes, selectedPages, tagged, routingConfig).stream()
                .map(i -> i.withRouting(PdfBoxParser.ROUTE, PdfBoxParser.ROUTE, false, null))
                .toList();
        var report = new PdfRouteReport(ParserMode.PDFJS.value(), PdfBoxParser.ROUTE, List.of(PdfBoxParser.ROUTE),
                "用户手动指定 PDFBox 原生提取", false, null, 0, 0, inspections);
        return new ParsedDocument(PdfBoxParser.ROUTE, nativePdf.pageCount(), tagged, Map.of(), null, report);
    }

    private ParsedDocument parseManualMineru(DocumentItem doc, byte[] bytes, List<Integer> pages) {
        var parsed = parseMineru(doc, bytes, pages, doc.pipelineType() == PipelineType.SCAN_OCR);
        var selectedPages = PdfBoxParser.selectedPages(parsed.pageCount(), pages);
        var inspections = selectedPages.stream()
                .map(p -> new PdfPageInspection(p, 0, 0, PdfPageType.MIXED_TEXT_IMAGE, 0, 0, 0, 0,
                        0, 0, 0, 0, 0, List.of(), List.of("用户手动指定 MinerU 解析"),
                        MINERU, MINERU, false, null))
                .toList();
        var report = new PdfRouteReport(ParserMode.MINERU.value(), MINERU, List.of(MINERU),
                "用户手动指定 MinerU 解析", false, null, 1, 0, inspections);
        return parsed.withRouteReport(report);
    }

    private ParsedDocument parseManualVlm(byte[] bytes, List<Integer> pages, int dpi) {
        try {
            var parsed = parseVlm(bytes, pages, dpi, null);
            var selectedPages = PdfBoxParser.selectedPages(parsed.pageCount(), pages);
            var inspections = selectedPages.stream()
                    .map(p -> new PdfPageInspection(p, 0, 0, PdfPageType.SCANNED, 0, 0, 0, 0,
                            0, 0, 0, 0, 0, List.of(), List.of("用户手动指定 VLM OCR 解析"),
                            VLM, VLM, false, null))
                    .toList();
            var report = new PdfRouteReport(ParserMode.VLM_OCR.value(), VLM, List.of(VLM),
                    "用户手动指定 VLM OCR 解析", false, null, 0, selectedPages.size(), inspections);
            return parsed.withRouteReport(report);
        } catch (RuntimeException e) {
            if (Thread.currentThread().isInterrupted()) throw e;
            var nativePdf = pdf.parse(bytes, pages);
            if (PdfBoxParser.isCmapGarbled(nativePdf.blocks())) throw e;
            var selectedPages = PdfBoxParser.selectedPages(nativePdf.pageCount(), pages);
            var inspected = routingConfig.enabled()
                    ? PdfPagePrechecker.inspect(bytes, selectedPages, nativePdf.blocks(), routingConfig)
                    : List.<PdfPageInspection>of();
            if (inspected.stream().anyMatch(i -> i.pageType() == PdfPageType.SCANNED || i.pageType() == PdfPageType.GARBLED_TEXT)) {
                throw e;
            }
            String reason = "手动 VLM 调用失败（" + sanitizeError(e) + "），已降级至 PDFBox 原生提取";
            var finalInspections = inspected.stream()
                    .map(i -> i.withRouting(VLM, PdfBoxParser.ROUTE, true, reason))
                    .toList();
            var mixedPages = finalInspections.stream()
                    .filter(i -> i.pageType() == PdfPageType.MIXED_TEXT_IMAGE)
                    .map(PdfPageInspection::page).collect(Collectors.toSet());
            var tagged = nativePdf.blocks().stream()
                    .map(b -> {
                        var withParser = b.withParser(PdfBoxParser.ROUTE);
                        return mixedPages.contains(b.page()) ? withParser.revise(withParser.text(), true, withParser.meta()) : withParser;
                    }).toList();
            var report = new PdfRouteReport(ParserMode.VLM_OCR.value(), PdfBoxParser.ROUTE, List.of(PdfBoxParser.ROUTE),
                    reason, true, reason, 0, 0, finalInspections);
            return new ParsedDocument(PdfBoxParser.ROUTE, nativePdf.pageCount(), tagged, Map.of(), null, report);
        }
    }

    // --- Smart AUTO PDF routing with lightweight page precheck & explicit non-silent degradation ---

    private record NativeBatchOutcome(ParsedDocument nativeDoc, boolean paginationApplied, int batchCount, String paginationReason) {}

    private NativeBatchOutcome parseNativeWithOptionalPagination(DocumentItem doc, byte[] bytes, List<Integer> pages) {
        int totalPages = pdf.pageSizes(bytes).size();
        var selectedPages = PdfBoxParser.selectedPages(totalPages, pages);
        int batchSize = Math.max(2, routingConfig.pageBatchSize());
        if (!routingConfig.paginationEnabled() || selectedPages.size() <= batchSize) {
            return new NativeBatchOutcome(pdf.parse(bytes, pages), false, 1,
                    selectedPages.size() <= batchSize ? "页数未超过分页阈值(" + batchSize + ")，单批解析" : "分页开关已关闭");
        }

        // Partition into contiguous batches (e.g. 23 pages -> 1-10, 11-20, 21-23).
        var batches = new ArrayList<List<Integer>>();
        for (int i = 0; i < selectedPages.size(); i += batchSize) {
            batches.add(List.copyOf(selectedPages.subList(i, Math.min(selectedPages.size(), i + batchSize))));
        }

        var semaphore = new Semaphore(Math.max(1, routingConfig.pageBatchConcurrency()));
        var futures = new ArrayList<CompletableFuture<List<ParsedBlock>>>(batches.size());
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1000L, routingConfig.pageBatchTimeoutMs()) * batches.size());
        int maxRetries = Math.max(0, routingConfig.pageBatchMaxRetries());

        for (var batchPages : batches) {
            var future = new CompletableFuture<List<ParsedBlock>>();
            Thread.ofVirtual().start(() -> {
                boolean acquired = false;
                try {
                    semaphore.acquire();
                    acquired = true;
                    RuntimeException lastError = null;
                    for (int attempt = 0; attempt <= maxRetries; attempt++) {
                        if (Thread.currentThread().isInterrupted()) {
                            future.completeExceptionally(new CancellationException("PDF 分页解析任务已取消"));
                            return;
                        }
                        try {
                            // Each batch opens its own independent PDDocument via pdf.parse; never share PDDocument across threads!
                            var part = pdf.parse(bytes, batchPages);
                            future.complete(part.blocks());
                            return;
                        } catch (RuntimeException e) {
                            if (Thread.currentThread().isInterrupted()) {
                                future.completeExceptionally(e);
                                return;
                            }
                            lastError = e;
                            LOG.warn("PDF batch {}-{} for doc {} v{} failed (attempt {}/{}): {}",
                                    batchPages.getFirst(), batchPages.getLast(), doc.id(), doc.version(),
                                    attempt + 1, maxRetries + 1, sanitizeError(e));
                        }
                    }
                    future.completeExceptionally(lastError != null ? lastError
                            : new RagException("PDF_BATCH_PARSE_FAILED", "PDF 分页子任务解析失败。", HttpStatus.INTERNAL_SERVER_ERROR, true, Map.of()));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    future.completeExceptionally(new CancellationException("PDF 分页解析等待被中断"));
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                } finally {
                    if (acquired) semaphore.release();
                }
            });
            futures.add(future);
        }

        // Wait & assemble strictly in ascending batch/page order (immune to out-of-order completion).
        var mergedBlocks = new ArrayList<ParsedBlock>();
        try {
            for (int i = 0; i < futures.size(); i++) {
                long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
                var batchBlocks = futures.get(i).get(Math.min(remainingMs, routingConfig.pageBatchTimeoutMs()), TimeUnit.MILLISECONDS);
                mergedBlocks.addAll(batchBlocks);
            }
        } catch (TimeoutException e) {
            futures.forEach(f -> f.cancel(true));
            throw new RagException("PDF_BATCH_TIMEOUT", "PDF 分页并行解析超时，已取消未完成子任务，未发布残缺版本。",
                    HttpStatus.GATEWAY_TIMEOUT, true, Map.of("batches", batches.size()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            futures.forEach(f -> f.cancel(true));
            throw new CancellationException("PDF 分页并行解析被中断");
        } catch (ExecutionException e) {
            futures.forEach(f -> f.cancel(true));
            if (e.getCause() instanceof RuntimeException re) throw re;
            throw new RagException("PDF_BATCH_PARSE_FAILED", "PDF 分页子任务失败，未发布残缺版本。",
                    HttpStatus.INTERNAL_SERVER_ERROR, true, Map.of());
        }

        String reason = String.format(Locale.ROOT, "按每批 %d 页拆分为 %d 批并发执行（PDFBox 本地线程隔离，并发上限 %d）",
                batchSize, batches.size(), routingConfig.pageBatchConcurrency());
        return new NativeBatchOutcome(new ParsedDocument(PdfBoxParser.ROUTE, totalPages, mergedBlocks), true, batches.size(), reason);
    }

    private ParsedDocument parseAutoPdfWithPrecheck(DocumentItem doc, byte[] bytes, List<Integer> pages, int dpi) {
        var nativeOutcome = parseNativeWithOptionalPagination(doc, bytes, pages);
        var nativePdf = nativeOutcome.nativeDoc();
        int pageCount = nativePdf.pageCount();
        var selectedPages = PdfBoxParser.selectedPages(pageCount, pages);
        var nativeByPage = groupByPage(nativePdf.blocks(), PdfBoxParser.ROUTE);

        var inspected = PdfPagePrechecker.inspect(bytes, selectedPages, nativePdf.blocks(), routingConfig);
        var inspectionByPage = new LinkedHashMap<Integer, PdfPageInspection>();
        for (var item : inspected) inspectionByPage.put(item.page(), item);

        boolean forceElevatedPipeline = doc.pipelineType() == PipelineType.SCAN_OCR
                || (doc.pipelineType() == PipelineType.TABLE_KV && mineru.configured());
        boolean allBlank = !inspected.isEmpty() && inspected.stream().allMatch(i -> i.pageType() == PdfPageType.BLANK_OR_LOW_TEXT);

        var elevatedPages = new ArrayList<Integer>();
        for (var item : inspected) {
            if (forceElevatedPipeline || item.pageType().requiresVisualOrLayoutParser() || allBlank) {
                elevatedPages.add(item.page());
            }
        }

        // Fast path: every selected page is clean PURE_TEXT (still enrich any suspicious small body regions via cropped Region VLM OCR!).
        if (elevatedPages.isEmpty()) {
            var blocksByPage = new LinkedHashMap<Integer, List<ParsedBlock>>();
            var finalByPage = new LinkedHashMap<Integer, PdfPageInspection>();
            for (var item : inspected) {
                blocksByPage.put(item.page(), new ArrayList<>(nativeByPage.getOrDefault(item.page(), List.of())));
                finalByPage.put(item.page(), item.withRouting(PdfBoxParser.ROUTE, PdfBoxParser.ROUTE, false, null));
            }
            int regionCalls = enrichSmallRegionsOnPureTextPages(bytes, blocksByPage, finalByPage);
            var finalInspections = selectedPages.stream().map(finalByPage::get).filter(Objects::nonNull).toList();
            var allBlocks = flattenPages(selectedPages, blocksByPage);
            var parsersUsed = new LinkedHashSet<String>();
            parsersUsed.add(PdfBoxParser.ROUTE);
            if (regionCalls > 0 && allBlocks.stream().anyMatch(b -> REGION_VLM.equals(b.meta().parser()))) {
                parsersUsed.add(REGION_VLM);
            }
            boolean anyDegraded = finalInspections.stream().anyMatch(PdfPageInspection::degraded);
            String reason = regionCalls > 0
                    ? "全部选中页面预检为纯文本，已对小面积可疑业务图执行裁剪区域 VLM OCR（" + regionCalls + " 处）"
                    : "全部选中页面预检为纯文本，优先使用 PDFBox 原生提取";
            var report = new PdfRouteReport(ParserMode.AUTO.value(), PdfBoxParser.ROUTE, List.copyOf(parsersUsed),
                    reason, anyDegraded, anyDegraded ? "部分小面积图片区域 OCR 失败或超限，已标记待复核" : null,
                    0, 0, finalInspections, regionCalls,
                    nativeOutcome.paginationApplied(), routingConfig.pageBatchSize(), nativeOutcome.batchCount(),
                    nativeOutcome.paginationReason());
            return new ParsedDocument(PdfBoxParser.ROUTE, pageCount, allBlocks, Map.of(), null, report);
        }

        // Prepare per-page output map, seeded with clean PDFBox native pages.
        var blocksByPage = new LinkedHashMap<Integer, List<ParsedBlock>>();
        var finalByPage = new LinkedHashMap<Integer, PdfPageInspection>();
        for (int p : selectedPages) {
            var insp = inspectionByPage.get(p);
            if (!elevatedPages.contains(p)) {
                blocksByPage.put(p, nativeByPage.getOrDefault(p, List.of()));
                finalByPage.put(p, insp.withRouting(PdfBoxParser.ROUTE, PdfBoxParser.ROUTE, false, null));
            }
        }

        var assets = new LinkedHashMap<String, byte[]>();
        var needsVlmPages = new ArrayList<Integer>();
        var degradedReasons = new LinkedHashMap<Integer, String>();
        int mineruCalls = 0;
        int vlmPageCalls = 0;
        boolean fallbackApplied = false;
        String fallbackReason = null;
        RuntimeException lastFatalError = null;
        boolean hasGarbledOrScan = elevatedPages.stream()
                .map(inspectionByPage::get)
                .anyMatch(i -> i.pageType() == PdfPageType.SCANNED || i.pageType() == PdfPageType.GARBLED_TEXT || allBlank);

        // Priority 1: MinerU (AT MOST 1 call / 1 upload per parse job).
        if (mineru.configured()) {
            boolean wholeDoc = pages == null && (
                    elevatedPages.size() == selectedPages.size()
                    || (double) elevatedPages.size() / selectedPages.size() >= routingConfig.mineruWholeDocPageRatio()
                    || (elevatedPages.getFirst() == 1 && elevatedPages.getLast() == pageCount)
                    || forceElevatedPipeline);
            List<Integer> mineruRequestedPages = wholeDoc ? null
                    : (pages != null ? selectedPages
                    : IntStream.rangeClosed(elevatedPages.getFirst(), elevatedPages.getLast()).boxed().toList());
            List<Integer> mineruCoveredPages = mineruRequestedPages == null ? selectedPages : mineruRequestedPages;
            try {
                mineruCalls = 1;
                var mineruDoc = parseMineru(doc, bytes, mineruRequestedPages, hasGarbledOrScan);
                assets.putAll(mineruDoc.assets());
                var mineruByPage = groupMineruBlocks(mineruDoc.blocks(), mineruCoveredPages);

                for (int p : mineruCoveredPages) {
                    var insp = inspectionByPage.get(p);
                    var mBlocks = mineruByPage.getOrDefault(p, List.of());
                    boolean elevated = elevatedPages.contains(p);
                    boolean poorMineru = elevated && (mBlocks.isEmpty() || PdfBoxParser.isCmapGarbled(mBlocks));
                    if (poorMineru) {
                        fallbackApplied = true;
                        fallbackReason = "MinerU 在第 " + p + " 页返回空或乱码结果，触发 VLM 兜底";
                        needsVlmPages.add(p);
                    } else if (!mBlocks.isEmpty()) {
                        blocksByPage.put(p, mBlocks);
                        finalByPage.put(p, insp.withRouting(MINERU, MINERU, false, null));
                    } else {
                        // Clean non-elevated page inside MinerU contiguous span that produced no MinerU blocks: keep native.
                        blocksByPage.put(p, nativeByPage.getOrDefault(p, List.of()));
                        finalByPage.put(p, insp.withRouting(MINERU, PdfBoxParser.ROUTE, false, null));
                    }
                }
            } catch (RuntimeException e) {
                if (Thread.currentThread().isInterrupted()) throw e;
                lastFatalError = e;
                fallbackApplied = true;
                fallbackReason = "MinerU 不可用或解析失败（" + sanitizeError(e) + "），尝试 VLM 兜底";
                LOG.warn("AUTO PDF MinerU failed for doc {}, falling back to VLM/degraded path: {}", doc.id(), sanitizeError(e));
                needsVlmPages.addAll(elevatedPages);
            }
        } else {
            needsVlmPages.addAll(elevatedPages);
        }

        // Priority 2: Page-level VLM fallback (ONLY on remaining elevated pages, never pure-text pages).
        String desiredPrimary = mineru.configured() ? MINERU : VLM;
        for (int p : needsVlmPages) {
            if (!routingConfig.vlmFallbackEnabled()) {
                fallbackApplied = true;
                String msg = "已关闭 VLM 兜底（rag.pdf-routing.vlm-fallback-enabled=false）且 MinerU 不可用";
                fallbackReason = fallbackReason == null ? msg : fallbackReason + "；" + msg;
                degradedReasons.put(p, msg);
                continue;
            }
            if (vlmPageCalls >= routingConfig.vlmMaxFallbackPages()) {
                fallbackApplied = true;
                String msg = "超出单文档 VLM 兜底页数上限（" + routingConfig.vlmMaxFallbackPages() + " 页）";
                fallbackReason = fallbackReason == null ? msg : fallbackReason + "；" + msg;
                degradedReasons.put(p, msg);
                continue;
            }
            try {
                vlmPageCalls++;
                String text = vlmPage(bytes, p, dpi, nativePdf);
                var vlmBlocks = OfficeAndTextParsers.parseMarkdown(text, "vlm-" + p).stream()
                        .map(block -> block.onPage(p, true).withParser(VLM))
                        .toList();
                if (vlmBlocks.isEmpty() || PdfBoxParser.isCmapGarbled(vlmBlocks)) {
                    fallbackApplied = true;
                    String msg = "VLM 在第 " + p + " 页返回空白或异常文本";
                    fallbackReason = fallbackReason == null ? msg : fallbackReason + "；" + msg;
                    degradedReasons.put(p, msg);
                } else {
                    blocksByPage.put(p, vlmBlocks);
                    finalByPage.put(p, inspectionByPage.get(p).withRouting(desiredPrimary, VLM, false, null));
                }
            } catch (RuntimeException e) {
                if (Thread.currentThread().isInterrupted()) throw e;
                lastFatalError = e;
                fallbackApplied = true;
                String msg = "VLM 不可用或调用失败（" + sanitizeError(e) + "）";
                fallbackReason = fallbackReason == null ? msg : fallbackReason + "；" + msg;
                LOG.warn("AUTO PDF VLM fallback failed for doc {} page {}: {}", doc.id(), p, sanitizeError(e));
                degradedReasons.put(p, msg);
            }
        }

        // Stage C: Explicit degradation handling — NEVER silently lose business info inside images!
        for (var entry : degradedReasons.entrySet()) {
            int p = entry.getKey();
            String reason = entry.getValue();
            var insp = inspectionByPage.get(p);
            var nativePageBlocks = nativeByPage.getOrDefault(p, List.of());
            if (insp.pageType() == PdfPageType.MIXED_TEXT_IMAGE) {
                var flagged = nativePageBlocks.stream()
                        .map(b -> b.revise(b.text(), true, b.meta()))
                        .toList();
                blocksByPage.put(p, flagged);
                finalByPage.put(p, insp.withRouting(desiredPrimary, PdfBoxParser.ROUTE, true,
                        "图文混排页未能使用 MinerU/VLM（" + reason + "），已降级为 PDFBox 原生提取，存在图片内容漏识别风险"));
            } else if (insp.pageType() == PdfPageType.PURE_TEXT) {
                blocksByPage.put(p, nativePageBlocks);
                finalByPage.put(p, insp.withRouting(desiredPrimary, PdfBoxParser.ROUTE, true, reason));
            } else {
                // SCANNED / GARBLED_TEXT / BLANK_OR_LOW_TEXT: keep native (if any) marked needsReview so quality gate catches it
                var flagged = nativePageBlocks.stream()
                        .map(b -> b.revise(b.text(), true, b.meta()))
                        .toList();
                blocksByPage.put(p, flagged);
                finalByPage.put(p, insp.withRouting(desiredPrimary, PdfBoxParser.ROUTE, true,
                        "扫描/乱码页 OCR 解析能力不可用（" + reason + "），需人工复核或恢复解析器后重解析"));
            }
        }

        // Also enrich any non-elevated PURE_TEXT pages that contain suspicious small body regions via cropped Region VLM OCR.
        int regionCalls = enrichSmallRegionsOnPureTextPages(bytes, blocksByPage, finalByPage);

        var mergedBlocks = flattenPages(selectedPages, blocksByPage);
        var orderedInspections = selectedPages.stream().map(finalByPage::get).filter(Objects::nonNull).toList();

        // If EVERY selected page failed OCR and there is zero usable non-garbled text across the whole doc, fail loudly!
        boolean allPagesUnreadable = !orderedInspections.isEmpty()
                && orderedInspections.stream().allMatch(i -> i.degraded()
                && (i.pageType() == PdfPageType.SCANNED || i.pageType() == PdfPageType.GARBLED_TEXT || i.pageType() == PdfPageType.BLANK_OR_LOW_TEXT))
                && (mergedBlocks.isEmpty() || PdfBoxParser.isCmapGarbled(mergedBlocks));
        if (allPagesUnreadable) {
            if (lastFatalError != null) throw lastFatalError;
            throw new RagException("PDF_OCR_PARSER_UNAVAILABLE",
                    "扫描件/乱码 PDF 需要 MinerU 或 VLM OCR 解析，但当前均不可用或已关闭兜底。",
                    HttpStatus.BAD_GATEWAY, true, Map.of("pages", selectedPages));
        }

        var parsersUsedSet = new LinkedHashSet<String>();
        orderedInspections.stream().map(PdfPageInspection::actualParser).filter(Objects::nonNull).forEach(parsersUsedSet::add);
        if (regionCalls > 0 && mergedBlocks.stream().anyMatch(b -> REGION_VLM.equals(b.meta().parser()))) {
            parsersUsedSet.add(REGION_VLM);
        }
        var parsersUsed = List.copyOf(parsersUsedSet);
        String effectiveParser = parsersUsed.contains(MINERU) ? MINERU
                : parsersUsed.contains(VLM) ? VLM : PdfBoxParser.ROUTE;
        String routeReason = buildRouteReason(orderedInspections, mineruCalls, vlmPageCalls, fallbackApplied);
        String paginationNote = mineruCalls > 0
                ? "MinerU 云端维持单次上传策略（不按每" + routingConfig.pageBatchSize() + "页重复上传）；" + nativeOutcome.paginationReason()
                : nativeOutcome.paginationReason();

        var report = new PdfRouteReport(ParserMode.AUTO.value(), effectiveParser, parsersUsed, routeReason,
                fallbackApplied, fallbackReason, mineruCalls, vlmPageCalls, orderedInspections,
                regionCalls, nativeOutcome.paginationApplied(), routingConfig.pageBatchSize(),
                nativeOutcome.batchCount(), paginationNote);
        ParsedDocument.Reocr reocr = (parsersUsed.contains(MINERU) || parsersUsed.contains(VLM) || parsersUsed.contains(REGION_VLM))
                ? block -> vlmPage(bytes, block.page(), (int) Math.min(dpi * 1.5, 300), null)
                : null;
        return new ParsedDocument(effectiveParser, pageCount, mergedBlocks, assets, reocr, report);
    }

    /**
     * Crops suspicious small body-area image regions on PDFBox-parsed PURE_TEXT pages and runs bounded VLM OCR.
     * Distinct from full-page VLM OCR: sends genuinely cropped PNG bytes and tags blocks as {@link #REGION_VLM}.
     * Deduplicates against overlapping native text; any failed/over-budget region is recorded explicitly for review.
     */
    private int enrichSmallRegionsOnPureTextPages(byte[] bytes, Map<Integer, List<ParsedBlock>> blocksByPage,
                                                  Map<Integer, PdfPageInspection> finalByPage) {
        if (!routingConfig.regionOcrEnabled()) return 0;
        var semaphore = new Semaphore(Math.max(1, routingConfig.regionOcrConcurrency()));
        int totalCalls = 0;

        for (var entry : finalByPage.entrySet()) {
            int pageNo = entry.getKey();
            var insp = entry.getValue();
            if (!PdfBoxParser.ROUTE.equals(insp.actualParser()) || insp.smallRegions().isEmpty()) continue;

            var pageBlocks = new ArrayList<>(blocksByPage.getOrDefault(pageNo, List.of()));
            var failedBboxes = new ArrayList<List<Double>>();
            int completed = 0;
            int maxPerPage = Math.max(1, routingConfig.regionMaxPerPage());
            var pageSize = List.of(insp.pageWidth(), insp.pageHeight());

            // Cap regions per page; excess regions are explicitly flagged as unparsed (never silently dropped).
            var candidates = insp.smallRegions();
            if (candidates.size() > maxPerPage) {
                for (int i = maxPerPage; i < candidates.size(); i++) {
                    failedBboxes.add(candidates.get(i).rect());
                }
            }

            int toRun = Math.min(maxPerPage, candidates.size());
            var futures = new ArrayList<CompletableFuture<RegionOcrResult>>(toRun);
            for (int i = 0; i < toRun; i++) {
                var region = candidates.get(i);
                int regionIdx = i;
                var future = new CompletableFuture<RegionOcrResult>();
                Thread.ofVirtual().start(() -> {
                    boolean acquired = false;
                    try {
                        semaphore.acquire();
                        acquired = true;
                        byte[] croppedPng = pdf.renderRegion(bytes, pageNo, region.rect(),
                                routingConfig.regionOcrDpi(), routingConfig.regionMaxPixels());
                        String text = mock ? vlm.transcribe(croppedPng, "") : vlm.transcribe(croppedPng, "");
                        future.complete(new RegionOcrResult(regionIdx, region, text, null));
                    } catch (Throwable t) {
                        future.complete(new RegionOcrResult(regionIdx, region, null,
                                t instanceof RuntimeException re ? sanitizeError(re) : t.getClass().getSimpleName()));
                    } finally {
                        if (acquired) semaphore.release();
                    }
                });
                futures.add(future);
            }

            for (int i = 0; i < futures.size(); i++) {
                var region = candidates.get(i);
                totalCalls++;
                try {
                    var res = futures.get(i).get(Math.max(500L, routingConfig.regionOcrTimeoutMs()), TimeUnit.MILLISECONDS);
                    if (res.error() != null || res.text() == null || res.text().isBlank()) {
                        failedBboxes.add(region.rect());
                        continue;
                    }
                    String cleaned = res.text().strip();
                    completed++;
                    // Deduplicate against overlapping native text on the same page.
                    if (isDuplicateAtRegion(pageBlocks, region.rect(), cleaned)) {
                        continue;
                    }
                    var pos = List.of(new ChunkPosition(pageNo, region.rect(), pageSize));
                    var block = new ParsedBlock("region-vlm-p" + pageNo + "-" + res.index(), ChunkKind.TEXT, cleaned,
                            pos, List.of(), pageNo, null, null, null, false, null).withParser(REGION_VLM);
                    pageBlocks.add(block);
                } catch (Exception e) {
                    futures.get(i).cancel(true);
                    failedBboxes.add(region.rect());
                }
            }

            // Re-sort page blocks by top-left reading order after inserting region blocks.
            pageBlocks.sort(Comparator
                    .comparingDouble((ParsedBlock b) -> b.positions().isEmpty() ? Double.MAX_VALUE : b.positions().getFirst().rect().get(2))
                    .thenComparingDouble(b -> b.positions().isEmpty() ? Double.MAX_VALUE : b.positions().getFirst().rect().get(0)));
            blocksByPage.put(pageNo, pageBlocks);

            if (!failedBboxes.isEmpty() || completed > 0) {
                boolean degraded = insp.degraded() || !failedBboxes.isEmpty();
                String degradeReason = !failedBboxes.isEmpty()
                        ? "第 " + pageNo + " 页有 " + failedBboxes.size() + " 处小面积可疑图片区域未能完成裁剪 OCR（失败或超限），需人工复核"
                        : insp.degradeReason();
                finalByPage.put(pageNo, insp.withRegionOutcome(completed, failedBboxes, degraded, degradeReason));
            }
        }
        return totalCalls;
    }

    private record RegionOcrResult(int index, PdfPageInspection.SmallRegionCandidate region, String text, String error) {}

    private static boolean isDuplicateAtRegion(List<ParsedBlock> existingBlocks, List<Double> rect, String ocrText) {
        String normOcr = ocrText.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
        if (normOcr.isEmpty()) return true;
        double l1 = rect.get(0), r1 = rect.get(1), t1 = rect.get(2), b1 = rect.get(3);
        double area1 = Math.max(1.0, (r1 - l1) * (b1 - t1));
        for (var block : existingBlocks) {
            boolean overlaps = false;
            for (var pos : block.positions()) {
                var r = pos.rect();
                double ix = Math.max(0.0, Math.min(r1, r.get(1)) - Math.max(l1, r.get(0)));
                double iy = Math.max(0.0, Math.min(b1, r.get(3)) - Math.max(t1, r.get(2)));
                if (ix * iy / area1 >= 0.35) {
                    overlaps = true;
                    break;
                }
            }
            if (!overlaps) continue;
            String normExisting = block.text().replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
            if (normExisting.equals(normOcr) || normExisting.contains(normOcr)) {
                return true;
            }
        }
        return false;
    }

    private ParsedDocument parseLegacyAutoPdf(DocumentItem doc, byte[] bytes, ParseRequest options,
                                              List<Integer> pages, int resolution) {
        String route = parserRoute(doc.ext(), options, doc.pipelineType(), mineru.configured());
        return switch (route) {
            case VLM -> parseManualVlm(bytes, pages, resolution);
            case MINERU -> {
                try {
                    yield parseMineru(doc, bytes, pages, false);
                } catch (RuntimeException e) {
                    if (Thread.currentThread().isInterrupted()) throw e;
                    yield parseManualVlm(bytes, pages, resolution);
                }
            }
            default -> {
                var nativePdf = pdf.parse(bytes, pages);
                if (!PdfBoxParser.isCmapGarbled(nativePdf.blocks())) yield nativePdf;
                if (mineru.configured()) {
                    try {
                        yield parseMineru(doc, bytes, pages, true);
                    } catch (RuntimeException e) {
                        if (Thread.currentThread().isInterrupted()) throw e;
                        yield parseVlm(bytes, pages, resolution, nativePdf);
                    }
                }
                yield parseVlm(bytes, pages, resolution, nativePdf);
            }
        };
    }

    private static String buildRouteReason(List<PdfPageInspection> inspections, int mineruCalls, int vlmPageCalls,
                                           boolean fallbackApplied) {
        long pure = inspections.stream().filter(i -> i.pageType() == PdfPageType.PURE_TEXT).count();
        long mixed = inspections.stream().filter(i -> i.pageType() == PdfPageType.MIXED_TEXT_IMAGE).count();
        long scan = inspections.stream().filter(i -> i.pageType() == PdfPageType.SCANNED).count();
        long garbled = inspections.stream().filter(i -> i.pageType() == PdfPageType.GARBLED_TEXT).count();
        long degraded = inspections.stream().filter(PdfPageInspection::degraded).count();
        var sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT, "页面预检共 %d 页（纯文本 %d / 图文混排 %d / 扫描 %d / 乱码 %d）",
                inspections.size(), pure, mixed, scan, garbled));
        sb.append(String.format(Locale.ROOT, "；调用 MinerU %d 次、VLM %d 页", mineruCalls, vlmPageCalls));
        if (degraded > 0) {
            sb.append(String.format(Locale.ROOT, "；%d 页发生显式降级并标记待核查", degraded));
        } else if (fallbackApplied) {
            sb.append("；已触发兜底切换");
        }
        return sb.toString();
    }

    private static Map<Integer, List<ParsedBlock>> groupByPage(List<ParsedBlock> blocks, String parserName) {
        var map = new LinkedHashMap<Integer, List<ParsedBlock>>();
        for (var block : blocks) {
            var tagged = block.withParser(parserName);
            Integer page = tagged.page();
            if (page == null && !tagged.positions().isEmpty()) page = tagged.positions().getFirst().page();
            if (page != null) map.computeIfAbsent(page, k -> new ArrayList<>()).add(tagged);
        }
        return map;
    }

    private static Map<Integer, List<ParsedBlock>> groupMineruBlocks(List<ParsedBlock> blocks, List<Integer> coveredPages) {
        var map = new LinkedHashMap<Integer, List<ParsedBlock>>();
        int fallbackPage = coveredPages.isEmpty() ? 1 : coveredPages.getFirst();
        for (var block : blocks) {
            var tagged = block.withParser(MINERU);
            Integer page = tagged.page();
            if (page == null && !tagged.positions().isEmpty()) page = tagged.positions().getFirst().page();
            int resolved = page == null ? fallbackPage : page;
            map.computeIfAbsent(resolved, k -> new ArrayList<>()).add(tagged);
        }
        return map;
    }

    private static List<ParsedBlock> flattenPages(List<Integer> selectedPages, Map<Integer, List<ParsedBlock>> byPage) {
        var result = new ArrayList<ParsedBlock>();
        for (int p : selectedPages) {
            result.addAll(byPage.getOrDefault(p, List.of()));
        }
        return List.copyOf(result);
    }

    private ParsedDocument parseVlm(byte[] bytes, List<Integer> pages, int dpi, ParsedDocument nativePdf) {
        if (mock && nativePdf == null) nativePdf = pdf.parse(bytes, pages);
        int pageCount = nativePdf == null ? pdf.pageSizes(bytes).size() : nativePdf.pageCount();
        var blocks = new ArrayList<ParsedBlock>();
        for (int page : PdfBoxParser.selectedPages(pageCount, pages)) {
            String text = vlmPage(bytes, page, dpi, nativePdf);
            blocks.addAll(OfficeAndTextParsers.parseMarkdown(text, "vlm-" + page).stream()
                    .map(block -> block.onPage(page, true).withParser(VLM)).toList());
        }
        return new ParsedDocument(VLM, pageCount, blocks, Map.of(),
                block -> vlmPage(bytes, block.page(), (int) Math.min(dpi * 1.5, 300), null));
    }

    private String vlmPage(byte[] bytes, int page, int dpi, ParsedDocument nativePdf) {
        if (!mock) return vlm.transcribe(pdf.renderPage(bytes, page, dpi), "");
        var parsed = nativePdf == null ? pdf.parse(bytes, List.of(page)) : nativePdf;
        var lines = parsed.blocks().stream().filter(b -> b.page() == page).toList();
        String fallback = PdfBoxParser.isCmapGarbled(lines) ? ""
                : lines.stream().map(ParsedBlock::text).collect(Collectors.joining("\n"));
        return vlm.transcribe(new byte[0], fallback);
    }

    private ParsedDocument parseMineru(DocumentItem doc, byte[] bytes, List<Integer> pages, boolean garbled) {
        var sizes = pdf.pageSizes(bytes);
        var requested = PdfBoxParser.selectedPages(sizes.size(), pages);
        var range = pages == null || requested.isEmpty() ? null : List.of(requested.getFirst(), requested.getLast());
        boolean scan = garbled || doc.pipelineType() == PipelineType.SCAN_OCR;
        var artifact = mineru.parse(new MineruClient.SubmitInput(bytes, doc.name(), scan ? "vlm" : "pipeline", scan, null, range));
        var blocks = new ArrayList<ParsedBlock>();
        if (artifact.blocks().isEmpty()) {
            var markdown = OfficeAndTextParsers.parseMarkdown(artifact.markdown(), "mineru");
            if (requested.size() == 1) {
                int page = requested.getFirst();
                markdown = markdown.stream().map(block -> block.onPage(page, true).withParser(MINERU)).toList();
            } else {
                markdown = markdown.stream().map(block -> block.withParser(MINERU)).toList();
            }
            blocks.addAll(markdown);
        } else {
            var path = new ArrayList<String>();
            var selected = Set.copyOf(requested);
            for (int i = 0; i < artifact.blocks().size(); i++) {
                var source = artifact.blocks().get(i);
                int page = source.pageIdx() == null ? 1 : source.pageIdx() + 1;
                if (source.textLevel() != null && source.textLevel() > 0 && source.text() != null && !source.text().isEmpty()) {
                    OfficeAndTextParsers.setHeading(path, Math.min(6, source.textLevel()), source.text());
                }
                if (!selected.contains(page)) continue;
                String id = "mineru-" + page + "-" + i;
                var positions = mineruPositions(page, sizes.get(page - 1), source.bbox());
                blocks.add(mineruBlock(doc.id(), source, artifact, id, page, OfficeAndTextParsers.headings(path), positions)
                        .withParser(MINERU));
            }
        }
        return new ParsedDocument(MINERU, sizes.size(), blocks, artifact.assets(),
                block -> vlmPage(bytes, block.page(), 216, null));
    }

    static List<ChunkPosition> mineruPositions(int page, List<Double> size, List<Double> bbox) {
        if (bbox == null || bbox.size() != 4 || bbox.stream().anyMatch(v -> v == null || !Double.isFinite(v) || v < 0 || v > 1000)) {
            return List.of();
        }
        double width = size.get(0), height = size.get(1);
        return PositionUtils.mergePositions(List.of(new ChunkPosition(page, List.of(bbox.get(0) * width / 1000,
                bbox.get(2) * width / 1000, bbox.get(1) * height / 1000, bbox.get(3) * height / 1000), size)));
    }

    private static ParsedBlock mineruBlock(String docId, MineruClient.Block source, MineruClient.Artifact artifact,
                                            String id, int page, List<String> path, List<ChunkPosition> positions) {
        if ("table".equals(source.type())) {
            var rows = OfficeAndTextParsers.cellsFromHtml(source.tableBody());
            var table = OfficeAndTextParsers.tableBlock(id, rows, path);
            Double height = null;
            if (!positions.isEmpty() && !rows.isEmpty()) {
                var rect = positions.getFirst().rect();
                height = (rect.get(3) - rect.get(2)) / rows.size();
            }
            return new ParsedBlock(id, ChunkKind.TABLE, table.text(), positions, path, page, height, rows, null, true, table.meta());
        }
        String image = source.imgPath() == null ? null : source.imgPath().substring(source.imgPath().lastIndexOf('/') + 1);
        if ("image".equals(source.type()) && image != null && artifact.assets().containsKey(image)) {
            return new ParsedBlock(id, ChunkKind.IMAGE, String.join(" ", source.caption()), positions, path, page,
                    null, null, "/api/assets/" + docId + "/" + ProviderHttp.encode(image), true, null);
        }
        boolean equation = "equation".equals(source.type());
        return new ParsedBlock(id, equation ? ChunkKind.EQUATION : ChunkKind.TEXT,
                equation && source.latex() != null ? source.latex() : source.text(),
                positions, path, page, null, null, null, true, null);
    }

    private static String sanitizeError(RuntimeException e) {
        if (e instanceof RagException re) return re.detail().code();
        return e.getClass().getSimpleName();
    }
}
