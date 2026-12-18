"""Official RAGAS 0.2.x adapter with per-sample / per-metric judge cache and independent retry.

Verified against RAGAS official API:
  - ragas.dataset_schema.SingleTurnSample
  - ragas.metrics: Faithfulness, ResponseRelevancy, LLMContextPrecisionWithReference, LLMContextRecall
  - ragas.llms.LangchainLLMWrapper / ragas.embeddings.LangchainEmbeddingsWrapper (OpenAI-compatible via langchain_openai)
"""
from __future__ import annotations

import os
import threading
from typing import Any, Callable

from ..budget import BudgetController, BudgetExceededError, ExternalCallBlockedError
from ..cache import EvalCache, build_judge_cache_key


def is_ragas_metric_applicable(metric_name: str, rec: dict[str, Any]) -> tuple[bool, str]:
    """Determine whether a RAGAS metric is semantically applicable to a sample (N/A != pass)."""
    behavior = (rec.get("expected_behavior") or "answer").strip().lower()
    has_gold = bool(rec.get("has_gold_docs", True))
    ref_ans = (rec.get("reference_answer") or "").strip()

    if behavior in ("refuse", "clarify"):
        if metric_name == "answer_relevancy":
            return False, f"N/A for expected_behavior={behavior} (refusal/clarification does not invert to original query)"
        if metric_name == "faithfulness":
            return False, f"N/A for expected_behavior={behavior} (no factual claim grounding expected)"
        if metric_name in ("context_precision", "context_recall"):
            return False, f"N/A for expected_behavior={behavior} (no gold retrieval context required)"

    if metric_name in ("context_precision", "context_recall"):
        if not has_gold:
            return False, "N/A because sample has no gold reference documents"
        if not ref_ans:
            return False, "N/A because sample has empty reference_answer"

    return True, "applicable"


def _extract_langchain_usage(response: Any) -> tuple[int, int, int]:
    """Extract (prompt_tokens, completion_tokens, total_tokens) from LangChain LLMResult if exposed."""
    prompt = 0
    completion = 0
    total = 0
    llm_output = getattr(response, "llm_output", None)
    if isinstance(llm_output, dict):
        usage = llm_output.get("token_usage") or llm_output.get("usage") or {}
        if isinstance(usage, dict):
            prompt = int(usage.get("prompt_tokens") or usage.get("input_tokens") or 0)
            completion = int(usage.get("completion_tokens") or usage.get("output_tokens") or 0)
            total = int(usage.get("total_tokens") or (prompt + completion))
    if total == 0:
        generations = getattr(response, "generations", None) or []
        for gen_list in generations:
            for gen in gen_list:
                msg = getattr(gen, "message", None)
                meta = getattr(msg, "usage_metadata", None) if msg is not None else None
                if isinstance(meta, dict):
                    p = int(meta.get("input_tokens") or meta.get("prompt_tokens") or 0)
                    c = int(meta.get("output_tokens") or meta.get("completion_tokens") or 0)
                    t = int(meta.get("total_tokens") or (p + c))
                    prompt += p
                    completion += c
                    total += t
    return prompt, completion, total


class _UsageAccumulator:
    """Thread-safe per-call usage accumulator fed by LangChain BaseCallbackHandler."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self.prompt_tokens = 0
        self.completion_tokens = 0
        self.total_tokens = 0
        self.calls = 0

    def reset(self) -> None:
        with self._lock:
            self.prompt_tokens = 0
            self.completion_tokens = 0
            self.total_tokens = 0
            self.calls = 0

    def add(self, prompt: int, completion: int, total: int) -> None:
        with self._lock:
            self.calls += 1
            self.prompt_tokens += max(0, prompt)
            self.completion_tokens += max(0, completion)
            self.total_tokens += max(0, total)

    def snapshot(self) -> tuple[int, int, int, int]:
        with self._lock:
            return self.prompt_tokens, self.completion_tokens, self.total_tokens, self.calls

RAGAS_METRIC_SPECS: list[dict[str, Any]] = [
    {
        "name": "faithfulness",
        "class": "ragas.metrics.Faithfulness",
        "inputs": ["user_input", "response", "retrieved_contexts"],
        "requires_llm": True,
        "requires_embeddings": False,
        "requires_reference": False,
        "est_tokens_per_sample": 750,
    },
    {
        "name": "answer_relevancy",
        "class": "ragas.metrics.ResponseRelevancy",
        "inputs": ["user_input", "response"],
        "requires_llm": True,
        "requires_embeddings": True,
        "requires_reference": False,
        "est_tokens_per_sample": 850,
    },
    {
        "name": "context_precision",
        "class": "ragas.metrics.LLMContextPrecisionWithReference",
        "inputs": ["user_input", "retrieved_contexts", "reference"],
        "requires_llm": True,
        "requires_embeddings": False,
        "requires_reference": True,
        "est_tokens_per_sample": 750,
    },
    {
        "name": "context_recall",
        "class": "ragas.metrics.LLMContextRecall",
        "inputs": ["user_input", "retrieved_contexts", "reference"],
        "requires_llm": True,
        "requires_embeddings": False,
        "requires_reference": True,
        "est_tokens_per_sample": 750,
    },
]


def is_ragas_installed() -> bool:
    try:
        import ragas  # noqa: F401
        import langchain_openai  # noqa: F401
        return True
    except ImportError:
        return False


def evaluate_with_ragas(
    records: list[dict[str, Any]],
    models_cfg: dict[str, Any],
    budget: BudgetController,
    *,
    mode: str = "offline",
    judge_cache: EvalCache | None = None,
    metric_version: str = "metrics-v1.0.0",
    scorer_override: Callable[[str, dict[str, Any]], tuple[float, int | None]] | None = None,
) -> dict[str, Any]:
    """Run RAGAS per-sample and per-metric with judge cache, single-metric retry, and scored counts.

    `scorer_override` is strictly for offline unit tests (returns `(score, actual_tokens_or_none)`).
    """
    if mode != "live" and scorer_override is None:
        raise ExternalCallBlockedError(f"RAGAS requires LLM/Embedding calls and is blocked in mode='{mode}'.")

    judge_cfg = models_cfg.get("judge_model", {})
    emb_cfg = models_cfg.get("embedding_model", {})
    judge_name = judge_cfg.get("name", "judge_model")
    emb_name = emb_cfg.get("name", "embedding_model")

    metric_objs: dict[str, Any] = {}
    usage_acc = _UsageAccumulator()
    if scorer_override is None:
        if not is_ragas_installed():
            return {
                "status": "unavailable_missing_dependency",
                "framework": "ragas",
                "reason": "Optional packages (ragas, langchain-openai) are not installed. See evaluation/requirements-optional.txt.",
                "metrics": {},
                "total_candidate_samples": len(records),
            }
        from langchain_core.callbacks import BaseCallbackHandler
        from langchain_openai import ChatOpenAI, OpenAIEmbeddings
        from ragas.dataset_schema import SingleTurnSample
        from ragas.embeddings import LangchainEmbeddingsWrapper
        from ragas.llms import LangchainLLMWrapper
        from ragas.metrics import (
            Faithfulness,
            LLMContextPrecisionWithReference,
            LLMContextRecall,
            ResponseRelevancy,
        )

        class _JudgeUsageCallback(BaseCallbackHandler):
            def on_llm_end(self, response: Any, **kwargs: Any) -> None:
                p, c, t = _extract_langchain_usage(response)
                usage_acc.add(p, c, t)

        judge_key = os.environ.get(judge_cfg.get("api_key_env", "RAG_EVAL_JUDGE_API_KEY"), "")
        judge_url = os.environ.get(judge_cfg.get("base_url_env", "RAG_EVAL_JUDGE_BASE_URL"), "")
        emb_key = os.environ.get(emb_cfg.get("api_key_env", "RAG_EVAL_EMBED_API_KEY"), "") or judge_key
        emb_url = os.environ.get(emb_cfg.get("base_url_env", "RAG_EVAL_EMBED_BASE_URL"), "") or judge_url
        if not judge_key:
            raise RuntimeError("Missing judge model API key environment variable for LIVE RAGAS run.")

        llm = LangchainLLMWrapper(
            ChatOpenAI(
                model=judge_name,
                api_key=judge_key,
                base_url=judge_url or None,
                temperature=0,
                callbacks=[_JudgeUsageCallback()],
                extra_body={"enable_thinking": False} if judge_cfg.get("disable_thinking") else None,
            )
        )
        embeddings = LangchainEmbeddingsWrapper(
            OpenAIEmbeddings(
                model=emb_name,
                api_key=emb_key,
                base_url=emb_url or None,
                check_embedding_ctx_length=False,
            )
        )
        metric_objs = {
            "faithfulness": Faithfulness(llm=llm),
            "answer_relevancy": ResponseRelevancy(llm=llm, embeddings=embeddings),
            "context_precision": LLMContextPrecisionWithReference(llm=llm),
            "context_recall": LLMContextRecall(llm=llm),
        }

        def _real_score(metric_name: str, rec: dict[str, Any]) -> tuple[float, Any]:
            usage_acc.reset()
            sample = SingleTurnSample(
                user_input=rec["question"],
                response=rec["answer"],
                retrieved_contexts=rec.get("retrieved_contexts") or [],
                reference=rec.get("reference_answer", ""),
            )
            val = float(metric_objs[metric_name].single_turn_score(sample))
            p_tok, c_tok, t_tok, subcalls = usage_acc.snapshot()
            if t_tok > 0:
                return val, {"input_tokens": p_tok, "output_tokens": c_tok, "total_tokens": t_tok, "subcalls": subcalls}
            return val, None

        scorer = _real_score
    else:
        scorer = scorer_override

    summary: dict[str, dict[str, Any]] = {}
    stopped_due_to_budget = False
    for spec in RAGAS_METRIC_SPECS:
        m_name = spec["name"]
        est_tok = int(spec["est_tokens_per_sample"])
        scores: list[float] = []
        applicable_count = 0
        na_count = 0
        na_cases: list[dict[str, str]] = []
        cached_count = 0
        failed_cases: list[dict[str, str]] = []
        for rec in records:
            applicable, na_reason = is_ragas_metric_applicable(m_name, rec)
            if not applicable:
                na_count += 1
                na_cases.append({"case_id": rec["case_id"], "reason": na_reason})
                continue
            applicable_count += 1
            j_key = build_judge_cache_key(
                exec_cache_key=rec["cache_key"],
                framework="ragas",
                metric_name=m_name,
                judge_model=judge_name,
                embedding_model=emb_name if spec["requires_embeddings"] else "",
                metric_version=metric_version,
            )
            if judge_cache is not None:
                hit = judge_cache.get(j_key, expected_mode=mode)
                if hit is not None and hit.get("status") == "ok" and hit.get("score") is not None:
                    scores.append(float(hit["score"]))
                    cached_count += 1
                    budget.record_cache_hit("judge_llm")
                    continue
            try:
                budget.reserve(judge_name, est_tok)
                if spec["requires_embeddings"]:
                    budget.reserve(emb_name, 150)
            except BudgetExceededError:
                stopped_due_to_budget = True
                break
            try:
                val, usage_info = scorer(m_name, rec)
                if isinstance(usage_info, dict):
                    budget.record_actual(
                        judge_name,
                        est_tok,
                        usage_info.get("total_tokens"),
                        input_tokens=usage_info.get("input_tokens"),
                        output_tokens=usage_info.get("output_tokens"),
                        role="judge_llm",
                        actual_subcalls=int(usage_info.get("subcalls") or 1),
                    )
                else:
                    budget.record_actual(judge_name, est_tok, usage_info, role="judge_llm")
                if spec["requires_embeddings"]:
                    # LangChain OpenAIEmbeddings does not expose embedding token usage; mark explicitly unavailable.
                    budget.record_actual(emb_name, 150, None, role="judge_embedding")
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
                budget.record_actual(judge_name, est_tok, None, role="judge_llm", failed=True)
                failed_cases.append({"case_id": rec["case_id"], "error": f"{type(exc).__name__}: {exc}"})
        summary[m_name] = {
            "mean_score": round(sum(scores) / len(scores), 6) if scores else None,
            "applicable_count": applicable_count,
            "na_count": na_count,
            "na_cases": na_cases,
            "scored_count": len(scores),
            "cached_count": cached_count,
            "failed_count": len(failed_cases),
            "failed_cases": failed_cases,
        }
    return {
        "status": "partial_budget_stopped" if stopped_due_to_budget else "completed",
        "framework": "ragas",
        "judge_model": judge_name,
        "total_candidate_samples": len(records),
        "metrics": summary,
        "third_party_usage_note": (
            "RAGAS judge LLM token usage is captured via LangChain BaseCallbackHandler.on_llm_end when exposed by the provider; "
            "calls whose provider/wrapper hides usage (e.g. OpenAIEmbeddings) are explicitly counted in unavailable_usage_calls "
            "and never fabricated as actual consumption."
        ),
    }
