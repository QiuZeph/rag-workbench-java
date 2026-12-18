package com.ragworkbench.ingest;

import com.ragworkbench.contract.ChunkKind;
import com.ragworkbench.contract.ChunkMeta;
import com.ragworkbench.provider.LlmCompletionRequest;
import com.ragworkbench.provider.LlmTextClient;
import com.ragworkbench.provider.ProviderHttp;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

@Component
public class OcrFixer {
    private static final Pattern URL = Pattern.compile("https?://[^\\s<>\"'，。；]+", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern ID = Pattern.compile("\\b[A-Z]{2,}-\\d+\\b|\\b\\d{4}-\\d{2}(?:-\\d{2})?\\b|ISBN[\\d -]+");
    private static final Pattern BUSINESS_CRITICAL = Pattern.compile(
            "[¥￥$€]\\s*\\d+(?:[.,]\\d+)*|\\d+(?:[.,]\\d+)*(?:%|万元|千元|元|天|日|小时|个月|年|件|台|kg|kW|V|A)|"
            + "\\d{4}年\\d{1,2}月\\d{1,2}日|第[一二三四五六七八九十百零0-9]+[条款项]");
    private static final Pattern PROTECTED = Pattern.compile(URL.pattern() + "|" + ID.pattern() + "|"
            + BUSINESS_CRITICAL.pattern() + "|\\d+(?:[.,]\\d+)*|[A-Z]{2,}[A-Za-z0-9-]*");
    private static final Pattern GARBLED = Pattern.compile("[\\uFFFD\\u0000-\\u0008□]");
    private static final Pattern DATE = Pattern.compile("\\b(\\d{4})-(\\d{2})-(\\d{2})\\b");
    private static final Pattern ISBN = Pattern.compile("(?i)ISBN(?:-1[03])?[:\\s]*([0-9X-]{10,17})");
    private static final Pattern BARE_URL = Pattern.compile("https?://(?:\\s|$)", Pattern.UNICODE_CHARACTER_CLASS);

    public static final String OCR_PROMPT = """
            1. 保留核心信息、业务意图、关键数字、专有名词与链接，禁止增删事实。
            2. 仅修正语病、错别字和语序，去除冗余。
            3. 输出 JSON，包含 standard（精炼标准版）与 polished（润色增强版）。
            4. 逐项列出修改说明 notes。
            5. 不编造信息或替换专业术语。""";

    public record Change(String blockId, String before, String after, String notes) {}
    public record Result(List<ParsedBlock> blocks, List<Change> changes, boolean ocrFixSkipped) {}

    private final LlmTextClient llm;

    public OcrFixer(LlmTextClient llm) { this.llm = llm; }

    public Result fix(List<ParsedBlock> blocks, ParsedDocument.Reocr reocr) {
        var trackA = blocks.stream().map(block -> recheck(block, reocr)).toList();
        var changes = new ArrayList<Change>();
        var corrected = new ArrayList<ParsedBlock>();
        int attempted = 0, failures = 0;
        for (var block : trackA) {
            if (block.kind() != ChunkKind.TEXT || block.text().length() < 20
                    || !(Boolean.TRUE.equals(block.meta().lowConfidence()) || garbled(block.text()) > 0)) {
                corrected.add(block);
                continue;
            }
            attempted++;
            try {
                String text = block.text();
                String mock = ProviderHttp.json(Map.of("standard", text, "polished", text, "notes", List.of()));
                String raw = llm.complete(new LlmCompletionRequest(LlmCompletionRequest.Tier.BALANCED, List.of(
                        new LlmCompletionRequest.Message("system", OCR_PROMPT), new LlmCompletionRequest.Message("user", text)),
                        true, 1600, mock));
                var response = ProviderHttp.read(raw);
                String standard = response.path("standard").textValue();
                var notes = response.path("notes");
                if (standard == null || standard.isBlank() || !response.path("polished").isTextual() || !notes.isArray()
                        || !protectedParts(standard).equals(protectedParts(text))) throw new IllegalArgumentException("OCR facts changed");
                if (standard.equals(text)) {
                    corrected.add(block);
                    continue;
                }
                var summaries = new ArrayList<String>();
                notes.forEach(note -> summaries.add(note.asText()));
                String summary = String.join("；", summaries);
                changes.add(new Change(block.id(), text, standard, summary));
                var m = block.meta();
                corrected.add(block.revise(standard, true, new ChunkMeta(m.parser(), m.pipelineType(), m.clauseNo(),
                        m.tableRows(), m.tableSpanPages(), m.tableHeaderDeduped(), m.tableHtml(), true, summary, m.lowConfidence())));
            } catch (RuntimeException | IOException e) {
                failures++;
                corrected.add(block.revise(block.text(), true, block.meta()));
            }
        }
        return attempted > 0 && (double) failures / attempted > .3
                ? new Result(trackA, List.of(), true)
                : new Result(List.copyOf(corrected), List.copyOf(changes), false);
    }

    private static ParsedBlock recheck(ParsedBlock source, ParsedDocument.Reocr reocr) {
        if (source.kind() != ChunkKind.TEXT) return source;
        boolean low = lowConfidence(source.text());
        if (reocr != null && source.page() != null && (low || URL.matcher(source.text()).find() || ID.matcher(source.text()).find())) {
            try {
                String fresh = reocr.transcribe(source).strip();
                if (!fresh.isEmpty() && !lowConfidence(fresh) && (source.positions().isEmpty() || fresh.equals(source.text()))) {
                    return source.withText(fresh);
                }
            } catch (RuntimeException ignored) {
                // Retain the extracted source when the optional second pass fails.
            }
        }
        if (!low) return source;
        var m = source.meta();
        return source.revise(source.text(), true, new ChunkMeta(m.parser(), m.pipelineType(), m.clauseNo(),
                m.tableRows(), m.tableSpanPages(), m.tableHeaderDeduped(), m.tableHtml(), m.ocrFixed(), m.ocrDiffSummary(), true));
    }

    public static boolean lowConfidence(String text) {
        return garbled(text) > .3 || DATE.matcher(text).results().anyMatch(OcrFixer::invalidDate)
                || ISBN.matcher(text).results().anyMatch(match -> !validIsbn(match.group(1)))
                || URL.matcher(text).results().anyMatch(match -> invalidUrl(match.group()))
                || BARE_URL.matcher(text).find();
    }

    private static boolean invalidDate(MatchResult match) {
        try {
            LocalDate.of(Integer.parseInt(match.group(1)), Integer.parseInt(match.group(2)), Integer.parseInt(match.group(3)));
            return false;
        } catch (DateTimeException e) {
            return true;
        }
    }

    private static boolean invalidUrl(String value) {
        try {
            String host = URI.create(value.replaceFirst("[.,!?;:]+$", "")).getHost();
            return host == null || !host.matches("(?i).*\\.[a-z]{2,}$");
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    private static boolean validIsbn(String raw) {
        String digits = raw.replace("-", "").toUpperCase(Locale.ROOT);
        boolean isbn10 = digits.matches("\\d{9}[\\dX]");
        if (!isbn10 && !digits.matches("\\d{13}")) return false;
        int sum = 0;
        for (int i = 0; i < digits.length(); i++) {
            int value = digits.charAt(i) == 'X' ? 10 : digits.charAt(i) - '0';
            sum += value * (isbn10 ? 10 - i : i % 2 == 0 ? 1 : 3);
        }
        return sum % (isbn10 ? 11 : 10) == 0;
    }

    private static double garbled(String text) {
        return (double) GARBLED.matcher(text).results().count() / Math.max(1, text.length());
    }

    private static List<String> protectedParts(String text) {
        return PROTECTED.matcher(text).results().map(MatchResult::group).toList();
    }
}
