package com.ragworkbench.generate;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public final class CitationParser {
    private static final Pattern MARK = Pattern.compile("\\[([0-9]+)\\]");
    private static final Pattern PARTS = Pattern.compile("(?:[^。．.!?！？\\n]|(?<=\\d)\\.(?=\\d))++[。．.!?！？\\n]*|[。．.!?！？\\n]+");
    private static final Pattern END = Pattern.compile("[。．.!?！？\\n]+\\z");
    private static final Pattern SUFFIX = Pattern.compile("(?:\\s*\\[[0-9]+\\])+\\z", Pattern.UNICODE_CHARACTER_CLASS);
    public record CitedSentence(String text, List<Integer> indices, String ending) {}
    public record Result(List<CitedSentence> sentences, int invalidCitation, boolean unsupported) {}

    private CitationParser() {}

    public static Result parseCitations(String answer, int count) {
        var parts = PARTS.matcher(answer);
        var sentences = new ArrayList<CitedSentence>();
        int invalid = 0;
        while (parts.find()) {
            String raw = parts.group();
            var endingMatch = END.matcher(raw);
            String ending = endingMatch.find() ? endingMatch.group() : "";
            String body = raw.substring(0, raw.length() - ending.length()).strip();
            if (body.isEmpty()) {
                if (!sentences.isEmpty()) {
                    var prior = sentences.removeLast();
                    sentences.add(new CitedSentence(prior.text(), prior.indices(), prior.ending() + ending));
                }
                continue;
            }
            var suffix = SUFFIX.matcher(body);
            int end = suffix.find() ? suffix.start() : body.length();
            var prose = MARK.matcher(body.substring(0, end));
            var clean = prose.replaceAll("").strip();
            prose.reset();
            while (prose.find()) invalid++;
            var markers = MARK.matcher(body.substring(end));
            var indices = new ArrayList<Integer>();
            while (markers.find()) {
                int index;
                try {
                    index = Integer.parseInt(markers.group(1));
                } catch (NumberFormatException ignored) {
                    invalid++;
                    continue;
                }
                if (index < 1 || index > count || indices.size() >= 4 || indices.contains(index)) invalid++;
                else indices.add(index);
            }
            if (!clean.isEmpty()) {
                sentences.add(new CitedSentence(clean, List.copyOf(indices), ending));
            } else if (!indices.isEmpty() && !sentences.isEmpty() && sentences.getLast().indices().isEmpty()) {
                var prior = sentences.removeLast();
                sentences.add(new CitedSentence(prior.text(), List.copyOf(indices), prior.ending() + ending));
            } else if (!indices.isEmpty()) {
                invalid += indices.size();
            }
        }
        return new Result(List.copyOf(sentences), invalid, sentences.stream().anyMatch(sentence -> sentence.indices().isEmpty()));
    }

    public static String renderSentence(CitedSentence sentence) {
        return sentence.text() + sentence.indices().stream().map(n -> "[" + n + "]").collect(Collectors.joining()) + sentence.ending();
    }
}
