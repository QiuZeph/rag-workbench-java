package com.ragworkbench.retrieve;

import com.ragworkbench.contract.GlossaryTerm;
import com.ragworkbench.contract.TermHit;
import com.ragworkbench.provider.CancellationToken;
import com.ragworkbench.provider.EmbeddingClient;
import com.ragworkbench.provider.ModelGateway;
import com.ragworkbench.shared.TextUtils;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public final class GlossaryRewriter {
    private static final Pattern ASCII = Pattern.compile("^[a-z0-9_-]+$");

    public record Result(String rewrittenQuery, List<String> expansionTerms, List<TermHit> termHits, boolean ambiguous) {}
    private record Match(String surface, GlossaryTerm term) {}
    private record Candidate(GlossaryTerm term, double score) {}

    private static final class Node {
        private final Map<Character, Node> children = new HashMap<>();
        private final List<Match> outputs = new ArrayList<>();
        private Node failure;
    }

    private GlossaryRewriter() {}

    public static Result rewrite(String query, List<GlossaryTerm> terms, EmbeddingClient embed, String domain,
                                 CancellationToken cancel) {
        cancel.throwIfCancelled();
        String normalized = query.toLowerCase(Locale.ROOT);
        int[] offsets = originalOffsets(query, normalized);
        var root = trie(terms);
        var cursor = root;
        var matches = new TreeMap<Integer, Map<String, List<GlossaryTerm>>>();
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            cursor = transition(root, cursor, c);
            for (Match match : cursor.outputs) {
                int start = i + 1 - match.surface().length();
                if (ASCII.matcher(match.surface()).matches()
                        && (asciiWord(normalized, start - 1) || asciiWord(normalized, i + 1))) continue;
                matches.computeIfAbsent(start, key -> new HashMap<>()).computeIfAbsent(match.surface(), key -> new ArrayList<>())
                        .add(match.term());
            }
        }
        var rewritten = new StringBuilder();
        var expansion = new LinkedHashSet<String>();
        var hits = new ArrayList<TermHit>();
        int offset = 0;
        boolean ambiguous = false;
        for (var entry : matches.entrySet()) {
            cancel.throwIfCancelled();
            int start = offsets[entry.getKey()];
            if (start < offset) continue;
            var surfaces = entry.getValue().keySet().stream()
                    .sorted(Comparator.comparingInt(String::length).reversed().thenComparing(TextUtils::compareIds)).toList();
            for (String surface : surfaces) {
                int end = offsets[entry.getKey() + surface.length()];
                if (end == start) continue;
                int before = Math.max(0, start - 10);
                int after = Math.min(query.length(), end + 10);
                String vicinity = query.substring(before, after);
                String context = (query.substring(before, start) + " " + query.substring(end, after)).strip();
                var eligible = entry.getValue().get(surface).stream().filter(term -> term.stopWords() == null
                        || term.stopWords().stream().noneMatch(word -> !word.isEmpty() && vicinity.contains(word))).toList();
                if (eligible.isEmpty()) continue;
                Candidate winner = new Candidate(eligible.getFirst(), 1);
                if (eligible.size() > 1) {
                    ambiguous = true;
                    winner = disambiguate(eligible, context, embed, domain, cancel);
                    if (winner == null) continue;
                }
                String original = query.substring(start, end);
                rewritten.append(query, offset, start).append(winner.term().term());
                offset = end;
                if (!original.equals(winner.term().term())) expansion.add(winner.term().term());
                hits.add(new TermHit(original, winner.term().term(), winner.term().definition(), winner.score()));
                break;
            }
        }
        return new Result(rewritten.append(query.substring(offset)).toString(), List.copyOf(expansion), List.copyOf(hits), ambiguous);
    }

    private static int[] originalOffsets(String query, String normalized) {
        var offsets = new int[normalized.length() + 1];
        int index = 0;
        for (int start = 0; start < query.length(); ) {
            int end = query.offsetByCodePoints(start, 1);
            int length = query.substring(start, end).toLowerCase(Locale.ROOT).length();
            for (int i = 0; i < length && index < normalized.length(); i++) offsets[index++] = start;
            start = end;
        }
        while (index <= normalized.length()) offsets[index++] = query.length();
        return offsets;
    }

    private static Node trie(List<GlossaryTerm> terms) {
        var root = new Node();
        for (GlossaryTerm term : terms) {
            var variants = Stream.concat(Stream.of(term.term()), term.synonyms().stream())
                    .map(surface -> surface.toLowerCase(Locale.ROOT)).filter(surface -> !surface.isEmpty()).distinct().toList();
            for (String surface : variants) {
                Node cursor = root;
                for (int i = 0; i < surface.length(); i++) cursor = cursor.children.computeIfAbsent(surface.charAt(i), c -> new Node());
                cursor.outputs.add(new Match(surface, term));
            }
        }
        var queue = new ArrayDeque<>(root.children.values());
        queue.forEach(child -> child.failure = root);
        while (!queue.isEmpty()) {
            var parent = queue.removeFirst();
            parent.children.forEach((c, child) -> {
                child.failure = transition(root, parent.failure, c);
                child.outputs.addAll(child.failure.outputs);
                queue.addLast(child);
            });
        }
        return root;
    }

    private static Node transition(Node root, Node cursor, char c) {
        while (cursor != root && !cursor.children.containsKey(c)) cursor = cursor.failure;
        return cursor.children.getOrDefault(c, root);
    }

    private static boolean asciiWord(String text, int index) {
        if (index < 0 || index >= text.length()) return false;
        char c = text.charAt(index);
        return c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '_';
    }

    private static Candidate disambiguate(List<GlossaryTerm> eligible, String context, EmbeddingClient embed,
                                          String domain, CancellationToken cancel) {
        List<float[]> vectors = List.of();
        if (embed != null && !context.isEmpty()) {
            var inputs = Stream.concat(Stream.of(context), eligible.stream()
                    .map(term -> String.join(" ", term.definition(), String.join(" ", term.contextTags())).strip())).toList();
            try (var registration = cancel.interruptCurrentThread()) {
                vectors = embed.embed(inputs);
                cancel.throwIfCancelled();
            } catch (RuntimeException error) {
                ModelGateway.rethrowControlFailure(error, cancel);
            }
        }
        var tokens = TextUtils.tokenize(context);
        var candidates = new ArrayList<Candidate>();
        for (int i = 0; i < eligible.size(); i++) {
            var term = eligible.get(i);
            var tags = String.join(" ", term.contextTags());
            double score = vectors.size() == eligible.size() + 1 ? TextUtils.cosine(vectors.getFirst(), vectors.get(i + 1))
                    : tokens.isEmpty() ? 0 : (double) tokens.stream().filter(tags::contains).count() / tokens.size();
            candidates.add(new Candidate(term, score));
        }
        candidates.sort(Comparator.comparingDouble(Candidate::score).reversed()
                .thenComparing(candidate -> !Objects.equals(domain, candidate.term().domain()))
                .thenComparing(candidate -> candidate.term().term(), TextUtils::compareIds));
        var first = candidates.getFirst();
        var second = candidates.get(1);
        if (first.score() < .6 || first.score() == second.score()
                && (!Objects.equals(first.term().domain(), domain) || Objects.equals(second.term().domain(), domain))) return null;
        return first;
    }
}
