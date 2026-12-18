package com.ragworkbench.generate.agentic;

import com.ragworkbench.config.AgenticProperties;
import com.ragworkbench.contract.ChunkKind;
import com.ragworkbench.generate.agentic.AgenticModels.EvidenceEntry;
import com.ragworkbench.shared.TextUtils;

import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Lightweight, zero-LLM lossy context compressor for long retrieved chunks entering Draft / SCA / Rewrite / Answer prompts.
 *
 * Design notes:
 * - Inspired by tutorial keyword-match sentence-window compression (default center sentence +/- 2 sentences = 5 sentences),
 *   NOT claimed as native RAGFlow core behavior.
 * - Never mutates the underlying full EvidenceEntry or RetrieveHit used for citations and provenance.
 * - Protects short texts, Markdown tables, amounts, dates, percentages, negation conditions, and exception clauses.
 * - Falls back safely to head + protected fact sentences + tail when no reliable keyword match is found,
 *   avoiding blind prefix truncation.
 */
public final class ContextWindowCompressor {
    private static final Pattern AMOUNT_OR_PERCENT = Pattern.compile(
            "(?:[¥￥$€]\\s*\\d[\\d,]*(?:\\.\\d+)?|\\d[\\d,]*(?:\\.\\d+)?\\s*(?:元|万元|亿元|美元|%|％|折|天|日|小时|个月|年|件|台|kg|kW))");
    private static final Pattern DATE_PATTERN = Pattern.compile(
            "(?:\\d{4}[-/.年]\\d{1,2}(?:[-/.月]\\d{1,2}日?)?|\\d{1,2}月\\d{1,2}日)");
    private static final Pattern NEGATION_OR_EXCEPTION = Pattern.compile(
            "(?:不得|不可|不支持|不退|不予|严禁|禁止|免责|无权|不适用|不承担|不享受|除外|除非|但是|但以下|但下列|例外|特殊情况|另行约定|仅限|需扣除|不包邮)");
    private static final Pattern CODE_OR_MODEL = Pattern.compile("\\b[A-Za-z]{1,6}[-_]?\\d{2,6}[A-Za-z0-9-]*\\b");
    private static final Set<String> STOP_TOKENS = Set.of(
            "的", "了", "和", "与", "及", "或", "是", "在", "对", "为", "有", "吗", "呢", "什么", "怎么", "如何", "哪些", "请问", "可以", "能否");

    private ContextWindowCompressor() {}

    public record CompressedEvidence(
            String evidenceId,
            String text,
            boolean compressed,
            boolean tableProtected,
            int originalChars,
            int compressedChars,
            long originalEstTokens,
            long compressedEstTokens,
            int matchedSentenceCount,
            int retainedSentenceCount,
            List<Integer> retainedSentenceIndices
    ) {
        public CompressedEvidence {
            retainedSentenceIndices = retainedSentenceIndices == null ? List.of() : List.copyOf(retainedSentenceIndices);
        }
    }

    public static CompressedEvidence compress(EvidenceEntry entry, List<String> focusQueries,
                                              AgenticProperties config, Integer maxCharsOverride) {
        String content = entry.content() == null ? "" : entry.content();
        int origChars = content.length();
        long origTokens = estimateTokens(content);
        int minChars = config.compressionMinChars();
        int maxChars = maxCharsOverride != null && maxCharsOverride > 0
                ? maxCharsOverride : config.compressionMaxCharsPerEntry();

        boolean isTable = entry.hit().kind() == ChunkKind.TABLE || looksLikeMarkdownTable(content);
        if (!config.compressionEnabled() || origChars <= minChars || origChars <= maxChars) {
            return new CompressedEvidence(entry.evidenceId(), content, false, isTable,
                    origChars, origChars, origTokens, origTokens, 0, 1, List.of(0));
        }

        if (isTable) {
            return compressTableSafely(entry.evidenceId(), content, focusQueries, Math.max(maxChars, 1800), origChars, origTokens);
        }

        List<String> sentences = splitSentences(content);
        if (sentences.size() <= 2) {
            return new CompressedEvidence(entry.evidenceId(), content, false, false,
                    origChars, origChars, origTokens, origTokens, 0, sentences.size(),
                    sentences.size() == 1 ? List.of(0) : List.of(0, 1));
        }

        Set<String> queryTerms = extractFocusTerms(focusQueries);
        double[] scores = new double[sentences.size()];
        boolean[] protectedFact = new boolean[sentences.size()];
        var matchedCenters = new ArrayList<Integer>();

        for (int i = 0; i < sentences.size(); i++) {
            String s = sentences.get(i);
            protectedFact[i] = isProtectedFactSentence(s);
            scores[i] = scoreSentence(s, queryTerms);
            if (scores[i] > 0.0) {
                matchedCenters.add(i);
            }
        }

        int radius = Math.max(0, config.compressionWindowRadius());
        var selected = new TreeSet<Integer>();

        if (!matchedCenters.isEmpty()) {
            // Rank hit centers by score descending so highest-signal windows are admitted first within budget.
            matchedCenters.sort((a, b) -> {
                int cmp = Double.compare(scores[b], scores[a]);
                return cmp != 0 ? cmp : Integer.compare(a, b);
            });

            int charCount = 0;
            for (int center : matchedCenters) {
                int from = Math.max(0, center - radius);
                int to = Math.min(sentences.size() - 1, center + radius);
                // Protect immediately adjacent negation/exception clause even when radius == 0.
                if (to + 1 < sentences.size() && isNegationOrException(sentences.get(to + 1))) {
                    to = to + 1;
                }
                if (from - 1 >= 0 && isNegationOrException(sentences.get(from - 1))) {
                    from = from - 1;
                }
                int deltaChars = 0;
                for (int idx = from; idx <= to; idx++) {
                    if (!selected.contains(idx)) deltaChars += sentences.get(idx).length() + 1;
                }
                if (!selected.isEmpty() && charCount + deltaChars > maxChars) {
                    // Try adding at least the center sentence + adjacent exception if it fits.
                    int centerCost = selected.contains(center) ? 0 : sentences.get(center).length() + 1;
                    if (centerCost > 0 && charCount + centerCost <= maxChars) {
                        selected.add(center);
                        charCount += centerCost;
                        if (center + 1 < sentences.size() && isNegationOrException(sentences.get(center + 1))
                                && !selected.contains(center + 1)
                                && charCount + sentences.get(center + 1).length() + 1 <= maxChars) {
                            selected.add(center + 1);
                            charCount += sentences.get(center + 1).length() + 1;
                        }
                    }
                    continue;
                }
                for (int idx = from; idx <= to; idx++) {
                    if (selected.add(idx)) charCount += sentences.get(idx).length() + 1;
                }
            }

            // Ensure any high-value negation/exception sentence adjacent to selected range is retained.
            var extraProtected = new ArrayList<Integer>();
            for (int idx : selected) {
                if (idx + 1 < sentences.size() && !selected.contains(idx + 1) && isNegationOrException(sentences.get(idx + 1))) {
                    extraProtected.add(idx + 1);
                }
            }
            for (int idx : extraProtected) {
                if (charCount + sentences.get(idx).length() <= maxChars + 180) {
                    selected.add(idx);
                    charCount += sentences.get(idx).length();
                }
            }
        } else {
            // Safe fallback when NO reliable keyword hit exists: keep head + protected fact/exception sentences + tail.
            int charCount = 0;
            // Always keep first sentence (heading/context) and last sentence (often carries conclusion/clause).
            int last = sentences.size() - 1;
            selected.add(0);
            charCount += sentences.getFirst().length();
            if (last > 0 && charCount + sentences.get(last).length() <= maxChars) {
                selected.add(last);
                charCount += sentences.get(last).length();
            }
            for (int i = 1; i < last; i++) {
                if (protectedFact[i] && charCount + sentences.get(i).length() + 1 <= maxChars) {
                    selected.add(i);
                    charCount += sentences.get(i).length() + 1;
                }
            }
            // Fill remaining budget from head & tail alternately rather than blind prefix cut.
            int left = 1, right = last - 1;
            while (left <= right) {
                boolean added = false;
                if (!selected.contains(left) && charCount + sentences.get(left).length() + 1 <= maxChars) {
                    selected.add(left);
                    charCount += sentences.get(left).length() + 1;
                    added = true;
                }
                if (right != left && !selected.contains(right) && charCount + sentences.get(right).length() + 1 <= maxChars) {
                    selected.add(right);
                    charCount += sentences.get(right).length() + 1;
                    added = true;
                }
                if (!added) break;
                left++;
                right--;
            }
        }

        if (selected.size() >= sentences.size()) {
            return new CompressedEvidence(entry.evidenceId(), content, false, false,
                    origChars, origChars, origTokens, origTokens, matchedCenters.size(), sentences.size(),
                    List.copyOf(selected));
        }

        String merged = joinMergedIntervals(sentences, selected);
        int compChars = merged.length();
        long compTokens = estimateTokens(merged);
        if (compChars >= origChars) {
            return new CompressedEvidence(entry.evidenceId(), content, false, false,
                    origChars, origChars, origTokens, origTokens, matchedCenters.size(), sentences.size(),
                    List.copyOf(selected));
        }
        return new CompressedEvidence(entry.evidenceId(), merged, true, false,
                origChars, compChars, origTokens, compTokens, matchedCenters.size(), selected.size(),
                List.copyOf(selected));
    }

    /**
     * Table protection: never split Markdown table rows into broken sentences.
     * Keep full table when under budget; if very large, retain header + separator + matched/protected rows in original order.
     */
    private static CompressedEvidence compressTableSafely(String evidenceId, String content, List<String> focusQueries,
                                                          int tableMaxChars, int origChars, long origTokens) {
        if (origChars <= tableMaxChars) {
            return new CompressedEvidence(evidenceId, content, false, true,
                    origChars, origChars, origTokens, origTokens, 0, 1, List.of(0));
        }
        var lines = content.lines().toList();
        if (lines.size() <= 4) {
            return new CompressedEvidence(evidenceId, content, false, true,
                    origChars, origChars, origTokens, origTokens, 0, lines.size(), List.of(0));
        }
        Set<String> queryTerms = extractFocusTerms(focusQueries);
        var kept = new TreeSet<Integer>();
        // Always keep header + separator (first 2 non-blank table lines).
        int headerLines = 0;
        for (int i = 0; i < lines.size() && headerLines < 2; i++) {
            kept.add(i);
            if (!lines.get(i).isBlank()) headerLines++;
        }
        int budget = kept.stream().mapToInt(i -> lines.get(i).length() + 1).sum();

        // Rank data rows by query match score + protected exception/negation signal.
        var rowIndices = new ArrayList<Integer>();
        for (int i = 0; i < lines.size(); i++) {
            if (!kept.contains(i)) rowIndices.add(i);
        }
        rowIndices.sort((a, b) -> {
            double sa = scoreSentence(lines.get(a), queryTerms) + (isNegationOrException(lines.get(a)) ? 0.25 : 0.0);
            double sb = scoreSentence(lines.get(b), queryTerms) + (isNegationOrException(lines.get(b)) ? 0.25 : 0.0);
            int cmp = Double.compare(sb, sa);
            return cmp != 0 ? cmp : Integer.compare(a, b);
        });
        int matched = 0;
        for (int idx : rowIndices) {
            if (scoreSentence(lines.get(idx), queryTerms) > 0) matched++;
            int cost = lines.get(idx).length() + 1;
            if (budget + cost <= tableMaxChars) {
                kept.add(idx);
                budget += cost;
            }
        }
        var sb = new StringBuilder();
        int prev = -1;
        for (int idx : kept) {
            if (prev >= 0 && idx > prev + 1) sb.append("...\n");
            sb.append(lines.get(idx)).append('\n');
            prev = idx;
        }
        String result = sb.toString().stripTrailing();
        int compChars = result.length();
        long compTokens = estimateTokens(result);
        return new CompressedEvidence(evidenceId, result, compChars < origChars, true,
                origChars, compChars, origTokens, compTokens, matched, kept.size(), List.copyOf(kept));
    }

    static List<String> splitSentences(String text) {
        if (text == null || text.isBlank()) return List.of();
        var sentences = new ArrayList<String>();
        var current = new StringBuilder();
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char ch = text.charAt(i);
            if (ch == '\r') continue;
            if (ch == '\n') {
                flushSentence(current, sentences);
                continue;
            }
            current.append(ch);
            boolean boundary = ch == '。' || ch == '！' || ch == '？' || ch == '；'
                    || ch == '!' || ch == '?' || ch == ';';
            if (!boundary && ch == '.') {
                // Avoid splitting decimals (3.14), versions (v1.2), or dates (2025.03.01).
                boolean prevDigit = i > 0 && Character.isDigit(text.charAt(i - 1));
                boolean nextDigit = i + 1 < len && Character.isDigit(text.charAt(i + 1));
                boolean nextSpaceOrEnd = i + 1 >= len || Character.isWhitespace(text.charAt(i + 1));
                boundary = !(prevDigit && nextDigit) && nextSpaceOrEnd;
            }
            if (boundary) {
                // Consume trailing closing quotes/brackets that belong to this sentence.
                while (i + 1 < len && isClosingPunct(text.charAt(i + 1))) {
                    current.append(text.charAt(++i));
                }
                flushSentence(current, sentences);
            }
        }
        flushSentence(current, sentences);
        return List.copyOf(sentences);
    }

    private static boolean isClosingPunct(char ch) {
        return ch == '”' || ch == '’' || ch == '」' || ch == '』' || ch == '）' || ch == ')' || ch == '"' || ch == ']';
    }

    private static void flushSentence(StringBuilder current, List<String> out) {
        String s = current.toString().strip();
        if (!s.isEmpty()) out.add(s);
        current.setLength(0);
    }

    private static Set<String> extractFocusTerms(List<String> queries) {
        var terms = new LinkedHashSet<String>();
        if (queries == null) return terms;
        for (String q : queries) {
            if (q == null || q.isBlank()) continue;
            for (String token : TextUtils.tokenize(q)) {
                String norm = Normalizer.normalize(token, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).strip();
                if (norm.isEmpty() || STOP_TOKENS.contains(norm)) continue;
                if (norm.length() == 1 && !Character.isDigit(norm.charAt(0))) continue;
                terms.add(norm);
            }
            var m = CODE_OR_MODEL.matcher(q);
            while (m.find()) terms.add(m.group().toLowerCase(Locale.ROOT));
        }
        return terms;
    }

    private static double scoreSentence(String sentence, Set<String> queryTerms) {
        if (sentence == null || sentence.isBlank() || queryTerms.isEmpty()) return 0.0;
        String lower = Normalizer.normalize(sentence, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        int hits = 0;
        double weightSum = 0.0;
        for (String term : queryTerms) {
            if (lower.contains(term)) {
                hits++;
                // Give higher weight to numbers, model codes, and multi-character domain terms.
                boolean highValue = term.chars().anyMatch(Character::isDigit) || term.length() >= 3;
                weightSum += highValue ? 1.5 : 1.0;
            }
        }
        if (hits == 0) return 0.0;
        double coverage = (double) hits / Math.min(queryTerms.size(), 8);
        return Math.min(1.0, coverage) * 0.6 + Math.min(1.0, weightSum / 4.0) * 0.4;
    }

    public static boolean isProtectedFactSentence(String sentence) {
        if (sentence == null || sentence.isBlank()) return false;
        return isNegationOrException(sentence)
                || AMOUNT_OR_PERCENT.matcher(sentence).find()
                || DATE_PATTERN.matcher(sentence).find();
    }

    private static boolean isNegationOrException(String sentence) {
        return sentence != null && NEGATION_OR_EXCEPTION.matcher(sentence).find();
    }

    private static boolean looksLikeMarkdownTable(String text) {
        long pipeLines = text.lines().filter(l -> l.contains("|")).count();
        return pipeLines >= 2 && text.contains("---");
    }

    private static String joinMergedIntervals(List<String> sentences, TreeSet<Integer> selected) {
        var sb = new StringBuilder();
        int prev = -1;
        for (int idx : selected) {
            if (prev >= 0) {
                if (idx > prev + 1) sb.append(" …… ");
                else sb.append(" ");
            }
            sb.append(sentences.get(idx));
            prev = idx;
        }
        return sb.toString().strip();
    }

    /**
     * Explicit deterministic token estimation heuristic matching {@link AgenticBudget#estimatePromptTokens}:
     * ceil(codePoints / 4). Clearly documented as heuristic estimate, not exact LLM BPE tokenization.
     */
    public static long estimateTokens(String text) {
        if (text == null || text.isEmpty()) return 0L;
        return (text.codePointCount(0, text.length()) + 3L) / 4L;
    }
}
