package com.ragworkbench.ingest.layout;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.contract.BBoxSpace;
import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.DocumentQualityReport;
import com.ragworkbench.contract.ParseRequest;
import com.ragworkbench.error.RagException;
import com.ragworkbench.ingest.ParsedBlock;
import com.ragworkbench.ingest.ParserRouter;
import com.ragworkbench.ingest.PdfBoxParser;
import com.ragworkbench.ingest.pdf.PdfRouteReport;
import com.ragworkbench.storage.object.ObjectStore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

@Component
public class LayoutSnapshotStore {
    public static final String OCR_RULES_VERSION = "ocr-rules-2";
    public static final String TABLE_MERGER_VERSION = "table-merger-2";
    public static final String READING_ORDER_VERSION = "reading-order-1";

    private final ObjectStore objects;
    private final ObjectMapper json;

    public LayoutSnapshotStore(ObjectStore objects, ObjectMapper json) {
        this.objects = objects;
        this.json = json;
    }

    public LayoutSnapshot buildSnapshot(DocumentItem doc, String parser, Integer pageCount, ParseRequest options,
                                        boolean ocrFixEnabled, List<ParsedBlock> blocks, Collection<String> assetNames) {
        return buildSnapshot(doc, parser, pageCount, options, ocrFixEnabled, blocks, assetNames, null);
    }

    public LayoutSnapshot buildSnapshot(DocumentItem doc, String parser, Integer pageCount, ParseRequest options,
                                        boolean ocrFixEnabled, List<ParsedBlock> blocks, Collection<String> assetNames,
                                        PdfRouteReport routeReport) {
        String digest = parseConfigDigest(doc.ext(), parser, options, ocrFixEnabled);
        boolean hasCoords = blocks.stream().anyMatch(b -> !b.positions().isEmpty());
        BBoxSpace coordSpace = hasCoords ? BBoxSpace.PDF_POINTS : null;
        var assetKeys = assetNames == null ? List.<String>of()
                : assetNames.stream().filter(Objects::nonNull).sorted()
                .map(name -> name.contains("/") ? name : doc.id() + "/assets/" + name)
                .distinct().toList();

        var layoutBlocks = new ArrayList<LayoutSnapshot.LayoutBlock>(blocks.size());
        for (int i = 0; i < blocks.size(); i++) {
            var block = blocks.get(i);
            String imageAssetKey = extractAssetKey(doc.id(), block.imageUrl());
            var sourceIds = block.meta().sourceBlockIds() != null && !block.meta().sourceBlockIds().isEmpty()
                    ? block.meta().sourceBlockIds()
                    : List.of(block.id());
            String sheetName = block.meta().sheetName();
            if (sheetName == null && ("xlsx".equalsIgnoreCase(doc.ext()) || "csv".equalsIgnoreCase(doc.ext()))
                    && !block.headingPath().isEmpty()) {
                sheetName = block.headingPath().getFirst();
            }
            Integer rowStart = block.meta().rowStart();
            Integer rowEnd = block.meta().rowEnd();
            if (rowStart == null && !block.rows().isEmpty()) {
                rowStart = 1;
                rowEnd = block.rows().size();
            }
            layoutBlocks.add(new LayoutSnapshot.LayoutBlock(
                    block.id(),
                    block.kind(),
                    i,
                    block.text(),
                    block.rows(),
                    sheetName,
                    rowStart,
                    rowEnd,
                    block.headingPath(),
                    block.page(),
                    block.charHeight(),
                    block.positions(),
                    sourceIds,
                    imageAssetKey,
                    block.imageUrl(),
                    block.needsReview(),
                    null,
                    block.meta()));
        }

        return new LayoutSnapshot(
                LayoutSnapshot.CURRENT_SCHEMA_VERSION,
                LayoutSnapshot.STAGE_POST_OCR_PRE_CHUNK,
                doc.id(),
                doc.version(),
                doc.sha256(),
                parser,
                parserImplVersion(parser),
                digest,
                pageCount,
                coordSpace,
                layoutBlocks,
                assetKeys,
                System.currentTimeMillis(),
                routeReport);
    }

    public String saveAndVerify(LayoutSnapshot snapshot) throws IOException {
        validateStructure(snapshot);
        String key = snapshot.docId() + "/layout/v" + snapshot.docVersion() + "-" + UUID.randomUUID() + ".json";
        byte[] bytes = json.writeValueAsBytes(snapshot);
        objects.putBytes(key, bytes, "application/json");
        // Verify persisted snapshot can be read back cleanly before switching document reference.
        var roundTripped = load(key, snapshot.docId(), snapshot.sourceSha256());
        if (roundTripped.blocks().size() != snapshot.blocks().size()) {
            throw new RagException("LAYOUT_SNAPSHOT_CORRUPT", "Layout 快照持久化校验不一致。",
                    HttpStatus.INTERNAL_SERVER_ERROR, true, Map.of());
        }
        return key;
    }

    public LayoutSnapshot load(String key, String expectedDocId, String expectedSha256) throws IOException {
        if (key == null || key.isBlank()) {
            throw new RagException("LAYOUT_SNAPSHOT_MISSING", "文档缺少有效的 Layout 快照，请先重新解析。",
                    HttpStatus.CONFLICT, false, Map.of());
        }
        byte[] bytes;
        try {
            bytes = objects.getBytes(key);
        } catch (RagException notFound) {
            throw new RagException("LAYOUT_SNAPSHOT_MISSING", "找不到文档的 Layout 快照，请先重新解析。",
                    HttpStatus.CONFLICT, false, Map.of());
        }
        final LayoutSnapshot snapshot;
        try {
            snapshot = json.readValue(bytes, LayoutSnapshot.class);
        } catch (IOException e) {
            throw new RagException("LAYOUT_SNAPSHOT_CORRUPT", "Layout 快照损坏，无法反序列化，请重新解析。",
                    HttpStatus.UNPROCESSABLE_ENTITY, false, Map.of());
        }
        validateStructure(snapshot);
        if (!Objects.equals(expectedDocId, snapshot.docId())) {
            throw new RagException("LAYOUT_SNAPSHOT_MISMATCH", "Layout 快照与目标文档不匹配。",
                    HttpStatus.CONFLICT, false, Map.of());
        }
        if (expectedSha256 != null && !expectedSha256.equals(snapshot.sourceSha256())) {
            throw new RagException("LAYOUT_SNAPSHOT_STALE", "源文件已变更，旧 Layout 快照已失效，请重新解析。",
                    HttpStatus.CONFLICT, false, Map.of());
        }
        return snapshot;
    }

    public Optional<LayoutSnapshot> trySplicePages(DocumentItem doc, List<Integer> reparsedPages,
                                                   List<ParsedBlock> replacementBlocks, Collection<String> newAssetNames) {
        return trySplicePages(doc, reparsedPages, replacementBlocks, newAssetNames, null);
    }

    public Optional<LayoutSnapshot> trySplicePages(DocumentItem doc, List<Integer> reparsedPages,
                                                   List<ParsedBlock> replacementBlocks, Collection<String> newAssetNames,
                                                   PdfRouteReport partialRouteReport) {
        if (doc.layoutSnapshotKey() == null || reparsedPages == null || reparsedPages.isEmpty()) {
            return Optional.empty();
        }
        try {
            var base = load(doc.layoutSnapshotKey(), doc.id(), doc.sha256());
            var pageSet = Set.copyOf(reparsedPages);
            // Refuse unsafe splice if any existing block spans both inside and outside the reparsed page range.
            for (var block : base.blocks()) {
                var blockPages = blockPages(block);
                boolean touches = blockPages.stream().anyMatch(pageSet::contains);
                boolean outside = blockPages.stream().anyMatch(p -> !pageSet.contains(p));
                if (touches && outside) {
                    return Optional.empty();
                }
            }
            var merged = new ArrayList<ParsedBlock>();
            boolean inserted = false;
            int minPage = reparsedPages.stream().mapToInt(Integer::intValue).min().orElse(1);
            for (var block : base.blocks()) {
                var pages = blockPages(block);
                boolean inTarget = !pages.isEmpty() && pages.stream().allMatch(pageSet::contains);
                if (inTarget) {
                    if (!inserted) {
                        merged.addAll(replacementBlocks);
                        inserted = true;
                    }
                    continue;
                }
                if (!inserted && !pages.isEmpty() && pages.getFirst() > minPage) {
                    merged.addAll(replacementBlocks);
                    inserted = true;
                }
                merged.add(block.toParsedBlock());
            }
            if (!inserted) merged.addAll(replacementBlocks);
            var assets = new LinkedHashSet<>(base.assetKeys());
            if (newAssetNames != null) {
                for (String name : newAssetNames) {
                    assets.add(name.contains("/") ? name : doc.id() + "/assets/" + name);
                }
            }
            var mergedRoute = mergeRouteReports(base.routeReport(), partialRouteReport);
            var rebuilt = buildSnapshot(doc, base.parser(), base.pageCount(), null, false, merged, assets, mergedRoute);
            // Preserve base parseConfigDigest to keep config provenance intact.
            return Optional.of(new LayoutSnapshot(rebuilt.schemaVersion(), rebuilt.stage(), rebuilt.docId(),
                    rebuilt.docVersion(), rebuilt.sourceSha256(), rebuilt.parser(), rebuilt.parserImplVersion(),
                    base.parseConfigDigest(), rebuilt.pageCount(), rebuilt.coordinateSystem(),
                    rebuilt.blocks(), rebuilt.assetKeys(), System.currentTimeMillis(), mergedRoute));
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    private static PdfRouteReport mergeRouteReports(PdfRouteReport base, PdfRouteReport partial) {
        if (base == null) return partial;
        if (partial == null) return base;
        var byPage = new LinkedHashMap<Integer, com.ragworkbench.ingest.pdf.PdfPageInspection>();
        for (var p : base.pages()) byPage.put(p.page(), p);
        for (var p : partial.pages()) byPage.put(p.page(), p);
        var mergedPages = byPage.values().stream()
                .sorted(Comparator.comparingInt(com.ragworkbench.ingest.pdf.PdfPageInspection::page))
                .toList();
        var parsersUsed = mergedPages.stream()
                .map(com.ragworkbench.ingest.pdf.PdfPageInspection::actualParser)
                .filter(Objects::nonNull).distinct().toList();
        return new PdfRouteReport(base.requestedMode(), base.effectiveParser(), parsersUsed,
                base.routeReason() + "；局部重解析已更新", base.fallbackApplied() || partial.fallbackApplied(),
                partial.fallbackReason() != null ? partial.fallbackReason() : base.fallbackReason(),
                base.mineruCalls() + partial.mineruCalls(), base.vlmPageCalls() + partial.vlmPageCalls(),
                mergedPages);
    }

    public String saveQualityReport(DocumentQualityReport report) throws IOException {
        String key = report.docId() + "/quality/v" + report.docVersion() + "-" + UUID.randomUUID() + ".json";
        objects.putBytes(key, json.writeValueAsBytes(report), "application/json");
        return key;
    }

    public Optional<DocumentQualityReport> loadQualityReport(String key) {
        if (key == null || key.isBlank()) return Optional.empty();
        try {
            return Optional.of(json.readValue(objects.getBytes(key), DocumentQualityReport.class));
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    public static String parseConfigDigest(String ext, String parser, ParseRequest options, boolean ocrFixEnabled) {
        String mode = options == null || options.parserMode() == null ? "auto" : options.parserMode().value();
        String seed = String.join("|",
                Objects.requireNonNullElse(ext, ""),
                Objects.requireNonNullElse(parser, ""),
                parserImplVersion(parser),
                mode,
                String.valueOf(ocrFixEnabled),
                OCR_RULES_VERSION,
                TABLE_MERGER_VERSION,
                READING_ORDER_VERSION);
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(seed.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String parserImplVersion(String parser) {
        if (parser == null) return "unknown";
        return switch (parser) {
            case PdfBoxParser.ROUTE -> "pdfbox-3.0.4";
            case ParserRouter.MINERU -> "mineru-v4";
            case ParserRouter.VLM -> "vlm-ocr-1";
            case ParserRouter.DOCX -> "poi-xwpf-5.4";
            case ParserRouter.EXCEL -> "poi-xssf-5.4";
            case ParserRouter.MARKDOWN -> "markdown-tree-1";
            default -> parser + "-1";
        };
    }

    private static void validateStructure(LayoutSnapshot snapshot) {
        if (snapshot == null) {
            throw new RagException("LAYOUT_SNAPSHOT_CORRUPT", "Layout 快照为空。", HttpStatus.UNPROCESSABLE_ENTITY, false, Map.of());
        }
        if (!LayoutSnapshot.CURRENT_SCHEMA_VERSION.equals(snapshot.schemaVersion())) {
            throw new RagException("UNSUPPORTED_LAYOUT_SCHEMA",
                    "不支持的 Layout 快照版本：" + snapshot.schemaVersion() + "，请重新解析文档。",
                    HttpStatus.UNPROCESSABLE_ENTITY, false, Map.of());
        }
        if (!LayoutSnapshot.STAGE_POST_OCR_PRE_CHUNK.equals(snapshot.stage())) {
            throw new RagException("UNSUPPORTED_LAYOUT_STAGE", "Layout 快照阶段不受支持。",
                    HttpStatus.UNPROCESSABLE_ENTITY, false, Map.of());
        }
        if (snapshot.docId() == null || snapshot.docId().isBlank() || snapshot.sourceSha256() == null || snapshot.sourceSha256().isBlank()) {
            throw new RagException("LAYOUT_SNAPSHOT_CORRUPT", "Layout 快照缺少文档标识或源文件哈希。",
                    HttpStatus.UNPROCESSABLE_ENTITY, false, Map.of());
        }
        for (String key : snapshot.assetKeys()) {
            if (key.startsWith("http://") || key.startsWith("https://") || key.contains("?")) {
                throw new RagException("LAYOUT_SNAPSHOT_CORRUPT", "Layout 快照禁止存储临时签名 URL。",
                        HttpStatus.UNPROCESSABLE_ENTITY, false, Map.of());
            }
        }
    }

    private static List<Integer> blockPages(LayoutSnapshot.LayoutBlock block) {
        var set = new TreeSet<Integer>();
        if (block.page() != null && block.page() > 0) set.add(block.page());
        block.positions().forEach(p -> set.add(p.page()));
        return List.copyOf(set);
    }

    private static String extractAssetKey(String docId, String imageUrl) {
        if (imageUrl == null || imageUrl.isBlank()) return null;
        String prefix = "/api/assets/" + docId + "/";
        if (imageUrl.startsWith(prefix)) {
            return docId + "/assets/" + imageUrl.substring(prefix.length());
        }
        return null;
    }
}
