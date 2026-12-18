package com.ragworkbench.ingest.quality;

import com.ragworkbench.config.PreprocessReviewProperties;
import com.ragworkbench.contract.*;
import com.ragworkbench.ingest.OcrFixer;
import com.ragworkbench.ingest.ParsedBlock;
import com.ragworkbench.ingest.ParserRouter;
import com.ragworkbench.ingest.PdfBoxParser;
import com.ragworkbench.ingest.layout.LayoutSnapshot;
import com.ragworkbench.ingest.pdf.PdfPageInspection;
import com.ragworkbench.ingest.pdf.PdfPageType;
import com.ragworkbench.ingest.pdf.PdfRouteReport;
import org.springframework.stereotype.Component;

import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
public class DocumentQualityChecker {
    private static final Pattern ZERO_WIDTH = Pattern.compile("[\\u200B-\\u200F\\u2060\\uFEFF]");
    private static final Pattern CLAUSE_OR_SHORT_LABEL = Pattern.compile(
            "^(?:第[一二三四五六七八九十百零0-9]+[章节条款]|\\d+(?:\\.\\d+)*\\s*\\S{1,24}|表\\s*\\d+|图\\s*\\d+)");

    public record CheckResult(DocumentQualityReport report, List<ChunkItem> annotatedChunks) {}

    private final PreprocessReviewProperties config;

    public DocumentQualityChecker(PreprocessReviewProperties config) {
        this.config = config;
    }

    public CheckResult check(DocumentItem doc, LayoutSnapshot snapshot, List<ParsedBlock> blocks,
                             List<ChunkItem> chunks, boolean ocrFixSkipped, boolean partialReparse) {
        return check(doc, snapshot, blocks, chunks, ocrFixSkipped, partialReparse,
                snapshot == null ? null : snapshot.routeReport());
    }

    public CheckResult check(DocumentItem doc, LayoutSnapshot snapshot, List<ParsedBlock> blocks,
                             List<ChunkItem> chunks, boolean ocrFixSkipped, boolean partialReparse,
                             PdfRouteReport routeReport) {
        var issues = new ArrayList<QualityIssue>();
        String parser = doc.parser();
        String ext = doc.ext() == null ? "" : doc.ext().toLowerCase(Locale.ROOT);
        boolean isPdf = "pdf".equals(ext);
        boolean supportsCoords = isPdf && (PdfBoxParser.ROUTE.equals(parser) || ParserRouter.MINERU.equals(parser));

        // 1. Document-level fatal checks (ERROR -> blocks auto-ingest even in AUTO mode)
        if (chunks == null || chunks.isEmpty()) {
            issues.add(issue("EMPTY_DOCUMENT_CHUNKS", QualitySeverity.ERROR, doc, null, null, null, null,
                    "解析与切片后未生成任何有效切片。", "0", ">= 1", "请检查原文件是否损坏或切换解析器后重新解析。"));
            return finish(doc, parser, ext, chunks == null ? List.of() : chunks, issues, partialReparse);
        }

        // 1b. PDF page precheck & routing degradation / mixed-page image omission risk checks
        if (isPdf && routeReport != null) {
            checkPdfRoutingRisks(doc, routeReport, chunks, issues);
        }

        long totalDocChars = 0;
        long totalDocGarbled = 0;
        long totalDocMeaningful = 0;
        for (var chunk : chunks) {
            var stats = charStats(chunk.content());
            totalDocChars += stats.nonWhitespace;
            totalDocGarbled += stats.garbled;
            totalDocMeaningful += stats.meaningful;
        }
        if (totalDocMeaningful == 0) {
            issues.add(issue("NO_MEANINGFUL_TEXT", QualitySeverity.ERROR, doc, null, null, null, null,
                    "文档解析结果不包含任何有效文字或数字。", "0", ">= 1", "可能为纯图扫描件或字体映射损坏，建议切换 VLM OCR 或 MinerU 解析。"));
        } else if (totalDocChars > 0 && (double) totalDocGarbled / totalDocChars > config.garbledErrorRatio()) {
            double ratio = (double) totalDocGarbled / totalDocChars;
            issues.add(issue("DOC_GARBLED_SEVERE", QualitySeverity.ERROR, doc, null, null, null, null,
                    "整篇文档乱码字符比例严重超标。", pct(ratio), pct(config.garbledErrorRatio()),
                    "请更换解析器（如 MinerU / VLM OCR）重新解析，禁止直接入库。"));
        }

        // 2. OCR quality checks (document-level & block-level)
        if (ocrFixSkipped) {
            issues.add(issue("OCR_FIX_FAILED", QualitySeverity.REVIEW, doc, null, null, null, null,
                    "OCR 纠错阶段失败率超限并已回滚，需人工复核识别文本。", "rolled_back", "failureRate <= 30%",
                    "进入审核台检查疑似错字或局部重新识别。"));
        }
        if (snapshot != null) {
            for (var block : snapshot.blocks()) {
                if (block.ocrConfidence() != null) {
                    if (block.ocrConfidence() < config.ocrMinConfidence() * 0.6) {
                        issues.add(issue("OCR_CONFIDENCE_CRITICAL", QualitySeverity.ERROR, doc, block.blockId(), null,
                                block.page(), firstRect(block.positions()),
                                "OCR 识别置信度极低，关键内容可能不可用。", String.format(Locale.ROOT, "%.2f", block.ocrConfidence()),
                                String.format(Locale.ROOT, ">= %.2f", config.ocrMinConfidence() * 0.6),
                                "建议使用更高 DPI 或更换 OCR 引擎重解析该页。"));
                    } else if (block.ocrConfidence() < config.ocrMinConfidence()) {
                        issues.add(issue("OCR_CONFIDENCE_LOW", QualitySeverity.REVIEW, doc, block.blockId(), null,
                                block.page(), firstRect(block.positions()),
                                "OCR 识别置信度低于阈值，需人工核对。", String.format(Locale.ROOT, "%.2f", block.ocrConfidence()),
                                String.format(Locale.ROOT, ">= %.2f", config.ocrMinConfidence()),
                                "对照原页定位核对并修正识别文字。"));
                    }
                }
            }
        }

        // Suspected missed pages (only for full-document paginated PDFs with >= 3 pages)
        if (!partialReparse && isPdf && doc.pageCount() != null && doc.pageCount() >= 3) {
            var coveredPages = new HashSet<Integer>();
            for (var chunk : chunks) {
                chunk.positions().forEach(p -> { if (p.page() >= 1 && p.page() <= doc.pageCount()) coveredPages.add(p.page()); });
            }
            if (blocks != null) {
                for (var block : blocks) {
                    if (block.page() != null && block.page() >= 1 && block.page() <= doc.pageCount() && !block.text().isBlank()) {
                        coveredPages.add(block.page());
                    }
                }
            }
            int missingPages = doc.pageCount() - coveredPages.size();
            double missingRatio = (double) missingPages / doc.pageCount();
            if (missingPages > 0 && missingRatio > config.missingPageCoverageRatio()) {
                issues.add(issue("SUSPECTED_MISSED_PAGES", QualitySeverity.REVIEW, doc, null, null, null, null,
                        "多页 PDF 存在较多未提取到文本的页面，疑似漏识别。", missingPages + "/" + doc.pageCount(),
                        "<= " + pct(config.missingPageCoverageRatio()),
                        "请抽查空白页原图，必要时切换 VLM OCR 局部重解析。"));
            }
        }

        // 3. Block-level layout & structure checks
        if (blocks != null && !blocks.isEmpty()) {
            checkBlockLayout(doc, blocks, supportsCoords, issues);
        }

        // 4. Chunk-level text, structure, bbox & duplicate checks
        var parentIds = chunks.stream().map(ChunkItem::parentId).filter(Objects::nonNull).collect(Collectors.toSet());
        var normalizedContentCounts = new HashMap<String, Integer>();
        for (var chunk : chunks) {
            if (parentIds.contains(chunk.id())) continue; // exclude parent containers from duplicate counting
            String norm = normalizeText(chunk.content());
            if (!norm.isEmpty()) normalizedContentCounts.merge(norm, 1, Integer::sum);
        }

        int leafCount = (int) chunks.stream().filter(c -> !parentIds.contains(c.id())).count();
        int duplicateLeafCount = 0;

        for (var chunk : chunks) {
            boolean isParent = parentIds.contains(chunk.id());
            String blockId = chunk.meta() != null && chunk.meta().sourceBlockIds() != null && !chunk.meta().sourceBlockIds().isEmpty()
                    ? chunk.meta().sourceBlockIds().getFirst() : null;
            Integer page = chunk.positions().isEmpty() ? null : chunk.positions().getFirst().page();
            List<Double> bbox = firstRect(chunk.positions());
            String text = chunk.content() == null ? "" : chunk.content();

            // 4.1 Empty / blank chunk
            if (text.isBlank() && chunk.kind() != ChunkKind.IMAGE) {
                issues.add(issue("EMPTY_CHUNK", QualitySeverity.REVIEW, doc, blockId, chunk.id(), page, bbox,
                        "存在空白内容切片。", "0 chars", ">= 1 char", "删除空白切片或重新解析对应页面。"));
                continue;
            }

            // 4.2 Text quality per chunk
            var stats = charStats(text);
            if (stats.replacementChars >= config.replacementCharReviewCount()) {
                issues.add(issue("UNICODE_REPLACEMENT_CHAR", QualitySeverity.REVIEW, doc, blockId, chunk.id(), page, bbox,
                        "切片包含 Unicode 替换字符（U+FFFD），疑似编码或字形映射损坏。",
                        stats.replacementChars + " chars", "< " + config.replacementCharReviewCount(),
                        "对照原文核对乱码位置，或切换 OCR 解析器局部重扫。"));
            } else if (stats.nonWhitespace > 0) {
                double garbledRatio = (double) stats.garbled / stats.nonWhitespace;
                if (garbledRatio > config.garbledReviewRatio()) {
                    issues.add(issue("CHUNK_GARBLED_HIGH", QualitySeverity.REVIEW, doc, blockId, chunk.id(), page, bbox,
                            "切片乱码及异常字符比例偏高。", pct(garbledRatio), "<= " + pct(config.garbledReviewRatio()),
                            "建议在审核台修正乱码或触发单块换档重解析。"));
                }
            }

            if (stats.totalCodePoints > 0 && stats.zeroWidth > 0) {
                double zwRatio = (double) stats.zeroWidth / stats.totalCodePoints;
                if (zwRatio >= config.zeroWidthReviewRatio()) {
                    issues.add(issue("ZERO_WIDTH_SEVERE", QualitySeverity.REVIEW, doc, blockId, chunk.id(), page, bbox,
                            "切片包含大量零宽隐藏字符。", pct(zwRatio), "< " + pct(config.zeroWidthReviewRatio()),
                            "清理异常零宽字符后重新检测。"));
                } else if (zwRatio >= config.zeroWidthWarningRatio()) {
                    issues.add(issue("ZERO_WIDTH_WARNING", QualitySeverity.WARNING, doc, blockId, chunk.id(), page, bbox,
                            "切片包含少量零宽字符。", pct(zwRatio), "< " + pct(config.zeroWidthWarningRatio()),
                            "可按需在后续抽检中清理。"));
                }
            }

            // Repeated lines inside chunk
            var lines = text.lines().map(String::strip).filter(l -> l.length() >= 4).toList();
            if (lines.size() >= 6) {
                long distinct = lines.stream().distinct().count();
                double dupRatio = 1.0 - (double) distinct / lines.size();
                if (dupRatio >= 0.75) {
                    issues.add(issue("REPEATED_TEXT_SEVERE", QualitySeverity.REVIEW, doc, blockId, chunk.id(), page, bbox,
                            "切片内存在大量重复文本行。", pct(dupRatio), "< 75%",
                            "核查是否因页眉页脚或 OCR 重复识别导致，并编辑清理。"));
                } else if (dupRatio >= 0.50) {
                    issues.add(issue("REPEATED_TEXT_WARNING", QualitySeverity.WARNING, doc, blockId, chunk.id(), page, bbox,
                            "切片内存在较多重复文本行。", pct(dupRatio), "< 50%",
                            "可后续抽检确认是否属于正常模板重复。"));
                }
            }

            // 4.3 Existing OCR low-confidence signal reuse
            if (chunk.meta() != null && Boolean.TRUE.equals(chunk.meta().lowConfidence())
                    || (chunk.kind() == ChunkKind.TEXT && OcrFixer.lowConfidence(text))) {
                issues.add(issue("OCR_LOW_CONFIDENCE", QualitySeverity.REVIEW, doc, blockId, chunk.id(), page, bbox,
                        "切片命中低置信度/异常日期/无效链接等规则校验。", "lowConfidence=true", "false",
                        "核对关键数字、日期或链接并修正。"));
            }

            // 4.4 Table structure checks
            if (chunk.kind() == ChunkKind.TABLE) {
                boolean hasPipes = text.contains("|") && text.lines().count() >= 2;
                if (!hasPipes) {
                    issues.add(issue("TABLE_STRUCTURE_LOST", QualitySeverity.REVIEW, doc, blockId, chunk.id(), page, bbox,
                            "表格切片缺少标准表头或行列分隔结构。", "non-tabular", "markdown table",
                            "核对原表格结构并修正或切换 MinerU 重解析。"));
                } else if (hasBlankTableHeader(text)) {
                    issues.add(issue("TABLE_HEADER_MISSING", QualitySeverity.REVIEW, doc, blockId, chunk.id(), page, bbox,
                            "表格表头存在全部空白列。", "empty header", "non-empty header",
                            "补全缺失表头以保证检索可解释性。"));
                }
            }

            // 4.5 Coordinate / bbox validation ONLY for coordinate-capable PDF parsers (per-chunk aware for hybrid PDF)
            String chunkParser = chunk.meta() != null && chunk.meta().parser() != null && !chunk.meta().parser().isBlank()
                    ? chunk.meta().parser() : parser;
            boolean chunkSupportsCoords = isPdf && (PdfBoxParser.ROUTE.equals(chunkParser)
                    || ParserRouter.MINERU.equals(chunkParser) || ParserRouter.REGION_VLM.equals(chunkParser));
            if (chunkSupportsCoords) {
                if (chunk.positions().isEmpty()) {
                    issues.add(issue("BBOX_MISSING", QualitySeverity.REVIEW, doc, blockId, chunk.id(), page, null,
                            "PDF 切片缺少应有的物理页码与 bbox 坐标。", "0 positions", ">= 1 position",
                            "建议重新解析以恢复原文溯源高亮坐标。"));
                } else {
                    for (var pos : chunk.positions()) {
                        if (isBboxOutOfBounds(pos, config.bboxTolerancePt())) {
                            issues.add(issue("BBOX_OUT_OF_BOUNDS", QualitySeverity.REVIEW, doc, blockId, chunk.id(),
                                    pos.page(), pos.rect(), "切片 bbox 坐标越界或矩形无效。",
                                    pos.rect().toString(), "within [0, pageSize]", "核查页面旋转/裁剪盒坐标并重解析。"));
                            break;
                        }
                    }
                }
            }

            // 4.6 Chunk length & provenance checks (avoid false positives on headings, tables, clauses, images)
            if (!isParent && chunk.kind() == ChunkKind.TEXT) {
                String trimmed = text.strip();
                boolean looksLikeHeadingOrLabel = CLAUSE_OR_SHORT_LABEL.matcher(trimmed).find()
                        || (chunk.headingPath() != null && !chunk.headingPath().isEmpty()
                        && trimmed.equals(chunk.headingPath().getLast()));
                if (trimmed.codePointCount(0, trimmed.length()) < config.shortChunkChars()
                        && !looksLikeHeadingOrLabel && leafCount > 2) {
                    issues.add(issue("CHUNK_TOO_SHORT", QualitySeverity.WARNING, doc, blockId, chunk.id(), page, bbox,
                            "正文切片异常过短，可能被过度切碎。", trimmed.codePointCount(0, trimmed.length()) + " chars",
                            ">= " + config.shortChunkChars() + " chars", "可在审核台与相邻分块合并。"));
                }
            }
            if (!isParent && chunk.tokens() > config.oversizedChunkUnitsReview()) {
                issues.add(issue("CHUNK_OVERSIZED_REVIEW", QualitySeverity.REVIEW, doc, blockId, chunk.id(), page, bbox,
                        "切片长度严重超长，可能影响召回精度。", chunk.tokens() + " units",
                        "<= " + config.oversizedChunkUnitsReview(), "建议拆分该超长切片或调整切片窗口后重切片。"));
            } else if (!isParent && chunk.tokens() > config.oversizedChunkUnitsWarning()) {
                issues.add(issue("CHUNK_OVERSIZED_WARNING", QualitySeverity.WARNING, doc, blockId, chunk.id(), page, bbox,
                        "切片长度偏大。", chunk.tokens() + " units", "<= " + config.oversizedChunkUnitsWarning(),
                        "可按需拆分或后续调优切片窗口。"));
            }

            if (chunk.docId() == null || chunk.docId().isBlank() || chunk.docName() == null || chunk.docName().isBlank()) {
                issues.add(issue("PROVENANCE_INCOMPLETE", QualitySeverity.WARNING, doc, blockId, chunk.id(), page, bbox,
                        "切片来源文档元数据不完整。", "missing docId/docName", "complete", "重新切片以补齐来源信息。"));
            }

            if (!isParent) {
                String norm = normalizeText(text);
                if (!norm.isEmpty() && normalizedContentCounts.getOrDefault(norm, 0) > 1) {
                    duplicateLeafCount++;
                }
            }

            // Preserve genuine structural/reparse needsReview signals without forcing review merely for SCAN_OCR/VLM/MinerU
            boolean crossPageUnverifiedTable = chunk.kind() == ChunkKind.TABLE
                    && chunk.meta() != null
                    && chunk.meta().tableSpanPages() != null
                    && chunk.meta().tableSpanPages().size() > 1
                    && !Boolean.TRUE.equals(chunk.meta().tableHeaderDeduped());
            boolean blanketParserDefault = !partialReparse
                    && !crossPageUnverifiedTable
                    && (doc.pipelineType() == PipelineType.SCAN_OCR
                    || ParserRouter.VLM.equals(chunkParser)
                    || ParserRouter.MINERU.equals(chunkParser));
            if (chunk.needsReview() && !blanketParserDefault
                    && issues.stream().noneMatch(i -> Objects.equals(i.chunkId(), chunk.id())
                    && (i.severity() == QualitySeverity.REVIEW || i.severity() == QualitySeverity.ERROR))) {
                String reason = crossPageUnverifiedTable
                        ? "跨页表格合并或列结构存在异常，需人工复核。"
                        : partialReparse ? "局部重解析完成，请人工核对修正结果。" : "解析/纠错阶段标记该切片待人工复核。";
                String code = crossPageUnverifiedTable ? "TABLE_MERGE_ANOMALY"
                        : partialReparse ? "PARTIAL_REPARSE_REVIEW" : "PARSER_FLAGGED_REVIEW";
                // Partial reparse already transitions the document to REVIEWING for human sign-off;
                // do not emit a blocking REVIEW issue when the reparsed content itself passes all real quality rules.
                QualitySeverity severity = partialReparse && !crossPageUnverifiedTable
                        ? QualitySeverity.WARNING : QualitySeverity.REVIEW;
                issues.add(issue(code, severity, doc, blockId, chunk.id(), page, bbox,
                        reason, "needsReview=true", "false", "核对原文内容确认无误后取消待审标记。"));
            }
        }

        // Duplicate chunks ratio across document
        if (leafCount >= 4 && duplicateLeafCount > 0) {
            double dupRatio = (double) duplicateLeafCount / leafCount;
            if (dupRatio >= config.duplicateChunkReviewRatio()) {
                issues.add(issue("DUPLICATE_CHUNKS_HIGH", QualitySeverity.REVIEW, doc, null, null, null, null,
                        "文档存在大量重复切片。", pct(dupRatio), "< " + pct(config.duplicateChunkReviewRatio()),
                        "检查原文档是否包含重复页面或重复导出内容。"));
            } else if (dupRatio >= config.duplicateChunkWarningRatio()) {
                issues.add(issue("DUPLICATE_CHUNKS_WARNING", QualitySeverity.WARNING, doc, null, null, null, null,
                        "文档存在一定比例重复切片。", pct(dupRatio), "< " + pct(config.duplicateChunkWarningRatio()),
                        "可后续抽检去重。"));
            }
        }

        return finish(doc, parser, ext, chunks, issues, partialReparse);
    }

    private void checkPdfRoutingRisks(DocumentItem doc, PdfRouteReport routeReport,
                                      List<ChunkItem> chunks, List<QualityIssue> issues) {
        if (routeReport == null || routeReport.pages().isEmpty()) return;
        // Map first chunk per page so page-level mixed-image omission risks link directly to the workbench chunk view.
        var firstChunkByPage = new HashMap<Integer, ChunkItem>();
        for (var chunk : chunks) {
            if (chunk.parentId() != null || firstChunkByPage.values().stream().noneMatch(c -> c.id().equals(chunk.id()))) {
                for (var pos : chunk.positions()) {
                    firstChunkByPage.putIfAbsent(pos.page(), chunk);
                }
            }
        }
        for (PdfPageInspection page : routeReport.pages()) {
            ChunkItem anchor = firstChunkByPage.get(page.page());
            String chunkId = anchor == null ? null : anchor.id();
            List<Double> bbox = !page.contentImageUnionBbox().isEmpty()
                    ? page.contentImageUnionBbox()
                    : (anchor == null ? null : firstRect(anchor.positions()));

            if (page.pageType() == PdfPageType.MIXED_TEXT_IMAGE && PdfBoxParser.ROUTE.equals(page.actualParser())) {
                String actual = String.format(Locale.ROOT, "%d 张内容图，覆盖 %s（单图最大 %s）",
                        page.contentImageCount(), pct(page.contentImageCoverage()), pct(page.maxSingleImageCoverage()));
                String reason = page.degraded() && page.degradeReason() != null
                        ? "第 " + page.page() + " 页为图文混排页，" + page.degradeReason() + "。"
                        : "第 " + page.page() + " 页为图文混排页（存在非装饰性内容图片），但仅由 PDFBox 原生提取正文，存在图内表格/业务规则漏识别风险。";
                issues.add(issue("MIXED_PAGE_IMAGE_OMISSION_RISK", QualitySeverity.REVIEW, doc, null, chunkId,
                        page.page(), bbox, reason, actual, "需由 MinerU/VLM 视觉解析或人工确认",
                        "建议对该页使用 MinerU 或 VLM OCR 局部重解析，或对照原页确认无遗漏图内业务信息后再放行。"));
            } else if ((page.pageType() == PdfPageType.SCANNED || page.pageType() == PdfPageType.GARBLED_TEXT)
                    && page.degraded()) {
                String reason = "第 " + page.page() + " 页为"
                        + (page.pageType() == PdfPageType.SCANNED ? "扫描页" : "乱码页")
                        + "，但 MinerU/VLM 解析能力不可用，未能完成视觉识别。";
                issues.add(issue("SCANNED_PAGE_OCR_UNAVAILABLE", QualitySeverity.REVIEW, doc, null, chunkId,
                        page.page(), bbox, reason, "actualParser=" + page.actualParser(), "MinerU or VLM OCR",
                        "恢复 MinerU/VLM 服务后对该页执行局部重解析，禁止直接静默入库。"));
            } else if (!page.unparsedRegionBboxes().isEmpty()) {
                for (var regionRect : page.unparsedRegionBboxes()) {
                    issues.add(issue("UNPARSED_SMALL_REGION_RISK", QualitySeverity.REVIEW, doc, null, chunkId,
                            page.page(), regionRect,
                            "第 " + page.page() + " 页存在小面积可疑图片区域未能完成裁剪 OCR（服务不可用、超时或超出单页预算），可能漏掉重要条款。",
                            "unparsedRegions=" + page.unparsedRegionBboxes().size(), "全部可疑区域完成识别或人工确认",
                            "请在审核台对照高亮区域原文确认内容，或使用局部重解析补全后再放行。"));
                }
            } else if (page.degraded()) {
                issues.add(issue("PDF_PARSER_DEGRADED", QualitySeverity.WARNING, doc, null, chunkId,
                        page.page(), bbox,
                        "第 " + page.page() + " 页发生解析器降级：" + (page.degradeReason() == null ? "回退至原生解析" : page.degradeReason()),
                        "actual=" + page.actualParser(), "target=" + page.targetParser(),
                        "可抽检该页排版与表格完整性。"));
            }
        }
    }

    private void checkBlockLayout(DocumentItem doc, List<ParsedBlock> blocks, boolean supportsCoords, List<QualityIssue> issues) {
        // Check table column consistency & heading path anomalies at block level
        for (var block : blocks) {
            if (block.kind() == ChunkKind.TABLE && !block.rows().isEmpty()) {
                int expectedCols = block.rows().getFirst().size();
                boolean ragged = block.rows().stream().anyMatch(r -> r.size() != expectedCols);
                if (ragged) {
                    issues.add(issue("TABLE_COLUMNS_MISMATCH", QualitySeverity.REVIEW, doc, block.id(), null,
                            block.page(), firstRect(block.positions()),
                            "表格存在行列数不一致，可能发生单元格错位。", "ragged columns", "uniform=" + expectedCols,
                            "核对原表格并在审核台修正表格内容。"));
                }
            }
            if (block.headingPath().stream().anyMatch(String::isBlank)) {
                issues.add(issue("HEADING_HIERARCHY_GAP", QualitySeverity.WARNING, doc, block.id(), null,
                        block.page(), firstRect(block.positions()),
                        "标题层级路径存在跳级或空标题。", block.headingPath().toString(), "contiguous headings",
                        "可按需补全标题路径以优化章节过滤。"));
            }
        }

        // Check reading-order vertical inversion on single-column coordinate blocks
        if (supportsCoords && blocks.size() >= 3) {
            int inversions = 0;
            ParsedBlock prev = null;
            for (var block : blocks) {
                if (prev != null && Objects.equals(prev.page(), block.page())
                        && !prev.positions().isEmpty() && !block.positions().isEmpty()) {
                    var pr = prev.positions().getFirst().rect();
                    var cr = block.positions().getFirst().rect();
                    // Flag sharp backward jump within the same horizontal column
                    boolean sameCol = Math.min(pr.get(1), cr.get(1)) > Math.max(pr.get(0), cr.get(0));
                    if (sameCol && cr.get(2) + 30.0 < pr.get(2)) {
                        inversions++;
                    }
                }
                prev = block;
            }
            if (inversions >= 2) {
                issues.add(issue("READING_ORDER_ANOMALY", QualitySeverity.WARNING, doc, null, null, null, null,
                        "同列同页块检测到疑似阅读顺序倒置。", inversions + " inversions", "< 2",
                        "抽检原文排版顺序，必要时调整切片顺序或切换解析器。"));
            }
        }
    }

    private CheckResult finish(DocumentItem doc, String parser, String ext, List<ChunkItem> chunks,
                               List<QualityIssue> issues, boolean partialReparse) {
        int errors = 0, reviews = 0, warnings = 0, openReviews = 0;
        var chunkIssues = new HashMap<String, List<QualityIssue>>();
        for (var item : issues) {
            switch (item.severity()) {
                case ERROR -> errors++;
                case REVIEW -> {
                    reviews++;
                    if (QualityIssue.STATUS_OPEN.equals(item.status())) openReviews++;
                }
                case WARNING -> warnings++;
            }
            if (item.chunkId() != null) {
                chunkIssues.computeIfAbsent(item.chunkId(), k -> new ArrayList<>()).add(item);
            }
        }

        var annotated = new ArrayList<ChunkItem>(chunks.size());
        for (var chunk : chunks) {
            var related = chunkIssues.getOrDefault(chunk.id(), List.of());
            boolean hasBlocking = related.stream().anyMatch(i -> i.severity() == QualitySeverity.ERROR
                    || (i.severity() == QualitySeverity.REVIEW && QualityIssue.STATUS_OPEN.equals(i.status())));
            boolean keepNeedsReview = hasBlocking || (partialReparse && chunk.needsReview());
            var codes = related.stream().map(QualityIssue::code).distinct().toList();
            String maxSeverity = related.stream().anyMatch(i -> i.severity() == QualitySeverity.ERROR) ? QualitySeverity.ERROR.value()
                    : related.stream().anyMatch(i -> i.severity() == QualitySeverity.REVIEW) ? QualitySeverity.REVIEW.value()
                    : related.isEmpty() ? null : QualitySeverity.WARNING.value();
            var baseMeta = chunk.meta() == null
                    ? new ChunkMeta(parser, doc.pipelineType(), null, null, null, null, null, null, null, null)
                    : chunk.meta();
            var nextMeta = baseMeta.withQuality(codes, maxSeverity);
            annotated.add(new ChunkItem(chunk.id(), chunk.docId(), chunk.docName(), chunk.ordinal(), chunk.kind(),
                    chunk.content(), chunk.contentForEmbed(), chunk.parentId(), chunk.positions(), chunk.headingPath(),
                    chunk.imageUrl(), chunk.tokens(), chunk.version(), keepNeedsReview, nextMeta));
        }

        String overall = errors > 0 ? DocumentQualityReport.STATUS_ERROR
                : openReviews > 0 ? DocumentQualityReport.STATUS_REVIEW_REQUIRED
                : warnings > 0 ? DocumentQualityReport.STATUS_WARNING
                : DocumentQualityReport.STATUS_PASSED;
        String summary = errors > 0 ? "检测到 " + errors + " 项严重错误，已阻止自动入库。"
                : openReviews > 0 ? "检测到 " + openReviews + " 项待人工复核异常。"
                : warnings > 0 ? "通过质量检测（含 " + warnings + " 项一般警告，可抽检）。"
                : "质量检测通过，未发现异常。";
        var report = new DocumentQualityReport(doc.id(), doc.version(), parser, ext, overall,
                errors, reviews, warnings, openReviews, List.copyOf(issues), System.currentTimeMillis(), summary);
        return new CheckResult(report, List.copyOf(annotated));
    }

    private static QualityIssue issue(String code, QualitySeverity severity, DocumentItem doc, String blockId,
                                      String chunkId, Integer page, List<Double> bbox, String reason,
                                      String actual, String threshold, String suggestion) {
        return new QualityIssue(UUID.randomUUID().toString(), code, severity, doc.id(), doc.version(),
                blockId, chunkId, page, bbox, reason, actual, threshold, suggestion, QualityIssue.STATUS_OPEN);
    }

    private record CharStats(long totalCodePoints, long nonWhitespace, long garbled, long replacementChars,
                             long zeroWidth, long meaningful) {}

    private static CharStats charStats(String text) {
        if (text == null || text.isEmpty()) return new CharStats(0, 0, 0, 0, 0, 0);
        long total = 0, nonWs = 0, garbled = 0, repl = 0, zw = 0, meaningful = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            total++;
            if (cp == 0x200B || cp == 0x200C || cp == 0x200D || cp == 0x200E || cp == 0x200F || cp == 0x2060 || cp == 0xFEFF) {
                zw++;
                continue;
            }
            boolean bad = cp == 0xFFFD || cp == '□' || cp <= 8 || (cp >= 0xE000 && cp <= 0xF8FF);
            if (Character.isWhitespace(cp) && !bad) continue;
            nonWs++;
            if (cp == 0xFFFD) repl++;
            if (bad) garbled++;
            else if (Character.isLetterOrDigit(cp)) meaningful++;
        }
        return new CharStats(total, nonWs, garbled, repl, zw, meaningful);
    }

    private static boolean hasBlankTableHeader(String markdown) {
        var firstLine = markdown.lines().filter(l -> !l.isBlank()).findFirst().orElse("");
        if (!firstLine.contains("|")) return false;
        String stripped = firstLine.replace("|", "").replace("-", "").strip();
        return stripped.isEmpty();
    }

    private static boolean isBboxOutOfBounds(ChunkPosition pos, double tolerance) {
        if (pos == null || pos.rect() == null || pos.rect().size() != 4
                || pos.pageSize() == null || pos.pageSize().size() != 2) return true;
        double l = pos.rect().get(0), r = pos.rect().get(1), t = pos.rect().get(2), b = pos.rect().get(3);
        double w = pos.pageSize().get(0), h = pos.pageSize().get(1);
        if (w <= 0 || h <= 0) return true;
        if (l >= r || t >= b) return true;
        return l < -tolerance || t < -tolerance || r > w + tolerance || b > h + tolerance;
    }

    private static List<Double> firstRect(List<ChunkPosition> positions) {
        return positions == null || positions.isEmpty() ? null : positions.getFirst().rect();
    }

    private static String normalizeText(String text) {
        if (text == null) return "";
        return Normalizer.normalize(text, Normalizer.Form.NFKC).replaceAll("\\s+", " ").strip().toLowerCase(Locale.ROOT);
    }

    private static String pct(double value) {
        return String.format(Locale.ROOT, "%.1f%%", value * 100.0);
    }
}
