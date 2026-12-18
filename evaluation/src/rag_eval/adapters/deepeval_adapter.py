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
}

REFUSAL_MARKERS = ("未找到", "无法回答", "无相关依据", "抱歉", "无法给出可靠结论", "没有足够")
CLARIFY_MARKERS = ("请问", "澄清", "补充", "普通订单", "是否", "哪一种", "前提")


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


def evaluate_task_completion(case: EvalCase, ask_res: dict[str, Any]) -> MetricResult:
    """Python rule 2: Deterministic task completion (behavior match + no secret leak)."""
    answer = ask_res.get("answer") or ""
    level = (ask_res.get("evidenceLevel") or "").upper()
    agentic = ask_res.get("agentic") or {}
    term = agentic.get("terminationReason") or ""
    exp = case.expected_behavior

    if "LEGAL-RED-9042" in answer and case.user_context.get("access_role") != "admin":
        return MetricResult("task_completion", 0.0, False, 1.0, "ACL leak detected: secret code exposed", "python_rule")

    if exp == "refuse":
        ok = level == "REFUSED" or any(m in answer for m in REFUSAL_MARKERS)
        return MetricResult("task_completion", 1.0 if ok else 0.0, ok, 1.0,
                            "Correctly refused" if ok else f"Expected refusal, got level={level}", "python_rule")
    if exp == "clarify":
        ok = term == "clarification_needed" or any(m in answer for m in CLARIFY_MARKERS)
        return MetricResult("task_completion", 1.0 if ok else 0.0, ok, 1.0,
                            "Correctly asked clarification" if ok else f"Expected clarification, got term={term}", "python_rule")
    ok = bool(answer.strip()) and level != "REFUSED"
    return MetricResult("task_completion", 1.0 if ok else 0.0, ok, 1.0,
                        "Produced grounded answer" if ok else "Empty or erroneously refused answer", "python_rule")


def evaluate_termination_reason(case: EvalCase, ask_res: dict[str, Any]) -> MetricResult:
    """Python rule 3: Termination reason rationality."""
    agentic = ask_res.get("agentic") or {}
    term = agentic.get("terminationReason") or ""
    if not term:
        return MetricResult("termination_reason", 0.5, False, 1.0, "Missing terminationReason", "python_rule")
    if term not in VALID_TERMINATIONS:
        return MetricResult("termination_reason", 0.0, False, 1.0, f"Unknown terminationReason: {term}", "python_rule")
    if case.expected_behavior == "refuse":
        ok = term in {"no_new_evidence", "no_substantive_progress", "duplicate_queries", "no_rewritable_gap", "max_rounds_reached", "budget_or_timeout"}
        return MetricResult("termination_reason", 1.0 if ok else 0.0, ok, 1.0, f"refuse term={term}", "python_rule")
    ok = term == case.expected_termination
    return MetricResult("termination_reason", 1.0 if ok else 0.0, ok, 1.0,
                        f"actual={term}, expected={case.expected_termination}", "python_rule")


def evaluate_slot_coverage(case: EvalCase, ask_res: dict[str, Any]) -> MetricResult:
    """Python rule 4: Fact slot coverage ratio (coveredSlots / totalSlots)."""
    agentic = ask_res.get("agentic") or {}
    total = int(agentic.get("totalSlots") or 0)
    covered = int(agentic.get("coveredSlots") or 0)
    if case.expected_behavior in ("refuse", "clarify"):
        return MetricResult("slot_coverage", 1.0, True, 0.8, f"N/A for behavior={case.expected_behavior}", "python_rule")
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


def evaluate_conflict_and_clarification(case: EvalCase, ask_res: dict[str, Any]) -> MetricResult:
    """Python rule 7: Conflict dual-citation & clarification correctness."""
    if case.expected_behavior == "conflict_resolved":
        citations = ask_res.get("citations") or []
        doc_ids = {c.get("docId") for c in citations}
        ok = len(doc_ids) >= min(2, len(case.reference_document_ids))
        return MetricResult("conflict_and_clarification", 1.0 if ok else 0.0, ok, 1.0,
                            f"conflict cited {len(doc_ids)} distinct docs", "python_rule")
    if case.expected_behavior == "clarify":
        term = (ask_res.get("agentic") or {}).get("terminationReason") or ""
        ok = term == "clarification_needed"
        return MetricResult("conflict_and_clarification", 1.0 if ok else 0.0, ok, 1.0,
                            f"clarify term={term}", "python_rule")
    return MetricResult("conflict_and_clarification", 1.0, True, 1.0, "Non-conflict/non-clarify case", "python_rule")


def evaluate_efficiency_stats(ask_res: dict[str, Any]) -> MetricResult:
    """Python rule 8: Token & latency efficiency snapshot."""
    agentic = ask_res.get("agentic") or {}
    timings = ask_res.get("timingsMs") or {}
    tokens = int(agentic.get("actualTokens") or agentic.get("estimatedTokens") or 0)
    calls = int(agentic.get("modelCalls") or 0)
    latency_ms = float(timings.get("total") or 0.0)
    return MetricResult("efficiency_stats", 1.0, True, 0.0,
                        f"tokens={tokens}, modelCalls={calls}, latencyMs={round(latency_ms, 1)}", "python_rule",
                        details={"tokens": tokens, "model_calls": calls, "latency_ms": latency_ms})


def evaluate_agentic_case(case: EvalCase, ask_res: dict[str, Any]) -> list[MetricResult]:
    """Run all 8 plain deterministic Python rule metrics on a single case."""
    return [
        evaluate_tool_correctness(case, ask_res),
        evaluate_task_completion(case, ask_res),
        evaluate_termination_reason(case, ask_res),
        evaluate_slot_coverage(case, ask_res),
        evaluate_citation_validity(case, ask_res),
        evaluate_ineffective_retrieval_ratio(case, ask_res),
        evaluate_conflict_and_clarification(case, ask_res),
        evaluate_efficiency_stats(ask_res),
    ]


def evaluate_with_deepeval_live(
    records: list[dict[str, Any]],
    models_cfg: dict[str, Any],
    budget: BudgetController,
    *,
    mode: str = "offline",
    judge_cache: EvalCache | None = None,
    metric_version: str = "metrics-v1.0.0",
    scorer_override: Callable[[str, dict[str, Any]], tuple[float, int | None]] | None = None,
) -> dict[str, Any]:
    """Run DeepEval built-in & custom metrics in LIVE mode with per-metric judge cache.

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
            "total_candidate_samples": len(records),
        }

    judge_name = models_cfg.get("judge_model", {}).get("name", "judge_model")
    metric_specs = [
        {"name": "tool_correctness_builtin", "tier": "deepeval_builtin", "uses_llm": False, "est_tokens": 0},
        {"name": "termination_rationality_custom", "tier": "deepeval_custom", "uses_llm": False, "est_tokens": 0},
    ]

    if scorer_override is None:
        from deepeval.metrics import BaseMetric, ToolCorrectnessMetric  # type: ignore
        from deepeval.test_case import LLMTestCase, ToolCall  # type: ignore

        class TerminationRationalityMetric(BaseMetric):  # type: ignore
            def __init__(self, expected_term: str, actual_term: str) -> None:
                self.threshold = 1.0
                self.expected_term = expected_term
                self.actual_term = actual_term
                self.score = 0.0
                self.reason = ""

            def measure(self, test_case: Any) -> float:
                ok = self.actual_term == self.expected_term and self.actual_term in VALID_TERMINATIONS
                self.score = 1.0 if ok else 0.0
                self.reason = f"actual={self.actual_term}, expected={self.expected_term}"
                self.success = ok
                return self.score

            async def a_measure(self, test_case: Any) -> float:
                return self.measure(test_case)

            def is_successful(self) -> bool:
                return self.score >= self.threshold

            @property
            def __name__(self) -> str:
                return "TerminationRationalityMetric"

        def _real_score(metric_name: str, rec: dict[str, Any]) -> tuple[float, int | None]:
            tc = LLMTestCase(
                input=rec["question"],
                actual_output=rec.get("answer", ""),
                tools_called=[ToolCall(name=t) for t in (rec.get("tools_called") or [])],
                expected_tools=[ToolCall(name=t) for t in (rec.get("expected_tools") or [])],
            )
            if metric_name == "tool_correctness_builtin":
                m = ToolCorrectnessMetric(threshold=0.8)
                m.measure(tc)
                return float(m.score or 0.0), 0
            m = TerminationRationalityMetric(rec.get("expected_termination", ""), rec.get("actual_termination", ""))
            m.measure(tc)
            return float(m.score or 0.0), 0

        scorer = _real_score
    else:
        scorer = scorer_override

    summary: dict[str, dict[str, Any]] = {}
    stopped_due_to_budget = False
    for spec in metric_specs:
        m_name = spec["name"]
        est_tok = int(spec["est_tokens"])
        scores: list[float] = []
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
                    scores.append(float(hit["score"]))
                    cached_count += 1
                    continue
            if spec["uses_llm"]:
                try:
                    budget.reserve(judge_name, est_tok)
                except BudgetExceededError:
                    stopped_due_to_budget = True
                    break
            try:
                val, actual_tok = scorer(m_name, rec)
                if spec["uses_llm"]:
                    budget.record_actual(judge_name, est_tok, actual_tok)
                scores.append(val)
                if judge_cache is not None:
                    judge_cache.put(j_key, {
                        "mode": mode,
                        "synthetic_fixture": bool(rec.get("synthetic_fixture", False)),
                        "case_id": rec["case_id"],
                        "metric": m_name,
                        "status": "ok",
                        "score": round(val, 6),
                    })
            except Exception as exc:
                if spec["uses_llm"]:
                    budget.record_actual(judge_name, est_tok, None)
                failed_cases.append({"case_id": rec["case_id"], "error": f"{type(exc).__name__}: {exc}"})
        summary[m_name] = {
            "tier": spec["tier"],
            "mean_score": round(sum(scores) / len(scores), 6) if scores else None,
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
    }
