package com.ragworkbench.generate.agentic;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.ragworkbench.contract.ChatEvent;
import com.ragworkbench.contract.CitationItem;
import com.ragworkbench.contract.EvidenceLevel;
import com.ragworkbench.contract.RetrievalFilters;
import com.ragworkbench.contract.RetrieveHit;
import com.ragworkbench.contract.RouteDecision;
import com.ragworkbench.contract.TermHit;
import com.ragworkbench.contract.Verification;
import com.ragworkbench.storage.repo.SessionRecord.SourceDependency;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class AgenticModels {
    private AgenticModels() {}

    public enum SlotStatus {
        UNKNOWN,
        SUPPORTED,
        MISSING,
        CONFLICT,
        FAILED
    }

    public enum GapKind {
        MISSING,
        CONFLICT,
        NEED_CLARIFICATION,
        FAILED
    }

    public record SubQuestion(String id, String question, List<String> constraints) {
        public SubQuestion {
            constraints = constraints == null ? List.of() : List.copyOf(constraints);
        }
    }

    public static final class Slot {
        private final String slotId;
        private final String subQuestionId;
        private final String factQuestion;
        private final boolean required;
        private final List<String> queryHints;
        private SlotStatus status = SlotStatus.UNKNOWN;
        private final LinkedHashSet<String> evidenceIds = new LinkedHashSet<>();
        private String note;

        public Slot(String slotId, String subQuestionId, String factQuestion, boolean required, List<String> queryHints) {
            this.slotId = slotId;
            this.subQuestionId = subQuestionId;
            this.factQuestion = factQuestion;
            this.required = required;
            this.queryHints = new ArrayList<>(queryHints == null ? List.of() : queryHints);
        }

        public String slotId() { return slotId; }
        public String subQuestionId() { return subQuestionId; }
        public String factQuestion() { return factQuestion; }
        public boolean required() { return required; }
        public List<String> queryHints() { return List.copyOf(queryHints); }
        public void addQueryHint(String query) {
            if (query != null && !query.isBlank() && !queryHints.contains(query)) queryHints.add(query);
        }
        public SlotStatus status() { return status; }
        public void status(SlotStatus next) { this.status = next; }
        public Set<String> evidenceIds() { return Set.copyOf(evidenceIds); }
        public void addEvidenceId(String id) { if (id != null && !id.isBlank()) evidenceIds.add(id); }
        public void removeEvidenceIds(Set<String> revoked) { evidenceIds.removeAll(revoked); }
        public String note() { return note; }
        public void note(String note) { this.note = note; }
    }

    public static final class EvidenceEntry {
        private final String evidenceId;
        private final RetrieveHit hit;
        private final String content;
        private final int admittedRound;
        private final LinkedHashSet<String> sourceQueries = new LinkedHashSet<>();
        private final LinkedHashSet<String> slotIds = new LinkedHashSet<>();
        private final LinkedHashSet<String> claimIds = new LinkedHashSet<>();

        public EvidenceEntry(String evidenceId, RetrieveHit hit, String content) {
            this(evidenceId, hit, content, 0);
        }

        public EvidenceEntry(String evidenceId, RetrieveHit hit, String content, int admittedRound) {
            this.evidenceId = evidenceId;
            this.hit = hit;
            this.content = content;
            this.admittedRound = admittedRound;
        }

        public String evidenceId() { return evidenceId; }
        public RetrieveHit hit() { return hit; }
        public String content() { return content; }
        public int admittedRound() { return admittedRound; }
        public Set<String> sourceQueries() { return Set.copyOf(sourceQueries); }
        public Set<String> slotIds() { return Set.copyOf(slotIds); }
        public Set<String> claimIds() { return Set.copyOf(claimIds); }
        public void addSourceQuery(String query) { if (query != null && !query.isBlank()) sourceQueries.add(query); }
        public void addSlotId(String slotId) { if (slotId != null && !slotId.isBlank()) slotIds.add(slotId); }
        public void addClaimId(String claimId) { if (claimId != null && !claimId.isBlank()) claimIds.add(claimId); }
        public void clearClaimIds() { claimIds.clear(); }
    }

    public record DraftClaim(String claimId, String slotId, String conclusion, List<String> evidenceIds, boolean directEvidence) {
        public DraftClaim {
            evidenceIds = evidenceIds == null ? List.of() : List.copyOf(evidenceIds);
        }
    }

    public record VerifiedClaim(String claimId, String slotId, String conclusion, List<String> validEvidenceIds, boolean directEvidence) {
        public VerifiedClaim {
            validEvidenceIds = validEvidenceIds == null ? List.of() : List.copyOf(validEvidenceIds);
        }

        public DraftClaim toDraftClaim() {
            return new DraftClaim(claimId, slotId, conclusion, validEvidenceIds, directEvidence);
        }
    }

    public record RoundSlotTrace(
            String slotId,
            String factQuestion,
            String status,
            @JsonInclude(JsonInclude.Include.NON_NULL) String reason,
            List<String> evidenceIds
    ) {
        public RoundSlotTrace {
            evidenceIds = evidenceIds == null ? List.of() : List.copyOf(evidenceIds);
        }
    }

    public record CandidateClaimTrace(String claimId, String slotId, String conclusion, List<String> evidenceIds) {
        public CandidateClaimTrace {
            evidenceIds = evidenceIds == null ? List.of() : List.copyOf(evidenceIds);
        }
    }

    public record VerifiedClaimTrace(String claimId, String slotId, String conclusion, List<String> validEvidenceIds,
                                     @JsonInclude(JsonInclude.Include.NON_NULL) Boolean boundInAnswer) {
        public VerifiedClaimTrace(String claimId, String slotId, String conclusion, List<String> validEvidenceIds) {
            this(claimId, slotId, conclusion, validEvidenceIds, null);
        }

        public VerifiedClaimTrace {
            validEvidenceIds = validEvidenceIds == null ? List.of() : List.copyOf(validEvidenceIds);
        }
    }

    public record ClaimFailureTrace(String claimId, String slotId, String conclusion, String reason) {}

    public record RoundTrace(
            int round,
            List<RoundSlotTrace> slots,
            List<CandidateClaimTrace> candidateClaims,
            List<VerifiedClaimTrace> verifiedClaims,
            List<ClaimFailureTrace> verificationFailures,
            @JsonInclude(JsonInclude.Include.NON_NULL) String rewriteReason,
            @JsonInclude(JsonInclude.Include.NON_NULL) List<String> rewriteQueries
    ) {
        public RoundTrace {
            slots = slots == null ? List.of() : List.copyOf(slots);
            candidateClaims = candidateClaims == null ? List.of() : List.copyOf(candidateClaims);
            verifiedClaims = verifiedClaims == null ? List.of() : List.copyOf(verifiedClaims);
            verificationFailures = verificationFailures == null ? List.of() : List.copyOf(verificationFailures);
            rewriteQueries = rewriteQueries == null ? null : List.copyOf(rewriteQueries);
        }
    }

    public record FinalEvidenceTrace(
            String evidenceId,
            String docId,
            String docName,
            String chunkId,
            String content
    ) {}

    public record StageCallDiagnostic(
            String stage,
            int round,
            int attempt,
            @JsonInclude(JsonInclude.Include.NON_NULL) String finishReason,
            long completionTokens,
            int maxOutputTokens,
            int contentChars,
            @JsonInclude(JsonInclude.Include.NON_NULL) Long reasoningTokens,
            @JsonInclude(JsonInclude.Include.NON_NULL) String failureType,
            @JsonInclude(JsonInclude.Include.NON_NULL) String failureDetail
    ) {}

    public record SlotGap(
            String slotId,
            String reason,
            GapKind kind,
            String rewriteHint,
            @JsonInclude(JsonInclude.Include.NON_NULL) String clarificationQuestion,
            @JsonInclude(JsonInclude.Include.NON_NULL) List<String> missingParams
    ) {
        public SlotGap {
            missingParams = (missingParams == null || missingParams.isEmpty()) ? null : List.copyOf(missingParams);
            clarificationQuestion = (clarificationQuestion == null || clarificationQuestion.isBlank())
                    ? null : clarificationQuestion.strip();
        }

        public SlotGap(String slotId, String reason, GapKind kind, String rewriteHint) {
            this(slotId, reason, kind, rewriteHint, null, null);
        }
    }

    public record ClarificationItem(
            String slotId,
            String factQuestion,
            String clarificationQuestion,
            List<String> missingParams
    ) {
        public ClarificationItem {
            missingParams = missingParams == null ? List.of() : List.copyOf(missingParams);
        }
    }

    public record ClarificationInfo(
            boolean required,
            boolean partialAnswerProvided,
            String clarificationQuestion,
            List<String> missingParams,
            List<ClarificationItem> items
    ) {
        public ClarificationInfo {
            missingParams = missingParams == null ? List.of() : List.copyOf(missingParams);
            items = items == null ? List.of() : List.copyOf(items);
        }

        public ClarificationInfo withPartialAnswerProvided(boolean provided) {
            return new ClarificationInfo(required, provided, clarificationQuestion, missingParams, items);
        }
    }

    public record AttemptedQuery(String query, int round, int newPoolEntries, int newMissingSlotLinks) {}

    public record CompressionStats(
            int entriesProcessed,
            int entriesCompressed,
            long originalChars,
            long compressedChars,
            long originalEstTokens,
            long compressedEstTokens,
            String tokenEstimateNote
    ) {
        public static final String ESTIMATE_NOTE = "启发式估算口径：ceil(Unicode码点数 / 4)，非模型精确BPE分词";
    }

    public record StageTrace(
            String stage,
            int round,
            int totalSlots,
            int coveredSlots,
            int evidenceCount,
            double durationMs,
            @JsonInclude(JsonInclude.Include.NON_NULL) String terminationReason
    ) {}

    public record AgenticSummary(
            String mode,
            int rounds,
            int totalSlots,
            int coveredSlots,
            int missingSlots,
            int conflictSlots,
            int failedSlots,
            int evidenceCount,
            int retrievalsUsed,
            int modelCalls,
            long estimatedTokens,
            long actualTokens,
            String terminationReason,
            boolean degradedToBasic,
            @JsonInclude(JsonInclude.Include.NON_NULL) String degradeReason,
            List<StageTrace> stages,
            @JsonInclude(JsonInclude.Include.NON_NULL) CompressionStats compression,
            @JsonInclude(JsonInclude.Include.NON_NULL) List<AttemptedQuery> attemptedQueries,
            @JsonInclude(JsonInclude.Include.NON_NULL) String degradeStage,
            @JsonInclude(JsonInclude.Include.NON_NULL) String degradeErrorType,
            @JsonInclude(JsonInclude.Include.NON_NULL) Long actualPromptTokens,
            @JsonInclude(JsonInclude.Include.NON_NULL) Long actualCompletionTokens,
            @JsonInclude(JsonInclude.Include.NON_NULL) List<RoundTrace> roundTraces,
            @JsonInclude(JsonInclude.Include.NON_NULL) List<FinalEvidenceTrace> finalGenerationEvidence,
            @JsonInclude(JsonInclude.Include.NON_NULL) List<StageCallDiagnostic> stageCallDiagnostics,
            @JsonInclude(JsonInclude.Include.NON_NULL) ClarificationInfo clarification
    ) {
        public AgenticSummary(
                String mode, int rounds, int totalSlots, int coveredSlots, int missingSlots,
                int conflictSlots, int failedSlots, int evidenceCount, int retrievalsUsed,
                int modelCalls, long estimatedTokens, long actualTokens, String terminationReason,
                boolean degradedToBasic, String degradeReason, List<StageTrace> stages) {
            this(mode, rounds, totalSlots, coveredSlots, missingSlots, conflictSlots, failedSlots,
                    evidenceCount, retrievalsUsed, modelCalls, estimatedTokens, actualTokens,
                    terminationReason, degradedToBasic, degradeReason, stages, null, null, null, null, null, null, null, null, null, null);
        }

        public AgenticSummary(
                String mode, int rounds, int totalSlots, int coveredSlots, int missingSlots,
                int conflictSlots, int failedSlots, int evidenceCount, int retrievalsUsed,
                int modelCalls, long estimatedTokens, long actualTokens, String terminationReason,
                boolean degradedToBasic, String degradeReason, List<StageTrace> stages,
                CompressionStats compression) {
            this(mode, rounds, totalSlots, coveredSlots, missingSlots, conflictSlots, failedSlots,
                    evidenceCount, retrievalsUsed, modelCalls, estimatedTokens, actualTokens,
                    terminationReason, degradedToBasic, degradeReason, stages, compression, null, null, null, null, null, null, null, null, null);
        }

        public AgenticSummary(
                String mode, int rounds, int totalSlots, int coveredSlots, int missingSlots,
                int conflictSlots, int failedSlots, int evidenceCount, int retrievalsUsed,
                int modelCalls, long estimatedTokens, long actualTokens, String terminationReason,
                boolean degradedToBasic, String degradeReason, List<StageTrace> stages,
                CompressionStats compression, List<AttemptedQuery> attemptedQueries) {
            this(mode, rounds, totalSlots, coveredSlots, missingSlots, conflictSlots, failedSlots,
                    evidenceCount, retrievalsUsed, modelCalls, estimatedTokens, actualTokens,
                    terminationReason, degradedToBasic, degradeReason, stages, compression, attemptedQueries,
                    null, null, null, null, null, null, null, null);
        }

        public AgenticSummary(
                String mode, int rounds, int totalSlots, int coveredSlots, int missingSlots,
                int conflictSlots, int failedSlots, int evidenceCount, int retrievalsUsed,
                int modelCalls, long estimatedTokens, long actualTokens, String terminationReason,
                boolean degradedToBasic, String degradeReason, List<StageTrace> stages,
                CompressionStats compression, List<AttemptedQuery> attemptedQueries,
                String degradeStage, String degradeErrorType, Long actualPromptTokens, Long actualCompletionTokens) {
            this(mode, rounds, totalSlots, coveredSlots, missingSlots, conflictSlots, failedSlots,
                    evidenceCount, retrievalsUsed, modelCalls, estimatedTokens, actualTokens,
                    terminationReason, degradedToBasic, degradeReason, stages, compression, attemptedQueries,
                    degradeStage, degradeErrorType, actualPromptTokens, actualCompletionTokens, null, null, null, null);
        }

        public AgenticSummary(
                String mode, int rounds, int totalSlots, int coveredSlots, int missingSlots,
                int conflictSlots, int failedSlots, int evidenceCount, int retrievalsUsed,
                int modelCalls, long estimatedTokens, long actualTokens, String terminationReason,
                boolean degradedToBasic, String degradeReason, List<StageTrace> stages,
                CompressionStats compression, List<AttemptedQuery> attemptedQueries,
                String degradeStage, String degradeErrorType, Long actualPromptTokens, Long actualCompletionTokens,
                List<RoundTrace> roundTraces, List<FinalEvidenceTrace> finalGenerationEvidence) {
            this(mode, rounds, totalSlots, coveredSlots, missingSlots, conflictSlots, failedSlots,
                    evidenceCount, retrievalsUsed, modelCalls, estimatedTokens, actualTokens,
                    terminationReason, degradedToBasic, degradeReason, stages, compression, attemptedQueries,
                    degradeStage, degradeErrorType, actualPromptTokens, actualCompletionTokens,
                    roundTraces, finalGenerationEvidence, null, null);
        }

        public AgenticSummary(
                String mode, int rounds, int totalSlots, int coveredSlots, int missingSlots,
                int conflictSlots, int failedSlots, int evidenceCount, int retrievalsUsed,
                int modelCalls, long estimatedTokens, long actualTokens, String terminationReason,
                boolean degradedToBasic, String degradeReason, List<StageTrace> stages,
                CompressionStats compression, List<AttemptedQuery> attemptedQueries,
                String degradeStage, String degradeErrorType, Long actualPromptTokens, Long actualCompletionTokens,
                List<RoundTrace> roundTraces, List<FinalEvidenceTrace> finalGenerationEvidence,
                List<StageCallDiagnostic> stageCallDiagnostics) {
            this(mode, rounds, totalSlots, coveredSlots, missingSlots, conflictSlots, failedSlots,
                    evidenceCount, retrievalsUsed, modelCalls, estimatedTokens, actualTokens,
                    terminationReason, degradedToBasic, degradeReason, stages, compression, attemptedQueries,
                    degradeStage, degradeErrorType, actualPromptTokens, actualCompletionTokens,
                    roundTraces, finalGenerationEvidence, stageCallDiagnostics, null);
        }
    }

    public static final class AgenticState {
        private final String originalQuestion;
        private final String resolvedQuestion;
        private final RetrievalFilters filters;
        private final List<String> explicitDocIds;
        private final List<SourceDependency> retainedDependencies;
        private final List<SubQuestion> subQuestions = new ArrayList<>();
        private final List<Slot> slots = new ArrayList<>();
        private final LinkedHashMap<String, EvidenceEntry> evidencePool = new LinkedHashMap<>();
        private final List<DraftClaim> claims = new ArrayList<>();
        private final List<VerifiedClaim> verifiedClaims = new ArrayList<>();
        private final List<ClaimFailureTrace> lastRoundFailures = new ArrayList<>();
        private final List<RoundTrace> roundTraces = new ArrayList<>();
        private final List<FinalEvidenceTrace> finalGenerationEvidence = new ArrayList<>();
        private final List<StageCallDiagnostic> stageCallDiagnostics = new ArrayList<>();
        private final List<SlotGap> gaps = new ArrayList<>();
        private final LinkedHashSet<String> executedQueries = new LinkedHashSet<>();
        private final List<AttemptedQuery> attemptedQueries = new ArrayList<>();
        private final LinkedHashMap<String, List<RetrieveHit>> queryResultCache = new LinkedHashMap<>();
        private final List<TermHit> termHits = new ArrayList<>();
        private final List<StageTrace> traces = new ArrayList<>();
        private int round;
        private int bm25Count;
        private int vectorCount;
        private int hydeCount;
        private boolean relaxPass;
        private boolean clarificationNeeded;
        private String clarificationPrompt;
        private ClarificationInfo clarificationInfo;
        private String terminationReason = "completed";
        private boolean degradedToBasic;
        private String degradeReason;
        private String degradeStage;
        private String degradeErrorType;
        private RouteDecision route;
        private String lastScaViewId;
        private String lastDraftViewSig;
        private String lastScaEvidenceSig;
        private final LinkedHashMap<String, Integer> slotNoProgressRounds = new LinkedHashMap<>();
        private final LinkedHashMap<String, String> slotLastScaEvidenceSig = new LinkedHashMap<>();
        private int lastCoveredSlots;
        private int consecutiveNoProgressRounds;
        private int compressedProcessedCount;
        private int compressedAppliedCount;
        private long compressedOriginalChars;
        private long compressedFinalChars;
        private long compressedOriginalTokens;
        private long compressedFinalTokens;

        public AgenticState(String originalQuestion, String resolvedQuestion, RetrievalFilters filters,
                            List<String> explicitDocIds, List<SourceDependency> retainedDependencies) {
            this.originalQuestion = originalQuestion;
            this.resolvedQuestion = resolvedQuestion;
            this.filters = filters;
            this.explicitDocIds = explicitDocIds == null ? null : List.copyOf(explicitDocIds);
            this.retainedDependencies = retainedDependencies == null ? List.of() : List.copyOf(retainedDependencies);
        }

        public String originalQuestion() { return originalQuestion; }
        public String resolvedQuestion() { return resolvedQuestion; }
        public RetrievalFilters filters() { return filters; }
        public List<String> explicitDocIds() { return explicitDocIds; }
        public List<SourceDependency> retainedDependencies() { return retainedDependencies; }
        public List<SubQuestion> subQuestions() { return subQuestions; }
        public List<Slot> slots() { return slots; }
        public LinkedHashMap<String, EvidenceEntry> evidencePool() { return evidencePool; }
        public List<DraftClaim> claims() { return claims; }
        public List<VerifiedClaim> verifiedClaims() { return verifiedClaims; }
        public List<ClaimFailureTrace> lastRoundFailures() { return lastRoundFailures; }
        public List<RoundTrace> roundTraces() { return roundTraces; }
        public List<FinalEvidenceTrace> finalGenerationEvidence() { return finalGenerationEvidence; }
        public List<StageCallDiagnostic> stageCallDiagnostics() { return stageCallDiagnostics; }
        public List<SlotGap> gaps() { return gaps; }
        public LinkedHashSet<String> executedQueries() { return executedQueries; }
        public List<AttemptedQuery> attemptedQueries() { return attemptedQueries; }
        public LinkedHashMap<String, List<RetrieveHit>> queryResultCache() { return queryResultCache; }
        public List<TermHit> termHits() { return termHits; }
        public List<StageTrace> traces() { return traces; }
        public int round() { return round; }
        public void round(int round) { this.round = round; }
        public int bm25Count() { return bm25Count; }
        public void addBm25Count(int delta) { this.bm25Count += delta; }
        public int vectorCount() { return vectorCount; }
        public void addVectorCount(int delta) { this.vectorCount += delta; }
        public int hydeCount() { return hydeCount; }
        public void addHydeCount(int delta) { this.hydeCount += delta; }
        public boolean relaxPass() { return relaxPass; }
        public void markRelaxPass(boolean value) { this.relaxPass |= value; }
        public boolean clarificationNeeded() { return clarificationNeeded; }
        public void clarification(String prompt) {
            String safe = prompt == null ? "" : prompt.strip();
            this.clarificationNeeded = true;
            this.clarificationPrompt = safe;
            this.clarificationInfo = new ClarificationInfo(true, false, safe, List.of(), List.of());
        }
        public void setClarification(ClarificationInfo info) {
            if (info == null || !info.required()) {
                clearClarification();
                return;
            }
            this.clarificationNeeded = true;
            this.clarificationPrompt = info.clarificationQuestion();
            this.clarificationInfo = info;
        }
        public void clearClarification() {
            this.clarificationNeeded = false;
            this.clarificationPrompt = null;
            this.clarificationInfo = null;
        }
        public String clarificationPrompt() { return clarificationPrompt; }
        public ClarificationInfo clarificationInfo() { return clarificationInfo; }
        public String terminationReason() { return terminationReason; }
        public void terminationReason(String reason) { this.terminationReason = reason; }
        public boolean degradedToBasic() { return degradedToBasic; }
        public String degradeReason() { return degradeReason; }
        public String degradeStage() { return degradeStage; }
        public String degradeErrorType() { return degradeErrorType; }
        public void markDegraded(String reason) {
            markDegraded(reason, null, null);
        }
        public void markDegraded(String reason, String stage, String errorType) {
            this.degradedToBasic = true;
            this.terminationReason = "degraded_to_basic";
            this.degradeReason = reason;
            this.degradeStage = stage;
            this.degradeErrorType = errorType;
        }
        public RouteDecision route() { return route; }
        public void route(RouteDecision route) { this.route = route; }

        public String lastScaViewId() { return lastScaViewId; }
        public void lastScaViewId(String id) { this.lastScaViewId = id; }
        public String lastDraftViewSig() { return lastDraftViewSig; }
        public void lastDraftViewSig(String sig) { this.lastDraftViewSig = sig; }
        public String lastScaEvidenceSig() { return lastScaEvidenceSig; }
        public void lastScaEvidenceSig(String sig) { this.lastScaEvidenceSig = sig; }
        public int slotNoProgressRounds(String slotId) {
            return slotId == null ? 0 : slotNoProgressRounds.getOrDefault(slotId, 0);
        }
        public int incrementSlotNoProgressRounds(String slotId) {
            if (slotId == null || slotId.isBlank()) return 0;
            int next = slotNoProgressRounds.getOrDefault(slotId, 0) + 1;
            slotNoProgressRounds.put(slotId, next);
            return next;
        }
        public void resetSlotNoProgressRounds(String slotId) {
            if (slotId != null) slotNoProgressRounds.remove(slotId);
        }
        public String slotLastScaEvidenceSig(String slotId) {
            return slotId == null ? null : slotLastScaEvidenceSig.get(slotId);
        }
        public void slotLastScaEvidenceSig(String slotId, String sig) {
            if (slotId != null && !slotId.isBlank()) slotLastScaEvidenceSig.put(slotId, sig == null ? "" : sig);
        }
        public int lastCoveredSlots() { return lastCoveredSlots; }
        public void lastCoveredSlots(int count) { this.lastCoveredSlots = count; }
        public int consecutiveNoProgressRounds() { return consecutiveNoProgressRounds; }
        public int incrementNoProgressRounds() { return ++this.consecutiveNoProgressRounds; }
        public void resetNoProgressRounds() { this.consecutiveNoProgressRounds = 0; }

        public void recordCompression(ContextWindowCompressor.CompressedEvidence item) {
            if (item == null) return;
            compressedProcessedCount++;
            if (item.compressed()) compressedAppliedCount++;
            compressedOriginalChars += item.originalChars();
            compressedFinalChars += item.compressedChars();
            compressedOriginalTokens += item.originalEstTokens();
            compressedFinalTokens += item.compressedEstTokens();
        }

        public CompressionStats compressionStats() {
            if (compressedProcessedCount == 0) return null;
            return new CompressionStats(compressedProcessedCount, compressedAppliedCount,
                    compressedOriginalChars, compressedFinalChars,
                    compressedOriginalTokens, compressedFinalTokens,
                    CompressionStats.ESTIMATE_NOTE);
        }

        public int coveredSlots() {
            return (int) slots.stream().filter(s -> s.status() == SlotStatus.SUPPORTED).count();
        }
        public int missingSlots() {
            return (int) slots.stream().filter(s -> s.status() == SlotStatus.MISSING || s.status() == SlotStatus.UNKNOWN).count();
        }
        public int conflictSlots() {
            return (int) slots.stream().filter(s -> s.status() == SlotStatus.CONFLICT).count();
        }
        public int failedSlots() {
            return (int) slots.stream().filter(s -> s.status() == SlotStatus.FAILED).count();
        }
    }

    public record AgenticOutcome(
            boolean degradedToBasic,
            String degradeReason,
            RouteDecision route,
            List<TermHit> termHits,
            EvidenceLevel evidenceLevel,
            boolean relaxPass,
            int bm25Count,
            int vectorCount,
            int hydeCount,
            List<RetrieveHit> sources,
            String answer,
            List<CitationItem> citations,
            Verification verification,
            AgenticSummary summary,
            ChatEvent.TimingsMs timingsMs
    ) {}
}
