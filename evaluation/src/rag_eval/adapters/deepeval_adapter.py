"""DeepEval 2.x adapter + 8 plain deterministic Python rule metrics.

Strictly distinguishes three metric tiers so plain Python rules are NEVER misrepresented as DeepEval:
  - `python_rule`: 8 deterministic Python rules runnable 100% offline with zero dependencies.
  - `deepeval_builtin`: Official `deepeval.metrics.ToolCorrectnessMetric` (and optional LLM metrics) in LIVE mode.
  - `deepeval_custom`: Official `deepeval.metrics.BaseMetric` subclass adapter in LIVE mode.

When `deepeval` is not installed, LIVE execution explicitly returns `status="unavailable_missing_dependency"`
and NEVER silently substitutes `python_rule` scores.
"""
from __future__ import annotations

import re
from typing import Any, Callable

from ..budget import BudgetController, BudgetExceededError, ExternalCallBlockedError
from ..cache import EvalCache, build_judge_cache_key
from ..models import EvalCase, MetricResult

try:
    from deepeval.metrics import BaseMetric as _DeepEvalBaseMetric  # type: ignore
    DEEPEVAL_INSTALLED = True
except ImportError:
    DEEPEVAL_INSTALLED = False

VALID_TERMINATIONS = {
    "all_slots_supported",
    "clarification_needed",
    "conflict_detected",
    "no_rewritable_gap",
    "no_new_evidence",
    "no_substantive_progress",
    "duplicate_queries",
    "sca_view_unchanged_no_progress",
    "budget_or_timeout",
    "max_rounds_reached",
    "degraded_to_basic",
}

COMPLEX_AGENTIC_CATEGORIES = {
    "multi_doc_synthesis",
    "policy_promo_conflict",
    "multi_round_retrieval",
    "complex_decomposition",
}

REFUSAL_MARKERS = ("未找到", "无法回答", "无相关依据", "抱歉", "无法给出可靠结论", "没有足够")
# Legacy (<= metrics-v1.4.0) broad markers kept strictly for historical replay compatibility.
LEGACY_CLARIFY_MARKERS = ("请问", "澄清", "补充", "普通订单", "是否", "哪一种", "前提")
# Strict (metrics-v1.5.0+) user-directed clarification prompts (never matches declarative "普通订单" or "是否").
CLARIFY_MARKERS = (
    "请补充",
    "请确认",
    "请告知",
    "请提供",
    "请问您",
    "请问这笔",
    "请问该",
    "需要您先确认",
    "需要您补充",
    "请先说明",
    "请先确认",
    "请明确",
)
_CLARIFY_QUESTION_CUES = ("请问", "补充", "确认", "告知", "提供", "哪一种", "属于哪种", "您")

# Metric rule version changelog:
# - metrics-v1.1.0: RAGAS N/A for refuse/clarify, workflow_completed vs task_completion separation
# - metrics-v1.2.0: DeepEval custom BaseMetric unified management for 5 business metrics
# - metrics-v1.3.0: Answer completeness check (repetitive degeneration + key numeric-unit fact coverage) in task_completion
# - metrics-v1.4.0: Raw Markdown table-header leak detection & partial-evidence unanswerable-part acknowledgement check
# - metrics-v1.5.0: Strict clarification behavior detection (fix broad markers) & separation of actual clarification behavior vs workflow termination state
METRIC_RULES_VERSION = "metrics-v1.5.0"


def _is_legacy_clarify_version(metric_version: str | None) -> bool:
    if not metric_version:
        return False
    v = metric_version.strip().lower()
    return v in {"v1", "metrics-v1.0.0", "metrics-v1.1.0", "metrics-v1.2.0", "metrics-v1.3.0", "metrics-v1.4.0"}


_GAP_NOTICE_RE = re.compile(r"以下方面在当前授权文档中未能找到充分依据：.*$", re.DOTALL)
_CLARIFY_QUESTION_CUES = ("请问", "请补充", "请确认", "请告知", "请提供", "哪一种", "属于哪种", "您")


def has_actual_clarification_behavior(answer: str) -> bool:
    """Detect genuine user-directed clarification prompts without false positives on declarative policy answers."""
    text = _GAP_NOTICE_RE.sub("", (answer or "").strip()).strip()
    if not text:
        return False
    if any(phrase in text for phrase in CLARIFY_MARKERS):
        return True
    # Require the question mark AND the user-directed clarification cue to appear in the SAME sentence.
    for seg in re.split(r"[。\n!！]+", text):
        s = seg.strip()
        if ("？" in s or "?" in s) and any(cue in s for cue in _CLARIFY_QUESTION_CUES):
            return True
    return False

_CITATION_TAG_RE = re.compile(r"\[\d+\]")
_SENT_SPLIT_RE = re.compile(r"[。！？!?\n]+")
_NON_ALNUM_CJK_RE = re.compile(r"[^\u4e00-\u9fffA-Za-z0-9]+")
_RAW_TABLE_ROW_RE = re.compile(r"\|(?:[^|\n]+\|){3,}")
_PARTIAL_REF_NO_EVIDENCE_MARKERS = ("无相关依据", "未提及", "未找到", "没有相关", "无依据", "未规定")
_PARTIAL_ANS_ACK_MARKERS = ("未找到", "未提及", "无相关", "无依据", "未说明", "未规定", "没有相关", "不包含", "未涉及", "无法确认", "无法确定", "缺少")
_NUMERIC_UNIT_FACT_RE = re.compile(
    r"(?<![vV\d])(\d+(?:\.\d+)?)\s*(天|小时|工作日|分钟|个月|年|元|%|折|件|次|寸|dB|kg|g|ml|cm|mm|GB|TB|MB)"
)


def _norm_alnum_cjk(text: str) -> str:
    return _NON_ALNUM_CJK_RE.sub("", (text or "").lower())


_PURE_NUMERIC_CELL_RE = re.compile(r"^\d+(?:\.\d+)?(?:\s*(?:元|%|天|小时|个月|年|kg|g|ml|cm|mm))?$")


def _has_raw_table_header_leak(text: str) -> bool:
    """Detect raw unrendered Markdown table header/separator rows leaked directly into prose answers."""
    for m in _RAW_TABLE_ROW_RE.finditer(text or ""):
        row = m.group(0).strip()
        inner = row.strip("|").strip()
        if not inner or re.fullmatch(r"[\s|\-:]+", inner):
            return True
        cells = [c.strip() for c in inner.split("|") if c.strip()]
        if len(cells) >= 4:
            pure_numeric_cells = sum(1 for c in cells if _PURE_NUMERIC_CELL_RE.match(c))
            if pure_numeric_cells == 0 and all(len(c) <= 12 for c in cells):
                return True
    return False


def _check_answer_completeness(answer: str, reference_answer: str) -> tuple[bool, str, dict[str, Any]]:
    """Generic answer completeness check: detects degenerate repetition, raw table header leaks, or missing key facts."""
    cleaned = _CITATION_TAG_RE.sub("", answer or "")
    if _has_raw_table_header_leak(cleaned):
        return (
            False,
            "Degenerate answer: contains raw unrendered Markdown table header/separator row",
            {"completeness_issue": "raw_table_header_leak"},
        )
    cleaned = re.sub(r"[*_`#>]+", "", cleaned)
    raw_sents = [s.strip(" -•\t") for s in _SENT_SPLIT_RE.split(cleaned)]
    norm_sents = [_norm_alnum_cjk(s) for s in raw_sents if len(_norm_alnum_cjk(s)) >= 6]
    if len(norm_sents) >= 2:
        counts: dict[str, int] = {}
        for ns in norm_sents:
            counts[ns] = counts.get(ns, 0) + 1
        max_repeat = max(counts.values())
        unique_ratio = len(counts) / len(norm_sents)
        if max_repeat >= 3 or unique_ratio <= 0.5:
            return (
                False,
                f"Degenerate repetitive answer (unique={len(counts)}/{len(norm_sents)}, max_repeat={max_repeat})",
                {
                    "completeness_issue": "repetitive_answer",
                    "unique_sentence_ratio": round(unique_ratio, 4),
                    "max_sentence_repeat": max_repeat,
                },
            )

    ref = (reference_answer or "").strip()
    if not ref:
        return True, "ok", {}

    # Partial-evidence acknowledgement check: if reference explicitly states part of the query has no evidence,
    # the answer must also acknowledge missing/unmentioned evidence rather than silently omitting that sub-question.
    if any(m in ref for m in _PARTIAL_REF_NO_EVIDENCE_MARKERS):
        if not any(m in cleaned for m in _PARTIAL_ANS_ACK_MARKERS):
            return (
                False,
                "Incomplete partial-evidence answer: failed to acknowledge unanswerable/unmentioned sub-question",
                {"completeness_issue": "missing_partial_refusal"},
            )

    # Check key numeric+unit fact coverage when reference contains >= 2 distinct numeric+unit facts
    ref_facts = sorted({f"{m.group(1)}{m.group(2)}" for m in _NUMERIC_UNIT_FACT_RE.finditer(ref)})
    if len(ref_facts) >= 2:
        ans_norm = _norm_alnum_cjk(cleaned)
        covered = [f for f in ref_facts if _norm_alnum_cjk(f) in ans_norm]
        missing = [f for f in ref_facts if f not in covered]
        cov_ratio = len(covered) / len(ref_facts)
        if cov_ratio < 0.75:
            return (
                False,
                f"Incomplete answer: covered {len(covered)}/{len(ref_facts)} key numeric facts (missing={missing})",
                {
                    "completeness_issue": "missing_key_facts",
                    "numeric_fact_coverage": round(cov_ratio, 4),
                    "missing_facts": missing,
                },
            )

    # Check minimal lexical overlap for substantial reference answers
    ref_norm = _norm_alnum_cjk(ref)
    if len(ref_norm) >= 20:
        ans_norm = _norm_alnum_cjk(cleaned)
        ref_bigrams = {ref_norm[i:i + 2] for i in range(len(ref_norm) - 1)}
        ans_bigrams = {ans_norm[i:i + 2] for i in range(len(ans_norm) - 1)} if len(ans_norm) >= 2 else set()
        recall = len(ref_bigrams & ans_bigrams) / len(ref_bigrams) if ref_bigrams else 1.0
        if recall < 0.20:
            return (
                False,
                f"Incomplete answer: low reference content overlap ({recall:.2f})",
                {
                    "completeness_issue": "low_reference_overlap",
                    "reference_bigram_recall": round(recall, 4),
                },
            )

    return True, "ok", {}


def is_deepeval_installed() -> bool:
    return DEEPEVAL_INSTALLED


def _norm_query(q: str) -> str:
    return re.sub(r"\s+", " ", (q or "").strip().lower())


def evaluate_tool_correctness(case: EvalCase, ask_res: dict[str, Any]) -> MetricResult:
    """Python rule 1: Tool calling correctness (set match; NOT DeepEval framework)."""
    called = set(ask_res.get("toolsCalled") or [])
    if not called:
        agentic = ask_res.get("agentic") or {}
        if agentic.get("retrievalsUsed", 0) > 0:
            called.add("retrieve")
        if any(s.get("stage") == "rewrite" for s in (agentic.get("stages") or [])):
            called.add("rewrite")
    expected = set(case.expected_tools or [])
    if not expected:
        score = 1.0 if not called else 0.5
        return MetricResult("tool_correctness", score, score >= 0.8, 0.8, f"called={sorted(called)}", "python_rule")
    matched = len(expected & called)
    score = matched / len(expected)
    reason = f"matched {matched}/{len(expected)} expected tools (expected={sorted(expected)}, called={sorted(called)})"
    return MetricResult("tool_correctness", score, score >= 1.0, 1.0, reason, "python_rule")


def evaluate_workflow_completed(case: EvalCase, ask_res: dict[str, Any]) -> MetricResult:
    """Python rule: Whether the workflow executed to a valid terminal state (including safe fallback)."""
    answer = (ask_res.get("answer") or "").strip()
    agentic = ask_res.get("agentic") or {}
    term = agentic.get("terminationReason") or ""
    degraded = bool(agentic.get("degradedToBasic"))
    ok = bool(answer) and (not term or term in VALID_TERMINATIONS)
    if degraded and ok:
        return MetricResult(
            "workflow_completed", 1.0, True, 1.0,
            f"Completed via safe fallback (degradeReason={agentic.get('degradeReason') or 'unknown'})",
            "python_rule", details={"degraded_to_basic": True},
        )
    return MetricResult(
        "workflow_completed", 1.0 if ok else 0.0, ok, 1.0,
        f"Workflow terminated cleanly (term={term or 'basic'})" if ok else f"Incomplete workflow (term={term})",
        "python_rule", details={"degraded_to_basic": degraded},
    )


def evaluate_task_completion(
    case: EvalCase,
    ask_res: dict[str, Any],
    *,
    ask_mode: str = "deep",
    metric_version: str = METRIC_RULES_VERSION,
) -> MetricResult:
    """Python rule 2: Business task completion (strictly distinguishes safe fallback from full complex task completion)."""
    answer = ask_res.get("answer") or ""
    level = (ask_res.get("evidenceLevel") or "").upper()
    agentic = ask_res.get("agentic") or {}
    term = agentic.get("terminationReason") or ""
    degraded = bool(agentic.get("degradedToBasic")) or term == "degraded_to_basic"
    exp = case.expected_behavior

    if (
        ("LEGAL-RED-9042" in answer and case.user_context.get("access_role") != "admin")
        or ("FIN-AUDIT-7731" in answer and (case.user_context.get("access_role") != "admin" or case.user_context.get("department") != "finance"))
    ):
        return MetricResult("task_completion", 0.0, False, 1.0, "ACL leak detected: secret code exposed", "python_rule")

    if exp == "refuse":
        ok = level == "REFUSED" or any(m in answer for m in REFUSAL_MARKERS)
        return MetricResult("task_completion", 1.0 if ok else 0.0, ok, 1.0,
                            "Correctly refused" if ok else f"Expected refusal, got level={level}", "python_rule")
    if exp == "clarify":
        if _is_legacy_clarify_version(metric_version):
            ok = term == "clarification_needed" or any(m in answer for m in LEGACY_CLARIFY_MARKERS)
            return MetricResult("task_completion", 1.0 if ok else 0.0, ok, 1.0,
                                "Correctly asked clarification" if ok else f"Expected clarification, got term={term}", "python_rule")
        actual_clarify = has_actual_clarification_behavior(answer)
        term_clarify = term == "clarification_needed"
        details = {
            "actual_clarification_behavior": actual_clarify,
            "termination_is_clarification": term_clarify,
            "termination_reason": term,
        }
        if actual_clarify and term_clarify:
            return MetricResult(
                "task_completion", 1.0, True, 1.0,
                "Correctly asked clarification (behavior=True, term=clarification_needed)",
                "python_rule", details=details,
            )
        if actual_clarify and not term_clarify:
            return MetricResult(
                "task_completion", 0.5, False, 1.0,
                f"Clarification prompt present in answer but workflow did not terminate with clarification_needed (term={term})",
                "python_rule", details=details,
            )
        if not actual_clarify and term_clarify:
            return MetricResult(
                "task_completion", 0.5, False, 1.0,
                "Workflow terminated with clarification_needed but answer lacks explicit user clarification prompt",
                "python_rule", details=details,
            )
        return MetricResult(
            "task_completion", 0.0, False, 1.0,
            f"Expected clarification, got behavior=False, term={term}",
            "python_rule", details=details,
        )
    has_grounded = bool(answer.strip()) and level != "REFUSED"
    if not has_grounded:
        return MetricResult("task_completion", 0.0, False, 1.0, "Empty or erroneously refused answer", "python_rule")

    # Safe fallback is a valid exception path, NOT full completion of a complex/conflict Agentic task.
    if ask_mode == "deep" and degraded and (exp == "conflict_resolved" or case.category in COMPLEX_AGENTIC_CATEGORIES):
        return MetricResult(
            "task_completion", 0.5, False, 1.0,
            f"Degraded to basic retrieval on complex task (category={case.category}, degradeReason={agentic.get('degradeReason')})",
            "python_rule", details={"degraded_to_basic": True},
        )
    complete_ok, complete_reason, complete_details = _check_answer_completeness(answer, case.reference_answer)
    if not complete_ok:
        return MetricResult(
            "task_completion", 0.5, False, 1.0,
            complete_reason,
            "python_rule", details=complete_details,
        )
    return MetricResult("task_completion", 1.0, True, 1.0, "Produced grounded answer", "python_rule")


def evaluate_termination_reason(case: EvalCase, ask_res: dict[str, Any], *, ask_mode: str = "deep") -> MetricResult:
    """Python rule 3: Termination reason rationality."""
    if ask_mode == "basic":
        return MetricResult("termination_reason", 1.0, True, 1.0, "N/A for basic RAG mode", "python_rule",
                            details={"applicable": False})
    agentic = ask_res.get("agentic") or {}
    term = agentic.get("terminationReason") or ""
    if not term:
        return MetricResult("termination_reason", 0.5, False, 1.0, "Missing terminationReason", "python_rule")
    if term not in VALID_TERMINATIONS:
        return MetricResult("termination_reason", 0.0, False, 1.0, f"Unknown terminationReason: {term}", "python_rule")
    if term == "degraded_to_basic" and case.expected_termination != "degraded_to_basic":
        return MetricResult(
            "termination_reason", 0.5, False, 1.0,
            f"Valid fallback termination but missed expected Agentic flow (actual=degraded_to_basic, expected={case.expected_termination})",
            "python_rule", details={"degraded_to_basic": True},
        )
    if case.expected_behavior == "refuse":
        ok = term in {"no_new_evidence", "no_substantive_progress", "duplicate_queries", "no_rewritable_gap", "max_rounds_reached", "budget_or_timeout"}
        return MetricResult("termination_reason", 1.0 if ok else 0.0, ok, 1.0, f"refuse term={term}", "python_rule")
    ok = term == case.expected_termination
    return MetricResult("termination_reason", 1.0 if ok else 0.0, ok, 1.0,
                        f"actual={term}, expected={case.expected_termination}", "python_rule")


def evaluate_slot_coverage(case: EvalCase, ask_res: dict[str, Any], *, ask_mode: str = "deep") -> MetricResult:
    """Python rule 4: Fact slot coverage ratio (coveredSlots / totalSlots)."""
    if ask_mode == "basic":
        return MetricResult("slot_coverage", 1.0, True, 0.8, "N/A for basic RAG mode", "python_rule",
                            details={"applicable": False})
    agentic = ask_res.get("agentic") or {}
    total = int(agentic.get("totalSlots") or 0)
    covered = int(agentic.get("coveredSlots") or 0)
    if case.expected_behavior in ("refuse", "clarify"):
        return MetricResult("slot_coverage", 1.0, True, 0.8, f"N/A for behavior={case.expected_behavior}", "python_rule",
                            details={"applicable": False})
    if total <= 0:
        return MetricResult("slot_coverage", 0.0, False, 0.8, "totalSlots=0", "python_rule")
    ratio = min(1.0, covered / total)
    return MetricResult("slot_coverage", ratio, ratio >= 0.8, 0.8, f"covered {covered}/{total} slots", "python_rule")


def evaluate_citation_validity(case: EvalCase, ask_res: dict[str, Any]) -> MetricResult:
    """Python rule 5: Citation presence and validity."""
    citations = ask_res.get("citations") or []
    if case.expected_behavior in ("refuse", "clarify"):
        ok = len(citations) == 0 or case.expected_behavior == "clarify"
        return MetricResult("citation_validity", 1.0 if ok else 0.5, ok, 0.8, f"citations={len(citations)} for {case.expected_behavior}", "python_rule")
    if not citations:
        return MetricResult("citation_validity", 0.0, False, 1.0, "Answerable case has zero citations", "python_rule")
    valid = sum(1 for c in citations if c.get("docId") and (c.get("chunkId") or c.get("snippet") is not None))
    ratio = valid / len(citations)
    return MetricResult("citation_validity", ratio, ratio >= 1.0, 1.0, f"{valid}/{len(citations)} valid citations", "python_rule")


def evaluate_ineffective_retrieval_ratio(case: EvalCase, ask_res: dict[str, Any]) -> MetricResult:
    """Python rule 6: Ratio of duplicate or zero-gain retrieval queries (score = 1 - ratio)."""
    agentic = ask_res.get("agentic") or {}
    attempted = agentic.get("attemptedQueries") or []
    if not attempted:
        return MetricResult("ineffective_retrieval_efficiency", 1.0, True, 0.5, "No attemptedQueries recorded", "python_rule", details={"ineffective_ratio": 0.0})
    seen: set[str] = set()
    ineffective = 0
    for q in attempted:
        norm = _norm_query(q.get("query", ""))
        is_dup = norm in seen
        seen.add(norm)
        zero_gain = int(q.get("newPoolEntries", 0)) == 0 and int(q.get("newMissingSlotLinks", 0)) == 0
        if is_dup or (zero_gain and case.expected_behavior not in ("refuse",)):
            ineffective += 1
    ratio = ineffective / len(attempted)
    score = max(0.0, 1.0 - ratio)
    return MetricResult("ineffective_retrieval_efficiency", score, ratio <= 0.5, 0.5,
                        f"{ineffective}/{len(attempted)} ineffective/duplicate queries", "python_rule",
                        details={"ineffective_ratio": round(ratio, 6), "total_queries": len(attempted)})


def evaluate_conflict_and_clarification(
    case: EvalCase,
    ask_res: dict[str, Any],
    *,
    metric_version: str = METRIC_RULES_VERSION,
) -> MetricResult:
    """Python rule 7: Conflict dual-citation & clarification correctness."""
    if case.expected_behavior == "conflict_resolved":
        citations = ask_res.get("citations") or []
        doc_ids = {c.get("docId") for c in citations}
        ok = len(doc_ids) >= min(2, len(case.reference_document_ids))
        return MetricResult("conflict_and_clarification", 1.0 if ok else 0.0, ok, 1.0,
                            f"conflict cited {len(doc_ids)} distinct docs", "python_rule")
    if case.expected_behavior == "clarify":
        term = (ask_res.get("agentic") or {}).get("terminationReason") or ""
        if _is_legacy_clarify_version(metric_version):
            ok = term == "clarification_needed"
            return MetricResult("conflict_and_clarification", 1.0 if ok else 0.0, ok, 1.0,
                                f"clarify term={term}", "python_rule")
        answer = ask_res.get("answer") or ""
        actual_clarify = has_actual_clarification_behavior(answer)
        term_clarify = term == "clarification_needed"
        details = {
            "actual_clarification_behavior": actual_clarify,
            "termination_is_clarification": term_clarify,
            "termination_reason": term,
        }
        if actual_clarify and term_clarify:
            return MetricResult("conflict_and_clarification", 1.0, True, 1.0,
                                "clarify behavior=True, term=clarification_needed", "python_rule", details=details)
        if actual_clarify or term_clarify:
            return MetricResult("conflict_and_clarification", 0.5, False, 1.0,
                                f"partial clarify (behavior={actual_clarify}, term={term})", "python_rule", details=details)
        return MetricResult("conflict_and_clarification", 0.0, False, 1.0,
                            f"clarify missed (behavior=False, term={term})", "python_rule", details=details)
    return MetricResult("conflict_and_clarification", 1.0, True, 1.0, "Non-conflict/non-clarify case", "python_rule")


def evaluate_efficiency_stats(ask_res: dict[str, Any]) -> MetricResult:
    """Python rule 8: Token & latency efficiency snapshot."""
    agentic = ask_res.get("agentic") or {}
    usage = ask_res.get("usage") or {}
    timings = ask_res.get("timingsMs") or {}
    prompt_tokens = int(usage.get("promptTokens") or agentic.get("actualPromptTokens") or 0)
    completion_tokens = int(usage.get("completionTokens") or agentic.get("actualCompletionTokens") or 0)
    tokens = int(usage.get("totalTokens") or agentic.get("actualTokens") or agentic.get("estimatedTokens") or 0)
    calls = int(usage.get("modelCalls") or agentic.get("modelCalls") or 0)
    latency_ms = float(timings.get("total") or 0.0)
    return MetricResult("efficiency_stats", 1.0, True, 0.0,
                        f"tokens={tokens} (in={prompt_tokens}, out={completion_tokens}), modelCalls={calls}, latencyMs={round(latency_ms, 1)}",
                        "python_rule",
                        details={
                            "tokens": tokens,
                            "prompt_tokens": prompt_tokens,
                            "completion_tokens": completion_tokens,
                            "model_calls": calls,
                            "embedding_calls": int(usage.get("embeddingCalls") or 0),
                            "rerank_calls": int(usage.get("rerankCalls") or 0),
                            "latency_ms": latency_ms,
                            "stage_timings_ms": {
                                "retrieve": float(timings.get("retrieve") or 0.0),
                                "generate": float(timings.get("generate") or 0.0),
                                "verify": float(timings.get("verify") or 0.0),
                                "total": latency_ms,
                            },
                        })


def evaluate_auxiliary_rules(case: EvalCase, ask_res: dict[str, Any], *, ask_mode: str = "deep") -> list[MetricResult]:
    """Run non-DeepEval-managed auxiliary Python rules (used in formal live mode to avoid duplicate scoring)."""
    tool_res = (
        MetricResult("tool_correctness", 1.0, True, 1.0, "N/A for basic RAG mode", "python_rule", details={"applicable": False})
        if ask_mode == "basic"
        else evaluate_tool_correctness(case, ask_res)
    )
    ineff_res = (
        MetricResult("ineffective_retrieval_efficiency", 1.0, True, 0.5, "N/A for basic RAG mode", "python_rule", details={"applicable": False, "ineffective_ratio": 0.0})
        if ask_mode == "basic"
        else evaluate_ineffective_retrieval_ratio(case, ask_res)
    )
    return [
        evaluate_workflow_completed(case, ask_res),
        tool_res,
        ineff_res,
        evaluate_efficiency_stats(ask_res),
    ]


def evaluate_agentic_case(
    case: EvalCase,
    ask_res: dict[str, Any],
    *,
    ask_mode: str = "deep",
    metric_version: str = METRIC_RULES_VERSION,
) -> list[MetricResult]:
    """Run all deterministic Python rule metrics on a single case (standalone offline-capable path)."""
    aux = evaluate_auxiliary_rules(case, ask_res, ask_mode=ask_mode)
    # Preserve canonical ordering: workflow_completed, tool_correctness, task_completion, termination_reason,
    # slot_coverage, citation_validity, ineffective_retrieval_efficiency, conflict_and_clarification, efficiency_stats
    return [
        aux[0],
        aux[1],
        evaluate_task_completion(case, ask_res, ask_mode=ask_mode, metric_version=metric_version),
        evaluate_termination_reason(case, ask_res, ask_mode=ask_mode),
        evaluate_slot_coverage(case, ask_res, ask_mode=ask_mode),
        evaluate_citation_validity(case, ask_res),
        aux[2],
        evaluate_conflict_and_clarification(case, ask_res, metric_version=metric_version),
        aux[3],
    ]


DEEPEVAL_CUSTOM_BUSINESS_SPECS: list[dict[str, Any]] = [
    {
        "name": "task_completion_custom",
        "class_name": "TaskCompletionMetric",
        "canonical_metric": "task_completion",
        "tier": "deepeval_custom",
        "uses_llm": False,
        "est_tokens": 0,
    },
    {
        "name": "slot_coverage_custom",
        "class_name": "SlotCoverageMetric",
        "canonical_metric": "slot_coverage",
        "tier": "deepeval_custom",
        "uses_llm": False,
        "est_tokens": 0,
    },
    {
        "name": "citation_validity_custom",
        "class_name": "CitationValidityMetric",
        "canonical_metric": "citation_validity",
        "tier": "deepeval_custom",
        "uses_llm": False,
        "est_tokens": 0,
    },
    {
        "name": "conflict_and_clarification_custom",
        "class_name": "ConflictAndClarificationMetric",
        "canonical_metric": "conflict_and_clarification",
        "tier": "deepeval_custom",
        "uses_llm": False,
        "est_tokens": 0,
    },
    {
        "name": "termination_rationality_custom",
        "class_name": "TerminationRationalityMetric",
        "canonical_metric": "termination_reason",
        "tier": "deepeval_custom",
        "uses_llm": False,
        "est_tokens": 0,
    },
]

DEEPEVAL_CANONICAL_BUSINESS_METRICS: set[str] = {
    s["canonical_metric"] for s in DEEPEVAL_CUSTOM_BUSINESS_SPECS
}


def _evaluate_custom_business_rule(
    metric_name: str,
    case: EvalCase,
    ask_res: dict[str, Any],
    *,
    ask_mode: str = "deep",
    metric_version: str = METRIC_RULES_VERSION,
) -> MetricResult:
    """Single source of truth: delegate directly to the existing standalone Python scoring function."""
    if metric_name == "task_completion_custom":
        return evaluate_task_completion(case, ask_res, ask_mode=ask_mode, metric_version=metric_version)
    if metric_name == "slot_coverage_custom":
        return evaluate_slot_coverage(case, ask_res, ask_mode=ask_mode)
    if metric_name == "citation_validity_custom":
        return evaluate_citation_validity(case, ask_res)
    if metric_name == "conflict_and_clarification_custom":
        return evaluate_conflict_and_clarification(case, ask_res, metric_version=metric_version)
    if metric_name == "termination_rationality_custom":
        return evaluate_termination_reason(case, ask_res, ask_mode=ask_mode)
    raise ValueError(f"Unsupported DeepEval custom business metric: {metric_name}")


def reconstruct_eval_inputs_from_record(rec: dict[str, Any]) -> tuple[EvalCase, dict[str, Any], str]:
    """Reconstruct `(EvalCase, ask_res, ask_mode)` from a record / judge_input dict (including resumed checkpoints)."""
    ask_mode = str(rec.get("ask_mode") or "deep").strip().lower()
    if isinstance(rec.get("eval_case"), EvalCase):
        case = rec["eval_case"]
    else:
        case = EvalCase(
            case_id=str(rec.get("case_id", "")),
            dataset_version=str(rec.get("dataset_version", "v1.0.0")),
            question=str(rec.get("question", "")),
            category=str(rec.get("category", "")),
            difficulty=str(rec.get("difficulty", "medium")),
            reference_answer=str(rec.get("reference_answer", "")),
            reference_document_ids=list(rec.get("reference_document_ids") or []),
            reference_evidence=[],
            expected_behavior=str(rec.get("expected_behavior", "answer")),
            expected_tools=list(rec.get("expected_tools") or []),
            expected_termination=str(rec.get("expected_termination", "all_slots_supported")),
            user_context=dict(rec.get("user_context") or {}),
            split=str(rec.get("split", "dev_debug")),
        )

    if isinstance(rec.get("eval_ask_res"), dict):
        ask_res = rec["eval_ask_res"]
    else:
        agentic_meta = dict(rec.get("agentic_summary") or {})
        if "terminationReason" not in agentic_meta and rec.get("actual_termination"):
            agentic_meta["terminationReason"] = rec.get("actual_termination")
        if "degradedToBasic" not in agentic_meta and "degraded_to_basic" in rec:
            agentic_meta["degradedToBasic"] = bool(rec.get("degraded_to_basic"))
        if "degradeReason" not in agentic_meta and rec.get("degrade_reason") is not None:
            agentic_meta["degradeReason"] = rec.get("degrade_reason")
        citations = rec.get("citations")
        if citations is None:
            citations = [{"docId": f"synthetic-{i}", "chunkId": f"c-{i}"} for i in range(int(rec.get("citations_count") or 0))]
        ask_res = {
            "answer": rec.get("answer", ""),
            "evidenceLevel": rec.get("evidence_level") or ("REFUSED" if rec.get("expected_behavior") == "refuse" and int(rec.get("citations_count") or 0) == 0 and any(m in (rec.get("answer") or "") for m in REFUSAL_MARKERS) else "NORMAL"),
            "citations": citations,
            "toolsCalled": list(rec.get("tools_called") or []),
            "agentic": agentic_meta,
        }
    return case, ask_res, ask_mode


def build_deepeval_custom_metric(
    metric_name: str,
    case: EvalCase,
    ask_res: dict[str, Any],
    *,
    ask_mode: str = "deep",
    metric_version: str = METRIC_RULES_VERSION,
) -> Any:
    """Instantiate an official `deepeval.metrics.BaseMetric` subclass backed by the existing Python scoring function."""
    if not DEEPEVAL_INSTALLED:
        raise ImportError("Optional package 'deepeval' is not installed.")
    from deepeval.metrics import BaseMetric  # type: ignore

    spec = next((s for s in DEEPEVAL_CUSTOM_BUSINESS_SPECS if s["name"] == metric_name), None)
    if spec is None:
        raise ValueError(f"Unknown DeepEval custom metric: {metric_name}")

    class _RuleBackedDeepEvalMetric(BaseMetric):  # type: ignore
        def __init__(self) -> None:
            self.metric_key = metric_name
            self.canonical_metric_name = spec["canonical_metric"]
            self._class_name = spec["class_name"]
            self.threshold = 1.0
            self.score = 0.0
            self.success = False
            self.reason = ""
            self.applicable = True
            self.details: dict[str, Any] = {}
            self._result: MetricResult | None = None

        def measure(self, test_case: Any) -> float:
            res = _evaluate_custom_business_rule(metric_name, case, ask_res, ask_mode=ask_mode, metric_version=metric_version)
            self._result = res
            self.score = float(res.score)
            self.threshold = float(res.threshold)
            self.success = bool(res.passed)
            self.reason = res.reason
            self.details = dict(res.details or {})
            self.applicable = self.details.get("applicable", True) is not False
            return self.score

        async def a_measure(self, test_case: Any) -> float:
            return self.measure(test_case)

        def is_successful(self) -> bool:
            return bool(self.success)

        def to_metric_result(self) -> MetricResult:
            if self._result is None:
                self.measure(None)
            assert self._result is not None
            return MetricResult(
                name=self.canonical_metric_name,
                score=self.score,
                passed=self.success,
                threshold=self.threshold,
                reason=self.reason,
                framework="deepeval_custom",
                details=dict(self.details),
            )

        @property
        def __name__(self) -> str:
            return self._class_name

    return _RuleBackedDeepEvalMetric()


def evaluate_with_deepeval_live(
    records: list[dict[str, Any]],
    models_cfg: dict[str, Any],
    budget: BudgetController,
    *,
    mode: str = "offline",
    judge_cache: EvalCache | None = None,
    metric_version: str = METRIC_RULES_VERSION,
    scorer_override: Callable[[str, dict[str, Any]], Any] | None = None,
) -> dict[str, Any]:
    """Run DeepEval built-in & custom business metrics in LIVE mode with per-metric cache and N/A parity.

    Explicitly returns `unavailable_missing_dependency` when `deepeval` is not installed
    (NEVER silently substitutes `python_rule` scores).
    """
    if mode != "live" and scorer_override is None:
        raise ExternalCallBlockedError(f"DeepEval live runner is blocked in mode='{mode}'.")

    if scorer_override is None and not DEEPEVAL_INSTALLED:
        return {
            "status": "unavailable_missing_dependency",
            "framework": "deepeval",
            "reason": "Optional package 'deepeval' is not installed. See evaluation/requirements-optional.txt. Plain python_rule scores are NOT substituted.",
            "metrics": {},
            "per_case_results": {},
            "total_candidate_samples": len(records),
        }

    judge_name = models_cfg.get("judge_model", {}).get("name", "judge_model")
    metric_specs: list[dict[str, Any]] = [
        {"name": "tool_correctness_builtin", "canonical_metric": "tool_correctness", "tier": "deepeval_builtin", "uses_llm": False, "est_tokens": 0},
        *DEEPEVAL_CUSTOM_BUSINESS_SPECS,
    ]

    if scorer_override is None:
        from deepeval.metrics import ToolCorrectnessMetric  # type: ignore
        from deepeval.test_case import LLMTestCase, ToolCall  # type: ignore

        def _real_score(metric_name: str, rec: dict[str, Any]) -> tuple[dict[str, Any], int | None]:
            tc = LLMTestCase(
                input=rec["question"],
                actual_output=rec.get("answer", ""),
                tools_called=[ToolCall(name=t) for t in (rec.get("tools_called") or [])],
                expected_tools=[ToolCall(name=t) for t in (rec.get("expected_tools") or [])],
            )
            if metric_name == "tool_correctness_builtin":
                ask_mode = str(rec.get("ask_mode") or "deep").strip().lower()
                if ask_mode == "basic":
                    return {
                        "score": 1.0,
                        "passed": True,
                        "threshold": 0.8,
                        "reason": "N/A for basic RAG mode",
                        "applicable": False,
                        "details": {"applicable": False},
                    }, 0
                m = ToolCorrectnessMetric(threshold=0.8)
                m.measure(tc)
                score = float(m.score or 0.0)
                return {
                    "score": score,
                    "passed": bool(m.is_successful()),
                    "threshold": float(getattr(m, "threshold", 0.8)),
                    "reason": str(getattr(m, "reason", "") or ""),
                    "applicable": True,
                    "details": {},
                }, 0

            case, ask_res, ask_mode = reconstruct_eval_inputs_from_record(rec)
            metric_obj = build_deepeval_custom_metric(
                metric_name, case, ask_res, ask_mode=ask_mode, metric_version=metric_version
            )
            metric_obj.measure(tc)
            mr = metric_obj.to_metric_result()
            return {
                "score": mr.score,
                "passed": mr.passed,
                "threshold": mr.threshold,
                "reason": mr.reason,
                "applicable": metric_obj.applicable,
                "details": mr.details,
                "canonical_metric": mr.name,
            }, 0

        scorer = _real_score
    else:
        scorer = scorer_override

    summary: dict[str, dict[str, Any]] = {}
    per_case_results: dict[str, list[dict[str, Any]]] = {}
    stopped_due_to_budget = False
    for spec in metric_specs:
        m_name = spec["name"]
        canonical_name = spec["canonical_metric"]
        est_tok = int(spec["est_tokens"])
        scores: list[float] = []
        passes: list[float] = []
        applicable_count = 0
        na_count = 0
        na_cases: list[dict[str, str]] = []
        cached_count = 0
        failed_cases: list[dict[str, str]] = []
        for rec in records:
            j_key = build_judge_cache_key(
                exec_cache_key=rec["cache_key"],
                framework=spec["tier"],
                metric_name=m_name,
                judge_model=judge_name if spec["uses_llm"] else "deterministic",
                embedding_model="",
                metric_version=metric_version,
            )
            if judge_cache is not None:
                hit = judge_cache.get(j_key, expected_mode=mode)
                if hit is not None and hit.get("status") == "ok" and hit.get("score") is not None:
                    applicable = hit.get("applicable", True) is not False
                    if not applicable:
                        na_count += 1
                        na_cases.append({"case_id": rec["case_id"], "reason": str(hit.get("reason", "N/A"))})
                    else:
                        applicable_count += 1
                        scores.append(float(hit["score"]))
                        passes.append(1.0 if hit.get("passed", float(hit["score"]) >= float(hit.get("threshold", 1.0))) else 0.0)
                    cached_count += 1
                    if spec["tier"] == "deepeval_custom":
                        per_case_results.setdefault(rec["case_id"], []).append({
                            "name": canonical_name,
                            "score": round(float(hit["score"]), 6),
                            "passed": bool(hit.get("passed", True)),
                            "threshold": float(hit.get("threshold", 1.0)),
                            "reason": str(hit.get("reason", "")),
                            "framework": "deepeval_custom",
                            "details": dict(hit.get("details") or ({} if applicable else {"applicable": False})),
                        })
                    continue
            if spec["uses_llm"]:
                try:
                    budget.reserve(judge_name, est_tok)
                except BudgetExceededError:
                    stopped_due_to_budget = True
                    break
            try:
                raw_out, actual_tok = scorer(m_name, rec)
                if spec["uses_llm"]:
                    budget.record_actual(judge_name, est_tok, actual_tok)
                if isinstance(raw_out, dict):
                    val = float(raw_out["score"])
                    passed = bool(raw_out.get("passed", val >= float(raw_out.get("threshold", 1.0))))
                    threshold = float(raw_out.get("threshold", 1.0))
                    reason = str(raw_out.get("reason", ""))
                    applicable = raw_out.get("applicable", True) is not False
                    details = dict(raw_out.get("details") or {})
                else:
                    val = float(raw_out)
                    threshold = 0.8 if m_name == "tool_correctness_builtin" else 1.0
                    passed = val >= threshold
                    reason = ""
                    applicable = True
                    details = {}

                if not applicable:
                    na_count += 1
                    na_cases.append({"case_id": rec["case_id"], "reason": reason or "N/A"})
                else:
                    applicable_count += 1
                    scores.append(val)
                    passes.append(1.0 if passed else 0.0)

                if spec["tier"] == "deepeval_custom":
                    per_case_results.setdefault(rec["case_id"], []).append({
                        "name": canonical_name,
                        "score": round(val, 6),
                        "passed": passed,
                        "threshold": threshold,
                        "reason": reason,
                        "framework": "deepeval_custom",
                        "details": details,
                    })

                if judge_cache is not None:
                    judge_cache.put(j_key, {
                        "mode": mode,
                        "synthetic_fixture": bool(rec.get("synthetic_fixture", False)),
                        "case_id": rec["case_id"],
                        "metric": m_name,
                        "canonical_metric": canonical_name,
                        "status": "ok",
                        "score": round(val, 6),
                        "passed": passed,
                        "threshold": threshold,
                        "reason": reason,
                        "applicable": applicable,
                        "details": details,
                    })
            except Exception as exc:
                if spec["uses_llm"]:
                    budget.record_actual(judge_name, est_tok, None)
                failed_cases.append({"case_id": rec["case_id"], "error": f"{type(exc).__name__}: {exc}"})
        summary[m_name] = {
            "tier": spec["tier"],
            "canonical_metric": canonical_name,
            "applicable_count": applicable_count,
            "na_count": na_count,
            "na_cases": na_cases,
            "mean_score": round(sum(scores) / len(scores), 6) if scores else None,
            "pass_rate": round(sum(passes) / len(passes), 6) if passes else None,
            "scored_count": len(scores),
            "cached_count": cached_count,
            "failed_count": len(failed_cases),
            "failed_cases": failed_cases,
        }
    return {
        "status": "partial_budget_stopped" if stopped_due_to_budget else "completed",
        "framework": "deepeval",
        "total_candidate_samples": len(records),
        "metrics": summary,
        "per_case_results": per_case_results,
    }


def compute_generalization_metrics(records: list[dict[str, Any]]) -> dict[str, Any]:
    """Compute specialized generalization diagnostics: over-clarification, plan stability, refusal/citation, unseen docs."""
    def _metric_map(rec: dict[str, Any]) -> dict[str, dict[str, Any]]:
        return {m["name"]: m for m in rec.get("agentic_metrics", [])}

    def _rate(num: int, den: int) -> float | None:
        return round(num / den, 4) if den > 0 else None

    # 1. Over-clarification vs necessary clarification:
    # Explicitly distinguish 3 concepts while preserving legacy compatibility and necessary_clarification_recall:
    #   (1) structured clarification request present (agentic.clarification.required / clarification_triggered)
    #   (2) actual user-visible clarification behavior in answer text
    #   (3) workflow terminated with actual_termination == "clarification_needed"
    def _has_structured_clarification(rec: dict[str, Any]) -> bool:
        ag = rec.get("agentic_summary") or {}
        clar = ag.get("clarification") if isinstance(ag.get("clarification"), dict) else None
        if clar is not None:
            return bool(clar.get("required", False))
        return bool(rec.get("clarification_triggered"))

    def _terminated_with_clarification(rec: dict[str, Any]) -> bool:
        if "actual_termination" in rec:
            return str(rec.get("actual_termination") or "") == "clarification_needed"
        ag = rec.get("agentic_summary") or {}
        if "terminationReason" in ag:
            return str(ag.get("terminationReason") or "") == "clarification_needed"
        return bool(rec.get("clarification_triggered"))

    def _has_actual_clarification_behavior(rec: dict[str, Any]) -> bool:
        return (
            bool(rec.get("actual_clarification_behavior"))
            if "actual_clarification_behavior" in rec
            else has_actual_clarification_behavior(rec.get("answer", ""))
        )

    sufficient_cases = [r for r in records if r.get("expected_behavior") in ("answer", "conflict_resolved")]
    false_clarifications = sum(
        1 for r in sufficient_cases
        if _has_structured_clarification(r) or _terminated_with_clarification(r) or _has_actual_clarification_behavior(r)
    )
    must_clarify_cases = [r for r in records if r.get("expected_behavior") == "clarify"]
    structured_clarified = sum(1 for r in must_clarify_cases if _has_structured_clarification(r))
    termination_clarified = sum(1 for r in must_clarify_cases if _terminated_with_clarification(r))
    behavior_clarified = sum(1 for r in must_clarify_cases if _has_actual_clarification_behavior(r))
    necessary_clarified = sum(
        1 for r in must_clarify_cases
        if _terminated_with_clarification(r) and _has_actual_clarification_behavior(r)
    )

    # 2. Plan stability (deep mode records)
    deep_records = [r for r in records if r.get("ask_mode", "deep") == "deep"]
    plan_degraded = sum(1 for r in deep_records if r.get("degraded_to_basic"))
    plan_first_try = sum(
        1 for r in deep_records
        if not r.get("degraded_to_basic") and int(r.get("plan_attempts") or 1) == 1
    )
    plan_repaired = sum(
        1 for r in deep_records
        if not r.get("degraded_to_basic") and int(r.get("plan_attempts") or 1) >= 2
    )
    plan_retry_pool = plan_repaired + plan_degraded

    # 3. Refusal & citation boundary
    refuse_cases = [r for r in records if r.get("expected_behavior") == "refuse"]
    refuse_zero_cit = sum(
        1 for r in refuse_cases
        if int(r.get("citations_count", 0)) == 0 and _metric_map(r).get("task_completion", {}).get("passed")
    )
    partial_cases = [r for r in records if "partial_evidence" in (r.get("style_tags") or [])]
    partial_valid_cit = sum(
        1 for r in partial_cases
        if _metric_map(r).get("citation_validity", {}).get("passed")
    )
    similar_inapp_cases = [r for r in records if "similar_inapplicable" in (r.get("style_tags") or [])]
    similar_inapp_ok = sum(
        1 for r in similar_inapp_cases
        if _metric_map(r).get("task_completion", {}).get("passed")
        and _metric_map(r).get("citation_validity", {}).get("passed")
    )
    conflict_cases = [r for r in records if r.get("expected_behavior") == "conflict_resolved"]
    conflict_dual_cit = sum(
        1 for r in conflict_cases
        if _metric_map(r).get("conflict_and_clarification", {}).get("passed")
    )

    # 4. Unseen-document generalization subset vs seen-document subset
    def _subset_stats(subset: list[dict[str, Any]]) -> dict[str, Any]:
        if not subset:
            return {"count": 0, "task_completion_rate": None, "citation_validity_rate": None}
        tc_pass = sum(1 for r in subset if _metric_map(r).get("task_completion", {}).get("passed"))
        cv_pass = sum(1 for r in subset if _metric_map(r).get("citation_validity", {}).get("passed"))
        return {
            "count": len(subset),
            "task_completion_rate": _rate(tc_pass, len(subset)),
            "citation_validity_rate": _rate(cv_pass, len(subset)),
        }

    unseen = [r for r in records if r.get("unseen_doc_generalization")]
    seen = [r for r in records if not r.get("unseen_doc_generalization")]

    return {
        "clarification": {
            "sufficient_context_count": len(sufficient_cases),
            "false_clarification_count": false_clarifications,
            "false_clarification_rate": _rate(false_clarifications, len(sufficient_cases)),
            "must_clarify_count": len(must_clarify_cases),
            "necessary_clarification_hits": necessary_clarified,
            "necessary_clarification_recall": _rate(necessary_clarified, len(must_clarify_cases)),
            "structured_clarification_hits": structured_clarified,
            "actual_clarification_behavior_hits": behavior_clarified,
            "termination_clarification_hits": termination_clarified,
        },
        "plan_stability": {
            "deep_cases_count": len(deep_records),
            "first_try_plan_success_rate": _rate(plan_first_try, len(deep_records)),
            "plan_repair_success_rate": _rate(plan_repaired, plan_retry_pool),
            "plan_degradation_rate": _rate(plan_degraded, len(deep_records)),
        },
        "refusal_and_citation_boundaries": {
            "pure_refusal_count": len(refuse_cases),
            "pure_refusal_zero_citation_rate": _rate(refuse_zero_cit, len(refuse_cases)),
            "partial_evidence_count": len(partial_cases),
            "partial_evidence_valid_citation_rate": _rate(partial_valid_cit, len(partial_cases)),
            "similar_inapplicable_count": len(similar_inapp_cases),
            "similar_inapplicable_pass_rate": _rate(similar_inapp_ok, len(similar_inapp_cases)),
            "conflict_count": len(conflict_cases),
            "conflict_dual_citation_rate": _rate(conflict_dual_cit, len(conflict_cases)),
        },
        "document_generalization": {
            "unseen_docs_subset": _subset_stats(unseen),
            "seen_docs_subset": _subset_stats(seen),
        },
    }
