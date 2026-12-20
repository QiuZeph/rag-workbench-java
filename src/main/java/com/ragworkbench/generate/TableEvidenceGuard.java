package com.ragworkbench.generate;

import com.ragworkbench.contract.ChunkKind;
import com.ragworkbench.contract.CitationItem;
import com.ragworkbench.contract.DegradeLevel;
import com.ragworkbench.contract.RetrieveHit;
import com.ragworkbench.contract.Verification;
import com.ragworkbench.generate.CitationParser.CitedSentence;
import com.ragworkbench.provider.RerankClient;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight structural + scope-first guard for partial table slices ({@link ChunkKind#TABLE}).
 *
 * <p>Because RAG table chunks only represent retrieved row slices rather than full tables:
 * <ul>
 *   <li>Triggers strictly on {@link ChunkKind#TABLE} hits and visible citations, using table column headers
 *       from retrieved markdown tables before applying general scope/ranking/extremum heuristics.</li>
 *   <li>Unified scope precedence for both queries and assertions: explicit global/full-table scope overrides
 *       local scope; otherwise explicit local-slice or closed-set comparisons remain valid (including rankings
 *       explicitly scoped to retrieved rows).</li>
 *   <li>For mixed queries (e.g. row lookup + full-table extremum), preserves verified row-level answers,
 *       blocks full-table extremum assertions, compacts/re-indexes visible sources consistently, and appends
 *       the full-table statistics notice.</li>
 * </ul>
 */
public final class TableEvidenceGuard {
    public static final String PARTIAL_TABLE_SCOPE_NOTE =
            "注：以上表格相关事实仅基于当前检索到的表格片段，不代表全表统计。";
    public static final String FULL_TABLE_STATS_REQUIRED =
            "当前仅检索到局部表格片段，无法确认全表极值或全局排名，需基于授权全量表格统计确认。";

    private static final Pattern MD_SEPARATOR_ROW = Pattern.compile("^\\|[\\s:|-]+\\|$");
    private static final Pattern CLAUSE_BOUNDARY = Pattern.compile(
            "[？?；;。！!\\n]+|(?:[，,]\\s*)?(?:另外|此外|同时|以及|还有|顺便(?:问下|问一下|查下|查一下)?)[，,：:\\s]*|[，,]+");
    private static final Pattern STRONG_BREAK_TOKEN = Pattern.compile(
            "[？?；;。！!\\n]|另外|此外|同时|以及|还有|顺便");

    // Explicit universal / full-table scope (excluding negated scope notes like "不代表全表").
    private static final Pattern GLOBAL_SCOPE_PATTERN = Pattern.compile(
            "(?<!不代表|并非|不是|非|未覆盖|不覆盖|无法确认|不能代表|不等于)"
            + "(?:全表|整表|整张表|全量|所有|全部|全场|全站|全库|整体|总榜)"
            + "|(?<![a-z0-9])(?:entire\\s+table|whole\\s+table|full\\s+table|all\\s+(?:rows?|items?|products?|records?|entries)|overall|across\\s+all)(?![a-z0-9])");

    // Table container reference (only triggers extremum when paired with predicative extremum, selection, or ranking).
    private static final Pattern TABLE_SCOPE_PATTERN = Pattern.compile(
            "表格[里中内]|表[里中内]|清单[里中内]|目录[里中内]|(?<![a-z0-9])in\\s+the\\s+table(?![a-z0-9])");

    // Explicit local slice or closed-set scope.
    // Bare "以上/以下" (e.g. "价格100元以上的商品") and bare "相比/对比" (e.g. "与其他商品相比") are NOT local scopes.
    private static final Pattern LOCAL_SCOPE_PATTERN = Pattern.compile(
            "当前检索|已检索|检索到的|局部表格|表格片段|当前表格片段|该片段|本片段|当前片段|所列|上述"
            + "|这(?:两|二|三|四|五|六|七|八|九|十|几|\\d+)|两者|二者|三者"
            + "|(?<![\\d一二三四五六七八九十百千万亿元块折天月年岁米克斤个件次位级分%％])(?:以上|以下|如下)"
            + "(?:这?(?:两|二|三|四|五|几|\\d+)(?:行|条|项|款|个|种|家|台|位|商品|产品|型号|记录)|所列|列出|给出)"
            + "|(?<![a-z0-9])(?:retrieved\\s+(?:rows?|slice|fragment|excerpt)|current\\s+(?:slice|fragment|rows?)"
            + "|these\\s+(?:two|three|four|five|\\d+)|among\\s+these|between\\s+these|only\\s+these)(?![a-z0-9])");

    // Closed explicit comparison among enumerated items, excluding open-ended sets ("其他/其余/同类/...").
    private static final Pattern CLOSED_COMPARE_PATTERN = Pattern.compile(
            "(?:对比|相比|比较)[^，,。？?；;]{1,25}(?:和|与|跟|及|vs|、)[^，,。？?；;]{1,25}"
            + "|[^，,。？?；;]{1,20}(?:和|与|跟|vs)[^，,。？?；;]{1,20}(?:相比|对比|比较|之间|哪[个款项条种]|谁)"
            + "|[^，,。？?；;]{1,20}、[^，,。？?；;]{1,20}(?:两|二|三|四|五)[个款项条行]");
    private static final Pattern OPEN_ENDED_SET_PATTERN = Pattern.compile(
            "其他|其它|其余|别的|同类|同行|同价位|市面上|市场上|全表|整表|所有|全部");

    private static final Pattern RANKING_PATTERN = Pattern.compile(
            "排(?:名|行|第[一二三四五六七八九十\\d]+)|榜首|极值|第[一1]名"
            + "|前[二三四五六七八九十\\d]+名|倒数第[一二三四五六七八九十\\d]+"
            + "|(?<![a-z0-9])(?:top\\s*\\d+|rank(?:ing|ed)?\\s*#?\\d*|first\\s+place)(?![a-z0-9])");

    private static final String SUPERLATIVE_ZH =
            "最(?:贵|便宜|高|低|大|小|长|短|多|少|早|晚|快|慢|重|轻|强|弱|优|差|好|坏|新|旧)";
    private static final String SUPERLATIVE_EN =
            "(?<![a-z0-9])(?:highest|lowest|most\\s+expensive|cheapest|largest|smallest|longest|shortest|maximum|minimum)(?![a-z0-9])";
    private static final Pattern SUPERLATIVE_PATTERN = Pattern.compile(SUPERLATIVE_ZH + "|" + SUPERLATIVE_EN);

    // Cross-item price superlatives (not single-row rule thresholds unless literally present as a table column header).
    private static final Pattern ITEM_SUPERLATIVE_PATTERN = Pattern.compile(
            "最贵|最便宜|最高价|最低价|(?<![a-z0-9])(?:most\\s+expensive|cheapest)(?![a-z0-9])");

    // Collection-selection interrogatives ("哪款/哪个/谁/which/who").
    private static final Pattern ITEM_SELECTION_PATTERN = Pattern.compile(
            "哪(?:[个款种家项条位台套批]|一[个款种家项条位])|谁|什么(?:商品|产品|型号|设备|方案|项目|记录)"
            + "|(?<![a-z0-9])(?:which|who)(?![a-z0-9])");

    // General syntactic pattern for winner/predicative superlatives (no business-field whitelist).
    private static final Pattern WINNER_SUPERLATIVE_PATTERN = Pattern.compile(
            "(?:" + SUPERLATIVE_ZH + ")的(?:是|为|商品|产品|型号|设备|方案|项目|记录|一款|一个|一项|一条|那[个款项条])"
            + "|(?:是|为)[^，,。；;！？?!]{0,16}(?:" + SUPERLATIVE_ZH + ")的"
            + "|(?:" + SUPERLATIVE_ZH + ")(?=$|[，,。；;！!？?])"
            + "|(?<![a-z0-9])(?:is|are)\\s+the\\s+(?:highest|lowest|most\\s+expensive|cheapest|largest|smallest|longest|shortest|maximum|minimum)(?![a-z0-9])");

    // Predicative superlative scoped to a table (e.g. "表格中保修最长是多少" vs attribute noun "表格中 SKU-BT01 的单笔最高赔付是多少").
    private static final Pattern PREDICATIVE_TABLE_EXTREMUM_PATTERN = Pattern.compile(
            "(?:" + SUPERLATIVE_ZH + ")(?:的|是|为|有|多少|几)");

    private static final Pattern SCOPE_PREFIX_END = Pattern.compile(
            "(?:中|里|内|下|相比|对比|比较|而言|来看|来说|方面|范围|片段|之中|之内|里面)$");
    private static final Pattern CLAUSE_PREDICATE_HINT = Pattern.compile(
            "多少|(?<!这)几|哪|谁|什么|是否|吗|为|是|有|\\?");
    private static final Pattern EN_SCOPE_PREFIX = Pattern.compile(
            "^(?:among|between|in\\s+these|in\\s+the|for\\s+these|compared\\s+(?:to|with))\\b");
    private static final Pattern EN_PREDICATE_HINT = Pattern.compile(
            "\\b(?:is|are|was|were|ranks?|which|who|what)\\b|\\?");

    private static final Pattern ALREADY_QUALIFIED_PATTERN = Pattern.compile(
            "检索到的表格|局部表格片段|当前表格片段|不代表全表");

    private TableEvidenceGuard() {}

    public record GuardResult(
            List<CitedSentence> sentences,
            List<RetrieveHit> sources,
            List<Integer> keptOriginalSourceIndices,
            boolean blockedAny,
            boolean fullStatsRequired,
            boolean tableCited
    ) {
        public GuardResult {
            sentences = sentences == null ? List.of() : List.copyOf(sentences);
            sources = sources == null ? List.of() : List.copyOf(sources);
            keptOriginalSourceIndices = keptOriginalSourceIndices == null ? List.of() : List.copyOf(keptOriginalSourceIndices);
        }

        public GuardResult withFullStatsRequired(boolean required) {
            return required == this.fullStatsRequired
                    ? this
                    : new GuardResult(sentences, sources, keptOriginalSourceIndices, blockedAny, required, tableCited);
        }
    }

    private record ClausePiece(String text, boolean strongBreakBefore) {}

    public static boolean hasTableHit(List<RetrieveHit> hits) {
        if (hits == null || hits.isEmpty()) return false;
        for (var hit : hits) {
            if (hit != null && hit.kind() == ChunkKind.TABLE) return true;
        }
        return false;
    }

    public static boolean hasTableCitation(List<CitationItem> citations) {
        if (citations == null || citations.isEmpty()) return false;
        for (var item : citations) {
            if (item != null && item.kind() == ChunkKind.TABLE) return true;
        }
        return false;
    }

    public static boolean citesTable(CitedSentence sentence, List<RetrieveHit> sources) {
        if (sentence == null || sources == null || sources.isEmpty()) return false;
        for (int index : sentence.indices()) {
            if (index >= 1 && index <= sources.size()) {
                var hit = sources.get(index - 1);
                if (hit != null && hit.kind() == ChunkKind.TABLE) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Extracts normalized column header names containing superlative modifiers from markdown {@link ChunkKind#TABLE}
     * hits so schema-defined threshold columns (e.g. "单笔最高赔付", "最大承重") are recognized structurally
     * without a hardcoded domain whitelist.
     */
    public static Set<String> extractTableHeaders(List<RetrieveHit> hits) {
        if (hits == null || hits.isEmpty()) return Set.of();
        var headers = new LinkedHashSet<String>();
        for (var hit : hits) {
            if (hit == null || hit.kind() != ChunkKind.TABLE || hit.snippet() == null) continue;
            List<String> lines = hit.snippet().lines().map(String::strip).filter(l -> !l.isEmpty()).toList();
            for (int i = 0; i + 1 < lines.size(); i++) {
                String row = lines.get(i);
                String next = lines.get(i + 1);
                if (row.startsWith("|") && MD_SEPARATOR_ROW.matcher(next).matches()) {
                    for (String cell : row.split("\\|")) {
                        String norm = normalize(cell);
                        if (norm.length() >= 3 && SUPERLATIVE_PATTERN.matcher(norm).find()) {
                            headers.add(norm);
                        }
                    }
                    break;
                }
            }
        }
        return Set.copyOf(headers);
    }

    /**
     * Returns true when any clause of {@code query} asks for a global/full-table extremum or ranking.
     */
    public static boolean isGlobalTableExtremumQuery(String query) {
        return hasAnyGlobalTableExtremumClause(query, Set.of());
    }

    public static boolean isGlobalTableExtremumQuery(String query, Set<String> tableHeaders) {
        return hasAnyGlobalTableExtremumClause(query, tableHeaders);
    }

    public static boolean hasAnyGlobalTableExtremumClause(String text) {
        return hasAnyGlobalTableExtremumClause(text, Set.of());
    }

    public static boolean hasAnyGlobalTableExtremumClause(String text, Set<String> tableHeaders) {
        List<ClausePiece> clauses = splitClauses(text);
        if (clauses.isEmpty()) return false;
        for (var clause : clauses) {
            if (isGlobalTableExtremumClause(clause.text(), tableHeaders)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns true when {@code query} is non-empty and ALL of its clauses ask for a global table extremum/ranking.
     * Mixed queries (e.g. "甲的单价是多少，另外全表最贵的是谁？") return false so row-level answers are preserved.
     */
    public static boolean isAllGlobalTableExtremumQuery(String query) {
        return isAllGlobalTableExtremumQuery(query, Set.of());
    }

    public static boolean isAllGlobalTableExtremumQuery(String query, Set<String> tableHeaders) {
        List<ClausePiece> clauses = splitClauses(query);
        if (clauses.isEmpty()) return false;
        for (var clause : clauses) {
            if (!isGlobalTableExtremumClause(clause.text(), tableHeaders)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Unified check for global extremum or ranking assertions (same scope precedence as query checks).
     */
    public static boolean isGlobalTableExtremumAssertion(String sentence) {
        return hasAnyGlobalTableExtremumClause(sentence, Set.of());
    }

    public static boolean isGlobalTableExtremumAssertion(String sentence, Set<String> tableHeaders) {
        return hasAnyGlobalTableExtremumClause(sentence, tableHeaders);
    }

    /**
     * Unified single-clause evaluator for both queries and assertions:
     * explicit full-table scope > explicit local/closed scope > ranking/extremum semantics.
     */
    private static boolean isGlobalTableExtremumClause(String text, Set<String> tableHeaders) {
        String norm = normalize(text);
        if (norm.isEmpty()) return false;

        boolean hasGlobalScope = GLOBAL_SCOPE_PATTERN.matcher(norm).find();
        boolean hasLocalScope = hasExplicitLocalScope(norm);
        if (hasLocalScope && !hasGlobalScope) {
            return false;
        }

        String effective = hasGlobalScope ? norm : maskTableHeaders(norm, tableHeaders);
        if (RANKING_PATTERN.matcher(effective).find()) {
            return true;
        }
        if (!SUPERLATIVE_PATTERN.matcher(effective).find()) {
            return false;
        }
        if (hasGlobalScope) {
            return true;
        }
        if (ITEM_SUPERLATIVE_PATTERN.matcher(effective).find()) {
            return true;
        }
        if (ITEM_SELECTION_PATTERN.matcher(effective).find()) {
            return true;
        }
        if (WINNER_SUPERLATIVE_PATTERN.matcher(effective).find()) {
            return true;
        }
        return TABLE_SCOPE_PATTERN.matcher(effective).find()
                && PREDICATIVE_TABLE_EXTREMUM_PATTERN.matcher(effective).find();
    }

    /**
     * Applies partial-table protection over cited sentences and their visible sources.
     * Drops any table-backed sentence or sub-clause that asserts a global extremum/ranking,
     * preserves verified row-level answers in mixed queries, and compacts/re-indexes remaining sources
     * so visible citations stay contiguous and aligned with actual sources.
     */
    public static GuardResult apply(String query, List<CitedSentence> sentences, List<RetrieveHit> sources) {
        List<CitedSentence> safeSentences = sentences == null ? List.of() : sentences;
        List<RetrieveHit> safeSources = sources == null ? List.of() : sources;
        Set<String> tableHeaders = extractTableHeaders(safeSources);

        boolean anyClauseGlobal = hasAnyGlobalTableExtremumClause(query, tableHeaders);
        boolean allClausesGlobal = isAllGlobalTableExtremumQuery(query, tableHeaders);

        boolean anyTableSource = hasTableHit(safeSources);
        var kept = new ArrayList<CitedSentence>(safeSentences.size());
        boolean anySentenceCitedTable = false;
        boolean blockedAny = false;

        for (var s : safeSentences) {
            boolean citesTable = citesTable(s, safeSources);
            if (citesTable) {
                anySentenceCitedTable = true;
            }
            boolean tableBacked = citesTable || (s.indices().isEmpty() && anyTableSource);
            if (!tableBacked) {
                kept.add(s);
                continue;
            }
            if (allClausesGlobal) {
                blockedAny = true;
                continue;
            }
            if (!isGlobalTableExtremumAssertion(s.text(), tableHeaders)) {
                kept.add(s);
                continue;
            }
            // Mixed/non-global query: try to preserve safe row-level sub-clauses within a multi-clause sentence.
            CitedSentence filtered = filterGlobalSubClauses(s, safeSources, tableHeaders);
            blockedAny = true;
            if (filtered != null) {
                kept.add(filtered);
            }
        }

        boolean nonTableAnsweredGlobal = kept.stream()
                .anyMatch(s -> !citesTable(s, safeSources) && isGlobalTableExtremumAssertion(s.text(), tableHeaders));
        boolean fullStatsRequired = blockedAny
                || (anyClauseGlobal && !nonTableAnsweredGlobal && (anySentenceCitedTable || (kept.isEmpty() && anyTableSource)));

        if (!blockedAny) {
            var allOriginal = new ArrayList<Integer>(safeSources.size());
            for (int i = 1; i <= safeSources.size(); i++) allOriginal.add(i);
            boolean tableCited = kept.stream().anyMatch(s -> citesTable(s, safeSources));
            return new GuardResult(kept, safeSources, allOriginal, false, fullStatsRequired, tableCited);
        }

        // Re-index surviving sentences and visible sources so no orphan citation from a dropped sentence remains.
        var usedIndices = new LinkedHashSet<Integer>();
        for (var s : kept) {
            for (int index : s.indices()) {
                if (index >= 1 && index <= safeSources.size()) {
                    usedIndices.add(index);
                }
            }
        }
        var keptOriginal = new ArrayList<>(usedIndices);
        keptOriginal.sort(Integer::compareTo);

        var oldToNew = new LinkedHashMap<Integer, Integer>();
        var compactedSources = new ArrayList<RetrieveHit>(keptOriginal.size());
        for (int i = 0; i < keptOriginal.size(); i++) {
            int oldIdx = keptOriginal.get(i);
            oldToNew.put(oldIdx, i + 1);
            compactedSources.add(safeSources.get(oldIdx - 1));
        }

        var reindexedSentences = new ArrayList<CitedSentence>(kept.size());
        for (var s : kept) {
            var mapped = new ArrayList<Integer>(s.indices().size());
            for (int index : s.indices()) {
                Integer next = oldToNew.get(index);
                if (next != null && !mapped.contains(next)) {
                    mapped.add(next);
                }
            }
            reindexedSentences.add(new CitedSentence(s.text(), mapped, s.ending()));
        }

        boolean tableCited = reindexedSentences.stream().anyMatch(s -> citesTable(s, compactedSources));
        return new GuardResult(reindexedSentences, compactedSources, keptOriginal, true, fullStatsRequired, tableCited);
    }

    /**
     * Returns the concise scope suffix to append after verified answer text, or empty string when none is needed.
     */
    public static String suffixForAnswer(String currentAnswer, GuardResult guard) {
        if (guard == null) return "";
        String text = currentAnswer == null ? "" : currentAnswer;
        if (guard.fullStatsRequired()) {
            return text.contains(FULL_TABLE_STATS_REQUIRED) ? "" : FULL_TABLE_STATS_REQUIRED;
        }
        if (guard.tableCited() && !text.isBlank() && !ALREADY_QUALIFIED_PATTERN.matcher(text).find()) {
            return PARTIAL_TABLE_SCOPE_NOTE;
        }
        return "";
    }

    public static String appendSuffix(String currentAnswer, String suffix) {
        if (suffix == null || suffix.isBlank()) {
            return currentAnswer == null ? "" : currentAnswer;
        }
        if (currentAnswer == null || currentAnswer.isBlank()) {
            return suffix;
        }
        return currentAnswer + "\n" + suffix;
    }

    public static Verification adjustVerification(Verification base, GuardResult guard) {
        if (base == null || guard == null || !guard.fullStatsRequired()) {
            return base;
        }
        var level = base.degradeLevel() == DegradeLevel.NORMAL
                ? DegradeLevel.PARTIAL_UNVERIFIED : base.degradeLevel();
        String notice;
        if (base.notice() == null || base.notice().isBlank()) {
            notice = FULL_TABLE_STATS_REQUIRED;
        } else if (base.notice().contains(FULL_TABLE_STATS_REQUIRED)) {
            notice = base.notice();
        } else {
            notice = FULL_TABLE_STATS_REQUIRED + " " + base.notice();
        }
        return new Verification(level, base.gates(), notice);
    }

    private static CitedSentence filterGlobalSubClauses(CitedSentence sentence,
                                                        List<RetrieveHit> sources,
                                                        Set<String> tableHeaders) {
        List<ClausePiece> pieces = splitClauses(sentence.text());
        if (pieces.size() < 2) {
            return null;
        }
        var keptTexts = new ArrayList<String>(pieces.size());
        boolean droppedAny = false;
        boolean prevDropped = false;
        for (var piece : pieces) {
            if (isGlobalTableExtremumClause(piece.text(), tableHeaders)) {
                droppedAny = true;
                prevDropped = true;
            } else if (prevDropped && !piece.strongBreakBefore()) {
                // Drop trailing comma-attached elaboration belonging to a dropped global extremum clause.
                droppedAny = true;
            } else {
                keptTexts.add(piece.text());
                prevDropped = false;
            }
        }
        if (!droppedAny || keptTexts.isEmpty()) {
            return null;
        }
        String survivingText = String.join("，", keptTexts);
        List<Integer> survivingIndices = selectMatchingIndices(survivingText, sentence.indices(), sources);
        return new CitedSentence(survivingText, survivingIndices, sentence.ending());
    }

    private static List<Integer> selectMatchingIndices(String text, List<Integer> indices, List<RetrieveHit> sources) {
        if (indices == null || indices.size() <= 1 || sources == null || sources.isEmpty()) {
            return indices == null ? List.of() : indices;
        }
        double maxCov = 0.0;
        var scores = new LinkedHashMap<Integer, Double>();
        for (int idx : indices) {
            if (idx < 1 || idx > sources.size()) continue;
            var hit = sources.get(idx - 1);
            double cov = hit == null || hit.snippet() == null ? 0.0 : RerankClient.termCoverage(text, hit.snippet());
            scores.put(idx, cov);
            if (cov > maxCov) maxCov = cov;
        }
        if (maxCov <= 0.0) {
            return indices;
        }
        var kept = new ArrayList<Integer>();
        double threshold = maxCov * 0.6;
        for (var entry : scores.entrySet()) {
            if (entry.getValue() >= threshold) {
                kept.add(entry.getKey());
            }
        }
        return kept.isEmpty() ? indices : List.copyOf(kept);
    }

    private static boolean hasExplicitLocalScope(String norm) {
        if (LOCAL_SCOPE_PATTERN.matcher(norm).find()) {
            return true;
        }
        Matcher m = CLOSED_COMPARE_PATTERN.matcher(norm);
        while (m.find()) {
            if (!OPEN_ENDED_SET_PATTERN.matcher(m.group()).find()) {
                return true;
            }
        }
        return false;
    }

    private static String maskTableHeaders(String norm, Set<String> tableHeaders) {
        if (tableHeaders == null || tableHeaders.isEmpty()) {
            return norm;
        }
        var ordered = new ArrayList<>(tableHeaders);
        ordered.sort(Comparator.comparingInt(String::length).reversed());
        String current = norm;
        for (String header : ordered) {
            if (header != null && header.length() >= 3 && current.contains(header)) {
                current = current.replace(header, " ");
            }
        }
        return current;
    }

    private static List<ClausePiece> splitClauses(String text) {
        if (text == null || text.isBlank()) return List.of();
        String trimmed = text.strip();
        var raw = new ArrayList<ClausePiece>();
        Matcher m = CLAUSE_BOUNDARY.matcher(trimmed);
        int start = 0;
        boolean nextStrong = true;
        while (m.find()) {
            String segment = trimmed.substring(start, m.start()).strip();
            if (!segment.isEmpty()) {
                raw.add(new ClausePiece(segment, nextStrong));
            }
            nextStrong = STRONG_BREAK_TOKEN.matcher(m.group()).find();
            start = m.end();
        }
        String tail = trimmed.substring(start).strip();
        if (!tail.isEmpty()) {
            raw.add(new ClausePiece(tail, nextStrong));
        }
        if (raw.size() <= 1) {
            return raw.stream().filter(p -> p.text().length() >= 2).toList();
        }

        // Re-join leading scope/condition prefixes separated only by weak commas (e.g. "在当前检索到的两行中，甲排名第一").
        var merged = new ArrayList<ClausePiece>(raw.size());
        for (int i = 0; i < raw.size(); i++) {
            ClausePiece piece = raw.get(i);
            if (!merged.isEmpty() && !piece.strongBreakBefore()
                    && isScopeOrConditionPrefix(merged.getLast().text())) {
                ClausePiece prev = merged.removeLast();
                merged.add(new ClausePiece(prev.text() + "，" + piece.text(), prev.strongBreakBefore()));
            } else {
                merged.add(piece);
            }
        }
        return merged.stream().filter(p -> p.text().length() >= 2).toList();
    }

    private static boolean isScopeOrConditionPrefix(String raw) {
        String norm = normalize(raw);
        if (norm.length() < 3) {
            return true;
        }
        if (EN_SCOPE_PREFIX.matcher(norm).find() && !EN_PREDICATE_HINT.matcher(norm).find()) {
            return true;
        }
        if (CLAUSE_PREDICATE_HINT.matcher(norm).find()) {
            return false;
        }
        if (hasExplicitLocalScope(norm) || SCOPE_PREFIX_END.matcher(norm).find()) {
            return true;
        }
        return norm.startsWith("对比") || norm.startsWith("相比") || norm.startsWith("比较") || norm.startsWith("与");
    }

    private static String normalize(String text) {
        if (text == null || text.isBlank()) return "";
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).strip();
    }
}
