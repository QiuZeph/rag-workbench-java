package com.ragworkbench.ingest;

import com.ragworkbench.contract.ChunkKind;
import com.ragworkbench.contract.ChunkMeta;
import com.ragworkbench.contract.ChunkPosition;

import java.util.List;

public record ParsedBlock(String id, ChunkKind kind, String text, List<ChunkPosition> positions, List<String> headingPath,
                          Integer page, Double charHeight, List<List<String>> rows, String imageUrl,
                          boolean needsReview, ChunkMeta meta) {
    public ParsedBlock {
        text = text == null ? "" : text;
        positions = positions == null ? List.of() : List.copyOf(positions);
        headingPath = headingPath == null ? List.of() : List.copyOf(headingPath);
        rows = rows == null ? List.of() : rows.stream().map(List::copyOf).toList();
        meta = meta == null ? new ChunkMeta(null, null, null, null, null, null, null, null, null, null) : meta;
    }

    public static ParsedBlock text(String id, String text, List<String> headingPath) {
        return new ParsedBlock(id, ChunkKind.TEXT, text, null, headingPath, null, null, null, null, false, null);
    }

    public ParsedBlock withText(String updated) { return revise(updated, needsReview, meta); }

    public ParsedBlock revise(String updated, boolean review, ChunkMeta metadata) {
        return new ParsedBlock(id, kind, updated, positions, headingPath, page, charHeight, rows, imageUrl, review, metadata);
    }

    public ParsedBlock onPage(int number, boolean review) {
        return new ParsedBlock(id, kind, text, positions, headingPath, number, charHeight, rows, imageUrl, review, meta);
    }
}
