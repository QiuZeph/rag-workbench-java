package com.ragworkbench.ingest;

import com.ibm.icu.text.BreakIterator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.ragworkbench.contract.ChunkItem;
import com.ragworkbench.contract.ChunkKind;
import com.ragworkbench.contract.ChunkMeta;
import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.ParseRequest;
import com.ragworkbench.error.RagException;
import com.ragworkbench.shared.TextUtils;
import org.openapitools.jackson.nullable.JsonNullable;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public final class Chunker {
    private static final Pattern CLAUSE = Pattern.compile(
            "^(第[一二三四五六七八九十百零0-9]+条|\\d+(?:\\.\\d+)+|[（(]\\d+[）)]|\\d+[、．)])(?=\\s*\\S)");
    private static final Pattern UNPAIRED_SURROGATE = Pattern.compile("\\p{Cs}");
    private static final JsonMapper COMPACT_JSON = JsonMapper.builder().disable(JsonWriteFeature.WRITE_HEX_UPPER_CASE).build();
    private static final ParseRequest DEFAULTS = new ParseRequest(null, null, null, null, null, null);

    private Chunker() {}

    public record Window(String text, int from, int to) {}
    private record Interval(int from, int to, ParsedBlock block) {}
    private record Entry(Slice slice, String embed, String signature, ChunkItem prior) {}
    public record Diff(List<String> deletedIds, List<ChunkItem> changed) {}

    private static final class Slice {
        String content;
        final ChunkKind kind;
        final List<String> headings;
        final List<ParsedBlock> sources;
        final String image;
        boolean review;
        ChunkMeta meta;
        Slice parent;
        String embedText;

        Slice(List<ParsedBlock> blocks, String content) {
            var first = blocks.getFirst();
            this.content = content;
            kind = first.kind();
            headings = first.headingPath();
            sources = new ArrayList<>(blocks);
            image = first.imageUrl();
            review = blocks.stream().anyMatch(ParsedBlock::needsReview);
            meta = first.meta();
        }

        void append(Slice other) {
            content += "\n" + other.content;
            sources.addAll(other.sources);
            review |= other.review;
        }
    }

    /**
     * Heuristic word/character-segment unit estimate based on {@link TextUtils#tokenize(String)}.
     * Note: this is a deterministic local length estimate, NOT exact LLM model BPE token counting.
     */
    public static int units(String text) { return Math.max(1, TextUtils.tokenize(text).size()); }

    public static List<Window> windows(String text, int limit, double overlap) {
        if (limit < 1 || !Double.isFinite(overlap) || overlap < 0 || overlap >= 1) {
            throw new RagException("INVALID_CHUNK_OPTIONS", "分块大小或重叠比例无效。");
        }
        var words = BreakIterator.getWordInstance(Locale.CHINESE);
        words.setText(text);
        var starts = new ArrayList<Integer>();
        int from = words.first();
        for (int to = words.next(); to != BreakIterator.DONE; from = to, to = words.next()) {
            if (words.getRuleStatus() >= BreakIterator.WORD_NUMBER) starts.add(from);
        }
        if (starts.size() <= limit) return List.of(new Window(text, 0, text.length()));
        var result = new ArrayList<Window>();
        for (int start = 0; ; ) {
            int end = Math.min(starts.size(), start + limit);
            int left = start == 0 ? 0 : starts.get(start);
            int right = end == starts.size() ? text.length() : starts.get(end);
            result.add(new Window(text.substring(left, right).strip(), left, right));
            if (end == starts.size()) return result;
            start = end - (int) Math.floor(limit * overlap);
        }
    }

    private static List<Slice> sectionSlices(List<ParsedBlock> blocks, ParseRequest options, int tableMaxRows) {
        var result = new ArrayList<Slice>();
        var section = new ArrayList<ParsedBlock>();
        for (var block : blocks) {
            if (block.kind() != ChunkKind.TEXT || !section.isEmpty() && !section.getFirst().headingPath().equals(block.headingPath())) {
                flushSection(section, options, result);
            }
            if (block.kind() == ChunkKind.TEXT) section.add(block);
            else if (block.kind() == ChunkKind.TABLE) result.addAll(rowGroupTableSlices(block, tableMaxRows));
            else result.add(new Slice(List.of(block), block.text()));
        }
        flushSection(section, options, result);
        return result;
    }

    private static void flushSection(List<ParsedBlock> section, ParseRequest options, List<Slice> result) {
        if (section.isEmpty()) return;
        int parentTarget = options.parentTarget() == null ? 1000 : options.parentTarget();
        int childTarget = options.childTarget() == null ? 220 : options.childTarget();
        double overlap = options.overlap() == null ? .15 : options.overlap();
        var intervals = new ArrayList<Interval>();
        var body = new StringBuilder();
        for (var block : section) {
            if (!body.isEmpty()) body.append("\n\n");
            int start = body.length();
            body.append(block.text());
            intervals.add(new Interval(start, body.length(), block));
        }
        String text = body.toString();
        for (var part : windows(text, parentTarget, overlap)) {
            String raw = text.substring(part.from(), part.to());
            int start = part.from();
            if (!raw.equals(part.text())) start += raw.length() - raw.stripLeading().length();
            var contributors = contributors(intervals, start, start + part.text().length());
            if (contributors.isEmpty()) continue;
            var parent = new Slice(contributors, part.text());
            result.add(parent);
            for (var child : windows(parent.content, childTarget, overlap)) {
                var included = contributors(intervals, start + child.from(), start + child.to());
                var slice = new Slice(included.isEmpty() ? contributors : included, child.text());
                slice.parent = parent;
                result.add(slice);
            }
        }
        section.clear();
    }

    private static List<ParsedBlock> contributors(List<Interval> intervals, int from, int to) {
        return intervals.stream().filter(i -> i.to > from && i.from < to).map(Interval::block).toList();
    }

    private static List<Slice> clauseSlices(List<ParsedBlock> blocks, ParseRequest options, int tableMaxRows) {
        var result = new ArrayList<Slice>();
        var clauses = new ArrayList<Slice>();
        int parentTarget = options.parentTarget() == null ? 1000 : options.parentTarget();
        for (var block : blocks) {
            if (block.kind() != ChunkKind.TEXT) {
                flushClauses(clauses, parentTarget, result);
                if (block.kind() == ChunkKind.TABLE) result.addAll(rowGroupTableSlices(block, tableMaxRows));
                else result.add(new Slice(List.of(block), block.text()));
                continue;
            }
            for (String raw : block.text().split("\\r?\\n")) {
                String line = raw.strip();
                if (line.isEmpty()) continue;
                var marker = CLAUSE.matcher(line);
                var entry = new Slice(List.of(block), line);
                var previous = clauses.isEmpty() ? null : clauses.getLast();
                if (marker.find()) {
                    var m = entry.meta;
                    entry.meta = new ChunkMeta(m.parser(), m.pipelineType(), marker.group(1), m.tableRows(),
                            m.tableSpanPages(), m.tableHeaderDeduped(), m.tableHtml(), m.ocrFixed(), m.ocrDiffSummary(), m.lowConfidence());
                    clauses.add(entry);
                } else if (previous == null || !previous.headings.equals(entry.headings)) clauses.add(entry);
                else previous.append(entry);
            }
        }
        flushClauses(clauses, parentTarget, result);
        return result;
    }

    private static void flushClauses(List<Slice> clauses, int parentTarget, List<Slice> result) {
        var combined = new ArrayList<Slice>();
        for (var clause : clauses) {
            var previous = combined.isEmpty() ? null : combined.getLast();
            if (previous != null && previous.headings.equals(clause.headings)
                    && units(previous.content) < 65 && units(clause.content) < 65) previous.append(clause);
            else combined.add(clause);
        }
        var section = new ArrayList<Slice>();
        int count = 0;
        for (var clause : combined) {
            int tokens = units(clause.content);
            if (!section.isEmpty() && (!section.getFirst().headings.equals(clause.headings) || count + tokens > parentTarget)) {
                flushPolicySection(section, result);
                count = 0;
            }
            section.add(clause);
            count += tokens;
        }
        flushPolicySection(section, result);
        clauses.clear();
    }

    private static void flushPolicySection(List<Slice> section, List<Slice> result) {
        if (section.size() > 1 && !section.getFirst().headings.isEmpty()) {
            var parent = new Slice(section.stream().flatMap(s -> s.sources.stream()).toList(),
                    section.stream().map(s -> s.content).collect(Collectors.joining("\n\n")));
            parent.meta = new ChunkMeta(null, null, null, null, null, null, null, null, null, null);
            parent.review = section.stream().anyMatch(s -> s.review);
            result.add(parent);
            section.forEach(clause -> clause.parent = parent);
        }
        result.addAll(section);
        section.clear();
    }

    private static List<Slice> rowGroupTableSlices(ParsedBlock block, int maxDataRows) {
        var whole = new Slice(List.of(block), block.text());
        if (block.kind() != ChunkKind.TABLE || block.rows().size() <= Math.max(2, maxDataRows) + 1) {
            return List.of(whole);
        }
        var header = block.rows().getFirst();
        if (block.rows().stream().anyMatch(r -> r.size() != header.size())) {
            whole.review = true;
            return List.of(whole);
        }
        var dataRows = block.rows().subList(1, block.rows().size());
        var slices = new ArrayList<Slice>();
        int step = Math.max(1, maxDataRows);
        var m = block.meta();
        for (int start = 0; start < dataRows.size(); start += step) {
            int end = Math.min(dataRows.size(), start + step);
            var group = new ArrayList<List<String>>(1 + (end - start));
            group.add(header);
            group.addAll(dataRows.subList(start, end));
            var slice = new Slice(List.of(block), TableMerger.markdownTable(group));
            slice.meta = new ChunkMeta(m.parser(), m.pipelineType(), m.clauseNo(), group.size(), m.tableSpanPages(),
                    m.tableHeaderDeduped(), TableMerger.tableHtml(group), m.ocrFixed(), m.ocrDiffSummary(), m.lowConfidence(),
                    m.sourceBlockIds(), m.qualityIssueCodes(), m.qualitySeverity(), m.sheetName(), start + 2, end + 1);
            slices.add(slice);
        }
        return slices;
    }

    private static List<Slice> slideSlices(List<ParsedBlock> blocks, ParseRequest settings) {
        int childTarget = settings.childTarget() == null ? 350 : settings.childTarget();
        double overlap = settings.overlap() == null ? 0.15 : settings.overlap();
        var byPage = new java.util.TreeMap<Integer, List<ParsedBlock>>();
        int fallbackPage = 1;
        for (var b : blocks) {
            int page = b.page() != null && b.page() > 0 ? b.page()
                    : (!b.positions().isEmpty() ? b.positions().getFirst().page() : fallbackPage++);
            byPage.computeIfAbsent(page, k -> new ArrayList<>()).add(b);
        }
        var out = new ArrayList<Slice>();
        for (var entry : byPage.entrySet()) {
            var pageBlocks = entry.getValue();
            String combined = pageBlocks.stream().map(ParsedBlock::text).filter(t -> !t.isBlank())
                    .collect(Collectors.joining("\n"));
            var whole = new Slice(pageBlocks, combined);
            if (units(combined) <= childTarget) {
                out.add(whole);
            } else {
                out.add(whole);
                for (var win : windows(combined, childTarget, overlap)) {
                    var child = new Slice(pageBlocks, win.text());
                    child.parent = whole;
                    out.add(child);
                }
            }
        }
        return out;
    }

    private static List<Slice> tableSlices(ParsedBlock block, int tableMaxRows) {
        var whole = new Slice(List.of(block), block.text());
        if (block.kind() != ChunkKind.TABLE || block.rows().isEmpty()) return List.of(whole);
        var header = block.rows().getFirst();
        if (block.rows().stream().anyMatch(row -> row.size() != header.size())) {
            whole.review = true;
            return List.of(whole);
        }
        var carried = new String[header.size()];
        var slices = new ArrayList<Slice>();
        var kvRows = new ArrayList<String>();
        for (int rowIndex = 1; rowIndex < block.rows().size(); rowIndex++) {
            var row = block.rows().get(rowIndex);
            var values = new ArrayList<String>(header.size());
            var pairs = new ArrayList<String>(header.size());
            for (int i = 0; i < header.size(); i++) {
                String value = row.get(i).strip();
                if (!value.isEmpty()) carried[i] = value;
                String filled = carried[i] == null ? "" : carried[i];
                values.add(filled);
                String key = header.get(i).isEmpty() ? "列 " + (i + 1) : header.get(i);
                pairs.add(key + "：" + filled);
            }
            String kv = String.join("；", pairs);
            kvRows.add(kv);
            if (block.meta().tableSpanPages() == null || block.meta().tableSpanPages().isEmpty()) {
                var body = List.of(header, values);
                var slice = new Slice(List.of(block), TableMerger.markdownTable(body));
                slice.embedText = kv;
                var meta = block.meta();
                slice.meta = new ChunkMeta(meta.parser(), meta.pipelineType(), meta.clauseNo(), 1, meta.tableSpanPages(),
                        meta.tableHeaderDeduped(), TableMerger.tableHtml(body), meta.ocrFixed(), meta.ocrDiffSummary(), meta.lowConfidence(),
                        meta.sourceBlockIds(), meta.qualityIssueCodes(), meta.qualitySeverity(), meta.sheetName(), rowIndex + 1, rowIndex + 1);
                slices.add(slice);
            }
        }
        if (slices.isEmpty()) {
            if (block.rows().size() > Math.max(2, tableMaxRows) + 1) {
                var grouped = rowGroupTableSlices(block, tableMaxRows);
                int step = Math.max(1, tableMaxRows);
                for (int g = 0; g < grouped.size(); g++) {
                    int from = g * step;
                    int to = Math.min(kvRows.size(), from + step);
                    grouped.get(g).embedText = String.join("\n", kvRows.subList(from, to));
                }
                return grouped;
            }
            whole.embedText = String.join("\n", kvRows);
            return List.of(whole);
        }
        return slices;
    }

    public static String contentForEmbed(String content, List<String> headings) {
        return java.util.stream.Stream.concat(headings.stream(), java.util.stream.Stream.of(content))
                .filter(s -> !s.isEmpty()).collect(Collectors.joining("\n"));
    }

    private static String signature(ChunkKind kind, List<String> headings, String content, String embed, boolean child) {
        return compactJson(List.of(kind.value(), headings, content, embed, child));
    }

    public static String chunkId(String docId, int ordinal, String content) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(compactJson(List.of(docId, ordinal, content))
                    .getBytes(StandardCharsets.UTF_8)), 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String compactJson(List<?> fields) {
        try {
            // JSON.stringify uses lower-case escapes and escapes lone UTF-16 surrogates.
            String json = COMPACT_JSON.writeValueAsString(fields);
            return UNPAIRED_SURROGATE.matcher(json).replaceAll(match -> Matcher.quoteReplacement(
                    "\\u" + HexFormat.of().toHexDigits(match.group().charAt(0))));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not serialize chunk identity", e);
        }
    }

    public static List<ChunkItem> chunkBlocks(DocumentItem doc, List<ParsedBlock> all, ParseRequest options,
                                              List<ChunkItem> previous, Map<String, List<Integer>> sourcePages) {
        return chunkBlocks(doc, all, options, previous, sourcePages, 20);
    }

    public static List<ChunkItem> chunkBlocks(DocumentItem doc, List<ParsedBlock> all, ParseRequest options,
                                              List<ChunkItem> previous, Map<String, List<Integer>> sourcePages,
                                              int tableMaxRows) {
        var blocks = all.stream().filter(b -> !b.text().isBlank() || !b.rows().isEmpty() || b.imageUrl() != null)
                .map(b -> b.text().isEmpty() && !b.rows().isEmpty() ? b.withText(TableMerger.markdownTable(b.rows())) : b).toList();
        ParseRequest settings = options == null ? DEFAULTS : options;
        boolean isSlideDoc = "ppt".equalsIgnoreCase(doc.ext()) || "pptx".equalsIgnoreCase(doc.ext());
        List<Slice> slices = isSlideDoc ? slideSlices(blocks, settings) : switch (doc.pipelineType()) {
            case GENERAL_SECTION -> sectionSlices(blocks, settings, tableMaxRows);
            case POLICY_CLAUSE -> clauseSlices(blocks, settings, tableMaxRows);
            case TABLE_KV -> blocks.stream().flatMap(b -> tableSlices(b, tableMaxRows).stream()).toList();
            case SCAN_OCR -> blocks.stream().flatMap(b -> {
                if (b.kind() == ChunkKind.TABLE) {
                    var grouped = rowGroupTableSlices(b, tableMaxRows);
                    grouped.forEach(s -> s.review = true);
                    return grouped.stream();
                }
                var slice = new Slice(List.of(b), b.text());
                slice.review = true;
                return java.util.stream.Stream.of(slice);
            }).toList();
        };
        var old = new HashMap<String, ArrayDeque<ChunkItem>>();
        var occupied = new HashSet<Integer>();
        for (var prior : previous) {
            String key = signature(prior.kind(), prior.headingPath(), prior.content(), prior.contentForEmbed(), prior.parentId() != null);
            old.computeIfAbsent(key, ignored -> new ArrayDeque<>()).add(prior);
            occupied.add(prior.ordinal());
        }
        var entries = new ArrayList<Entry>();
        for (var slice : slices) {
            String embed = contentForEmbed(slice.embedText == null ? slice.content : slice.embedText, slice.headings);
            String key = signature(slice.kind, slice.headings, slice.content, embed, slice.parent != null);
            var candidates = old.get(key);
            entries.add(new Entry(slice, embed, key, candidates == null ? null : candidates.poll()));
        }
        int ordinal = 0;
        var remainingAnchors = new TreeSet<Integer>();
        for (var entry : entries) if (entry.prior != null) remainingAnchors.add(entry.prior.ordinal());
        var ids = new IdentityHashMap<Slice, String>();
        var chunks = new ArrayList<ChunkItem>();
        for (var entry : entries) {
            var prior = entry.prior;
            if (prior != null) remainingAnchors.remove(prior.ordinal());
            if (prior != null && prior.ordinal() > ordinal) {
                ordinal = prior.ordinal();
            } else {
                ordinal += remainingAnchors.higher(ordinal) != null ? 1 : 1024;
                while (occupied.contains(ordinal)) ordinal++;
            }
            var slice = entry.slice;
            String id = prior != null && prior.ordinal() == ordinal ? prior.id() : chunkId(doc.id(), ordinal, entry.signature);
            ids.put(slice, id);
            String parent = ids.get(slice.parent);
            var positions = PositionUtils.mergePositions(slice.sources.stream().flatMap(b -> b.positions().stream()).toList());
            if (sourcePages != null) {
                var pages = new TreeSet<Integer>();
                positions.forEach(p -> pages.add(p.page()));
                slice.sources.forEach(b -> { if (b.page() != null && b.page() > 0) pages.add(b.page()); });
                sourcePages.put(id, List.copyOf(pages));
            }
            var meta = slice.meta;
            var sourceBlockIds = new java.util.LinkedHashSet<String>();
            for (var src : slice.sources) {
                if (src.meta() != null && src.meta().sourceBlockIds() != null && !src.meta().sourceBlockIds().isEmpty()) {
                    sourceBlockIds.addAll(src.meta().sourceBlockIds());
                } else if (src.id() != null && !src.id().isBlank()) {
                    sourceBlockIds.add(src.id());
                }
            }
            String blockParser = meta.parser() != null && !meta.parser().isBlank() ? meta.parser() : doc.parser();
            var metadata = new ChunkMeta(blockParser, doc.pipelineType(), meta.clauseNo(), meta.tableRows(),
                    meta.tableSpanPages(), meta.tableHeaderDeduped(), meta.tableHtml(), meta.ocrFixed(), meta.ocrDiffSummary(), meta.lowConfidence(),
                    sourceBlockIds.isEmpty() ? null : List.copyOf(sourceBlockIds),
                    meta.qualityIssueCodes(), meta.qualitySeverity(), meta.sheetName(), meta.rowStart(), meta.rowEnd(),
                    meta.headerKeyMap());
            boolean same = prior != null && Objects.equals(prior.parentId(), parent) && prior.needsReview() == slice.review
                    && prior.positions().equals(positions) && Objects.equals(prior.meta(), metadata)
                    && prior.imageUrl().equals(image(slice.image));
            chunks.add(new ChunkItem(id, doc.id(), doc.name(), ordinal, slice.kind, slice.content, entry.embed, parent,
                    positions, slice.headings, image(slice.image), units(slice.content),
                    prior == null ? 1 : prior.version() + (same ? 0 : 1), slice.review, metadata));
        }
        return List.copyOf(chunks);
    }

    private static JsonNullable<String> image(String url) {
        return url == null ? JsonNullable.undefined() : JsonNullable.of(url);
    }

    public static Diff chunkDiff(List<ChunkItem> before, List<ChunkItem> after) {
        var old = before.stream().collect(Collectors.toMap(ChunkItem::id, c -> c));
        var current = after.stream().map(ChunkItem::id).collect(Collectors.toSet());
        return new Diff(before.stream().map(ChunkItem::id).filter(id -> !current.contains(id)).toList(),
                after.stream().filter(chunk -> !chunk.equals(old.get(chunk.id()))).toList());
    }
}
