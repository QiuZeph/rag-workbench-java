package com.ragworkbench.generate.agentic;

import com.ragworkbench.generate.AnswerVerifier;
import com.ragworkbench.generate.agentic.AgenticModels.EvidenceEntry;
import com.ragworkbench.provider.RerankClient;

import java.text.Normalizer;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Structured numeric, unit, entity-scope, and derivation verifier for Agentic SCA grounding.
 *
 * Explicitly separates:
 *  1. Product model / SKU identifiers AND registered product names (e.g. K87, SKU-CUP03, 蓝牙耳机 Pro, A1, B2)
 *  2. Authentic user input parameters strictly from userQuestion (NEVER from LLM-generated slotQuestion)
 *  3. Source-evidence fact numbers across headingPath, heading+bullet sections, and table rows (excluding ordinal/filename noise)
 *  4. Derived calculation results, strictly requiring verifiable operand provenance and explicit operation semantics
 */
public final class NumericEvidenceVerifier {
    private NumericEvidenceVerifier() {}

    public record VerificationResult(boolean supported, String failureReason, String diagnostic) {
        public VerificationResult(boolean supported, String failureReason) {
            this(supported, failureReason, null);
        }

        public static VerificationResult ok() {
            return new VerificationResult(true, null, null);
        }

        public static VerificationResult okWithDiagnostic(String diagnostic) {
            return new VerificationResult(true, null, diagnostic);
        }

        public static VerificationResult fail(String reason) {
            return new VerificationResult(false, reason, null);
        }
    }

    private static final Pattern NUMBER_PATTERN = Pattern.compile("\\d+(?:\\.\\d+)?");
    // Letter-first alphanumeric codes (e.g. k87, sku-cup03, bt01, a1, b2); excludes pure version tags (v1/v2) and digit-first units (4000mah, 2.4g).
    private static final Pattern ENTITY_CODE_PATTERN = Pattern.compile("(?<![a-z0-9])([a-z][a-z0-9_-]*\\d[a-z0-9_-]*)(?![a-z0-9])");
    private static final Pattern VERSION_TAG_PATTERN = Pattern.compile("^v\\d+(?:\\.\\d+)*$");
    private static final Pattern NUM_UNIT_PAIR = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*(mah|wh|ah|h|min|kg|g|ml|cm|mm|db|w|元|天|工作日|个月|年|%|折|寸|gb|tb|mb)");
    private static final Pattern EXPLICIT_FORMULA_PATTERN = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*(%|元|天|小时|h|个月|年|kg|g|ml|cm|mm|mah)?\\s*([+\\-*/×÷]|乘以?|除以?|加上?|减去?|按)\\s*(\\d+(?:\\.\\d+)?)\\s*(%|元|天|小时|h|个月|年|kg|g|ml|cm|mm|mah)?\\s*(?:计算|折合|得出|等于|为|是|=)\\s*(\\d+(?:\\.\\d+)?)");
    private static final Pattern MARKDOWN_HEADING_PATTERN = Pattern.compile("^#{1,6}\\s+.*$");
    private static final Pattern LIST_ITEM_PATTERN = Pattern.compile("^[-*•+]\\s+.*$");
    // Strip structural ordinals ("### 2. ", "1. ", "2、", "(3)") before fact-number extraction so numbering never leaks as facts.
    private static final Pattern HEADING_ORDINAL_PREFIX = Pattern.compile("(?m)^(#{1,6}\\s*)\\d+\\s*[.、)）]\\s*");
    private static final Pattern LIST_ORDINAL_PREFIX = Pattern.compile("(?m)^\\s*\\d+\\s*[.、)）]\\s+");
    private static final Pattern CLAUSE_SPLIT_PATTERN = Pattern.compile("[；;。\\n]+");
    private static final Pattern SUB_CLAUSE_SPLIT_PATTERN = Pattern.compile("[，,]+");

    private static final List<String> DIFF_CUES = List.of("价差", "差额", "便宜", "优惠", "节省", "少付", "少花", "相减", "减去", "差价");
    private static final List<String> SUM_CUES = List.of("合计", "总计", "共计", "总共", "相加", "之和", "总和", "共需");
    private static final List<String> PERCENT_CUES = List.of("按", "比例", "折合", "计算", "乘", "×", "*", "折");
    private static final List<String> NEGATION_CUES = List.of("不是", "并非", "而非", "并不", "实际为", "实际上", "而不是", "不能", "不支持", "不适用");
    private static final Set<String> GENERIC_HEADING_WORDS = Set.of(
            "产品目录", "商品目录", "价格表", "常见问答", "售后政策", "退货规则", "运费说明", "对比", "总览", "简介", "说明", "规则", "目录");

    public static VerificationResult verify(String claim, EvidenceEntry entry, String userQuestion, String slotQuestion) {
        return verify(claim, entry, userQuestion, slotQuestion, true);
    }

    public static VerificationResult verify(String claim, EvidenceEntry entry, String userQuestion, String slotQuestion,
                                            boolean enforceLexicalGate) {
        if (entry == null) {
            return VerificationResult.fail("empty_claim_or_evidence");
        }
        return verifyAcrossEntries(claim, List.of(entry), userQuestion, slotQuestion, enforceLexicalGate);
    }

    public static VerificationResult verifyAcrossEntries(String claim, List<EvidenceEntry> entries,
                                                         String userQuestion, String slotQuestion) {
        return verifyAcrossEntries(claim, entries, userQuestion, slotQuestion, true);
    }

    /**
     * Verifies a claim against one or more authorized EvidenceEntries (supporting multi-document synthesis claims
     * whose facts come from the union of cited evidences, while preserving per-entry entity/table-row isolation).
     *
     * @param enforceLexicalGate true in strict mode (Group A); false in lean mode (Group B) where hard numeric/unit/entity
     *                           checks remain strictly enforced while low lexical overlap is recorded as diagnostic only.
     */
    public static VerificationResult verifyAcrossEntries(String claim, List<EvidenceEntry> entries,
                                                         String userQuestion, String slotQuestion,
                                                         boolean enforceLexicalGate) {
        if (entries == null || entries.isEmpty() || claim == null || claim.isBlank()) {
            return VerificationResult.fail("empty_claim_or_evidence");
        }
        String normClaim = normalizeUnitsForGrounding(claim);

        List<EvidenceScope> allScopes = new ArrayList<>();
        Set<String> allEvidenceFactNums = new HashSet<>();
        Map<String, Set<String>> allowedEvidenceUnits = new HashMap<>();
        Set<String> registeredNameAliases = new LinkedHashSet<>();
        var combinedNormBuilder = new StringBuilder();
        var fullCheckBuilder = new StringBuilder();

        for (EvidenceEntry entry : entries) {
            if (entry == null) continue;
            String rawEvidence = entry.content() == null ? "" : entry.content();
            String docName = entry.hit() != null && entry.hit().docName() != null ? entry.hit().docName() : "";
            String headingPath = entry.hit() != null && entry.hit().headingPath() != null
                    ? String.join(" / ", entry.hit().headingPath()) : "";

            String normBody = normalizeUnitsForGrounding(rawEvidence);
            // Keep headingPath for semantic section facts, but do NOT pull filename digits (e.g. policy_2025_v2.md) into fact numbers!
            String normHeadingMeta = normalizeUnitsForGrounding(headingPath);
            String normDocName = normalizeUnitsForGrounding(docName);
            String combinedNormForLexical = (normDocName + " " + normHeadingMeta + "\n" + normBody).strip();

            List<EvidenceScope> entryScopes = parseEvidenceScopes(rawEvidence, normBody, normHeadingMeta);
            allScopes.addAll(entryScopes);
            for (EvidenceScope sc : entryScopes) {
                registeredNameAliases.addAll(sc.nameAliases());
            }

            String factSourceText = normHeadingMeta.isBlank() ? normBody : (normHeadingMeta + "\n" + normBody);
            allEvidenceFactNums.addAll(extractFactNumbers(factSourceText));
            extractNumUnitPairs(factSourceText).forEach((k, v) ->
                    allowedEvidenceUnits.computeIfAbsent(k, ignored -> new HashSet<>()).addAll(v));
            enrichTableInferredUnits(rawEvidence, allowedEvidenceUnits);

            if (!combinedNormBuilder.isEmpty()) combinedNormBuilder.append('\n');
            combinedNormBuilder.append(combinedNormForLexical);
            if (!fullCheckBuilder.isEmpty()) fullCheckBuilder.append('\n');
            if (!docName.isBlank() || !headingPath.isBlank()) {
                fullCheckBuilder.append(docName).append(' ').append(headingPath).append('\n');
            }
            fullCheckBuilder.append(rawEvidence);
        }

        String combinedNormEvidence = combinedNormBuilder.toString();
        String fullCheckText = fullCheckBuilder.toString();

        // 1. Extract authentic user input parameters STRICTLY from userQuestion (never from LLM-generated slotQuestion!).
        String normUserQuestion = normalizeUnitsForGrounding(userQuestion);
        Set<String> userInputNums = extractFactNumbers(normUserQuestion);
        Map<String, Set<String>> userInputUnits = extractNumUnitPairs(normUserQuestion);

        // 2. Extract claim fact numbers (with entity codes and ordinals stripped).
        Set<String> claimFactNums = extractFactNumbers(normClaim);
        if (!claimFactNums.isEmpty()) {
            // 3. Entity-scoped verification (supports alphanumeric SKU/model codes AND registered Chinese product names,
            //    handles multi-entity comparison claims clause-by-clause, and rejects missing entities instead of skipping!).
            String entityError = verifyEntityScopes(
                    normClaim, claimFactNums, allScopes, allEvidenceFactNums,
                    userInputNums, registeredNameAliases, combinedNormEvidence);
            if (entityError != null) {
                return VerificationResult.fail(entityError);
            }

            // 4. Verify every claim fact number is grounded in evidence, authentic user input, or a verified derivation.
            Set<String> availableOperands = new HashSet<>(allEvidenceFactNums);
            availableOperands.addAll(userInputNums);
            for (String num : claimFactNums) {
                if (allEvidenceFactNums.contains(num)) {
                    continue;
                }
                if (userInputNums.contains(num)) {
                    // Reject un-negated false user premise when evidence explicitly specifies a different value in the same unit!
                    String premiseError = checkContradictedUserPremise(num, normClaim, userInputUnits, allowedEvidenceUnits, allEvidenceFactNums);
                    if (premiseError != null) {
                        return VerificationResult.fail(premiseError);
                    }
                    continue;
                }
                if (!isValidDerivation(num, normClaim, claimFactNums, availableOperands)) {
                    return VerificationResult.fail("unsupported_number:" + num);
                }
            }

            // 5. Strict unit consistency check BEFORE any lexical early return.
            String unitError = checkUnitConsistency(normClaim, allowedEvidenceUnits, userInputNums);
            if (unitError != null) {
                return VerificationResult.fail(unitError);
            }
        }

        // 6. Lexical / n-gram / numeric-anchored grounding check.
        double ngram = AnswerVerifier.supportScore(claim, fullCheckText);
        if (ngram >= 0.25) return VerificationResult.ok();
        double rawCov = RerankClient.termCoverage(claim, fullCheckText);
        if (rawCov >= 0.35) return VerificationResult.ok();
        double normNgram = AnswerVerifier.supportScore(normClaim, combinedNormEvidence);
        if (normNgram >= 0.25) return VerificationResult.ok();
        double normCov = RerankClient.termCoverage(normClaim, combinedNormEvidence);
        if (normCov >= 0.30) return VerificationResult.ok();
        if (!claimFactNums.isEmpty() && normCov >= 0.18) return VerificationResult.ok();

        String diag = String.format(Locale.ROOT, "low_lexical_support(ngram=%.2f,cov=%.2f)", ngram, normCov);
        if (!enforceLexicalGate) {
            return VerificationResult.okWithDiagnostic(diag);
        }
        return VerificationResult.fail(diag);
    }

    /**
     * Checks cross-entity numeric isolation for both single-entity and multi-entity (comparison) claims.
     */
    private static String verifyEntityScopes(String normClaim, Set<String> claimFactNums,
                                             List<EvidenceScope> allScopes, Set<String> allEvidenceFactNums,
                                             Set<String> userInputNums, Set<String> registeredNameAliases,
                                             String combinedNormEvidence) {
        List<String> allClaimEntities = extractAllClaimEntities(normClaim, registeredNameAliases);
        if (allClaimEntities.isEmpty()) {
            return null;
        }

        // First verify every entity mentioned in the claim actually exists in the cited evidence when the evidence defines entity scopes!
        for (String entity : allClaimEntities) {
            boolean inAnyScope = allScopes.stream().anyMatch(s -> s.matchesEntity(entity));
            if (!inAnyScope && !combinedNormEvidence.contains(entity) && !allScopes.isEmpty()) {
                return "entity_not_in_evidence:" + entity;
            }
        }

        if (allClaimEntities.size() == 1) {
            return verifyClauseForEntity(allClaimEntities.getFirst(), normClaim, claimFactNums,
                    allScopes, allEvidenceFactNums, userInputNums);
        }

        // Multi-entity claim (e.g. comparison "SKU-BT01 618价 249元；SKU-KB02 618价 399元"):
        // Split into clauses and validate each single-entity clause strictly against its own entity scope.
        List<String> clauses = splitIntoEntityClauses(normClaim, registeredNameAliases);
        for (String clause : clauses) {
            Set<String> clauseNums = extractFactNumbers(clause);
            if (clauseNums.isEmpty()) continue;
            List<String> clauseEntities = extractAllClaimEntities(clause, registeredNameAliases);
            if (clauseEntities.size() == 1) {
                String err = verifyClauseForEntity(clauseEntities.getFirst(), clause, clauseNums,
                        allScopes, allEvidenceFactNums, userInputNums);
                if (err != null) return err;
            } else if (clauseEntities.size() >= 2) {
                // Atomic clause naming >=2 entities (e.g. "A1与B2价差100元" or "A1和B2均为12个月"):
                // Numbers must belong to the union of those named entities' scopes (or valid derivations of them),
                // NOT a third unrelated entity!
                Set<String> unionNums = new HashSet<>();
                boolean anyMatched = false;
                for (String ent : clauseEntities) {
                    for (EvidenceScope sc : allScopes) {
                        if (sc.matchesEntity(ent)) {
                            unionNums.addAll(sc.factNumbers());
                            anyMatched = true;
                        }
                    }
                }
                if (anyMatched) {
                    Set<String> avail = new HashSet<>(unionNums);
                    avail.addAll(userInputNums);
                    for (String num : clauseNums) {
                        if (unionNums.contains(num) || userInputNums.contains(num)) continue;
                        if (isValidDerivation(num, clause, clauseNums, avail)
                                || isValidDerivation(num, normClaim, claimFactNums, avail)) {
                            continue;
                        }
                        if (allEvidenceFactNums.contains(num)) {
                            return "cross_entity_numeric_mismatch:" + String.join("+", clauseEntities) + "->" + num;
                        }
                        return "unsupported_number:" + num;
                    }
                }
            }
        }
        return null;
    }

    private static String verifyClauseForEntity(String entity, String clauseText, Set<String> clauseNums,
                                                List<EvidenceScope> allScopes, Set<String> allEvidenceFactNums,
                                                Set<String> userInputNums) {
        List<EvidenceScope> matchingScopes = allScopes.stream()
                .filter(s -> s.matchesEntity(entity))
                .toList();
        if (matchingScopes.isEmpty()) {
            return null;
        }
        Set<String> entityScopedNums = new HashSet<>();
        for (EvidenceScope sc : matchingScopes) {
            entityScopedNums.addAll(sc.factNumbers());
        }
        Set<String> availableOperandsForEntity = new HashSet<>(entityScopedNums);
        availableOperandsForEntity.addAll(userInputNums);
        for (String num : clauseNums) {
            if (entityScopedNums.contains(num) || userInputNums.contains(num)) {
                continue;
            }
            if (isValidDerivation(num, clauseText, clauseNums, availableOperandsForEntity)) {
                continue;
            }
            if (allEvidenceFactNums.contains(num)) {
                return "cross_entity_numeric_mismatch:" + entity + "->" + num;
            }
            return "unsupported_number:" + num;
        }
        return null;
    }

    private static List<String> splitIntoEntityClauses(String normClaim, Set<String> registeredNameAliases) {
        List<String> result = new ArrayList<>();
        for (String major : CLAUSE_SPLIT_PATTERN.split(normClaim)) {
            String trimmed = major.strip();
            if (trimmed.isEmpty()) continue;
            List<String> ents = extractAllClaimEntities(trimmed, registeredNameAliases);
            if (ents.size() >= 2) {
                // Further split on commas ONLY when sub-clauses actually separate distinct entities
                String[] parts = SUB_CLAUSE_SPLIT_PATTERN.split(trimmed);
                boolean splitsEntities = Arrays.stream(parts)
                        .filter(p -> extractAllClaimEntities(p, registeredNameAliases).size() == 1)
                        .count() >= 2;
                if (splitsEntities) {
                    for (String p : parts) {
                        if (!p.isBlank()) result.add(p.strip());
                    }
                    continue;
                }
            }
            result.add(trimmed);
        }
        return result;
    }

    private static List<String> extractAllClaimEntities(String normText, Set<String> registeredNameAliases) {
        List<String> codes = extractEntityCodes(normText);
        var entities = new LinkedHashSet<String>(codes);
        if (registeredNameAliases != null) {
            for (String alias : registeredNameAliases) {
                if (alias.length() >= 3 && normText.contains(alias)) {
                    // Avoid double-counting a full title alias (e.g. "机械键盘 k87") when its entity code ("k87") is already extracted.
                    boolean coveredByCode = codes.stream().anyMatch(alias::contains);
                    if (!coveredByCode) {
                        entities.add(alias);
                    }
                }
            }
        }
        return List.copyOf(entities);
    }

    /**
     * Prevents affirmative hallucination of a false numeric premise from the user question
     * (e.g. user asks "K87 电池容量是 5000mAh 吗？", evidence says "4000mAh", claim affirms "K87 电池容量为 5000mAh").
     */
    private static String checkContradictedUserPremise(String num, String normClaim,
                                                       Map<String, Set<String>> userInputUnits,
                                                       Map<String, Set<String>> evidenceUnits,
                                                       Set<String> allEvidenceFactNums) {
        Set<String> uUnits = userInputUnits.get(num);
        if (uUnits == null || uUnits.isEmpty()) return null;
        // Skip check if the claim explicitly negates/corrects the premise (e.g. "不是 5000mAh，实际为 4000mAh").
        if (NEGATION_CUES.stream().anyMatch(normClaim::contains)) return null;
        // Skip currency/amount user inputs (e.g. "80元订单", "600元实付") because order amounts legitimately coexist with policy yuan thresholds.
        for (String u : uUnits) {
            if ("元".equals(u) || "%".equals(u)) continue;
            boolean evidenceHasDifferentValueInSameUnit = evidenceUnits.entrySet().stream()
                    .anyMatch(e -> !e.getKey().equals(num) && e.getValue().contains(u));
            if (evidenceHasDifferentValueInSameUnit && !allEvidenceFactNums.contains(num)) {
                return "user_premise_contradicts_evidence:" + num + "(" + u + ")";
            }
        }
        return null;
    }

    /**
     * Strictly verifies a derived numeric result:
     * requires BOTH operand provenance (from evidence or authentic user input) AND explicit arithmetic formula or semantic cue.
     * Prohibits arbitrary combinations of unrelated numbers.
     */
    static boolean isValidDerivation(String targetStr, String normClaim, Set<String> claimFactNums, Set<String> allowedOperands) {
        double target;
        try {
            target = Double.parseDouble(targetStr);
        } catch (NumberFormatException e) {
            return false;
        }

        // Path A: Explicit arithmetic expression in the claim (e.g. "129 - 109 = 20", "80元按5%计算为4元", "80 * 5% = 4")
        Matcher fm = EXPLICIT_FORMULA_PATTERN.matcher(normClaim);
        while (fm.find()) {
            String leftStr = fm.group(1);
            String leftUnit = fm.group(2) == null ? "" : fm.group(2);
            String op = fm.group(3);
            String rightStr = fm.group(4);
            String rightUnit = fm.group(5) == null ? "" : fm.group(5);
            String resStr = fm.group(6);
            if (!numbersEqual(resStr, target)) continue;
            if (!allowedOperands.contains(leftStr) || !allowedOperands.contains(rightStr)) continue;
            if (matchesOperation(leftStr, leftUnit, op, rightStr, rightUnit, target)) {
                return true;
            }
        }

        // Path B: Bounded semantic derivation with explicit operation cue AND both operands cited in the SAME claim.
        boolean hasDiffCue = DIFF_CUES.stream().anyMatch(normClaim::contains);
        boolean hasSumCue = SUM_CUES.stream().anyMatch(normClaim::contains);
        boolean hasPercentCue = PERCENT_CUES.stream().anyMatch(normClaim::contains) && normClaim.contains("%");
        if (!hasDiffCue && !hasSumCue && !hasPercentCue) {
            return false;
        }

        List<String> citedOperands = claimFactNums.stream()
                .filter(n -> !n.equals(targetStr))
                .filter(allowedOperands::contains)
                .distinct()
                .toList();
        if (citedOperands.size() < 2) {
            return false;
        }

        Map<String, Set<String>> claimUnits = extractNumUnitPairs(normClaim);
        for (int i = 0; i < citedOperands.size(); i++) {
            for (int j = i + 1; j < citedOperands.size(); j++) {
                String aStr = citedOperands.get(i);
                String bStr = citedOperands.get(j);
                double a, b;
                try {
                    a = Double.parseDouble(aStr);
                    b = Double.parseDouble(bStr);
                } catch (NumberFormatException ignored) {
                    continue;
                }
                if (hasDiffCue && Math.abs(Math.abs(a - b) - target) < 1e-6) {
                    return true;
                }
                if (hasSumCue && Math.abs((a + b) - target) < 1e-6) {
                    return true;
                }
                if (hasPercentCue) {
                    boolean aPct = claimUnits.getOrDefault(aStr, Set.of()).contains("%");
                    boolean bPct = claimUnits.getOrDefault(bStr, Set.of()).contains("%");
                    if (bPct && Math.abs(a * (b / 100.0) - target) < 1e-6) return true;
                    if (aPct && Math.abs(b * (a / 100.0) - target) < 1e-6) return true;
                }
            }
        }
        return false;
    }

    private static boolean matchesOperation(String leftStr, String leftUnit, String op,
                                            String rightStr, String rightUnit, double target) {
        double a, b;
        try {
            a = Double.parseDouble(leftStr);
            b = Double.parseDouble(rightStr);
        } catch (NumberFormatException e) {
            return false;
        }
        boolean leftPct = "%".equals(leftUnit);
        boolean rightPct = "%".equals(rightUnit);
        if (op.startsWith("+") || op.startsWith("加")) {
            return Math.abs((a + b) - target) < 1e-6;
        }
        if (op.startsWith("-") || op.startsWith("减")) {
            return Math.abs((a - b) - target) < 1e-6 || Math.abs(Math.abs(a - b) - target) < 1e-6;
        }
        if (op.startsWith("*") || op.startsWith("×") || op.startsWith("乘") || op.equals("按")) {
            double effA = leftPct ? a / 100.0 : a;
            double effB = rightPct ? b / 100.0 : b;
            return Math.abs((effA * effB) - target) < 1e-6;
        }
        if (op.startsWith("/") || op.startsWith("÷") || op.startsWith("除")) {
            return Math.abs(b) > 1e-9 && Math.abs((a / b) - target) < 1e-6;
        }
        return false;
    }

    private static boolean numbersEqual(String str, double val) {
        try {
            return Math.abs(Double.parseDouble(str) - val) < 1e-6;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static String checkUnitConsistency(String normClaim, Map<String, Set<String>> evPairs, Set<String> userInputNums) {
        Map<String, Set<String>> claimPairs = extractNumUnitPairs(normClaim);
        if (claimPairs.isEmpty()) return null;
        for (var entry : claimPairs.entrySet()) {
            String num = entry.getKey();
            if (userInputNums.contains(num) && !evPairs.containsKey(num)) {
                continue;
            }
            Set<String> evUnitsForNum = evPairs.get(num);
            if (evUnitsForNum == null || evUnitsForNum.isEmpty()) continue;
            for (String claimUnit : entry.getValue()) {
                if (!evUnitsForNum.contains(claimUnit)) {
                    return "unit_mismatch:" + num + "(" + claimUnit + "!=" + evUnitsForNum + ")";
                }
            }
        }
        return null;
    }

    private record EvidenceScope(Set<String> codes, Set<String> nameAliases, Set<String> factNumbers) {
        boolean matchesEntity(String entity) {
            return codes.contains(entity) || nameAliases.contains(entity);
        }

        boolean hasAnyEntity() {
            return !codes.isEmpty() || !nameAliases.isEmpty();
        }
    }

    /**
     * Parses evidence into isolated logical scopes carrying BOTH alphanumeric SKU/model codes
     * AND Chinese/mixed product name aliases (from Markdown headings and table name columns):
     *  - Markdown table rows: each data row is an isolated scope (inheriting column header numbers, e.g. "618价")
     *  - Markdown heading / entity-header blocks: heading + subsequent subordinate bullet/detail lines
     *    until the next heading, table row, or line introducing a different entity
     */
    private static List<EvidenceScope> parseEvidenceScopes(String rawBody, String normBody, String normHeadingMeta) {
        List<EvidenceScope> scopes = new ArrayList<>();
        String[] rawLines = (rawBody == null ? "" : rawBody).split("\\r?\\n");
        String[] normLines = normBody.split("\\r?\\n");
        List<String> metaCodes = extractEntityCodes(normHeadingMeta);
        Set<String> metaNums = extractFactNumbers(normHeadingMeta);

        Set<String> activeCodes = new LinkedHashSet<>(metaCodes);
        Set<String> activeAliases = new LinkedHashSet<>();
        Set<String> activeBlockNums = new LinkedHashSet<>(metaNums);
        Set<String> activeTableHeaderNums = Set.of();
        int nameColIdx = -1;

        for (int i = 0; i < normLines.length; i++) {
            String line = normLines[i].strip();
            String rawLine = i < rawLines.length ? rawLines[i].strip() : line;
            if (line.isEmpty()) continue;

            // 1. Markdown table row: strictly isolated single-row scope
            if (line.startsWith("|") && line.endsWith("|")) {
                String inner = line.substring(1, line.length() - 1).strip();
                if (inner.replaceAll("[\\s|\\-:]", "").isEmpty()) {
                    continue; // separator row
                }
                if (i + 1 < normLines.length) {
                    String nxt = normLines[i + 1].strip();
                    if (nxt.startsWith("|") && nxt.endsWith("|")
                            && nxt.substring(1, nxt.length() - 1).replaceAll("[\\s|\\-:]", "").isEmpty()) {
                        activeTableHeaderNums = extractFactNumbers(line);
                        nameColIdx = findNameColumnIndex(rawLine);
                        continue; // header row
                    }
                }
                Set<String> rowCodes = new LinkedHashSet<>(extractEntityCodes(line));
                Set<String> rowAliases = new LinkedHashSet<>();
                if (nameColIdx >= 0) {
                    String[] cells = line.substring(1, line.length() - 1).split("\\|");
                    if (nameColIdx < cells.length) {
                        String alias = cleanProductAlias(cells[nameColIdx]);
                        if (alias != null) rowAliases.add(alias);
                    }
                }
                Set<String> rowNums = new LinkedHashSet<>(extractFactNumbers(line));
                rowNums.addAll(activeTableHeaderNums);
                rowNums.addAll(metaNums);
                if ((!rowCodes.isEmpty() || !rowAliases.isEmpty()) && !rowNums.isEmpty()) {
                    scopes.add(new EvidenceScope(rowCodes, rowAliases, rowNums));
                }
                continue;
            }
            activeTableHeaderNums = Set.of();
            nameColIdx = -1;

            List<String> lineCodes = extractEntityCodes(line);
            Set<String> lineNums = extractFactNumbers(line);

            boolean isHeading = MARKDOWN_HEADING_PATTERN.matcher(line).matches();
            boolean isListItem = LIST_ITEM_PATTERN.matcher(line).matches();

            if (isHeading) {
                if ((!activeCodes.isEmpty() || !activeAliases.isEmpty()) && !activeBlockNums.isEmpty()) {
                    scopes.add(new EvidenceScope(new LinkedHashSet<>(activeCodes), new LinkedHashSet<>(activeAliases), new LinkedHashSet<>(activeBlockNums)));
                }
                activeCodes = new LinkedHashSet<>(lineCodes);
                activeAliases = extractHeadingAliases(line);
                if (activeCodes.isEmpty() && activeAliases.isEmpty()) {
                    activeCodes.addAll(metaCodes);
                }
                activeBlockNums = new LinkedHashSet<>(metaNums);
                activeBlockNums.addAll(lineNums);
                continue;
            }

            if (!lineCodes.isEmpty()) {
                final Set<String> currentCodes = activeCodes;
                boolean introducesDifferent = lineCodes.stream().anyMatch(e -> !currentCodes.contains(e));
                if (introducesDifferent) {
                    if ((!activeCodes.isEmpty() || !activeAliases.isEmpty()) && !activeBlockNums.isEmpty()) {
                        scopes.add(new EvidenceScope(new LinkedHashSet<>(activeCodes), new LinkedHashSet<>(activeAliases), new LinkedHashSet<>(activeBlockNums)));
                    }
                    activeCodes = new LinkedHashSet<>(lineCodes);
                    activeAliases = extractPrefixLabelAlias(line);
                    activeBlockNums = new LinkedHashSet<>(metaNums);
                    activeBlockNums.addAll(lineNums);
                    continue;
                }
                activeBlockNums.addAll(lineNums);
                continue;
            }

            // Detail / bullet line with no new entity code belongs to the current active heading/entity block.
            if ((!activeCodes.isEmpty() || !activeAliases.isEmpty()) && (isListItem || !lineNums.isEmpty())) {
                activeBlockNums.addAll(lineNums);
            }
        }

        if ((!activeCodes.isEmpty() || !activeAliases.isEmpty()) && !activeBlockNums.isEmpty()) {
            scopes.add(new EvidenceScope(new LinkedHashSet<>(activeCodes), new LinkedHashSet<>(activeAliases), new LinkedHashSet<>(activeBlockNums)));
        }
        return scopes;
    }

    private static int findNameColumnIndex(String rawHeaderLine) {
        if (rawHeaderLine == null || !rawHeaderLine.startsWith("|")) return -1;
        String[] headers = rawHeaderLine.substring(1, rawHeaderLine.length() - 1).split("\\|");
        for (int c = 0; c < headers.length; c++) {
            String h = headers[c].strip();
            if (h.contains("商品名称") || h.contains("产品名称") || h.equals("名称") || h.equals("商品名")) {
                return c;
            }
        }
        return -1;
    }

    private static Set<String> extractHeadingAliases(String normHeadingLine) {
        var aliases = new LinkedHashSet<String>();
        String stripped = HEADING_ORDINAL_PREFIX.matcher(normHeadingLine).replaceFirst("")
                .replaceFirst("^#{1,6}\\s*", "").strip();
        // Remove trailing parenthetical SKU code e.g. "蓝牙耳机 pro(sku-bt01)" -> "蓝牙耳机 pro"
        String mainName = stripped.replaceAll("[（(][^）)]*[）)]", "").strip();
        String cleaned = cleanProductAlias(mainName);
        if (cleaned != null) aliases.add(cleaned);
        return aliases;
    }

    private static Set<String> extractPrefixLabelAlias(String normLine) {
        var aliases = new LinkedHashSet<String>();
        String stripped = normLine.replaceFirst("^[-*•+]\\s*", "").strip();
        int colon = stripped.indexOf('：');
        if (colon < 0) colon = stripped.indexOf(':');
        if (colon > 2 && colon <= 18) {
            String cleaned = cleanProductAlias(stripped.substring(0, colon));
            if (cleaned != null) aliases.add(cleaned);
        }
        return aliases;
    }

    private static String cleanProductAlias(String raw) {
        if (raw == null) return null;
        String s = raw.strip().replaceAll("\\s+", " ");
        if (s.length() < 3 || s.length() > 24) return null;
        if (GENERIC_HEADING_WORDS.contains(s)) return null;
        // Must contain at least two CJK characters so we don't register bare numbers or generic Latin tokens as product names.
        long cjkCount = s.chars().filter(ch -> ch >= 0x4E00 && ch <= 0x9FFF).count();
        if (cjkCount < 2) return null;
        return s;
    }

    /**
     * Infers units for bare numeric cells in Markdown tables from their column headers
     * (e.g. "日常价" / "618价" / "运费" -> "元", "保修月数" -> "个月").
     */
    private static void enrichTableInferredUnits(String rawEvidence, Map<String, Set<String>> unitMap) {
        if (rawEvidence == null || !rawEvidence.contains("|")) return;
        String[] lines = rawEvidence.split("\\r?\\n");
        String[] headers = null;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].strip();
            if (!line.startsWith("|") || !line.endsWith("|")) {
                headers = null;
                continue;
            }
            if (headers == null && i + 1 < lines.length) {
                String nxt = lines[i + 1].strip();
                if (nxt.startsWith("|") && nxt.endsWith("|") && nxt.replaceAll("[\\s|\\-:]", "").isEmpty()) {
                    headers = line.substring(1, line.length() - 1).split("\\|");
                    i++; // skip separator row
                    continue;
                }
            }
            if (headers != null) {
                String[] cells = line.substring(1, line.length() - 1).split("\\|");
                if (cells.length == headers.length) {
                    for (int c = 0; c < cells.length; c++) {
                        String inferred = inferUnitFromHeader(headers[c]);
                        if (inferred == null) continue;
                        String cell = cells[c].strip();
                        if (NUMBER_PATTERN.matcher(cell).matches()) {
                            unitMap.computeIfAbsent(cell, k -> new HashSet<>()).add(inferred);
                        }
                    }
                }
            }
        }
    }

    private static String inferUnitFromHeader(String header) {
        if (header == null) return null;
        String h = header.strip();
        if (h.contains("价") || h.contains("费") || h.contains("门槛") || h.contains("金额") || h.contains("元")) return "元";
        if (h.contains("月数") || h.contains("个月")) return "个月";
        if (h.contains("天数") || h.endsWith("天")) return "天";
        if (h.contains("小时")) return "h";
        return null;
    }

    public static List<String> extractEntityCodes(String normText) {
        if (normText == null || normText.isBlank()) return List.of();
        var result = new LinkedHashSet<String>();
        Matcher m = ENTITY_CODE_PATTERN.matcher(normText);
        while (m.find()) {
            String token = m.group(1);
            if (VERSION_TAG_PATTERN.matcher(token).matches()) continue;
            result.add(token);
        }
        return List.copyOf(result);
    }

    public static Set<String> extractFactNumbers(String normText) {
        if (normText == null || normText.isBlank()) return Set.of();
        // Strip structural heading/list ordinals ("### 2. ", "1. ") and mask entity codes so non-fact digits never pollute fact numbers.
        String stripped = HEADING_ORDINAL_PREFIX.matcher(normText).replaceAll("$1");
        stripped = LIST_ORDINAL_PREFIX.matcher(stripped).replaceAll("");
        String masked = ENTITY_CODE_PATTERN.matcher(stripped).replaceAll(" ");
        var nums = new HashSet<String>();
        Matcher m = NUMBER_PATTERN.matcher(masked);
        while (m.find()) {
            nums.add(m.group());
        }
        return nums;
    }

    public static Map<String, Set<String>> extractNumUnitPairs(String normText) {
        var map = new HashMap<String, Set<String>>();
        String stripped = HEADING_ORDINAL_PREFIX.matcher(normText == null ? "" : normText).replaceAll("$1");
        stripped = LIST_ORDINAL_PREFIX.matcher(stripped).replaceAll("");
        String masked = ENTITY_CODE_PATTERN.matcher(stripped).replaceAll(" ");
        Matcher m = NUM_UNIT_PAIR.matcher(masked);
        while (m.find()) {
            map.computeIfAbsent(m.group(1), k -> new HashSet<>()).add(m.group(2));
        }
        return map;
    }

    public static String normalizeUnitsForGrounding(String text) {
        if (text == null || text.isBlank()) return "";
        String s = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        s = s.replace("毫安时", " mah ")
                .replace("毫安", " mah ")
                .replace("小时", " h ")
                .replace("分钟", " min ")
                .replace("公斤", " kg ")
                .replace("千克", " kg ")
                .replace("毫升", " ml ")
                .replace("厘米", " cm ")
                .replace("毫米", " mm ")
                .replace("分贝", " db ")
                .replace("人民币", " 元 ");
        // Split digits from immediately adjacent Latin unit letters (e.g. "4000mah" -> "4000 mah", "42db" -> "42 db"),
        // without splitting letter-first entity codes like "k87" or "sku-cup03".
        s = s.replaceAll("(?<![a-z_-])(\\d+(?:\\.\\d+)?)([a-z]+)", "$1 $2");
        return s.replaceAll("[ \\t]+", " ").strip();
    }
}
