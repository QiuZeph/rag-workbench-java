package com.ragworkbench.generate;

import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.*;
import com.ragworkbench.generate.CitationParser.CitedSentence;
import io.micrometer.core.instrument.MeterRegistry;
import org.openapitools.jackson.nullable.JsonNullable;
import org.springframework.stereotype.Component;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
public class AnswerVerifier {
    public static final String REFUSAL = "知识库中未找到相关内容。";
    private static final Pattern NON_WORD = Pattern.compile("[^\\p{L}\\p{N}]+");
    private final MeterRegistry meters;

    public AnswerVerifier(MeterRegistry meters) { this.meters = meters; }

    public EvidenceLevel evidenceLevel(List<RetrieveHit> hits, RagProperties.Evidence evidence) {
        var level = EvidenceLevel.REFUSED;
        if (!hits.isEmpty()) {
            var scores = hits.getFirst().scores();
            var thresholds = scores.rerank() == null ? evidence.local() : evidence.rerank();
            double score = scores.rerank() == null ? scores.finalScore() : scores.rerank();
            if (score >= thresholds.refuse()) level = score < thresholds.weak() ? EvidenceLevel.WEAK : EvidenceLevel.NORMAL;
        }
        meters.counter("rag_g1_decisions_total", "level", level.value()).increment();
        return level;
    }

    public static double supportScore(String claim, String evidence) {
        int[] points = normalized(claim).codePoints().toArray();
        String source = normalized(evidence);
        if (points.length == 0) return 0;
        if (points.length < 8) return source.contains(new String(points, 0, points.length)) ? 1 : 0;
        int matching = 0;
        for (int i = 0; i <= points.length - 8; i++) {
            if (source.contains(new String(points, i, 8))) matching++;
        }
        return (double) matching / (points.length - 7);
    }

    private static String normalized(String text) {
        return NON_WORD.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)).replaceAll("");
    }

    public record Result(List<CitationItem> items, Verification verification, String answer) {}

    public static Result verifyAnswer(List<CitedSentence> sentences, List<RetrieveHit> hits, EvidenceLevel level,
                                      GateResult semantic, Map<String, JsonNullable<String>> imageUrls) {
        return verifyAnswer(sentences, hits, level, semantic, imageUrls, false);
    }

    public static Result verifyAnswer(List<CitedSentence> sentences, List<RetrieveHit> hits, EvidenceLevel level,
                                      GateResult semantic, Map<String, JsonNullable<String>> imageUrls,
                                      boolean invalidCitation) {
        GateResult g1 = level == EvidenceLevel.REFUSED ? GateResult.FAIL : GateResult.PASS;
        GateResult g2 = GateResult.SKIPPED;
        GateResult g3 = GateResult.SKIPPED;
        GateResult g4 = semantic == null ? GateResult.SKIPPED : semantic;
        var items = new TreeMap<Integer, CitationItem>();
        boolean unsupported = false;
        if (level != EvidenceLevel.REFUSED) {
            for (var sentence : sentences) {
                boolean supported = false;
                for (int index : sentence.indices()) {
                    if (index < 1 || index > hits.size()) continue;
                    var hit = hits.get(index - 1);
                    double score = supportScore(sentence.text(), hit.snippet());
                    var prior = items.get(index);
                    double support = prior == null ? score : Math.min(score, prior.supportScore());
                    supported |= score >= .6;
                    items.put(index, new CitationItem(index, hit.chunkId(), hit.docId(), hit.docName(), hit.docVersion(),
                            hit.kind(), hit.snippet(), hit.headingPath(), hit.positions(),
                            imageUrls == null ? null : imageUrls.get(hit.chunkId()),
                            support >= .6 ? VerificationStatus.VERIFIED : VerificationStatus.REFERENCE, support));
                }
                unsupported |= !supported;
            }
            g2 = !invalidCitation && !sentences.isEmpty() && sentences.stream().allMatch(sentence ->
                    !sentence.indices().isEmpty() && sentence.indices().stream().allMatch(index -> index >= 1 && index <= hits.size()))
                    ? GateResult.PASS : GateResult.FAIL;
            if (!items.isEmpty()) g3 = items.values().stream().allMatch(item -> item.supportScore() >= .6) ? GateResult.PASS : GateResult.FAIL;
        }
        var gates = new Verification.Gates(g1, g2, g3, g4);
        Verification verification;
        if (level == EvidenceLevel.REFUSED) verification = new Verification(DegradeLevel.REFUSED, gates, REFUSAL);
        else if (unsupported || g2 == GateResult.FAIL || g3 == GateResult.FAIL || g4 == GateResult.FAIL) {
            verification = new Verification(DegradeLevel.PARTIAL_UNVERIFIED, gates,
                    g4 == GateResult.FAIL ? "部分结论未能核实。" : "部分句子未标注来源或证据支撑不足。");
        } else if (level == EvidenceLevel.WEAK) verification = new Verification(DegradeLevel.WEAK_EVIDENCE, gates, "相关内容较少，仅供参考。");
        else verification = new Verification(DegradeLevel.NORMAL, gates, null);
        return new Result(List.copyOf(items.values()), verification,
                sentences.stream().map(CitationParser::renderSentence).collect(Collectors.joining(" ")));
    }
}
