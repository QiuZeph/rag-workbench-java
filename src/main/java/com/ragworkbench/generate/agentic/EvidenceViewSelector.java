package com.ragworkbench.generate.agentic;

import com.ragworkbench.config.AgenticProperties;
import com.ragworkbench.contract.ChunkKind;
import com.ragworkbench.generate.agentic.AgenticModels.*;
import com.ragworkbench.provider.RerankClient;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Decouples full Evidence Pool storage from task-specific model input views (Draft / SCA / Rewrite / Answer),
 * inspired by official RAGFlow v0.27.3 (_MAX_SNIPPET_POOL, _select_sca_view, slot_evidence, cite_chunks).
 */
public final class EvidenceViewSelector {
    private EvidenceViewSelector() {}

    public record ScaView(List<EvidenceEntry> entries, String viewId) {
        public ScaView {
            entries = entries == null ? List.of() : List.copyOf(entries);
        }
    }

    /**
     * Admit a verified authorized entry into the global Evidence Pool under {@code maxEvidencePoolSize}.
     * Never evicts entries already cited by validated claims, linked to CONFLICT slots, or critical tables
     * unless all pool entries are strictly lower-scoring unreferenced raw passages.
     *
     * @return true if the candidate was admitted (newly added) into the pool
     */
    public static boolean admitIntoPool(AgenticState state, EvidenceEntry candidate, AgenticProperties props) {
        var pool = state.evidencePool();
        if (pool.containsKey(candidate.evidenceId())) {
            return false;
        }
        int cap = props.maxEvidencePoolSize();
        if (pool.size() < cap) {
            pool.put(candidate.evidenceId(), candidate);
            return true;
        }

        // Pool at global ceiling: only replace a strictly lower-priority, uncited, non-table, non-conflict entry.
        var protectedIds = protectedPoolIds(state);
        EvidenceEntry victim = null;
        double victimScore = Double.MAX_VALUE;
        for (var entry : pool.values()) {
            if (protectedIds.contains(entry.evidenceId())) continue;
            if (entry.hit().kind() == ChunkKind.TABLE) continue;
            double s = entryRelevance(entry) + Math.min(entry.slotIds().size() * 0.10, 0.30);
            if (s < victimScore) {
                victimScore = s;
                victim = entry;
            }
        }
        double candidateScore = entryRelevance(candidate) + (candidate.hit().kind() == ChunkKind.TABLE ? 0.25 : 0.0);
        if (victim == null || candidateScore <= victimScore) {
            return false;
        }
        pool.remove(victim.evidenceId());
        var removedSet = Set.of(victim.evidenceId());
        for (var slot : state.slots()) {
            slot.removeEvidenceIds(removedSet);
        }
        pool.put(candidate.evidenceId(), candidate);
        return true;
    }

    /**
     * Select evidence for Draft generation:
     * Priority: (1) missing/unknown/failed slot candidates -> (2) already-cited / conflict evidence ->
     * (3) table chunks (up to answerTableCap) -> (4) top remaining by relevance + freshness, capped at draftViewCap.
     */
    public static List<EvidenceEntry> selectDraftView(AgenticState state, AgenticProperties props) {
        var pool = state.evidencePool();
        if (pool.isEmpty()) return List.of();
        int cap = Math.max(2, props.draftViewCap());

        var missingSlotIds = state.slots().stream()
                .filter(s -> s.status() != SlotStatus.SUPPORTED)
                .map(Slot::slotId).collect(Collectors.toSet());
        var citedIds = citedEvidenceIds(state);
        var focusText = buildFocusText(state, true);

        var ranked = rankPool(pool.values(), focusText, state.round());
        var result = new LinkedHashMap<String, EvidenceEntry>();

        // 1. Evidence linked to active missing/conflict slots
        for (var e : ranked) {
            if (result.size() >= cap) break;
            if (e.slotIds().stream().anyMatch(missingSlotIds::contains)) {
                result.putIfAbsent(e.evidenceId(), e);
            }
        }
        // 2. Previously cited evidence (preserve continuity across rounds)
        for (String eid : citedIds) {
            if (result.size() >= cap) break;
            var e = pool.get(eid);
            if (e != null) result.putIfAbsent(eid, e);
        }
        // 3. Critical table chunks (guaranteed quota up to answerTableCap)
        int tablesAdded = (int) result.values().stream().filter(e -> e.hit().kind() == ChunkKind.TABLE).count();
        for (var e : ranked) {
            if (result.size() >= cap || tablesAdded >= props.answerTableCap()) break;
            if (e.hit().kind() == ChunkKind.TABLE && result.putIfAbsent(e.evidenceId(), e) == null) {
                tablesAdded++;
            }
        }
        // 4. Fill remaining capacity by ranked score
        for (var e : ranked) {
            if (result.size() >= cap) break;
            result.putIfAbsent(e.evidenceId(), e);
        }
        return List.copyOf(result.values());
    }

    /**
     * Select evidence for Sufficient Context Agent (SCA), mirroring RAGFlow _select_sca_view:
     * - Scores by retrieval relevance (0.45) + focus term coverage (0.45) + freshness bonus (up to 0.20).
     * - Guarantees visibility of every evidence entry cited by claims or active slot_evidence.
     * - Computes a stable viewId (sorted evidenceIds + slot status digest) for unproductive-round detection.
     */
    public static ScaView selectScaView(AgenticState state, AgenticProperties props) {
        var pool = state.evidencePool();
        if (pool.isEmpty()) {
            return new ScaView(List.of(), stableViewId(List.of(), state.slots()));
        }
        int cap = Math.max(2, props.scaViewCap());
        String focusText = buildFocusText(state, true);
        var ranked = rankPool(pool.values(), focusText, state.round());

        var selected = new LinkedHashMap<String, EvidenceEntry>();
        // 1. Guaranteed: every evidence referenced by validated claims
        for (var claim : state.claims()) {
            for (String eid : claim.evidenceIds()) {
                var e = pool.get(eid);
                if (e != null) selected.putIfAbsent(eid, e);
            }
        }
        // 2. Guaranteed: active slot_evidence (up to cap, keeping all claim evidence even if cap is small)
        for (var slot : state.slots()) {
            for (String eid : slot.evidenceIds()) {
                if (selected.size() >= cap) break;
                var e = pool.get(eid);
                if (e != null) selected.putIfAbsent(eid, e);
            }
        }
        // 3. Guaranteed table chunks
        int tablesAdded = (int) selected.values().stream().filter(e -> e.hit().kind() == ChunkKind.TABLE).count();
        for (var e : ranked) {
            if (selected.size() >= cap || tablesAdded >= props.answerTableCap()) break;
            if (e.hit().kind() == ChunkKind.TABLE && selected.putIfAbsent(e.evidenceId(), e) == null) {
                tablesAdded++;
            }
        }
        // 4. Fill remaining SCA view cap by ranked score
        for (var e : ranked) {
            if (selected.size() >= cap) break;
            selected.putIfAbsent(e.evidenceId(), e);
        }

        var list = List.copyOf(selected.values());
        return new ScaView(list, stableViewId(list, state.slots()));
    }

    /**
     * Select prioritized sources for Final Answer synthesis, mirroring RAGFlow cite_chunks:
     * (1) surviving claim-cited evidence (including conflict slots) ->
     * (2) relevant authorized table chunks supporting active slots (up to answerTableCap) ->
     * capped at answerCiteCap while never dropping an explicitly cited claim source if under cap.
     */
    public static List<EvidenceEntry> selectAnswerSources(AgenticState state, List<DraftClaim> survivingClaims,
                                                          AgenticProperties props) {
        if (survivingClaims == null || survivingClaims.isEmpty()) {
            return List.of();
        }
        var pool = state.evidencePool();
        int cap = Math.max(2, props.answerCiteCap());
        var selected = new LinkedHashMap<String, EvidenceEntry>();

        // 1. Primary: all surviving claim-cited evidence in deterministic claim order
        for (var claim : survivingClaims) {
            for (String eid : claim.evidenceIds()) {
                var e = pool.get(eid);
                if (e != null) selected.putIfAbsent(eid, e);
            }
        }
        if (selected.isEmpty()) {
            return List.of();
        }
        // 2. Secondary: complementary distinct-document evidence directly linked to grounded (SUPPORTED/CONFLICT) slots
        // so original source documents remain visible alongside any summary/applicability snippet.
        var groundedSlotIds = state.slots().stream()
                .filter(s -> s.status() == SlotStatus.SUPPORTED || s.status() == SlotStatus.CONFLICT)
                .map(Slot::slotId).collect(Collectors.toSet());
        if (selected.size() < cap && !groundedSlotIds.isEmpty()) {
            var presentDocIds = selected.values().stream()
                    .map(e -> e.hit().docId())
                    .collect(Collectors.toCollection(HashSet::new));
            var slotMap = state.slots().stream().collect(Collectors.toMap(Slot::slotId, s -> s));
            int complementaryAdded = 0;
            int complementaryCap = Math.min(3, cap - selected.size());
            var ranked = rankPool(pool.values(), state.resolvedQuestion(), state.round());
            for (var e : ranked) {
                if (selected.size() >= cap || complementaryAdded >= complementaryCap) break;
                if (selected.containsKey(e.evidenceId()) || presentDocIds.contains(e.hit().docId())) continue;
                var matchingGroundedSlots = e.slotIds().stream().filter(groundedSlotIds::contains).toList();
                if (matchingGroundedSlots.isEmpty()) continue;
                double maxSlotCov = matchingGroundedSlots.stream()
                        .map(slotMap::get)
                        .filter(Objects::nonNull)
                        .mapToDouble(s -> RerankClient.termCoverage(s.factQuestion(), e.content()))
                        .max().orElse(0.0);
                if (maxSlotCov >= 0.25 || entryRelevance(e) >= 0.50) {
                    if (selected.putIfAbsent(e.evidenceId(), e) == null) {
                        presentDocIds.add(e.hit().docId());
                        complementaryAdded++;
                    }
                }
            }
        }
        // 3. Tertiary: authorized table chunks directly attached to SUPPORTED/CONFLICT slots only (never MISSING/FAILED)
        int tables = (int) selected.values().stream().filter(e -> e.hit().kind() == ChunkKind.TABLE).count();
        if (tables < props.answerTableCap() && selected.size() < cap) {
            var ranked = rankPool(pool.values(), state.resolvedQuestion(), state.round());
            for (var e : ranked) {
                if (selected.size() >= cap || tables >= props.answerTableCap()) break;
                if (e.hit().kind() == ChunkKind.TABLE && e.slotIds().stream().anyMatch(groundedSlotIds::contains)) {
                    if (selected.putIfAbsent(e.evidenceId(), e) == null) tables++;
                }
            }
        }
        // Preserve all explicitly cited sources if they exceed cap only by trimming non-cited extras first.
        if (selected.size() > cap) {
            var cited = survivingClaims.stream().flatMap(c -> c.evidenceIds().stream()).collect(Collectors.toSet());
            var trimmed = new ArrayList<EvidenceEntry>(cap);
            for (var e : selected.values()) {
                if (cited.contains(e.evidenceId())) trimmed.add(e);
            }
            for (var e : selected.values()) {
                if (trimmed.size() >= cap) break;
                if (!cited.contains(e.evidenceId())) trimmed.add(e);
            }
            return List.copyOf(trimmed);
        }
        return List.copyOf(selected.values());
    }

    public static List<String> focusQueriesForEntry(AgenticState state, EvidenceEntry entry) {
        var queries = new ArrayList<String>();
        queries.add(state.resolvedQuestion());
        if (!Objects.equals(state.originalQuestion(), state.resolvedQuestion())) {
            queries.add(state.originalQuestion());
        }
        var slotMap = state.slots().stream().collect(Collectors.toMap(Slot::slotId, s -> s));
        for (String sid : entry.slotIds()) {
            var slot = slotMap.get(sid);
            if (slot != null) {
                queries.add(slot.factQuestion());
                queries.addAll(slot.queryHints());
            }
        }
        // If entry is not yet linked to specific slots, include missing slot questions so compressor keeps relevant facts.
        if (entry.slotIds().isEmpty()) {
            for (var slot : state.slots()) {
                if (slot.status() != SlotStatus.SUPPORTED) {
                    queries.add(slot.factQuestion());
                }
            }
        }
        queries.addAll(entry.sourceQueries());
        return queries;
    }

    private static List<EvidenceEntry> rankPool(Collection<EvidenceEntry> entries, String focusText, int currentRound) {
        var list = new ArrayList<>(entries);
        list.sort((a, b) -> Double.compare(
                compositeScore(b, focusText, currentRound),
                compositeScore(a, focusText, currentRound)));
        return list;
    }

    private static double compositeScore(EvidenceEntry entry, String focusText, int currentRound) {
        double rel = entryRelevance(entry);
        double cov = RerankClient.termCoverage(focusText, entry.content());
        double fresh = currentRound > 0
                ? Math.min(0.20, Math.max(0.0, (double) entry.admittedRound() / Math.max(1, currentRound) * 0.20))
                : 0.0;
        double claimBoost = entry.claimIds().isEmpty() ? 0.0 : 0.15;
        double tableBoost = entry.hit().kind() == ChunkKind.TABLE ? 0.08 : 0.0;
        return rel * 0.45 + Math.min(1.0, cov) * 0.45 + fresh + claimBoost + tableBoost;
    }

    private static double entryRelevance(EvidenceEntry entry) {
        if (entry == null || entry.hit() == null || entry.hit().scores() == null) return 0.0;
        return Math.max(0.0, Math.min(1.0, entry.hit().scores().finalScore()));
    }

    private static Set<String> protectedPoolIds(AgenticState state) {
        var ids = new HashSet<String>(citedEvidenceIds(state));
        for (var slot : state.slots()) {
            if (slot.status() == SlotStatus.CONFLICT || slot.status() == SlotStatus.SUPPORTED) {
                ids.addAll(slot.evidenceIds());
            }
        }
        return ids;
    }

    private static Set<String> citedEvidenceIds(AgenticState state) {
        var ids = new LinkedHashSet<String>();
        for (var claim : state.claims()) {
            ids.addAll(claim.evidenceIds());
        }
        return ids;
    }

    private static String buildFocusText(AgenticState state, boolean prioritizeMissing) {
        var parts = new ArrayList<String>();
        parts.add(state.resolvedQuestion());
        for (var slot : state.slots()) {
            if (!prioritizeMissing || slot.status() != SlotStatus.SUPPORTED) {
                parts.add(slot.factQuestion());
            }
        }
        return String.join(" ", parts);
    }

    private static String stableViewId(List<EvidenceEntry> view, List<Slot> slots) {
        var ids = view.stream().map(EvidenceEntry::evidenceId).sorted().collect(Collectors.joining("|"));
        var slotSig = slots.stream()
                .sorted(Comparator.comparing(Slot::slotId))
                .map(s -> s.slotId() + "=" + s.status().name() + ":" + s.evidenceIds().size())
                .collect(Collectors.joining(","));
        String seed = ids + "##" + slotSig;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(seed.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 12);
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(seed.hashCode());
        }
    }
}
