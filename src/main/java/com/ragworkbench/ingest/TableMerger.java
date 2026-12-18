package com.ragworkbench.ingest;

import com.ragworkbench.contract.ChunkKind;
import com.ragworkbench.contract.ChunkMeta;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

public final class TableMerger {
    private TableMerger() {}

    public static double jaccard(String a, String b) {
        var first = codePoints(a);
        var second = codePoints(b);
        var union = new HashSet<>(first);
        union.addAll(second);
        first.retainAll(second);
        return union.isEmpty() ? 0 : (double) first.size() / union.size();
    }

    private static Set<Integer> codePoints(String text) {
        return normalizedHeader(text).codePoints().boxed().collect(Collectors.toCollection(HashSet::new));
    }

    private static String normalizedHeader(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).codePoints()
                .filter(c -> !Character.isWhitespace(c) && !Character.isSpaceChar(c) && c != 0xfeff)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                .toString();
    }

    public static String markdownTable(List<List<String>> rows) {
        if (rows.isEmpty()) return "";
        var lines = new ArrayList<String>();
        lines.add(markdownRow(rows.getFirst()));
        lines.add(markdownRow(rows.getFirst().stream().map(cell -> "---").toList()));
        rows.stream().skip(1).map(TableMerger::markdownRow).forEach(lines::add);
        return String.join("\n", lines);
    }

    private static String markdownRow(List<String> row) {
        return "| " + row.stream().map(cell -> cell.replace("|", "\\|").replaceAll("\\r?\\n", " "))
                .collect(Collectors.joining(" | ")) + " |";
    }

    public static String tableHtml(List<List<String>> rows) {
        var html = new StringBuilder("<table>");
        for (int i = 0; i < rows.size(); i++) {
            String tag = i == 0 ? "th" : "td";
            html.append("<tr>");
            for (String cell : rows.get(i)) {
                html.append('<').append(tag).append('>').append(cell.replace("&", "&amp;")
                        .replace("<", "&lt;").replace(">", "&gt;")).append("</").append(tag).append('>');
            }
            html.append("</tr>");
        }
        return html.append("</table>").toString();
    }

    public static List<ParsedBlock> mergeTables(List<ParsedBlock> blocks) {
        var result = new ArrayList<ParsedBlock>();
        for (var current : blocks) {
            if (result.isEmpty() || !isTable(result.getLast()) || !isTable(current)) {
                result.add(current);
                continue;
            }
            var previous = result.getLast();
            var m = previous.meta();
            List<Integer> pages = m.tableSpanPages() != null ? m.tableSpanPages()
                    : previous.page() == null ? List.of() : List.of(previous.page());
            Integer page = current.page();
            if (pages.isEmpty() || page == null || page - pages.getLast() != 1 || pages.size() >= 3
                    || !previous.headingPath().equals(current.headingPath())
                    || !close(previous, current, pages.getLast(), page)) {
                result.add(current);
                continue;
            }
            var previousHeader = previous.rows().getFirst();
            var currentHeader = current.rows().getFirst();
            int columns = previousHeader.size();
            boolean dedup = jaccard(String.join("|", previousHeader), String.join("|", currentHeader)) >= .9;
            boolean incompatibleHeader = dedup && currentHeader.size() == columns
                    && IntStream.range(0, columns).anyMatch(i -> {
                        String before = previousHeader.get(i);
                        String after = currentHeader.get(i);
                        return !normalizedHeader(before).equals(normalizedHeader(after));
                    });
            var rows = new ArrayList<>(previous.rows());
            rows.addAll(current.rows().subList(dedup ? 1 : 0, current.rows().size()));
            if (incompatibleHeader || Stream.concat(previous.rows().stream(), current.rows().stream()).anyMatch(row -> row.size() != columns)
                    || !withinRowLimit(rows.size(), previous.rows().size(), current.rows().size())) {
                result.set(result.size() - 1, previous.revise(previous.text(), true, previous.meta()));
                result.add(current.revise(current.text(), true, current.meta()));
                continue;
            }
            var span = new ArrayList<>(pages);
            span.add(page);
            var positions = PositionUtils.mergePositions(Stream.concat(previous.positions().stream(), current.positions().stream()).toList());
            var sourceIds = new ArrayList<String>();
            if (m.sourceBlockIds() != null && !m.sourceBlockIds().isEmpty()) sourceIds.addAll(m.sourceBlockIds());
            else sourceIds.add(previous.id());
            if (current.meta().sourceBlockIds() != null && !current.meta().sourceBlockIds().isEmpty()) {
                current.meta().sourceBlockIds().forEach(id -> { if (!sourceIds.contains(id)) sourceIds.add(id); });
            } else if (!sourceIds.contains(current.id())) {
                sourceIds.add(current.id());
            }
            var meta = new ChunkMeta(m.parser(), m.pipelineType(), m.clauseNo(), rows.size(), List.copyOf(span),
                    Boolean.TRUE.equals(m.tableHeaderDeduped()) || dedup, tableHtml(rows), m.ocrFixed(), m.ocrDiffSummary(), m.lowConfidence(),
                    List.copyOf(sourceIds), m.qualityIssueCodes(), m.qualitySeverity(), m.sheetName(), 1, rows.size());
            result.set(result.size() - 1, new ParsedBlock(previous.id(), previous.kind(), markdownTable(rows), positions,
                    previous.headingPath(), previous.page(), current.charHeight(), rows, previous.imageUrl(),
                    previous.needsReview() || current.needsReview(), meta));
        }
        return List.copyOf(result);
    }

    static boolean withinRowLimit(int merged, int previous, int current) {
        return merged <= 3L * Math.max(previous, current);
    }

    private static boolean isTable(ParsedBlock block) {
        return block.kind() == ChunkKind.TABLE && !block.rows().isEmpty();
    }

    private static boolean close(ParsedBlock previous, ParsedBlock current, int lastPage, int page) {
        var before = previous.positions().stream().filter(p -> p.page() == lastPage).reduce((a, b) -> b).orElse(null);
        var after = current.positions().stream().filter(p -> p.page() == page).findFirst().orElse(null);
        return before != null && after != null && before.pageSize().get(1) - before.rect().get(3) + after.rect().get(2)
                <= 23 * (previous.charHeight() == null ? 10 : previous.charHeight());
    }
}
