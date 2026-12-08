package com.ragworkbench.ingest;

import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.ChunkKind;
import com.ragworkbench.contract.ChunkPosition;
import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.ParseRequest;
import com.ragworkbench.contract.ParserMode;
import com.ragworkbench.contract.PipelineType;
import com.ragworkbench.contract.RagMode;
import com.ragworkbench.provider.MineruClient;
import com.ragworkbench.provider.ProviderHttp;
import com.ragworkbench.provider.VlmOcrClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Component
public class ParserRouter {
    public static final String MINERU = "mineru-cloud";
    public static final String VLM = "dashscope-vlm-ocr";
    public static final String DOCX = "docx-struct";
    public static final String EXCEL = "excel-kv";
    public static final String MARKDOWN = "markdown-tree";

    private final PdfBoxParser pdf;
    private final MineruClient mineru;
    private final VlmOcrClient vlm;
    private final boolean mock;

    @Autowired
    public ParserRouter(PdfBoxParser pdf, MineruClient mineru, VlmOcrClient vlm, RagProperties properties) {
        this(pdf, mineru, vlm, properties.mode() == RagMode.MOCK);
    }

    public ParserRouter(PdfBoxParser pdf, MineruClient mineru, VlmOcrClient vlm, boolean mock) {
        this.pdf = pdf;
        this.mineru = mineru;
        this.vlm = vlm;
        this.mock = mock;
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
        String route = parserRoute(doc.ext(), options, doc.pipelineType(), mineru.configured());
        int resolution = dpi == null ? 144 : dpi;
        return switch (route) {
            case MARKDOWN -> new ParsedDocument(route, null, OfficeAndTextParsers.parseMarkdown(
                    new String(bytes, StandardCharsets.UTF_8), "md"));
            case DOCX -> new ParsedDocument(route, null, OfficeAndTextParsers.parseDocx(bytes));
            case EXCEL -> new ParsedDocument(route, null, doc.ext().equals("csv")
                    ? List.of(OfficeAndTextParsers.tableBlock("csv-0",
                    OfficeAndTextParsers.parseCsv(new String(bytes, StandardCharsets.UTF_8)), List.of()))
                    : OfficeAndTextParsers.parseXlsx(bytes));
            case VLM -> vlmOrNative(bytes, pages, resolution);
            case MINERU -> mineruOrFallback(doc, bytes, options, pages, resolution, null);
            default -> {
                var nativePdf = pdf.parse(bytes, pages);
                if (mode(options) == ParserMode.PDFJS || !PdfBoxParser.isCmapGarbled(nativePdf.blocks())) yield nativePdf;
                if (mineru.configured()) yield mineruOrFallback(doc, bytes, options, pages, resolution, nativePdf);
                yield parseVlm(bytes, pages, resolution, nativePdf);
            }
        };
    }

    public ParsedDocument parse(DocumentItem doc, byte[] bytes, ParseRequest options) {
        return parse(doc, bytes, options, null, null);
    }

    private static ParserMode mode(ParseRequest options) {
        return options == null || options.parserMode() == null ? ParserMode.AUTO : options.parserMode();
    }

    private ParsedDocument mineruOrFallback(DocumentItem doc, byte[] bytes, ParseRequest options,
                                             List<Integer> pages, int dpi, ParsedDocument nativePdf) {
        try {
            return parseMineru(doc, bytes, pages, nativePdf != null);
        } catch (RuntimeException e) {
            if (mode(options) == ParserMode.MINERU || Thread.currentThread().isInterrupted()) throw e;
            return nativePdf == null ? vlmOrNative(bytes, pages, dpi) : parseVlm(bytes, pages, dpi, nativePdf);
        }
    }

    private ParsedDocument vlmOrNative(byte[] bytes, List<Integer> pages, int dpi) {
        try {
            return parseVlm(bytes, pages, dpi, null);
        } catch (RuntimeException e) {
            if (Thread.currentThread().isInterrupted()) throw e;
            var nativePdf = pdf.parse(bytes, pages);
            if (PdfBoxParser.isCmapGarbled(nativePdf.blocks())) throw e;
            return nativePdf;
        }
    }

    private ParsedDocument parseVlm(byte[] bytes, List<Integer> pages, int dpi, ParsedDocument nativePdf) {
        if (mock && nativePdf == null) nativePdf = pdf.parse(bytes, pages);
        int pageCount = nativePdf == null ? pdf.pageSizes(bytes).size() : nativePdf.pageCount();
        var blocks = new ArrayList<ParsedBlock>();
        for (int page : PdfBoxParser.selectedPages(pageCount, pages)) {
            String text = vlmPage(bytes, page, dpi, nativePdf);
            blocks.addAll(OfficeAndTextParsers.parseMarkdown(text, "vlm-" + page).stream()
                    .map(block -> block.onPage(page, true)).toList());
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
                markdown = markdown.stream().map(block -> block.onPage(page, true)).toList();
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
                blocks.add(mineruBlock(doc.id(), source, artifact, id, page, OfficeAndTextParsers.headings(path), positions));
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
}
