"""Official RAGAS 0.2.x adapter with per-sample / per-metric judge cache and independent retry.

Verified against RAGAS official API:
  - ragas.dataset_schema.SingleTurnSample
  - ragas.metrics: Faithfulness, ResponseRelevancy, LLMContextPrecisionWithReference, LLMContextRecall
  - ragas.llms.LangchainLLMWrapper / ragas.embeddings.LangchainEmbeddingsWrapper (OpenAI-compatible via langchain_openai)
"""
from __future__ import annotations

import os
from typing import Any, Callable

from ..budget import BudgetController, BudgetExceededError, ExternalCallBlockedError
from ..cache import EvalCache, build_judge_cache_key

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
    if scorer_override is None:
        if not is_ragas_installed():
            return {
                "status": "unavailable_missing_dependency",
                "framework": "ragas",
                "reason": "Optional packages (ragas, langchain-openai) are not installed. See evaluation/requirements-optional.txt.",
                "metrics": {},
                "total_candidate_samples": len(records),
            }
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

        judge_key = os.environ.get(judge_cfg.get("api_key_env", "RAG_EVAL_JUDGE_API_KEY"), "")
        judge_url = os.environ.get(judge_cfg.get("base_url_env", "RAG_EVAL_JUDGE_BASE_URL"), "")
        emb_key = os.environ.get(emb_cfg.get("api_key_env", "RAG_EVAL_EMBED_API_KEY"), "") or judge_key
        emb_url = os.environ.get(emb_cfg.get("base_url_env", "RAG_EVAL_EMBED_BASE_URL"), "") or judge_url
        if not judge_key:
            raise RuntimeError("Missing judge model API key environment variable for LIVE RAGAS run.")

        llm = LangchainLLMWrapper(
            ChatOpenAI(model=judge_name, api_key=judge_key, base_url=judge_url or None, temperature=0)
        )
        embeddings = LangchainEmbeddingsWrapper(
            OpenAIEmbeddings(model=emb_name, api_key=emb_key, base_url=emb_url or None)
        )
        metric_objs = {
            "faithfulness": Faithfulness(llm=llm),
            "answer_relevancy": ResponseRelevancy(llm=llm, embeddings=embeddings),
            "context_precision": LLMContextPrecisionWithReference(llm=llm),
            "context_recall": LLMContextRecall(llm=llm),
        }

        def _real_score(metric_name: str, rec: dict[str, Any]) -> tuple[float, int | None]:
            sample = SingleTurnSample(
                user_input=rec["question"],
                response=rec["answer"],
                retrieved_contexts=rec.get("retrieved_contexts") or [],
                reference=rec.get("reference_answer", ""),
            )
            val = float(metric_objs[metric_name].single_turn_score(sample))
            # RAGAS single_turn_score hides internal LLM call token headers unless intercepted at HTTP/callback layer.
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
        cached_count = 0
        failed_cases: list[dict[str, str]] = []
        for rec in records:
            if spec["requires_reference"] and not (rec.get("reference_answer") or "").strip():
                continue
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
                    continue
            try:
                budget.reserve(judge_name, est_tok)
                if spec["requires_embeddings"]:
                    budget.reserve(emb_name, 150)
            except BudgetExceededError:
                stopped_due_to_budget = True
                break
            try:
                val, actual_tok = scorer(m_name, rec)
                budget.record_actual(judge_name, est_tok, actual_tok)
                if spec["requires_embeddings"]:
                    budget.record_actual(emb_name, 150, None)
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
                budget.record_actual(judge_name, est_tok, None)
                failed_cases.append({"case_id": rec["case_id"], "error": f"{type(exc).__name__}: {exc}"})
        summary[m_name] = {
            "mean_score": round(sum(scores) / len(scores), 6) if scores else None,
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
            "RAGAS single_turn_score performs internal LLM calls; when actual token counts are not "
            "exposed, untracked_third_party_calls is incremented and heuristic estimates remain reserved."
        ),
    }
