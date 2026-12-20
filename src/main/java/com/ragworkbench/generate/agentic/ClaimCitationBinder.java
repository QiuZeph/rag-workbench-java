package com.ragworkbench.generate.agentic;

import com.ragworkbench.generate.CitationParser.CitedSentence;
import com.ragworkbench.generate.agentic.AgenticModels.DraftClaim;
import com.ragworkbench.generate.agentic.AgenticModels.Slot;
import com.ragworkbench.generate.agentic.AgenticModels.SlotStatus;

import java.text.Normalizer;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Binds local claim tags ([C1], [C2], ...) in the Final Answer stage to real 1-based numeric
 * citation indices strictly derived from authorized, final-selected evidenceId -> index mappings.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>No indiscriminate evidence appending, unauthorized/out-of-range citation, or 4-citation truncation.</li>
 *   <li>Clean deduplication when multiple claim tags share the same underlying evidence.</li>
 *   <li>Rejection of forged, out-of-bounds, malformed, and mixed claim+numeric tags.</li>
 *   <li>Backward compatibility with pure numeric [1] responses.</li>
 *   <li>In claim-tagged mode, prevents silent omission of required grounded slots (and omitted conflict sides)
 *       by deterministically supplementing verified claims with their real sources — never attaching unrelated
 *       citations onto existing sentences — or safely degrading when supplementation cannot cover the slot.</li>
 * </ul>
 */
public final class ClaimCitationBinder {
    private static final Pattern PARTS = Pattern.compile("(?:[^。．.!?！？\\n]|(?<=\\d)\\.(?=\\d))++[。．.!?！？\\n]*|[。．.!?！？\\n]+");
    private static final Pattern END = Pattern.compile("[。．.!?！？\\n]+\\z");
    private static final Pattern NUMERIC_MARK = Pattern.compile("\\[([0-9]+)\\]");
    private static final Pattern NUMERIC_SUFFIX = Pattern.compile("(?:\\s*\\[[0-9]+\\])+\\z", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern ANY_CLAIM_LIKE_TAG = Pattern.compile("\\[[Cc][^\\]]*\\]");
    private static final Pattern BRACKET_TOKEN = Pattern.compile("\\[([^\\]]+)\\]");
    private static final Pattern VALID_CLAIM_INNER = Pattern.compile("^[Cc]([0-9]+)$");
    private static final Pattern PURE_NUMERIC_INNER = Pattern.compile("^[0-9]+$");

    private ClaimCitationBinder() {}

    public enum Mode {
        CLAIM_TAGGED,
        NUMERIC_COMPAT,
        UNBOUND
    }

    public record BoundClaim(
            int tagNumber,
            String tag,
            String claimId,
            String slotId,
            String conclusion,
            List<Integer> sourceIndices,
            boolean requiredSlot,
            SlotStatus slotStatus
    ) {
        public BoundClaim {
            sourceIndices = sourceIndices == null ? List.of() : List.copyOf(sourceIndices);
        }

        public String bracketTag() {
            return "[" + tag + "]";
        }
    }

    public record ClaimTable(
            List<BoundClaim> claims,
            Map<Integer, BoundClaim> byNumber,
            Set<String> requiredGroundedSlotIds,
            Set<String> conflictGroundedSlotIds
    ) {
        public ClaimTable {
            claims = claims == null ? List.of() : List.copyOf(claims);
            byNumber = byNumber == null ? Map.of() : Map.copyOf(byNumber);
            requiredGroundedSlotIds = requiredGroundedSlotIds == null ? Set.of() : Set.copyOf(requiredGroundedSlotIds);
            conflictGroundedSlotIds = conflictGroundedSlotIds == null ? Set.of() : Set.copyOf(conflictGroundedSlotIds);
        }

        public boolean isEmpty() {
            return claims.isEmpty();
        }

        public int size() {
            return claims.size();
        }

        public BoundClaim get(int tagNumber) {
            return byNumber.get(tagNumber);
        }

        public List<BoundClaim> claimsForSlot(String slotId) {
            if (slotId == null || claims.isEmpty()) return List.of();
            return claims.stream().filter(c -> slotId.equals(c.slotId())).toList();
        }
    }

    public record BindResult(
            Mode mode,
            List<CitedSentence> sentences,
            int invalidCitation,
            boolean unsupported,
            Set<Integer> usedClaimNumbers,
            Set<String> coveredSlotIds,
            List<String> missingRequiredSlotIds,
            List<String> supplementedSlotIds,
            boolean missingRequiredSupport
    ) {
        public BindResult {
            sentences = sentences == null ? List.of() : List.copyOf(sentences);
            usedClaimNumbers = usedClaimNumbers == null ? Set.of() : Set.copyOf(usedClaimNumbers);
            coveredSlotIds = coveredSlotIds == null ? Set.of() : Set.copyOf(coveredSlotIds);
            missingRequiredSlotIds = missingRequiredSlotIds == null ? List.of() : List.copyOf(missingRequiredSlotIds);
            supplementedSlotIds = supplementedSlotIds == null ? List.of() : List.copyOf(supplementedSlotIds);
        }

        public boolean hasIssues() {
            return invalidCitation > 0 || unsupported || missingRequiredSupport;
        }
    }

    /**
     * Builds the local [C1], [C2], ... binding table from already-authorized surviving claims
     * and the final-selected evidenceId -> 1-based index mapping.
     */
    public static ClaimTable buildTable(List<Slot> slots, List<DraftClaim> survivingClaims,
                                        Map<String, Integer> idToIndex, int sourceCount) {
        if (survivingClaims == null || survivingClaims.isEmpty() || idToIndex == null || idToIndex.isEmpty() || sourceCount <= 0) {
            return new ClaimTable(List.of(), Map.of(), Set.of(), Set.of());
        }
        var slotOrder = slots == null ? List.<Slot>of() : slots;
        var slotMap = new LinkedHashMap<String, Slot>();
        for (var s : slotOrder) {
            if (s != null && s.slotId() != null) {
                slotMap.putIfAbsent(s.slotId(), s);
            }
        }

        // Order claims by slot order first so [C1], [C2], ... align cleanly with prompt presentation.
        var orderedClaims = new ArrayList<DraftClaim>(survivingClaims.size());
        var added = new HashSet<Integer>();
        for (var slot : slotOrder) {
            for (int i = 0; i < survivingClaims.size(); i++) {
                var c = survivingClaims.get(i);
                if (c != null && slot.slotId().equals(c.slotId()) && added.add(i)) {
                    orderedClaims.add(c);
                }
            }
        }
        for (int i = 0; i < survivingClaims.size(); i++) {
            var c = survivingClaims.get(i);
            if (c != null && added.add(i)) {
                orderedClaims.add(c);
            }
        }

        var boundClaims = new ArrayList<BoundClaim>(orderedClaims.size());
        var byNumber = new LinkedHashMap<Integer, BoundClaim>();
        var requiredGrounded = new LinkedHashSet<String>();
        var conflictGrounded = new LinkedHashSet<String>();
        int nextTag = 1;

        for (var claim : orderedClaims) {
            var indices = new LinkedHashSet<Integer>();
            for (String eid : claim.evidenceIds()) {
                Integer idx = idToIndex.get(eid);
                if (idx != null && idx >= 1 && idx <= sourceCount) {
                    indices.add(idx);
                }
            }
            if (indices.isEmpty()) {
                continue;
            }
            Slot slot = slotMap.get(claim.slotId());
            boolean required = slot != null && slot.required();
            SlotStatus status = slot != null ? slot.status() : SlotStatus.SUPPORTED;
            int tagNum = nextTag++;
            var bound = new BoundClaim(
                    tagNum,
                    "C" + tagNum,
                    claim.claimId(),
                    claim.slotId(),
                    claim.conclusion() == null ? "" : claim.conclusion().strip(),
                    List.copyOf(indices),
                    required,
                    status);
            boundClaims.add(bound);
            byNumber.put(tagNum, bound);
            if (required && (status == SlotStatus.SUPPORTED || status == SlotStatus.CONFLICT)) {
                requiredGrounded.add(claim.slotId());
            }
            if (status == SlotStatus.CONFLICT) {
                conflictGrounded.add(claim.slotId());
            }
        }
        return new ClaimTable(boundClaims, byNumber, requiredGrounded, conflictGrounded);
    }

    /**
     * Parses and binds citations in {@code rawAnswer} into {@link CitedSentence}s carrying real 1-based numeric indices.
     */
    public static BindResult bind(String rawAnswer, ClaimTable table, int sourceCount) {
        ClaimTable safeTable = table == null ? new ClaimTable(List.of(), Map.of(), Set.of(), Set.of()) : table;
        if (rawAnswer == null || rawAnswer.isBlank()) {
            var missing = List.copyOf(safeTable.requiredGroundedSlotIds());
            return new BindResult(Mode.UNBOUND, List.of(), 0, true, Set.of(), Set.of(),
                    missing, List.of(), !missing.isEmpty());
        }
        if (ANY_CLAIM_LIKE_TAG.matcher(rawAnswer).find()) {
            return bindClaimTagged(rawAnswer, safeTable);
        }
        return parseNumericCompat(rawAnswer, sourceCount);
    }

    /** Never publish a forged or numerically altered sentence as a verified fact. */
    static BindResult bindForEmission(String text, ClaimTable table, int sourceCount) {
        var result = bind(text, table, sourceCount);
        boolean fallback = result.invalidCitation() > 0 || result.missingRequiredSupport()
                || result.unsupported();
        if (!fallback && result.mode() == Mode.NUMERIC_COMPAT) {
            // Legacy markers have no claim identity. Require visible sources for every required slot
            // and every conflicting claim before accepting a numeric-only answer.
            var seenSources = new HashSet<Integer>();
            for (var claim : table.claims()) {
                for (int index : claim.sourceIndices()) {
                    if (!seenSources.add(index)) fallback = true; // ambiguous even when several facts share a row
                }
            }
            var matched = new HashSet<Integer>();
            for (var sentence : result.sentences()) {
                if (fallback) break;
                var candidates = table.claims().stream()
                        .filter(c -> sentence.indices().containsAll(c.sourceIndices())).toList();
                var available = new HashSet<Integer>();
                for (var claim : candidates) {
                    matched.add(claim.tagNumber());
                    available.addAll(claim.sourceIndices());
                }
                fallback = !available.containsAll(sentence.indices()) || !consistentNumbers(sentence.text(), candidates);
            }
            fallback |= table.claims().stream().anyMatch(c -> (c.requiredSlot() || c.slotStatus() == SlotStatus.CONFLICT)
                    && !matched.contains(c.tagNumber()));
        }
        if (!fallback) return result;

        // Render verified text directly. Do not reparse brackets in quoted source material as model tags.
        var sentences = new ArrayList<CitedSentence>();
        for (var claim : table.claims()) {
            String body = cleanSentence(NUMERIC_MARK.matcher(ANY_CLAIM_LIKE_TAG.matcher(claim.conclusion()).replaceAll("")).replaceAll(""));
            if (body.isBlank()) continue;
            if (claim.slotStatus() == SlotStatus.CONFLICT) body = "不同来源表述：" + body;
            sentences.add(new CitedSentence(body, claim.sourceIndices(), "。"));
        }
        return new BindResult(Mode.UNBOUND, deduplicateSentences(sentences), result.invalidCitation(),
                sentences.isEmpty(), Set.of(), Set.of(), result.missingRequiredSlotIds(), List.of(), false);
    }

    private static boolean consistentNumbers(String text, List<BoundClaim> claims) {
        String normalized = NumericEvidenceVerifier.normalizeUnitsForGrounding(text);
        if (NumericEvidenceVerifier.extractFactNumbers(normalized).isEmpty()) return true;
        var facts = claims.stream().map(c -> new AgenticModels.EvidenceEntry(
                c.tag(), null, c.conclusion())).toList();
        return NumericEvidenceVerifier.verifyAcrossEntries(text, facts, "", "", false).supported();
    }

    private record ParsedTaggedSentence(
            CitedSentence sentence,
            Set<Integer> claimNumbers,
            Set<String> slotIds
    ) {}

    private static BindResult bindClaimTagged(String rawAnswer, ClaimTable table) {
        var parts = PARTS.matcher(rawAnswer);
        var entries = new ArrayList<ParsedTaggedSentence>();
        int invalid = 0;

        while (parts.find()) {
            String raw = parts.group();
            var endingMatch = END.matcher(raw);
            String ending = endingMatch.find() ? endingMatch.group() : "";
            String body = raw.substring(0, raw.length() - ending.length()).strip();
            if (body.isEmpty()) {
                if (!entries.isEmpty()) {
                    var prior = entries.removeLast();
                    var updated = new CitedSentence(prior.sentence().text(), prior.sentence().indices(), prior.sentence().ending() + ending);
                    entries.add(new ParsedTaggedSentence(updated, prior.claimNumbers(), prior.slotIds()));
                }
                continue;
            }

            var indices = new LinkedHashSet<Integer>();
            var claimNums = new LinkedHashSet<Integer>();
            var slotIds = new LinkedHashSet<String>();
            var sb = new StringBuilder(body.length());
            Matcher m = BRACKET_TOKEN.matcher(body);
            int lastPos = 0;
            while (m.find()) {
                String inner = m.group(1).strip();
                var validClaim = VALID_CLAIM_INNER.matcher(inner);
                if (validClaim.matches()) {
                    sb.append(body, lastPos, m.start());
                    lastPos = m.end();
                    int tagNum;
                    try {
                        tagNum = Integer.parseInt(validClaim.group(1));
                    } catch (NumberFormatException ignored) {
                        invalid++;
                        continue;
                    }
                    BoundClaim bc = table.get(tagNum);
                    if (bc == null) {
                        invalid++;
                    } else {
                        indices.addAll(bc.sourceIndices());
                        claimNums.add(tagNum);
                        if (bc.slotId() != null && !bc.slotId().isBlank()) {
                            slotIds.add(bc.slotId());
                        }
                    }
                } else if (PURE_NUMERIC_INNER.matcher(inner).matches()) {
                    // Mixed numeric [1] inside claim-tagged mode: reject and strip without binding.
                    sb.append(body, lastPos, m.start());
                    lastPos = m.end();
                    invalid++;
                } else if (!inner.isEmpty() && (inner.charAt(0) == 'C' || inner.charAt(0) == 'c')) {
                    // Malformed / forged C-tag such as [C-1], [Cfoo], [C1, C2], [C1, 2].
                    sb.append(body, lastPos, m.start());
                    lastPos = m.end();
                    invalid++;
                }
                // Any other bracket expression (e.g. [VIP], [注]) is left untouched as prose.
            }
            sb.append(body, lastPos, body.length());
            String cleanText = sb.toString().replaceAll("\\s{2,}", " ").strip();

            if (!cleanText.isEmpty()) {
                entries.add(new ParsedTaggedSentence(
                        new CitedSentence(cleanText, List.copyOf(indices), ending),
                        Set.copyOf(claimNums),
                        Set.copyOf(slotIds)));
            } else if (!indices.isEmpty() && !entries.isEmpty() && entries.getLast().sentence().indices().isEmpty()) {
                var prior = entries.removeLast();
                var mergedClaims = new LinkedHashSet<>(prior.claimNumbers());
                mergedClaims.addAll(claimNums);
                var mergedSlots = new LinkedHashSet<>(prior.slotIds());
                mergedSlots.addAll(slotIds);
                var updated = new CitedSentence(prior.sentence().text(), List.copyOf(indices), prior.sentence().ending() + ending);
                entries.add(new ParsedTaggedSentence(updated, Set.copyOf(mergedClaims), Set.copyOf(mergedSlots)));
            } else if (!indices.isEmpty()) {
                invalid += Math.max(1, claimNums.size());
            }
        }

        // Deduplicate sentences by normalized text; compute coverage strictly from surviving sentences.
        var seenKeys = new HashSet<String>();
        var finalSentences = new ArrayList<CitedSentence>(entries.size());
        var usedClaimNums = new LinkedHashSet<Integer>();
        var coveredSlotIds = new LinkedHashSet<String>();

        for (var entry : entries) {
            if (!entry.claimNumbers().isEmpty() && !consistentNumbers(entry.sentence().text(),
                    entry.claimNumbers().stream().map(table::get).toList())) invalid++;
            String key = normalizeText(entry.sentence().text());
            seenKeys.add(key);
            finalSentences.add(entry.sentence());
            usedClaimNums.addAll(entry.claimNumbers());
            coveredSlotIds.addAll(entry.slotIds());
        }

        var initiallyMissingRequired = table.requiredGroundedSlotIds().stream()
                .filter(id -> !coveredSlotIds.contains(id)).toList();
        var supplementedSlotIds = new LinkedHashSet<String>();
        boolean stillMissingRequired = false;

        // Coverage is per claim, never inferred from an index also used by another slot.
        for (var claim : table.claims()) {
            if (usedClaimNums.contains(claim.tagNumber())) continue;
            if (claim.slotStatus() != SlotStatus.CONFLICT && !initiallyMissingRequired.contains(claim.slotId())) continue;
            String body = cleanSentence(claim.conclusion());
            if (body.isBlank() || !seenKeys.add(normalizeText(body))) {
                // Text already bound to another claim. Rebuild from verified claims at emission.
                stillMissingRequired = true;
                continue;
            }
            finalSentences.add(new CitedSentence(body, claim.sourceIndices(), "。"));
            usedClaimNums.add(claim.tagNumber());
            coveredSlotIds.add(claim.slotId());
            supplementedSlotIds.add(claim.slotId());
        }

        boolean unsupported = finalSentences.isEmpty()
                || finalSentences.stream().anyMatch(s -> s.indices().isEmpty());
        return new BindResult(
                Mode.CLAIM_TAGGED,
                deduplicateSentences(finalSentences),
                invalid,
                unsupported,
                usedClaimNums,
                coveredSlotIds,
                initiallyMissingRequired,
                List.copyOf(supplementedSlotIds),
                stillMissingRequired);
    }

    /**
     * Backward-compatible parser for pure numeric [1][2] responses, without arbitrary 4-citation truncation.
     */
    private static BindResult parseNumericCompat(String rawAnswer, int sourceCount) {
        var parts = PARTS.matcher(rawAnswer);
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
            var suffix = NUMERIC_SUFFIX.matcher(body);
            int end = suffix.find() ? suffix.start() : body.length();
            var prose = NUMERIC_MARK.matcher(body.substring(0, end));
            var clean = prose.replaceAll("").strip();
            prose.reset();
            while (prose.find()) invalid++;
            var markers = NUMERIC_MARK.matcher(body.substring(end));
            var indices = new ArrayList<Integer>();
            while (markers.find()) {
                int index;
                try {
                    index = Integer.parseInt(markers.group(1));
                } catch (NumberFormatException ignored) {
                    invalid++;
                    continue;
                }
                if (index < 1 || index > sourceCount || indices.contains(index)) {
                    invalid++;
                } else {
                    indices.add(index);
                }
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
        var deduped = deduplicateSentences(sentences);
        boolean unsupported = deduped.isEmpty() || deduped.stream().anyMatch(s -> s.indices().isEmpty());
        return new BindResult(Mode.NUMERIC_COMPAT, deduped, invalid, unsupported,
                Set.of(), Set.of(), List.of(), List.of(), false);
    }

    private static List<CitedSentence> deduplicateSentences(List<CitedSentence> sentences) {
        if (sentences.size() <= 1) return List.copyOf(sentences);
        var merged = new LinkedHashMap<String, CitedSentence>();
        for (var sentence : sentences) {
            merged.merge(normalizeText(sentence.text()), sentence, (first, next) -> {
                var refs = new LinkedHashSet<>(first.indices());
                refs.addAll(next.indices());
                return new CitedSentence(first.text(), List.copyOf(refs), first.ending());
            });
        }
        return List.copyOf(merged.values());
    }

    private static String cleanSentence(String text) {
        return text == null ? "" : text.strip().replaceAll("[。！？!?；;]+$", "");
    }

    private static String normalizeText(String text) {
        if (text == null) return "";
        return Normalizer.normalize(text, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", " ")
                .strip();
    }
}
