package com.ragworkbench.ingest.layout;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.ragworkbench.contract.BBoxSpace;
import com.ragworkbench.contract.ChunkKind;
import com.ragworkbench.contract.ChunkMeta;
import com.ragworkbench.contract.ChunkPosition;
import com.ragworkbench.ingest.ParsedBlock;
import com.ragworkbench.ingest.pdf.PdfRouteReport;

import java.util.List;

public record LayoutSnapshot(
        String schemaVersion,
        String stage,
        String docId,
        int docVersion,
        String sourceSha256,
        String parser,
        String parserImplVersion,
        String parseConfigDigest,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer pageCount,
        @JsonInclude(JsonInclude.Include.NON_NULL) BBoxSpace coordinateSystem,
        List<LayoutBlock> blocks,
        List<String> assetKeys,
        long createdAt,
        @JsonInclude(JsonInclude.Include.NON_NULL) PdfRouteReport routeReport
) {
    public static final String CURRENT_SCHEMA_VERSION = "1.0";
    public static final String STAGE_POST_OCR_PRE_CHUNK = "post_ocr_pre_chunk";

    public LayoutSnapshot(
            String schemaVersion,
            String stage,
            String docId,
            int docVersion,
            String sourceSha256,
            String parser,
            String parserImplVersion,
            String parseConfigDigest,
            Integer pageCount,
            BBoxSpace coordinateSystem,
            List<LayoutBlock> blocks,
            List<String> assetKeys,
            long createdAt) {
        this(schemaVersion, stage, docId, docVersion, sourceSha256, parser, parserImplVersion,
                parseConfigDigest, pageCount, coordinateSystem, blocks, assetKeys, createdAt, null);
    }

    public LayoutSnapshot {
        blocks = blocks == null ? List.of() : List.copyOf(blocks);
        assetKeys = assetKeys == null ? List.of() : List.copyOf(assetKeys);
    }

    public record LayoutBlock(
            String blockId,
            ChunkKind kind,
            int readingOrder,
            String text,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<List<String>> rows,
            @JsonInclude(JsonInclude.Include.NON_NULL) String sheetName,
            @JsonInclude(JsonInclude.Include.NON_NULL) Integer rowStart,
            @JsonInclude(JsonInclude.Include.NON_NULL) Integer rowEnd,
            List<String> headingPath,
            @JsonInclude(JsonInclude.Include.NON_NULL) Integer page,
            @JsonInclude(JsonInclude.Include.NON_NULL) Double charHeight,
            List<ChunkPosition> positions,
            List<String> sourceBlockIds,
            @JsonInclude(JsonInclude.Include.NON_NULL) String imageAssetKey,
            @JsonInclude(JsonInclude.Include.NON_NULL) String imageUrl,
            boolean needsReview,
            @JsonInclude(JsonInclude.Include.NON_NULL) Double ocrConfidence,
            ChunkMeta meta
    ) {
        public LayoutBlock {
            text = text == null ? "" : text;
            rows = rows == null ? List.of() : rows.stream().map(List::copyOf).toList();
            headingPath = headingPath == null ? List.of() : List.copyOf(headingPath);
            positions = positions == null ? List.of() : List.copyOf(positions);
            sourceBlockIds = sourceBlockIds == null ? List.of() : List.copyOf(sourceBlockIds);
        }

        public ParsedBlock toParsedBlock() {
            var enrichedMeta = meta == null
                    ? new ChunkMeta(null, null, null, null, null, null, null, null, null, null,
                            sourceBlockIds.isEmpty() ? List.of(blockId) : sourceBlockIds, null, null, sheetName, rowStart, rowEnd)
                    : new ChunkMeta(meta.parser(), meta.pipelineType(), meta.clauseNo(), meta.tableRows(),
                            meta.tableSpanPages(), meta.tableHeaderDeduped(), meta.tableHtml(), meta.ocrFixed(),
                            meta.ocrDiffSummary(), meta.lowConfidence(),
                            sourceBlockIds.isEmpty() ? List.of(blockId) : sourceBlockIds,
                            meta.qualityIssueCodes(), meta.qualitySeverity(),
                            sheetName != null ? sheetName : meta.sheetName(),
                            rowStart != null ? rowStart : meta.rowStart(),
                            rowEnd != null ? rowEnd : meta.rowEnd());
            return new ParsedBlock(blockId, kind, text, positions, headingPath, page, charHeight, rows,
                    imageUrl, needsReview, enrichedMeta);
        }
    }

    public List<ParsedBlock> toParsedBlocks() {
        return blocks.stream().map(LayoutBlock::toParsedBlock).toList();
    }
}
