package com.ragworkbench.shared;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.DocumentStatus;
import com.ragworkbench.contract.GlossaryTerm;
import com.ragworkbench.contract.RetrieveRequest;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.Comparator;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public final class QueryCacheKey {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern SPACE = Pattern.compile("[\\p{Zs}\\t\\n\\u000B\\f\\r\\u2028\\u2029\\uFEFF]+");

    private QueryCacheKey() {}

    public record RetrievalOptions(Boolean vectorOnly, Boolean fixedWeights, Boolean fastMode, Integer slaMs,
                                   Boolean ambiguous, List<String> noHydeTerms, String domain, Boolean allowLlm) {}

    public static String build(RetrieveRequest input, List<DocumentItem> documents, List<String> corpusIds,
                               List<GlossaryTerm> glossary, RetrievalOptions options) {
        return build(input, documents, corpusIds, glossary, options, false);
    }

    public static String build(RetrieveRequest input, List<DocumentItem> documents, List<String> corpusIds,
                               List<GlossaryTerm> glossary, RetrievalOptions options, boolean includeAccess) {
        List<String> requested = input.docIds() == null ? null : input.docIds().stream().distinct().sorted().toList();
        Set<String> restricted = corpusIds == null ? null : Set.copyOf(corpusIds);
        Set<String> explicit = requested == null ? null : Set.copyOf(requested);
        var corpusVersion = documents.stream()
                .filter(doc -> doc.status() == DocumentStatus.INDEXED
                        || doc.status() == DocumentStatus.ARCHIVED && explicit != null && selected(doc.id(), explicit, restricted))
                .sorted(Comparator.comparing(DocumentItem::id))
                .toList();

        Map<String, Object> value = new LinkedHashMap<>();
        put(value, "accessRole", input.accessRole());
        put(value, "department", input.department());
        put(value, "headingPath", input.headingPath());
        put(value, "docIds", requested);
        value.put("selectedIds", corpusVersion.stream().map(DocumentItem::id)
                .filter(id -> selected(id, explicit, restricted)).toList());
        value.put("corpusVersion", corpusVersion.stream()
                .map(d -> List.of(d.id(), d.version(), d.updatedAt(), d.status().value())).toList());
        if (includeAccess) {
            value.put("corpusAccess", corpusVersion.stream().map(d -> Arrays.asList(d.department(), d.accessRoles())).toList());
        }
        value.put("topK", input.topK() == null ? 5 : input.topK());
        value.put("enableGlossary", enabled(input.enableGlossary()));
        value.put("enableHyde", enabled(input.enableHyde()));
        value.put("enableRerank", enabled(input.enableRerank()));
        value.put("enableParentExpand", enabled(input.enableParentExpand()));
        value.put("normalizedQuery", SPACE.matcher(Normalizer.normalize(input.query(), Normalizer.Form.NFC))
                .replaceAll(" ").replaceAll("^ | $", ""));
        if (enabled(input.enableGlossary())) put(value, "glossary", glossary);

        Map<String, Object> retrieval = new LinkedHashMap<>();
        if (options != null) {
            put(retrieval, "vectorOnly", options.vectorOnly());
            put(retrieval, "fixedWeights", options.fixedWeights());
            put(retrieval, "fastMode", options.fastMode());
            put(retrieval, "slaMs", options.slaMs());
            put(retrieval, "ambiguous", options.ambiguous());
            put(retrieval, "noHydeTerms", options.noHydeTerms());
            put(retrieval, "domain", options.domain());
            if (!enabled(options.allowLlm())) retrieval.put("allowLlm", false);
        }
        value.put("retrievalOptions", retrieval);
        try {
            byte[] json = JSON.writeValueAsString(value).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Cannot encode query cache key", e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean enabled(Boolean setting) {
        return !Boolean.FALSE.equals(setting);
    }

    private static boolean selected(String id, Set<String> explicit, Set<String> restricted) {
        return (explicit == null || explicit.contains(id)) && (restricted == null || restricted.contains(id));
    }

    private static void put(Map<String, Object> fields, String key, Object value) {
        if (value != null) fields.put(key, value);
    }
}
