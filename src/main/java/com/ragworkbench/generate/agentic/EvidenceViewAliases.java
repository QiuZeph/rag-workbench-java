package com.ragworkbench.generate.agentic;

import com.ragworkbench.generate.agentic.AgenticModels.EvidenceEntry;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * View-local short identifier map (E1, E2, ...) for a single model stage view (Draft or SCA).
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Short IDs are strictly scoped to the entries present in this specific view.</li>
 *   <li>Valid full canonical IDs are accepted ONLY when present in this view (backward compatibility),
 *       forbidding cross-view references even if an ID exists elsewhere in the global evidence pool.</li>
 *   <li>Invalid, malformed, out-of-view, unauthorized, and mixed short+full references are rejected cleanly.</li>
 * </ul>
 */
public final class EvidenceViewAliases {
    private static final Pattern SHORT_ID_PATTERN = Pattern.compile("^[Ee]([1-9][0-9]*)$");

    public enum ReferenceStyle {
        NONE,
        SHORT_ID,
        FULL_ID,
        MIXED
    }

    public record Resolution(
            boolean valid,
            List<String> realIds,
            ReferenceStyle style,
            String errorCode,
            List<String> rejectedTokens
    ) {
        public Resolution {
            realIds = realIds == null ? List.of() : List.copyOf(realIds);
            rejectedTokens = rejectedTokens == null ? List.of() : List.copyOf(rejectedTokens);
        }

        public static Resolution ok(List<String> realIds, ReferenceStyle style) {
            return new Resolution(true, realIds, style, null, List.of());
        }

        public static Resolution fail(ReferenceStyle style, String errorCode, List<String> rejectedTokens) {
            return new Resolution(false, List.of(), style, errorCode, rejectedTokens);
        }
    }

    private final Map<String, String> shortToReal;
    private final Map<String, String> realToShort;
    private final Set<String> viewRealIds;

    private EvidenceViewAliases(Map<String, String> shortToReal, Map<String, String> realToShort) {
        this.shortToReal = Collections.unmodifiableMap(shortToReal);
        this.realToShort = Collections.unmodifiableMap(realToShort);
        this.viewRealIds = Collections.unmodifiableSet(realToShort.keySet());
    }

    public static EvidenceViewAliases of(List<EvidenceEntry> viewEntries) {
        if (viewEntries == null || viewEntries.isEmpty()) {
            return new EvidenceViewAliases(Map.of(), Map.of());
        }
        var s2r = new LinkedHashMap<String, String>(viewEntries.size());
        var r2s = new LinkedHashMap<String, String>(viewEntries.size());
        int idx = 1;
        for (EvidenceEntry entry : viewEntries) {
            if (entry == null || entry.evidenceId() == null || entry.evidenceId().isBlank()) continue;
            if (r2s.containsKey(entry.evidenceId())) continue;
            String shortId = "E" + (idx++);
            s2r.put(shortId, entry.evidenceId());
            r2s.put(entry.evidenceId(), shortId);
        }
        return new EvidenceViewAliases(s2r, r2s);
    }

    public int size() {
        return shortToReal.size();
    }

    public boolean isEmpty() {
        return shortToReal.isEmpty();
    }

    public String shortIdOf(String realId) {
        if (realId == null) return null;
        return realToShort.get(realId);
    }

    public String realIdOfShort(String shortId) {
        if (shortId == null) return null;
        Matcher m = SHORT_ID_PATTERN.matcher(shortId.strip());
        if (!m.matches()) return null;
        return shortToReal.get("E" + m.group(1));
    }

    public boolean containsRealId(String realId) {
        return realId != null && viewRealIds.contains(realId);
    }

    public Map<String, String> shortToReal() {
        return shortToReal;
    }

    public Map<String, String> realToShort() {
        return realToShort;
    }

    public Set<String> viewRealIds() {
        return viewRealIds;
    }

    /** Maps real evidenceIds to their view-local short IDs, dropping any ID not visible in this view. */
    public List<String> mapToShortIds(Collection<String> realIds) {
        if (realIds == null || realIds.isEmpty() || realToShort.isEmpty()) return List.of();
        var mapped = new LinkedHashSet<String>();
        for (String realId : realIds) {
            String shortId = realToShort.get(realId);
            if (shortId != null) mapped.add(shortId);
        }
        return List.copyOf(mapped);
    }

    /**
     * Resolves raw evidence reference tokens strictly within this view and the currently authorized pool.
     *
     * <p>Rejects:
     * <ul>
     *   <li>empty or blank tokens</li>
     *   <li>out-of-range or malformed short IDs (e.g. E0, E99, [E1], E1,E2)</li>
     *   <li>cross-view full IDs (present in global pool or another view, but absent from this view)</li>
     *   <li>unauthorized/forged IDs</li>
     *   <li>mixed short + full references within the same list</li>
     * </ul>
     */
    public Resolution resolve(List<String> rawIds, Set<String> authorizedPoolIds) {
        if (rawIds == null || rawIds.isEmpty()) {
            return Resolution.fail(ReferenceStyle.NONE, "empty_evidence_ids", List.of());
        }
        var resolved = new LinkedHashSet<String>();
        var rejected = new ArrayList<String>();
        boolean sawShort = false;
        boolean sawFull = false;
        String firstError = null;

        for (String raw : rawIds) {
            String token = raw == null ? "" : raw.strip();
            if (token.isEmpty()) {
                rejected.add("");
                if (firstError == null) firstError = "blank_evidence_id";
                continue;
            }
            Matcher m = SHORT_ID_PATTERN.matcher(token);
            if (m.matches()) {
                String canonicalShort = "E" + m.group(1);
                String realId = shortToReal.get(canonicalShort);
                if (realId == null) {
                    rejected.add(token);
                    if (firstError == null) firstError = "out_of_view_short_id";
                } else if (authorizedPoolIds != null && !authorizedPoolIds.contains(realId)) {
                    rejected.add(token);
                    if (firstError == null) firstError = "unauthorized_evidence_id";
                } else {
                    sawShort = true;
                    resolved.add(realId);
                }
            } else if (viewRealIds.contains(token)) {
                if (authorizedPoolIds != null && !authorizedPoolIds.contains(token)) {
                    rejected.add(token);
                    if (firstError == null) firstError = "unauthorized_evidence_id";
                } else {
                    sawFull = true;
                    resolved.add(token);
                }
            } else if (authorizedPoolIds != null && authorizedPoolIds.contains(token)) {
                rejected.add(token);
                if (firstError == null) firstError = "cross_view_evidence_id";
            } else {
                rejected.add(token);
                if (firstError == null) firstError = "invalid_or_unauthorized_evidence_id";
            }
        }

        if (sawShort && sawFull) {
            return Resolution.fail(ReferenceStyle.MIXED, "mixed_evidence_id_styles", rejected);
        }
        ReferenceStyle style = sawShort ? ReferenceStyle.SHORT_ID
                : (sawFull ? ReferenceStyle.FULL_ID : ReferenceStyle.NONE);
        if (!rejected.isEmpty()) {
            return Resolution.fail(style, firstError, rejected);
        }
        if (resolved.isEmpty()) {
            return Resolution.fail(ReferenceStyle.NONE, "empty_evidence_ids", List.of());
        }
        return Resolution.ok(List.copyOf(resolved), style);
    }
}
