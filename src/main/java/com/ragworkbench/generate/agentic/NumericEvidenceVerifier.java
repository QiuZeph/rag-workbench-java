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

    public enum Status {
        SUPPORTED,
        NEEDS_SEMANTIC_CONFIRMATION,
        REJECTED
    }

    public record VerificationResult(
            boolean supported,
            String failureReason,
            String diagnostic,
            Status status,
            List<String> softReasons
    ) {
        public VerificationResult {
            softReasons = softReasons == null ? List.of() : List.copyOf(softReasons);
            if (status == null) {
                status = supported ? Status.SUPPORTED : Status.REJECTED;
            }
        }

        public VerificationResult(boolean supported, String failureReason) {
            this(supported, failureReason, null, supported ? Status.SUPPORTED : Status.REJECTED, List.of());
        }

        public VerificationResult(boolean supported, String failureReason, String diagnostic) {
            this(supported, failureReason, diagnostic, supported ? Status.SUPPORTED : Status.REJECTED, List.of());
        }

        public boolean needsSemanticConfirmation() {
            return status == Status.NEEDS_SEMANTIC_CONFIRMATION;
        }

        public static VerificationResult ok() {
            return new VerificationResult(true, null, null, Status.SUPPORTED, List.of());
        }

        public static VerificationResult okWithDiagnostic(String diagnostic) {
            return new VerificationResult(true, null, diagnostic, Status.SUPPORTED, List.of());
        }

        public static VerificationResult deferToSemantic(String reason, List<String> softReasons, String diagnostic) {
            List<String> list = (softReasons == null || softReasons.isEmpty())
                    ? (reason == null ? List.of() : List.of(reason))
                    : List.copyOf(softReasons);
            String primary = reason != null ? reason : (list.isEmpty() ? "semantic_confirmation_required" : list.getFirst());
            return new VerificationResult(false, primary, diagnostic, Status.NEEDS_SEMANTIC_CONFIRMATION, list);
        }

        public static VerificationResult fail(String reason) {
            return new VerificationResult(false, reason, null, Status.REJECTED, List.of());
        }
    }

    private static final Pattern NUMBER_PATTERN = Pattern.compile("\\d+(?:\\.\\d+)?");
    // Letter-first alphanumeric codes (e.g. k87, sku-cup03, bt01, a1, b2); excludes pure version tags (v1/v2) and digit-first units (4000mah, 2.4g).
    static final Pattern ENTITY_CODE_PATTERN = Pattern.compile("(?<![a-z0-9])([a-z][a-z0-9_-]*\\d[a-z0-9_-]*)(?![a-z0-9])");
    private static final Pattern VERSION_TAG_PATTERN = Pattern.compile("^v\\d+(?:\\.\\d+)*$");
    private static final Pattern NUM_UNIT_PAIR = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*(mah|wh|ah|h|min|kg|g|ml|cm|mm|db|w|元|天|工作日|个月|年|%|折|寸|gb|tb|mb)");
    private static final String EQ_UNIT = "(?:%|元|天|工作日|小时|h|min|个月|年|kg|g|ml|cm|mm|mah|wh|ah|gb|tb|mb|db|w)";
    private static final String EQ_OP = "(?:[+\\-\\u2212*/×÷]|乘以?|除以?|加上?|减去?|按)";
    private static final Pattern EXPLICIT_EQUATION_PATTERN = Pattern.compile(
            "(?<![\\d)])"
                    + "((?:[-\\u2212]\\s*)?\\d+(?:\\.\\d+)?\\s*" + EQ_UNIT + "?"
                    + "(?:\\s*" + EQ_OP + "\\s*(?:\\(\\s*[-\\u2212]?\\s*\\d+(?:\\.\\d+)?\\s*" + EQ_UNIT + "?\\s*\\)|[-\\u2212]?\\s*\\d+(?:\\.\\d+)?\\s*" + EQ_UNIT + "?))+)"
                    + "\\s*(?:((?:计算|折合|得出|得到)(?:结果)?(?:为|是|等于|=)?|等于|=)|(为|是))"
                    + "\\s*([-\\u2212])?\\s*(\\d+(?:\\.\\d+)?)\\s*(" + EQ_UNIT + ")?");
    private static final Pattern EQ_FIRST_TERM = Pattern.compile(
            "^\\s*([-\\u2212])?\\s*(\\d+(?:\\.\\d+)?)\\s*(" + EQ_UNIT + ")?");
    private static final Pattern EQ_NEXT_TERM = Pattern.compile(
            "\\s*(" + EQ_OP + ")\\s*(?:\\(\\s*([-\\u2212])?\\s*(\\d+(?:\\.\\d+)?)\\s*(" + EQ_UNIT + ")?\\s*\\)|([-\\u2212])?\\s*(\\d+(?:\\.\\d+)?)\\s*(" + EQ_UNIT + ")?)");
    private static final Pattern EQUATION_SUBCLAUSE_SPLIT = Pattern.compile("[，,、；;。！!？?\\n]+");
    private static final Pattern TRAILING_RANGE_PATTERN = Pattern.compile("^\\s*(?:~|至|到)\\s*\\d.*");
    private static final List<String> RANGE_PREFIX_CUES = List.of("第", "范围", "区间");
    private static final Pattern MARKDOWN_HEADING_PATTERN = Pattern.compile("^#{1,6}\\s+.*$");
    private static final Pattern LIST_ITEM_PATTERN = Pattern.compile("^[-*•+]\\s+.*$");
    // Strip structural ordinals ("### 2. ", "1. ", "2、", "(3)") before fact-number extraction so numbering never leaks as facts.
    static final Pattern HEADING_ORDINAL_PREFIX = Pattern.compile("(?m)^(#{1,6}\\s*)\\d+\\s*[.、)）](?!\\d)\\s*");
    static final Pattern LIST_ORDINAL_PREFIX = Pattern.compile("(?m)^\\s*\\d+\\s*[.、)）]\\s+");
    private static final Pattern CLAUSE_SPLIT_PATTERN = Pattern.compile("[；;。\\n]+");
    private static final Pattern SUB_CLAUSE_SPLIT_PATTERN = Pattern.compile("[，,]+");

    private static final List<String> DIFF_CUES = List.of("价差", "差额", "便宜", "优惠", "节省", "少付", "少花", "差价");
    private static final List<String> SUM_CUES = List.of("合计", "总计", "共计", "总共", "相加", "之和", "总和", "共需");
    private static final List<String> PERCENT_CUES = List.of("按", "比例", "折合", "计算", "乘", "×", "*", "折");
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
        List<NumericMention> allFacts = new ArrayList<>();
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

            ParsedEvidence parsed = parseEvidenceScopes(rawEvidence, normBody, normHeadingMeta);
            List<EvidenceScope> entryScopes = parsed.scopes();
            allScopes.addAll(entryScopes);
            allFacts.addAll(parsed.facts());
            allEvidenceFactNums.addAll(parsed.numberValues());
            for (EvidenceScope sc : entryScopes) {
                registeredNameAliases.addAll(sc.nameAliases());
            }

            String factSourceText = normHeadingMeta.isBlank() ? normBody : (normHeadingMeta + "\n" + normBody);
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

        // 1. Type the authentic user numbers STRICTLY from userQuestion (never from LLM-generated slotQuestion!):
        //    scenario parameters (the asker's own situation) vs. fact assertions about an evidence attribute.
        Set<String> labelAliases = buildLabelAliases(registeredNameAliases);
        List<UserMention> userMentions = classifyUserMentions(
                normalizeUnitsForGrounding(userQuestion), allFacts, labelAliases);
        // Facts outside every entity scope (general rules such as "满199元免运费") stay valid inside entity paths.
        Set<NumericMention> scopedFacts = Collections.newSetFromMap(new IdentityHashMap<>());
        for (EvidenceScope sc : allScopes) scopedFacts.addAll(sc.facts());
        List<NumericMention> unscopedFacts = allFacts.stream().filter(f -> !scopedFacts.contains(f)).toList();
        CalendarDateSupport.TemporalIndex allTemporal = CalendarDateSupport.TemporalIndex.fromFacts(allFacts);
        var ctx = new NumericContext(allEvidenceFactNums, allTemporal, userMentions, labelAliases, unscopedFacts);

        // 2. Extract claim fact numbers (with entity codes and ordinals stripped).
        Set<String> claimFactNums = extractFactNumbers(normClaim);
        Set<String> softIssues = new LinkedHashSet<>();
        if (!claimFactNums.isEmpty()) {
            // 3. Entity-scoped verification (supports alphanumeric SKU/model codes AND registered Chinese product names,
            //    handles multi-entity comparison claims clause-by-clause, and rejects missing entities instead of skipping!).
            String entityError = verifyEntityScopes(
                    normClaim, claimFactNums, allScopes, registeredNameAliases, combinedNormEvidence, ctx, softIssues);
            if (entityError != null) {
                return VerificationResult.fail(entityError);
            }

            // 4. Every claim number or date/year, by position, must be an evidence attribute value, an eligible user
            //    parameter, or a verified derivation from eligible operands (same evaluator as the entity paths).
            String globalError = evaluateTextMentions(normClaim, allFacts, allEvidenceFactNums, allTemporal, ctx,
                    normClaim, claimFactNums, null, null, null, softIssues);
            if (globalError != null) {
                return VerificationResult.fail(globalError);
            }

            // A sourced number can still be the wrong result of an explicit equation (=, 等于, 计算为, 得出, etc.).
            for (ParsedEquation eq : extractExplicitEquations(normClaim)) {
                if (!eq.validMath()) {
                    return VerificationResult.fail("invalid_equation:" + eq.rhsRaw());
                }
            }

            // 5. Strict unit consistency check BEFORE any lexical early return or semantic deferral.
            String unitError = checkUnitConsistency(normClaim, allowedEvidenceUnits, ctx);
            if (unitError != null) {
                return VerificationResult.fail(unitError);
            }
        }

        // 6. Lexical / n-gram / numeric-anchored grounding check.
        double ngram = AnswerVerifier.supportScore(claim, fullCheckText);
        boolean lexicalOk = ngram >= 0.25;
        double normCov = 0.0;
        if (!lexicalOk) {
            double rawCov = RerankClient.termCoverage(claim, fullCheckText);
            lexicalOk = rawCov >= 0.35;
        }
        if (!lexicalOk) {
            double normNgram = AnswerVerifier.supportScore(normClaim, combinedNormEvidence);
            lexicalOk = normNgram >= 0.25;
        }
        if (!lexicalOk) {
            normCov = RerankClient.termCoverage(normClaim, combinedNormEvidence);
            lexicalOk = normCov >= 0.30 || (!claimFactNums.isEmpty() && normCov >= 0.18);
        }

        if (!lexicalOk) {
            String diag = String.format(Locale.ROOT, "low_lexical_support(ngram=%.2f,cov=%.2f)", ngram, normCov);
            if (!enforceLexicalGate) {
                if (softIssues.isEmpty()) {
                    return VerificationResult.okWithDiagnostic(diag);
                }
                return VerificationResult.deferToSemantic(softIssues.iterator().next(), List.copyOf(softIssues), diag);
            }
            softIssues.add(diag);
            return VerificationResult.deferToSemantic(softIssues.iterator().next(), List.copyOf(softIssues), diag);
        }
        if (!softIssues.isEmpty()) {
            return VerificationResult.deferToSemantic(softIssues.iterator().next(), List.copyOf(softIssues), null);
        }
        return VerificationResult.ok();
    }

    /**
     * Checks cross-entity numeric isolation for both single-entity and multi-entity (comparison) claims.
     */
    private static String verifyEntityScopes(String normClaim, Set<String> claimFactNums,
                                             List<EvidenceScope> allScopes, Set<String> registeredNameAliases,
                                             String combinedNormEvidence, NumericContext ctx,
                                             Set<String> softIssues) {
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
            String entity = allClaimEntities.getFirst();
            return verifyClauseForScopes(entity, scopesFor(List.of(entity), allScopes),
                    normClaim, claimFactNums, null, null, ctx, softIssues);
        }

        // Multi-entity claim (e.g. comparison "SKU-BT01 618价 249元；SKU-KB02 618价 399元"):
        // Split into clauses and validate each single-entity clause strictly against its own entity scope.
        List<String> clauses = splitIntoEntityClauses(normClaim, registeredNameAliases);
        for (String clause : clauses) {
            Set<String> clauseNums = extractFactNumbers(clause);
            if (clauseNums.isEmpty()) continue;
            List<String> clauseEntities = extractAllClaimEntities(clause, registeredNameAliases);
            if (clauseEntities.size() == 1) {
                String err = verifyClauseForScopes(clauseEntities.getFirst(), scopesFor(clauseEntities, allScopes),
                        clause, clauseNums, null, null, ctx, softIssues);
                if (err != null) return err;
            } else if (clauseEntities.size() >= 2) {
                // Atomic clause naming >=2 entities (e.g. "A1与B2价差100元" or "A1和B2均为12个月"):
                // Numbers must belong to the union of those named entities' scopes (or valid derivations of them),
                // NOT a third unrelated entity!
                String err = verifyClauseForScopes(String.join("+", clauseEntities), scopesFor(clauseEntities, allScopes),
                        clause, clauseNums, normClaim, claimFactNums, ctx, softIssues);
                if (err != null) return err;
            }
        }
        return null;
    }

    private static List<EvidenceScope> scopesFor(List<String> entities, List<EvidenceScope> allScopes) {
        return allScopes.stream().filter(s -> entities.stream().anyMatch(s::matchesEntity)).toList();
    }

    private static String verifyClauseForScopes(String entityTag, List<EvidenceScope> matchingScopes,
                                                String clauseText, Set<String> clauseNums,
                                                String altDerivationText, Set<String> altDerivationNums,
                                                NumericContext ctx, Set<String> softIssues) {
        if (matchingScopes.isEmpty()) {
            return null;
        }
        Set<String> scopeNums = new HashSet<>();
        List<NumericMention> scopeFacts = new ArrayList<>(ctx.unscopedFacts());
        for (NumericMention f : ctx.unscopedFacts()) {
            if (!f.isTemporal()) scopeNums.add(f.value());
        }
        for (EvidenceScope sc : matchingScopes) {
            scopeNums.addAll(sc.factNumbers());
            scopeFacts.addAll(sc.facts());
        }
        CalendarDateSupport.TemporalIndex scopeTemporal = CalendarDateSupport.TemporalIndex.fromFacts(scopeFacts);
        return evaluateTextMentions(clauseText, scopeFacts, scopeNums, scopeTemporal, ctx,
                clauseText, clauseNums, altDerivationText, altDerivationNums, entityTag, softIssues);
    }

    private static String evaluateTextMentions(String text, List<NumericMention> scopeFacts, Set<String> scopeNums,
                                               CalendarDateSupport.TemporalIndex scopeTemporal, NumericContext ctx,
                                               String derivationText, Set<String> derivationNums,
                                               String altDerivationText, Set<String> altDerivationNums,
                                               String entityTag, Set<String> softIssues) {
        if (text == null || text.isBlank()) return null;
        for (String sentence : CLAUSE_SPLIT_PATTERN.split(text)) {
            if (sentence.isBlank()) continue;
            List<NumericMention> mentions = NumericMention.extract(sentence);
            for (int i = 0; i < mentions.size(); i++) {
                NumericMention m = mentions.get(i);
                String clauseYear = m.kind() == NumericMention.Kind.MONTH_DAY
                        ? CalendarDateSupport.resolveClauseYear(mentions, i) : null;
                String err = evaluateMention(m, scopeFacts, scopeNums, scopeTemporal, ctx, clauseYear,
                        derivationText, derivationNums, altDerivationText, altDerivationNums, entityTag, softIssues);
                if (err != null) return err;
            }
        }
        return null;
    }

    /** Authentic user-question number with its role relative to the evidence. */
    private record UserMention(NumericMention mention, boolean assertion, boolean contradicted) {
        boolean eligibleOperand() {
            return !assertion;
        }
    }

    /**
     * A user number is a fact ASSERTION when it is phrased as an attribute value ("售价是199元吗", "按10%赔付吗")
     * and is CONTRADICTED only if a matching attribute has a different value. An unverified assertion cannot supply an operand.
     * Everything else (e.g. "我实付199元", "购买20天了", "订单金额80元") is a SCENARIO parameter of the asker's situation.
     */
    private static List<UserMention> classifyUserMentions(String normUserQuestion, List<NumericMention> facts,
                                                          Set<String> labelAliases) {
        if (normUserQuestion == null || normUserQuestion.isBlank()) return List.of();
        List<UserMention> out = new ArrayList<>();
        for (String sentence : CLAUSE_SPLIT_PATTERN.split(normUserQuestion)) {
            if (sentence.isBlank()) continue;
            List<NumericMention> mentions = NumericMention.extract(sentence);
            for (int i = 0; i < mentions.size(); i++) {
                NumericMention m = mentions.get(i);
                if (!m.assertive() || m.aspectMarked() || m.describesPayment() || m.negated()) {
                    out.add(new UserMention(m, false, false));
                    continue;
                }
                String clauseYear = m.kind() == NumericMention.Kind.MONTH_DAY
                        ? CalendarDateSupport.resolveClauseYear(mentions, i) : null;
                List<NumericMention> bound = facts.stream().filter(f -> m.binds(f, labelAliases)).toList();
                if (bound.isEmpty()) {
                    out.add(new UserMention(m, true, false));
                } else {
                    boolean consistent = bound.stream().anyMatch(f -> m.matchesBoundFact(f, clauseYear));
                    out.add(new UserMention(m, true, !consistent));
                }
            }
        }
        return out;
    }

    private record NumericContext(Set<String> allEvidenceNums, CalendarDateSupport.TemporalIndex allTemporal,
                                  List<UserMention> userMentions, Set<String> labelAliases,
                                  List<NumericMention> unscopedFacts) {
        Set<String> eligibleUserNums() {
            Set<String> nums = new HashSet<>();
            for (UserMention u : userMentions) {
                if (u.eligibleOperand() && !u.mention().isTemporal()) nums.add(u.mention().value());
            }
            return nums;
        }

        Set<String> eligibleUserUnits(String num) {
            Set<String> units = new HashSet<>();
            for (UserMention u : userMentions) {
                if (u.eligibleOperand() && !u.mention().isTemporal()
                        && u.mention().sameValueAs(num) && !u.mention().unit().isEmpty()) {
                    units.add(u.mention().unit());
                }
            }
            return units;
        }

        /** Same value and compatible kind/unit as a user mention that is not a contradicted assertion. */
        boolean echoesEligibleUserNumber(NumericMention m) {
            return userMentions.stream().anyMatch(u -> u.eligibleOperand() && matchesUserMention(m, u.mention()));
        }

        boolean isAnyUserValue(String v) {
            return userMentions.stream().anyMatch(u -> !u.mention().isTemporal() && u.mention().sameValueAs(v));
        }

        boolean isAnyUserTemporal(NumericMention m) {
            return userMentions.stream().anyMatch(u -> u.mention().isTemporal() && matchesUserMention(m, u.mention()));
        }

        private static boolean matchesUserMention(NumericMention claimMention, NumericMention userMention) {
            if (claimMention.sameTypedValue(userMention)) return true;
            return claimMention.kind() == NumericMention.Kind.CALENDAR_YEAR
                    && claimMention.value().equals(CalendarDateSupport.yearOf(userMention));
        }

        /** A contradicted user assertion with the same value AND compatible kind/unit as {@code m}. */
        UserMention contradictedAssertion(NumericMention m) {
            return userMentions.stream()
                    .filter(u -> u.contradicted() && matchesUserMention(m, u.mention()))
                    .findFirst().orElse(null);
        }

        String userUnitsWithOtherDimension(NumericMention m) {
            if (m.isTemporal()) return null;
            for (UserMention u : userMentions) {
                if (u.eligibleOperand() && !u.mention().isTemporal()
                        && m.sameValueAs(u.mention().value())
                        && !NumericMention.unitsCompatible(m.unit(), u.mention().unit())) {
                    return u.mention().unit();
                }
            }
            return null;
        }
    }

    /**
     * Evaluates ONE positioned claim number or temporal mention against a fact scope (all facts, or one entity's facts).
     * Shared by the single-entry, joint and entity paths, independent of STRICT/LEAN lexical profile.
     *
     * @return failure reason, or null when the mention is grounded
     */
    private static String evaluateMention(NumericMention m, List<NumericMention> scopeFacts, Set<String> scopeNums,
                                          CalendarDateSupport.TemporalIndex scopeTemporal, NumericContext ctx,
                                          String clauseYear, String derivationText, Set<String> derivationNums,
                                          String altDerivationText, Set<String> altDerivationNums, String entityTag,
                                          Set<String> softIssues) {
        String v = m.value();
        String displayVal = (m.kind() == NumericMention.Kind.MONTH_DAY && clauseYear != null)
                ? CalendarDateSupport.resolveMonthDayWithYear(v, clauseYear) : v;
        // (a) Locally negated value ("售价不是199元", "不是2025年"): states nothing; may only echo a value that was given.
        if (m.negated()) {
            if (m.isTemporal()) {
                if (ctx.allTemporal().supports(m, clauseYear) || ctx.isAnyUserTemporal(m)) return null;
                return "unsupported_number:" + displayVal;
            }
            if (ctx.allEvidenceNums().contains(v) || ctx.isAnyUserValue(v)) return null;
            return "unsupported_number:" + v;
        }
        // (b) The asker's own situation restated as a measured quantity ("您购买20天", "已80小时未发货", "您于2026-06-10下单").
        if (!m.assertive() && (m.aspectMarked() || m.personMarked()) && ctx.echoesEligibleUserNumber(m)) {
            return null;
        }
        // (c) Attribute binding: the mention states the value of an evidence attribute -> must equal that attribute's
        //     value; another field holding the same value (e.g. "满199元") never vouches for it.
        List<NumericMention> bound = scopeFacts.stream().filter(f -> m.binds(f, ctx.labelAliases())).toList();
        if (!bound.isEmpty()) {
            List<NumericMention> matching = bound.stream().filter(f -> m.matchesBoundFact(f, clauseYear)).toList();
            if (!matching.isEmpty()) {
                boolean hasStrongMismatch = !m.isTemporal() && bound.stream()
                        .anyMatch(f -> !m.matchesBoundFact(f, clauseYear) && m.stronglyBinds(f, ctx.labelAliases()));
                boolean hasStrongMatch = matching.stream()
                        .anyMatch(f -> m.stronglyBinds(f, ctx.labelAliases()) || m.strongLabelMatch(f, ctx.labelAliases()));
                if (!hasStrongMismatch || hasStrongMatch) {
                    return null;
                }
            }
            String unit = m.unit();
            String tag = unit.isEmpty() ? displayVal : displayVal + "(" + unit + ")";
            if (ctx.contradictedAssertion(m) != null) return "user_premise_contradicts_evidence:" + tag;
            // A scenario value can supply an input, never redefine a rule or a named attribute.
            boolean userInput = ctx.echoesEligibleUserNumber(m);
            // The label preceding an expression describes its result, not its first operand.
            boolean operand = userInput && m.right().matches("[+*/×÷-]");
            if (userInput && (m.isTemporal() || m.threshold() || (m.assertive() && !operand)
                    || bound.stream().anyMatch(f -> m.strongLabelMatch(f, ctx.labelAliases())))) {
                return "user_parameter_misbound:" + tag;
            }
            if (m.isTemporal()) {
                if (scopeTemporal.supports(m, clauseYear)) return "attribute_value_mismatch:" + tag;
                if (entityTag != null && ctx.allTemporal().supports(m, clauseYear)) {
                    return "cross_entity_numeric_mismatch:" + entityTag + "->" + displayVal;
                }
                if (ctx.allTemporal().supports(m, clauseYear)) return "attribute_value_mismatch:" + tag;
                return "unsupported_number:" + displayVal;
            }
            boolean hasStrongBinding = bound.stream().anyMatch(f -> m.stronglyBinds(f, ctx.labelAliases()));
            if (!hasStrongBinding) {
                // Weak-only binding against rule bounds must not falsely reject a verified arithmetic derivation
                // (e.g. a derived percentage/difference compared against min/max bounds sharing the same lineKey).
                if (!m.hasThresholdCue() && bound.stream().allMatch(NumericMention::hasThresholdCue)) {
                    Set<String> operands = new HashSet<>(scopeNums);
                    operands.addAll(ctx.eligibleUserNums());
                    boolean neg = isUnaryNegativeResultMention(m);
                    if (isValidDerivation(v, neg, derivationText, derivationNums, operands)
                            || (altDerivationText != null && isValidDerivation(v, neg, altDerivationText, altDerivationNums, operands))) {
                        return null;
                    }
                }
                // Weak-association ambiguity: same entity has a same-value compatible-unit source.
                // Do NOT short-circuit before verifying subsequent numbers, entity scopes, and unit consistency.
                if (userInput || hasSameValueCompatibleUnit(m, scopeFacts)) {
                    softIssues.add("weak_attribute_binding:" + tag);
                    return null;
                }
            }
            if (scopeNums.contains(v)) return "attribute_value_mismatch:" + tag;
            if (entityTag != null && ctx.allEvidenceNums().contains(v)) {
                return "cross_entity_numeric_mismatch:" + entityTag + "->" + v;
            }
            if (ctx.allEvidenceNums().contains(v)) return "attribute_value_mismatch:" + tag;
            return "unsupported_number:" + v;
        }
        // (d) Unbound temporal mention: strictly grounded against same-entity authorized temporal evidence.
        if (m.isTemporal()) {
            UserMention contra = ctx.contradictedAssertion(m);
            if (contra != null) {
                String unit = !m.unit().isEmpty() ? m.unit() : contra.mention().unit();
                String tag = unit.isEmpty() ? displayVal : displayVal + "(" + unit + ")";
                return "user_premise_contradicts_evidence:" + tag;
            }
            if (scopeTemporal.supports(m, clauseYear)) return null;
            if (ctx.echoesEligibleUserNumber(m)) return null;
            if (entityTag != null && ctx.allTemporal().supports(m, clauseYear)) {
                return "cross_entity_numeric_mismatch:" + entityTag + "->" + displayVal;
            }
            return "unsupported_number:" + displayVal;
        }
        // (e) Unbound ordinary number.
        if (m.threshold() && scopeFacts.stream().anyMatch(f -> f.kind() == NumericMention.Kind.NUMBER
                && f.threshold() && m.sameValueAs(f.value()))) {
            return null;
        }
        UserMention contra = ctx.contradictedAssertion(m);
        if (contra != null) {
            String unit = !m.unit().isEmpty() ? m.unit() : contra.mention().unit();
            return "user_premise_contradicts_evidence:" + v + "(" + unit + ")";
        }
        if (scopeNums.contains(v)) return null;
        if (m.unit().isEmpty() && CalendarDateSupport.isCalendarYearValue(v)
                && scopeTemporal.calendarYears().contains(v)) {
            return null;
        }
        if (ctx.echoesEligibleUserNumber(m)) return null;
        Set<String> operands = new HashSet<>(scopeNums);
        operands.addAll(ctx.eligibleUserNums());
        boolean neg = isUnaryNegativeResultMention(m);
        if (isValidDerivation(v, neg, derivationText, derivationNums, operands)
                || (altDerivationText != null && isValidDerivation(v, neg, altDerivationText, altDerivationNums, operands))) {
            return null;
        }
        String otherUnit = ctx.userUnitsWithOtherDimension(m);
        if (otherUnit != null) {
            return "unit_mismatch:" + v + "(" + m.unit() + "!=[" + otherUnit + "])";
        }
        if (entityTag != null && (ctx.allEvidenceNums().contains(v)
                || (m.unit().isEmpty() && CalendarDateSupport.isCalendarYearValue(v)
                && ctx.allTemporal().calendarYears().contains(v)))) {
            return "cross_entity_numeric_mismatch:" + entityTag + "->" + v;
        }
        return "unsupported_number:" + v;
    }

    private static boolean hasSameValueCompatibleUnit(NumericMention m, List<NumericMention> scopeFacts) {
        if (m == null || m.isTemporal() || scopeFacts == null) return false;
        for (NumericMention f : scopeFacts) {
            if (f != null && f.kind() == NumericMention.Kind.NUMBER
                    && m.sameValueAs(f.value())
                    && NumericMention.unitsCompatible(m.unit(), f.unit())) {
                return true;
            }
        }
        return false;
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
     * Entity names (and their code-stripped forms) are removed from attribute labels before bigram comparison, so two
     * numbers never count as the same attribute merely because both sentences mention the same product name.
     */
    private static Set<String> buildLabelAliases(Set<String> registeredNameAliases) {
        Set<String> out = new LinkedHashSet<>();
        for (String alias : registeredNameAliases) {
            if (alias == null || alias.isBlank()) continue;
            out.add(alias);
            String stripped = ENTITY_CODE_PATTERN.matcher(alias).replaceAll(" ").replaceAll("\\s+", " ").strip();
            if (stripped.length() >= 2) out.add(stripped);
        }
        return out;
    }

    /**
     * Strictly verifies a derived numeric result:
     * requires BOTH operand provenance (from evidence or authentic user input) AND explicit arithmetic formula or semantic cue.
     * Prohibits arbitrary combinations of unrelated numbers.
     */
    static boolean isValidDerivation(String targetStr, String normClaim, Set<String> claimFactNums, Set<String> allowedOperands) {
        return isValidDerivation(targetStr, false, normClaim, claimFactNums, allowedOperands);
    }

    static boolean isValidDerivation(String targetStr, boolean negativeMention, String normClaim,
                                     Set<String> claimFactNums, Set<String> allowedOperands) {
        double target;
        try {
            target = Double.parseDouble(targetStr);
        } catch (NumberFormatException e) {
            return false;
        }
        double signedTarget = negativeMention ? -target : target;

        // Path A: Explicit directed arithmetic expression in the claim (e.g. "129 - 109 = 20", "40 - 60 = -20",
        // "80元按5%计算为4元", "40×4=160"). Subtraction is strictly directed (NEVER absolute value).
        for (ParsedEquation eq : extractExplicitEquations(normClaim)) {
            if (!eq.validMath()) continue;
            if (eq.rhsNegative() != negativeMention) continue;
            if (Math.abs(eq.rhsValue() - signedTarget) >= 1e-6) continue;
            if (!eq.operandNumbers().isEmpty() && allowedOperands.containsAll(eq.operandNumbers())) {
                return true;
            }
        }

        // Path B: Natural-language symmetric price/value difference, sum, or percentage derivation
        // with explicit operation cue AND both operands cited in the SAME claim.
        if (negativeMention) {
            return false;
        }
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

    private record EqOperand(double value, String absStr, String unit) {}

    private record ParsedEquation(
            List<String> operandNumbers,
            double lhsValue,
            double rhsValue,
            String rhsRaw,
            boolean rhsNegative,
            boolean validMath
    ) {}

    private static boolean isUnaryNegativeResultMention(NumericMention m) {
        if (m == null || m.left() == null) return false;
        String left = m.left().strip();
        if (!left.endsWith("-") && !left.endsWith("\u2212")) return false;
        String before = left.substring(0, left.length() - 1).strip();
        return before.isEmpty() || before.endsWith("=") || before.endsWith("等于")
                || before.endsWith("为") || before.endsWith("是") || before.endsWith("得出")
                || before.endsWith("得到") || before.endsWith("折合") || before.endsWith("(")
                || before.endsWith(":") || before.endsWith("：");
    }

    private static List<ParsedEquation> extractExplicitEquations(String normText) {
        if (normText == null || normText.isBlank()) return List.of();
        String cleaned = HEADING_ORDINAL_PREFIX.matcher(normText).replaceAll("$1");
        cleaned = LIST_ORDINAL_PREFIX.matcher(cleaned).replaceAll("");
        cleaned = maskMatchesWithSpaces(cleaned, ENTITY_CODE_PATTERN);
        List<ParsedEquation> results = new ArrayList<>();
        for (String sub : EQUATION_SUBCLAUSE_SPLIT.split(cleaned)) {
            if (sub.isBlank()) continue;
            String masked = maskTemporalSpans(sub);
            Matcher m = EXPLICIT_EQUATION_PATTERN.matcher(masked);
            int searchFrom = 0;
            while (searchFrom < masked.length() && m.find(searchFrom)) {
                String lhsText = m.group(1);
                boolean strictConnector = m.group(2) != null;
                boolean rhsNegative = m.group(4) != null;
                String rhsAbs = m.group(5);
                String rhsUnit = m.group(6) == null ? "" : m.group(6);
                String tailAfterRhs = masked.substring(m.end());
                // Skip when RHS itself starts a numeric range (e.g., "= 24-72小时" or "等于 10~20").
                boolean rhsIsRange = TRAILING_RANGE_PATTERN.matcher(tailAfterRhs).matches()
                        || (rhsUnit.isEmpty() && tailAfterRhs.startsWith("-") && tailAfterRhs.length() > 1
                        && Character.isDigit(tailAfterRhs.charAt(1)));
                if (!rhsIsRange) {
                    ParsedEquation eq = parseEquationCandidate(
                            masked, m.start(), lhsText, strictConnector, rhsNegative, rhsAbs, rhsUnit);
                    if (eq != null) {
                        results.add(eq);
                    }
                }
                searchFrom = m.end();
            }
        }
        return results;
    }

    private static ParsedEquation parseEquationCandidate(String sub, int matchStart, String lhsText,
                                                         boolean strictConnector, boolean rhsNegative,
                                                         String rhsAbs, String rhsUnit) {
        Matcher first = EQ_FIRST_TERM.matcher(lhsText);
        if (!first.find()) return null;
        List<EqOperand> operands = new ArrayList<>();
        List<String> ops = new ArrayList<>();
        try {
            double v0 = Double.parseDouble(first.group(2));
            if (first.group(1) != null) v0 = -v0;
            operands.add(new EqOperand(v0, first.group(2), first.group(3) == null ? "" : first.group(3)));

            int pos = first.end();
            Matcher next = EQ_NEXT_TERM.matcher(lhsText);
            while (pos < lhsText.length()) {
                next.region(pos, lhsText.length());
                if (!next.lookingAt()) return null;
                String op = next.group(1);
                boolean parenForm = next.group(3) != null;
                boolean neg = parenForm ? next.group(2) != null : next.group(5) != null;
                String numStr = parenForm ? next.group(3) : next.group(6);
                String unit = parenForm
                        ? (next.group(4) == null ? "" : next.group(4))
                        : (next.group(7) == null ? "" : next.group(7));
                double v = Double.parseDouble(numStr);
                if (neg) v = -v;
                ops.add(op);
                operands.add(new EqOperand(v, numStr, unit));
                pos = next.end();
            }
        } catch (NumberFormatException e) {
            return null;
        }
        if (ops.isEmpty()) return null;

        // Bare copula ("为"/"是") never parses bare "-" or "/" to avoid misparsing ranges or ratios (e.g. "3-5天为100元").
        if (!strictConnector) {
            for (String op : ops) {
                if ("-".equals(op) || "\u2212".equals(op) || "/".equals(op)) {
                    return null;
                }
            }
        }

        // Guard against numeric ranges written with tight bare hyphen (e.g. "第1-3天=100元", "1-3天=100元", "范围10-20=15").
        if (ops.size() == 1 && ("-".equals(ops.getFirst()) || "\u2212".equals(ops.getFirst()))) {
            EqOperand a = operands.get(0);
            EqOperand b = operands.get(1);
            boolean tightHyphen = lhsText.contains(a.absStr() + "-" + b.absStr())
                    || lhsText.contains(a.absStr() + "\u2212" + b.absStr());
            if (tightHyphen && a.value() >= 0 && b.value() >= 0 && a.value() <= b.value()) {
                String before = sub.substring(0, matchStart).strip();
                if (RANGE_PREFIX_CUES.stream().anyMatch(before::endsWith)) {
                    return null;
                }
                if (a.unit().isEmpty() && !b.unit().isEmpty()
                        && !rhsUnit.isEmpty() && !NumericMention.unitsCompatible(b.unit(), rhsUnit)) {
                    return null;
                }
            }
        }

        double rhsMag;
        try {
            rhsMag = Double.parseDouble(rhsAbs);
        } catch (NumberFormatException e) {
            return null;
        }
        double rhsVal = rhsNegative ? -rhsMag : rhsMag;
        Double eval = evaluateDirectedExpression(operands, ops, "%".equals(rhsUnit));
        if (eval == null) return null;

        double targetCompare = ("%".equals(rhsUnit) && hasMulOrDivOp(ops)) ? rhsVal / 100.0 : rhsVal;
        boolean valid = Math.abs(eval - targetCompare) < 1e-6;
        String rhsRaw = rhsNegative ? ("-" + rhsAbs) : rhsAbs;
        List<String> operandNums = operands.stream().map(EqOperand::absStr).toList();
        return new ParsedEquation(operandNums, eval, rhsVal, rhsRaw, rhsNegative, valid);
    }

    private static boolean hasMulOrDivOp(List<String> ops) {
        for (String op : ops) {
            if (isMulOp(op) || isDivOp(op)) return true;
        }
        return false;
    }

    private static boolean isMulOp(String op) {
        return op.startsWith("*") || op.startsWith("×") || op.startsWith("乘") || op.equals("按");
    }

    private static boolean isDivOp(String op) {
        return op.startsWith("/") || op.startsWith("÷") || op.startsWith("除");
    }

    private static boolean isAddOp(String op) {
        return op.startsWith("+") || op.startsWith("加");
    }

    private static boolean isSubOp(String op) {
        return op.startsWith("-") || op.startsWith("\u2212") || op.startsWith("减");
    }

    /**
     * Evaluates a directed arithmetic expression with standard precedence (*, / before +, -).
     * Subtraction is strictly directed (a - b), never absolute value.
     */
    private static Double evaluateDirectedExpression(List<EqOperand> operands, List<String> ops, boolean rhsPct) {
        boolean anyMulDiv = hasMulOrDivOp(ops);
        List<Double> values = new ArrayList<>(operands.size());
        List<String> addSubOps = new ArrayList<>();

        EqOperand first = operands.getFirst();
        double acc = (anyMulDiv && "%".equals(first.unit())) ? first.value() / 100.0 : first.value();

        for (int i = 0; i < ops.size(); i++) {
            String op = ops.get(i);
            EqOperand next = operands.get(i + 1);
            double nextVal = (anyMulDiv && "%".equals(next.unit())) ? next.value() / 100.0 : next.value();
            if (isMulOp(op)) {
                acc = acc * nextVal;
            } else if (isDivOp(op)) {
                if (Math.abs(nextVal) <= 1e-9) return Double.NaN;
                acc = acc / nextVal;
            } else if (isAddOp(op) || isSubOp(op)) {
                values.add(acc);
                addSubOps.add(op);
                acc = nextVal;
            } else {
                return null;
            }
        }
        values.add(acc);

        double result = values.getFirst();
        for (int i = 0; i < addSubOps.size(); i++) {
            String op = addSubOps.get(i);
            double rhs = values.get(i + 1);
            if (isAddOp(op)) {
                result += rhs;
            } else if (isSubOp(op)) {
                result -= rhs;
            }
        }
        return result;
    }

    private static final Pattern TEMPORAL_SCAN_NUMBER_PATTERN = Pattern.compile("(\\d+(?:\\.\\d+)?)()()");

    private static String maskTemporalSpans(String sub) {
        List<CalendarDateSupport.RawToken> tokens = CalendarDateSupport.scanSubClause(sub, TEMPORAL_SCAN_NUMBER_PATTERN);
        boolean hasTemporal = tokens.stream().anyMatch(t -> t.kind() != NumericMention.Kind.NUMBER);
        if (!hasTemporal) return sub;
        char[] chars = sub.toCharArray();
        for (CalendarDateSupport.RawToken t : tokens) {
            if (t.kind() == NumericMention.Kind.NUMBER) continue;
            int end = Math.min(t.end(), chars.length);
            for (int i = Math.max(0, t.start()); i < end; i++) {
                chars[i] = ' ';
            }
        }
        return new String(chars);
    }

    private static String maskMatchesWithSpaces(String text, Pattern pattern) {
        Matcher m = pattern.matcher(text);
        if (!m.find()) return text;
        char[] chars = text.toCharArray();
        do {
            for (int i = m.start(); i < m.end(); i++) {
                chars[i] = ' ';
            }
        } while (m.find());
        return new String(chars);
    }

    /**
     * Position-aware unit check: a claim number carrying a unit must match a unit the evidence uses for that number,
     * unless the claim merely restates the asker's own (non-contradicted) parameter in its own unit or negates it.
     */
    private static String checkUnitConsistency(String normClaim, Map<String, Set<String>> evPairs, NumericContext ctx) {
        for (NumericMention m : NumericMention.extract(normClaim)) {
            if (m.isTemporal() || m.unit().isEmpty() || m.negated()) continue;
            String num = m.value();
            boolean userEcho = ctx.echoesEligibleUserNumber(m) && !ctx.eligibleUserUnits(num).isEmpty();
            if (userEcho || (ctx.isAnyUserValue(num) && !evPairs.containsKey(num))) {
                continue;
            }
            Set<String> evUnitsForNum = evPairs.get(num);
            if (evUnitsForNum == null || evUnitsForNum.isEmpty()) continue;
            boolean compatible = evUnitsForNum.stream().anyMatch(u -> NumericMention.unitsCompatible(m.unit(), u));
            if (!compatible) {
                return "unit_mismatch:" + num + "(" + m.unit() + "!=" + evUnitsForNum + ")";
            }
        }
        return null;
    }

    private record ParsedEvidence(List<EvidenceScope> scopes, List<NumericMention> facts, Set<String> numberValues) {}

    private record EvidenceScope(Set<String> codes, Set<String> nameAliases, Set<String> factNumbers,
                                 List<NumericMention> facts) {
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
     * Alongside the scopes it returns every positioned numeric/temporal fact (line facts with their local labels, table
     * cells labelled by their column header and header-inferred unit), so claim mentions can be bound to attributes.
     */
    private static ParsedEvidence parseEvidenceScopes(String rawBody, String normBody, String normHeadingMeta) {
        List<EvidenceScope> scopes = new ArrayList<>();
        List<NumericMention> allFacts = new ArrayList<>();
        Set<String> allNumberValues = new HashSet<>();
        String[] rawLines = (rawBody == null ? "" : rawBody).split("\\r?\\n");
        String[] normLines = normBody.split("\\r?\\n");
        List<String> metaCodes = extractEntityCodes(normHeadingMeta);
        List<NumericMention> metaFacts = NumericMention.extract(normHeadingMeta);
        Set<String> metaNums = extractNonTemporalValues(metaFacts);
        allFacts.addAll(metaFacts);
        allNumberValues.addAll(metaNums);

        Set<String> activeCodes = new LinkedHashSet<>(metaCodes);
        Set<String> activeAliases = new LinkedHashSet<>();
        Set<String> activeBlockNums = new LinkedHashSet<>(metaNums);
        List<NumericMention> activeFacts = new ArrayList<>(metaFacts);
        Set<String> activeTableHeaderNums = Set.of();
        List<NumericMention> activeTableHeaderTemporal = List.of();
        String[] activeHeaders = null;
        int nameColIdx = -1;

        for (int i = 0; i < normLines.length; i++) {
            String line = normLines[i].strip();
            String rawLine = i < rawLines.length ? rawLines[i].strip() : line;
            if (line.isEmpty()) continue;

            // 1. Markdown table row: strictly isolated single-row scope
            if (line.startsWith("|") && line.endsWith("|") && line.length() >= 2) {
                String inner = line.substring(1, line.length() - 1).strip();
                if (inner.replaceAll("[\\s|\\-:]", "").isEmpty()) {
                    continue; // separator row
                }
                if (i + 1 < normLines.length) {
                    String nxt = normLines[i + 1].strip();
                    if (nxt.startsWith("|") && nxt.endsWith("|") && nxt.length() >= 2
                            && nxt.substring(1, nxt.length() - 1).replaceAll("[\\s|\\-:]", "").isEmpty()) {
                        List<NumericMention> headerMentions = NumericMention.extract(line);
                        activeTableHeaderNums = extractNonTemporalValues(headerMentions);
                        activeTableHeaderTemporal = headerMentions.stream().filter(NumericMention::isTemporal).toList();
                        allNumberValues.addAll(activeTableHeaderNums);
                        allFacts.addAll(activeTableHeaderTemporal);
                        nameColIdx = findNameColumnIndex(rawLine);
                        activeHeaders = rawLine.startsWith("|") && rawLine.endsWith("|") && rawLine.length() >= 2
                                ? rawLine.substring(1, rawLine.length() - 1).split("\\|") : null;
                        continue; // header row
                    }
                }
                String[] cells = line.substring(1, line.length() - 1).split("\\|");
                Set<String> rowCodes = new LinkedHashSet<>(extractEntityCodes(line));
                Set<String> rowAliases = new LinkedHashSet<>();
                if (nameColIdx >= 0 && nameColIdx < cells.length) {
                    String alias = cleanProductAlias(cells[nameColIdx]);
                    if (alias != null) rowAliases.add(alias);
                }
                List<NumericMention> rowFacts = new ArrayList<>();
                for (int c = 0; c < cells.length; c++) {
                    String header = activeHeaders != null && c < activeHeaders.length ? activeHeaders[c] : null;
                    String headerLabel = header == null ? null : normalizeUnitsForGrounding(header);
                    String inferred = header == null ? null : inferUnitFromHeader(header);
                    for (NumericMention cm : NumericMention.extract(cells[c])) {
                        rowFacts.add(header == null ? cm : cm.withColumn(headerLabel, inferred));
                    }
                }
                rowFacts.addAll(activeTableHeaderTemporal);
                rowFacts.addAll(metaFacts);
                allFacts.addAll(rowFacts);
                Set<String> rowNums = new LinkedHashSet<>(extractNonTemporalValues(rowFacts));
                rowNums.addAll(activeTableHeaderNums);
                rowNums.addAll(metaNums);
                allNumberValues.addAll(rowNums);
                if ((!rowCodes.isEmpty() || !rowAliases.isEmpty()) && (!rowNums.isEmpty() || !rowFacts.isEmpty())) {
                    scopes.add(new EvidenceScope(rowCodes, rowAliases, rowNums, rowFacts));
                }
                continue;
            }
            activeTableHeaderNums = Set.of();
            activeTableHeaderTemporal = List.of();
            activeHeaders = null;
            nameColIdx = -1;

            List<String> lineCodes = extractEntityCodes(line);
            List<NumericMention> lineFacts = NumericMention.extract(line);
            Set<String> lineNums = extractNonTemporalValues(lineFacts);
            allFacts.addAll(lineFacts);
            allNumberValues.addAll(lineNums);

            boolean isHeading = MARKDOWN_HEADING_PATTERN.matcher(line).matches();
            boolean isListItem = LIST_ITEM_PATTERN.matcher(line).matches();

            if (isHeading) {
                flushScope(scopes, activeCodes, activeAliases, activeBlockNums, activeFacts);
                activeCodes = new LinkedHashSet<>(lineCodes);
                activeAliases = extractHeadingAliases(line);
                if (activeCodes.isEmpty() && activeAliases.isEmpty()) {
                    activeCodes.addAll(metaCodes);
                }
                activeBlockNums = new LinkedHashSet<>(metaNums);
                activeBlockNums.addAll(lineNums);
                activeFacts = new ArrayList<>(metaFacts);
                activeFacts.addAll(lineFacts);
                continue;
            }

            if (!lineCodes.isEmpty()) {
                final Set<String> currentCodes = activeCodes;
                boolean introducesDifferent = lineCodes.stream().anyMatch(e -> !currentCodes.contains(e));
                if (introducesDifferent) {
                    flushScope(scopes, activeCodes, activeAliases, activeBlockNums, activeFacts);
                    activeCodes = new LinkedHashSet<>(lineCodes);
                    activeAliases = extractPrefixLabelAlias(line);
                    activeBlockNums = new LinkedHashSet<>(metaNums);
                    activeBlockNums.addAll(lineNums);
                    activeFacts = new ArrayList<>(metaFacts);
                    activeFacts.addAll(lineFacts);
                    continue;
                }
                activeBlockNums.addAll(lineNums);
                activeFacts.addAll(lineFacts);
                continue;
            }

            // Detail / bullet line with no new entity code belongs to the current active heading/entity block.
            if ((!activeCodes.isEmpty() || !activeAliases.isEmpty()) && (isListItem || !lineNums.isEmpty() || !lineFacts.isEmpty())) {
                activeBlockNums.addAll(lineNums);
                activeFacts.addAll(lineFacts);
            }
        }

        flushScope(scopes, activeCodes, activeAliases, activeBlockNums, activeFacts);
        return new ParsedEvidence(scopes, allFacts, allNumberValues);
    }

    private static Set<String> extractNonTemporalValues(List<NumericMention> facts) {
        Set<String> out = new LinkedHashSet<>();
        for (NumericMention f : facts) {
            if (!f.isTemporal()) out.add(f.value());
        }
        return out;
    }

    private static void flushScope(List<EvidenceScope> scopes, Set<String> codes, Set<String> aliases,
                                   Set<String> nums, List<NumericMention> facts) {
        if ((!codes.isEmpty() || !aliases.isEmpty()) && (!nums.isEmpty() || !facts.isEmpty())) {
            scopes.add(new EvidenceScope(new LinkedHashSet<>(codes), new LinkedHashSet<>(aliases),
                    new LinkedHashSet<>(nums), List.copyOf(facts)));
        }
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
        if (CalendarDateSupport.isDurationYearHeader(h)) return "年";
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
