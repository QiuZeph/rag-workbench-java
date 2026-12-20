package com.ragworkbench.generate.agentic;

import com.ragworkbench.generate.agentic.AgenticModels.*;
import com.ragworkbench.shared.TextUtils;
import java.text.Normalizer;
import java.util.*;
import java.util.stream.Collectors;

/** One eligibility decision for follow-up research, rewrite prompts, progress detection, and model output. */
final class FollowUpPolicy {
    private static final int DEFAULT_MAX_NO_PROGRESS_ROUNDS = 2;

    private FollowUpPolicy() {}

    static Map<String, SlotGap> targets(AgenticState state) {
        return targets(state, DEFAULT_MAX_NO_PROGRESS_ROUNDS);
    }

    static Map<String, SlotGap> targets(AgenticState state, int maxNoProgressRounds) {
        Map<String, Slot> slots = state.slots().stream().collect(Collectors.toMap(Slot::slotId, s -> s));
        var result = new LinkedHashMap<String, SlotGap>();
        for (SlotGap gap : state.gaps()) {
            Slot slot = slots.get(gap.slotId());
            if (slot == null || slot.status() == SlotStatus.SUPPORTED) continue;
            if (maxNoProgressRounds > 0 && state.slotNoProgressRounds(slot.slotId()) >= maxNoProgressRounds) {
                continue;
            }
            boolean eligible = switch (gap.kind()) {
                case NEED_CLARIFICATION -> false;
                case MISSING, FAILED -> true;
                case CONFLICT -> {
                    String hint = normalizeQuery(gap.rewriteHint());
                    yield !hint.equals(normalizeQuery(slot.factQuestion())) && isNewQuery(hint, state.executedQueries());
                }
            };
            if (eligible) result.put(slot.slotId(), gap);
        }
        return result;
    }

    static String normalizeQuery(String query) {
        if (query == null) return "";
        return Normalizer.normalize(query, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").strip();
    }

    static boolean isNewQuery(String normalized, Set<String> executed) {
        if (normalized.isEmpty() || executed.contains(normalized)) return false;
        var candidate = new HashSet<>(TextUtils.tokenize(normalized));
        if (candidate.isEmpty()) return false;
        for (String prior : executed) {
            var tokens = new HashSet<>(TextUtils.tokenize(prior));
            long common = candidate.stream().filter(tokens::contains).count();
            if ((double) common / (candidate.size() + tokens.size() - common) >= 0.85) return false;
        }
        return true;
    }

    /**
     * Captures substantive per-round slot state (verified facts, conflicts, clarifications, recoveries)
     * so anti-loop governance eliminates stagnant follow-ups without suppressing genuine new facts,
     * newly discovered/updated conflicts, or clarification transitions.
     */
    record ProgressSnapshot(
            Set<String> supportedSlotIds,
            Set<String> conflictSlotIds,
            Set<String> clarificationSlotIds,
            Set<String> failedSlotIds,
            Map<String, Set<String>> slotVerifiedFactKeys,
            Map<String, Set<String>> slotClarificationKeys,
            Map<String, String> slotConflictHints
    ) {
        static ProgressSnapshot capture(AgenticState state) {
            var supported = new LinkedHashSet<String>();
            var conflict = new LinkedHashSet<String>();
            var failed = new LinkedHashSet<String>();
            for (Slot slot : state.slots()) {
                if (slot.status() == SlotStatus.SUPPORTED) supported.add(slot.slotId());
                else if (slot.status() == SlotStatus.CONFLICT) conflict.add(slot.slotId());
                else if (slot.status() == SlotStatus.FAILED) failed.add(slot.slotId());
            }

            var facts = new LinkedHashMap<String, Set<String>>();
            for (VerifiedClaim vc : state.verifiedClaims()) {
                var sortedIds = vc.validEvidenceIds().stream().sorted().collect(Collectors.joining(","));
                String factKey = sortedIds + "|" + normalizeQuery(vc.conclusion());
                facts.computeIfAbsent(vc.slotId(), k -> new LinkedHashSet<>()).add(factKey);
            }

            var clarificationSlots = new LinkedHashSet<String>();
            var clarificationKeys = new LinkedHashMap<String, Set<String>>();
            var conflictHints = new LinkedHashMap<String, String>();
            for (SlotGap gap : state.gaps()) {
                if (gap.kind() == GapKind.NEED_CLARIFICATION) {
                    clarificationSlots.add(gap.slotId());
                    var keys = clarificationKeys.computeIfAbsent(gap.slotId(), k -> new LinkedHashSet<>());
                    if (gap.clarificationQuestion() != null && !gap.clarificationQuestion().isBlank()) {
                        keys.add("q:" + normalizeQuery(gap.clarificationQuestion()));
                    }
                    if (gap.missingParams() != null) {
                        for (String p : gap.missingParams()) {
                            String np = normalizeQuery(p);
                            if (!np.isEmpty()) keys.add("p:" + np);
                        }
                    }
                } else if (gap.kind() == GapKind.CONFLICT) {
                    String nh = normalizeQuery(gap.rewriteHint());
                    if (!nh.isEmpty()) conflictHints.put(gap.slotId(), nh);
                }
            }

            return new ProgressSnapshot(
                    Set.copyOf(supported),
                    Set.copyOf(conflict),
                    Set.copyOf(clarificationSlots),
                    Set.copyOf(failed),
                    immutableCopy(facts),
                    immutableCopy(clarificationKeys),
                    Map.copyOf(conflictHints));
        }

        boolean hasAnyProgressFrom(ProgressSnapshot prev) {
            if (prev == null) return true;
            if (!prev.supportedSlotIds.containsAll(supportedSlotIds)) return true;
            if (!conflictSlotIds.equals(prev.conflictSlotIds)) return true;
            if (!clarificationSlotIds.equals(prev.clarificationSlotIds)) return true;
            if (prev.failedSlotIds.stream().anyMatch(id -> !failedSlotIds.contains(id))) return true;
            for (var entry : slotVerifiedFactKeys.entrySet()) {
                var prior = prev.slotVerifiedFactKeys.getOrDefault(entry.getKey(), Set.of());
                if (!prior.containsAll(entry.getValue())) return true;
            }
            for (var entry : slotClarificationKeys.entrySet()) {
                var prior = prev.slotClarificationKeys.getOrDefault(entry.getKey(), Set.of());
                if (!prior.containsAll(entry.getValue())) return true;
            }
            for (var entry : slotConflictHints.entrySet()) {
                String priorHint = prev.slotConflictHints.get(entry.getKey());
                if (!entry.getValue().equals(priorHint)) return true;
            }
            return false;
        }

        boolean slotProgressedFrom(String slotId, ProgressSnapshot prev) {
            if (prev == null || slotId == null) return true;
            if (supportedSlotIds.contains(slotId) && !prev.supportedSlotIds.contains(slotId)) return true;
            if (conflictSlotIds.contains(slotId) != prev.conflictSlotIds.contains(slotId)) return true;
            if (clarificationSlotIds.contains(slotId) != prev.clarificationSlotIds.contains(slotId)) return true;
            if (prev.failedSlotIds.contains(slotId) && !failedSlotIds.contains(slotId)) return true;
            var curFacts = slotVerifiedFactKeys.getOrDefault(slotId, Set.of());
            var prevFacts = prev.slotVerifiedFactKeys.getOrDefault(slotId, Set.of());
            if (!prevFacts.containsAll(curFacts)) return true;
            var curClar = slotClarificationKeys.getOrDefault(slotId, Set.of());
            var prevClar = prev.slotClarificationKeys.getOrDefault(slotId, Set.of());
            if (!prevClar.containsAll(curClar)) return true;
            String curHint = slotConflictHints.get(slotId);
            String prevHint = prev.slotConflictHints.get(slotId);
            return curHint != null && !curHint.equals(prevHint);
        }

        private static Map<String, Set<String>> immutableCopy(Map<String, Set<String>> source) {
            var out = new LinkedHashMap<String, Set<String>>(source.size());
            source.forEach((k, v) -> out.put(k, Set.copyOf(v)));
            return Map.copyOf(out);
        }
    }
}
