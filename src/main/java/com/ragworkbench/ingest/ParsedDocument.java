package com.ragworkbench.ingest;

import java.util.List;
import java.util.Map;

public record ParsedDocument(String parser, Integer pageCount, List<ParsedBlock> blocks, Map<String, byte[]> assets,
                             Reocr reocr) {
    @FunctionalInterface
    public interface Reocr {
        String transcribe(ParsedBlock block);
    }

    public ParsedDocument(String parser, Integer pageCount, List<ParsedBlock> blocks) {
        this(parser, pageCount, blocks, Map.of(), null);
    }

    public ParsedDocument {
        blocks = List.copyOf(blocks);
        assets = Map.copyOf(assets);
    }
}
