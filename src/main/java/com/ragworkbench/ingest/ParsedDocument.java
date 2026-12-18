package com.ragworkbench.ingest;

import com.ragworkbench.ingest.pdf.PdfRouteReport;

import java.util.List;
import java.util.Map;

public record ParsedDocument(String parser, Integer pageCount, List<ParsedBlock> blocks, Map<String, byte[]> assets,
                             Reocr reocr, PdfRouteReport routeReport) {
    @FunctionalInterface
    public interface Reocr {
        String transcribe(ParsedBlock block);
    }

    public ParsedDocument(String parser, Integer pageCount, List<ParsedBlock> blocks) {
        this(parser, pageCount, blocks, Map.of(), null, null);
    }

    public ParsedDocument(String parser, Integer pageCount, List<ParsedBlock> blocks, Map<String, byte[]> assets,
                          Reocr reocr) {
        this(parser, pageCount, blocks, assets, reocr, null);
    }

    public ParsedDocument {
        blocks = List.copyOf(blocks);
        assets = Map.copyOf(assets);
    }

    public ParsedDocument withRouteReport(PdfRouteReport report) {
        return new ParsedDocument(parser, pageCount, blocks, assets, reocr, report);
    }
}
