package com.ragworkbench.ingest.layout;

import com.ragworkbench.contract.ChunkKind;
import com.ragworkbench.contract.ChunkMeta;
import com.ragworkbench.ingest.ParsedBlock;
import com.ragworkbench.ingest.PositionUtils;

import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Merges genuinely split cross-page paragraphs across adjacent pages (including 10-page batch boundaries like p10->p11)
 * while refusing to merge across different chapters, clauses, headings, lists, tables, or repeated headers/footers.
 */
public final class CrossPageBoundaryMerger {
    private static final Pattern TERMINAL_PUNCT = Pattern.compile("[。！？.!?;；：:」』”）)\\]]$");
    private static final Pattern NEW_SECTION_OR_CLAUSE = Pattern.compile(
            "^(?:第[一二三四五六七八九十百零0-9]+[章节条款]|\\d+(?:\\.\\d+)*[、.\\s]|（[一二三四五六七八九十0-9]+）|\\([0-9]+\\)|[-•*#]|表\\s*\\d+|图\\s*\\d+)");

    private CrossPageBoundaryMerger() {}

    public static List<ParsedBlock> mergeParagraphContinuations(List<ParsedBlock> blocks) {
        if (blocks == null || blocks.size() <= 1) return blocks == null ? List.of() : List.copyOf(blocks);
        // Detect repeated header/footer text appearing on >= 3 distinct pages so they are never merged into paragraphs.
        var textPages = new HashMap<String, Set<Integer>>();
        for (var b : blocks) {
            if (b.kind() == ChunkKind.TEXT && b.page() != null && b.text().length() <= 60) {
                textPages.computeIfAbsent(b.text().strip(), k -> new HashSet<>()).add(b.page());
            }
        }
        var repeatedHeaderFooter = new HashSet<String>();
        for (var e : textPages.entrySet()) {
            if (e.getValue().size() >= 3) repeatedHeaderFooter.add(e.getKey());
        }

        var result = new ArrayList<ParsedBlock>(blocks.size());
        for (var current : blocks) {
            if (result.isEmpty()) {
                result.add(current);
                continue;
            }
            var prev = result.getLast();
            if (shouldMergeParagraph(prev, current, repeatedHeaderFooter)) {
                String joined = joinText(prev.text(), current.text());
                var mergedPos = PositionUtils.mergePositions(
                        Stream.concat(prev.positions().stream(), current.positions().stream()).toList());
                var sourceIds = new ArrayList<String>();
                addSources(sourceIds, prev);
                addSources(sourceIds, current);
                var m = prev.meta();
                var mergedMeta = new ChunkMeta(m.parser(), m.pipelineType(), m.clauseNo(), m.tableRows(),
                        m.tableSpanPages(), m.tableHeaderDeduped(), m.tableHtml(), m.ocrFixed(), m.ocrDiffSummary(),
                        m.lowConfidence(), List.copyOf(sourceIds), m.qualityIssueCodes(), m.qualitySeverity(),
                        m.sheetName(), m.rowStart(), m.rowEnd());
                result.set(result.size() - 1, new ParsedBlock(prev.id(), ChunkKind.TEXT, joined, mergedPos,
                        prev.headingPath(), prev.page(), current.charHeight() != null ? current.charHeight() : prev.charHeight(),
                        null, null, prev.needsReview() || current.needsReview(), mergedMeta));
            } else {
                result.add(current);
            }
        }
        return List.copyOf(result);
    }

    private static boolean shouldMergeParagraph(ParsedBlock prev, ParsedBlock curr, Set<String> repeatedHeaderFooter) {
        if (prev.kind() != ChunkKind.TEXT || curr.kind() != ChunkKind.TEXT) return false;
        Integer prevPage = lastPage(prev);
        Integer currPage = firstPage(curr);
        if (prevPage == null || currPage == null || currPage - prevPage != 1) return false;
        if (!Objects.equals(prev.headingPath(), curr.headingPath())) return false;

        String prevText = prev.text().strip();
        String currText = curr.text().strip();
        if (prevText.length() < 12 || currText.isEmpty()) return false;
        if (repeatedHeaderFooter.contains(prevText) || repeatedHeaderFooter.contains(currText)) return false;
        if (TERMINAL_PUNCT.matcher(prevText).find()) return false;
        if (NEW_SECTION_OR_CLAUSE.matcher(currText).find()) return false;

        // If coordinates exist, require prev near bottom half and curr near top half (avoid merging across mid-page breaks).
        if (!prev.positions().isEmpty() && !curr.positions().isEmpty()) {
            var pPos = prev.positions().getLast();
            var cPos = curr.positions().getFirst();
            double pBottomRatio = pPos.rect().get(3) / Math.max(1.0, pPos.pageSize().get(1));
            double cTopRatio = cPos.rect().get(2) / Math.max(1.0, cPos.pageSize().get(1));
            if (pBottomRatio < 0.55 || cTopRatio > 0.45) return false;
        }
        return true;
    }

    private static String joinText(String left, String right) {
        String a = left.stripTrailing();
        String b = right.stripLeading();
        if (a.endsWith("-") && !b.isEmpty() && Character.isLetter(b.charAt(0))) {
            return a.substring(0, a.length() - 1) + b;
        }
        boolean asciiBoundary = !a.isEmpty() && !b.isEmpty() && a.charAt(a.length() - 1) < 128 && b.charAt(0) < 128;
        return asciiBoundary ? a + " " + b : a + b;
    }

    private static Integer lastPage(ParsedBlock b) {
        if (!b.positions().isEmpty()) return b.positions().getLast().page();
        return b.page();
    }

    private static Integer firstPage(ParsedBlock b) {
        if (!b.positions().isEmpty()) return b.positions().getFirst().page();
        return b.page();
    }

    private static void addSources(List<String> target, ParsedBlock b) {
        if (b.meta() != null && b.meta().sourceBlockIds() != null && !b.meta().sourceBlockIds().isEmpty()) {
            for (String id : b.meta().sourceBlockIds()) if (!target.contains(id)) target.add(id);
        } else if (b.id() != null && !target.contains(b.id())) {
            target.add(b.id());
        }
    }
}
