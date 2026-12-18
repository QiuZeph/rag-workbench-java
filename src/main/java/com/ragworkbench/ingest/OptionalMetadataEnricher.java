package com.ragworkbench.ingest;

import com.ragworkbench.config.EnrichmentProperties;
import com.ragworkbench.contract.ChunkItem;
import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.shared.TextUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Optional metadata enrichment (summary & keywords) after chunking.
 * Failures NEVER block ingest: they record {@code pending_backfill} + error.
 * Manual edits ({@code enrichmentStatus="manual"}) are NEVER overwritten by automatic/retry runs.
 */
@Component
public class OptionalMetadataEnricher {
    public static final String STATUS_COMPLETED = "completed";
    public static final String STATUS_PENDING_BACKFILL = "pending_backfill";
    public static final String STATUS_MANUAL = "manual";
    public static final String STATUS_SKIPPED = "skipped";

    public record EnrichmentOutput(String summary, List<String> keywords) {}

    private final EnrichmentProperties properties;
    private final Function<List<ChunkItem>, EnrichmentOutput> extractor;

    @Autowired
    public OptionalMetadataEnricher(EnrichmentProperties properties) {
        this(properties, null);
    }

    public OptionalMetadataEnricher(EnrichmentProperties properties, Function<List<ChunkItem>, EnrichmentOutput> extractor) {
        this.properties = properties == null ? EnrichmentProperties.defaults() : properties;
        this.extractor = extractor;
    }

    public EnrichmentProperties properties() {
        return properties;
    }

    public DocumentItem enrichIfAllowed(DocumentItem doc, List<ChunkItem> chunks, boolean forceWhenDisabled) {
        if (doc == null) return null;
        if (STATUS_MANUAL.equals(doc.enrichmentStatus())) {
            return doc;
        }
        if (!properties.enabled() && !forceWhenDisabled) {
            return doc;
        }
        try {
            EnrichmentOutput out = extractor != null ? extractor.apply(chunks) : defaultExtract(chunks);
            String summary = clip(out == null ? null : out.summary(), properties.maxSummaryChars());
            List<String> keywords = out == null || out.keywords() == null ? List.of()
                    : out.keywords().stream()
                    .filter(Objects::nonNull)
                    .map(String::strip)
                    .filter(s -> !s.isEmpty())
                    .distinct()
                    .limit(properties.maxKeywords())
                    .toList();
            return doc.withEnrichment(summary, keywords, STATUS_COMPLETED, null);
        } catch (RuntimeException error) {
            String msg = error.getClass().getSimpleName()
                    + (error.getMessage() == null || error.getMessage().isBlank() ? "" : ": " + clip(error.getMessage(), 200));
            return doc.withEnrichment(doc.docSummary(), doc.docKeywords(), STATUS_PENDING_BACKFILL, msg);
        }
    }

    public DocumentItem applyManual(DocumentItem doc, String summary, List<String> keywords) {
        String cleanedSummary = summary == null ? doc.docSummary() : clip(summary.strip(), properties.maxSummaryChars());
        List<String> cleanedKeywords = keywords == null ? doc.docKeywords()
                : keywords.stream()
                .filter(Objects::nonNull)
                .map(String::strip)
                .filter(s -> !s.isEmpty())
                .distinct()
                .limit(properties.maxKeywords())
                .toList();
        return doc.withEnrichment(cleanedSummary, cleanedKeywords, STATUS_MANUAL, null);
    }

    private EnrichmentOutput defaultExtract(List<ChunkItem> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return new EnrichmentOutput("", List.of());
        }
        String joined = chunks.stream()
                .map(ChunkItem::content)
                .filter(Objects::nonNull)
                .limit(5)
                .collect(Collectors.joining(" "));
        String summary = clip(joined.replaceAll("\\s+", " ").strip(), properties.maxSummaryChars());
        var freq = new LinkedHashMap<String, Integer>();
        for (var chunk : chunks.stream().limit(20).toList()) {
            for (String token : TextUtils.tokenize(chunk.content())) {
                if (token.length() >= 2) freq.merge(token, 1, Integer::sum);
            }
        }
        List<String> keywords = freq.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(properties.maxKeywords())
                .map(Map.Entry::getKey)
                .toList();
        return new EnrichmentOutput(summary, keywords);
    }

    private static String clip(String text, int max) {
        if (text == null) return "";
        return text.length() <= max ? text : text.substring(0, max);
    }
}
