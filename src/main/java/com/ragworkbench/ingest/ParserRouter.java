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
import java.util.stream.Collectors;
import java.util.stream.IntStream;

@Component
public class ParserRouter {
    private static final Logger LOG = LoggerFactory.getLogger(ParserRouter.class);

    public static final String MINERU = "mineru-cloud";
    public static final String VLM = "dashscope-vlm-ocr";
    public static final String DOCX = "docx-struct";
    public static final String EXCEL = "excel-kv";
    public static final String MARKDOWN = "markdown-tree";

    private final PdfBoxParser pdf;
    private final MineruClient mineru;
    private final VlmOcrClient vlm;
    private final boolean mock;
    private final PdfRoutingProperties routingConfig;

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
            default -> MARKDOWN;
        };
    }

    public ParsedDocument parse(DocumentItem doc, byte[] bytes, ParseRequest options, List<Integer> pages, Integer dpi) {
        if (!"pdf".equalsIgnoreCase(doc.ext())) {
            String route = parserRoute(doc.ext(), options, doc.pipelineType(), mineru.configured());
            return switch (route) {
                case MARKDOWN -> new ParsedDocument(route, null, OfficeAndTextParsers.parseMarkdown(
                        new String(bytes, StandardCharsets.UTF_8), "md"));
                case DOCX -> new ParsedDocument(route, null, OfficeAndTextParsers.parseDocx(bytes));
                case EXCEL -> new ParsedDocument(route, null, doc.ext().equals("csv")
                        ? List.of(OfficeAndTextParsers.tableBlock("csv-0",
                        OfficeAndTextParsers.parseCsv(new String(bytes, StandardCharsets.UTF_8)), List.of()))
                        : OfficeAndTextParsers.parseXlsx(bytes));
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

    private ParsedDocument parseAutoPdfWithPrecheck(DocumentItem doc, byte[] bytes, List<Integer> pages, int dpi) {
        var nativePdf = pdf.parse(bytes, pages);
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

        // Fast path: every selected page is clean PURE_TEXT (decorative logos/watermarks already filtered).
        if (elevatedPages.isEmpty()) {
            var finalInspections = inspected.stream()
                    .map(i -> i.withRouting(PdfBoxParser.ROUTE, PdfBoxParser.ROUTE, false, null))
                    .toList();
            var allNativeBlocks = flattenPages(selectedPages, nativeByPage);
            var report = new PdfRouteReport(ParserMode.AUTO.value(), PdfBoxParser.ROUTE, List.of(PdfBoxParser.ROUTE),
                    "全部选中页面预检为纯文本，优先使用 PDFBox 原生提取", false, null, 0, 0, finalInspections);
            return new ParsedDocument(PdfBoxParser.ROUTE, pageCount, allNativeBlocks, Map.of(), null, report);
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

        var parsersUsed = orderedInspections.stream()
                .map(PdfPageInspection::actualParser)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        String effectiveParser = parsersUsed.contains(MINERU) ? MINERU
                : parsersUsed.contains(VLM) ? VLM : PdfBoxParser.ROUTE;
        String routeReason = buildRouteReason(orderedInspections, mineruCalls, vlmPageCalls, fallbackApplied);

        var report = new PdfRouteReport(ParserMode.AUTO.value(), effectiveParser, parsersUsed, routeReason,
                fallbackApplied, fallbackReason, mineruCalls, vlmPageCalls, orderedInspections);
        ParsedDocument.Reocr reocr = (parsersUsed.contains(MINERU) || parsersUsed.contains(VLM))
                ? block -> vlmPage(bytes, block.page(), (int) Math.min(dpi * 1.5, 300), null)
                : null;
        return new ParsedDocument(effectiveParser, pageCount, mergedBlocks, assets, reocr, report);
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
