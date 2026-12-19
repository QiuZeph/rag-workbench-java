"""Official RAGAS 0.2.x adapter with per-sample / per-metric judge cache and independent retry.

Verified against RAGAS official API:
  - ragas.dataset_schema.SingleTurnSample
  - ragas.metrics: Faithfulness, ResponseRelevancy, LLMContextPrecisionWithReference, LLMContextRecall
  - ragas.llms.LangchainLLMWrapper / ragas.embeddings.LangchainEmbeddingsWrapper (OpenAI-compatible via langchain_openai)
"""
from __future__ import annotations

import json
import os
import re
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


_CODE_FENCE_RE = re.compile(r"^\s*```(?:json)?\s*(.*?)\s*```\s*$", re.DOTALL | re.IGNORECASE)


def _escape_unescaped_inner_quotes(text: str) -> str:
    """Repair unescaped ASCII double quotes inside JSON string values without altering semantics."""
    out: list[str] = []
    n = len(text)
    in_string = False
    escaped = False
    i = 0
    while i < n:
        ch = text[i]
        if not in_string:
            if ch == '"':
                in_string = True
            out.append(ch)
            i += 1
            continue

        if escaped:
            out.append(ch)
            escaped = False
            i += 1
            continue

        if ch == "\\":
            out.append(ch)
            escaped = True
            i += 1
            continue

        if ch == '"':
            # Look ahead past whitespace to decide whether this quote closes the JSON string.
            j = i + 1
            while j < n and text[j] in " \t\r\n":
                j += 1
            if j >= n:
                in_string = False
                out.append(ch)
            else:
                nxt = text[j]
                if nxt in (":", "}", "]"):
                    in_string = False
                    out.append(ch)
                elif nxt == ",":
                    # A real string terminator before ',' is followed by another JSON value/key or container end.
                    k = j + 1
                    while k < n and text[k] in " \t\r\n":
                        k += 1
                    if k < n and (text[k] in ('"', "{", "[", "}", "]", "-") or text[k].isdigit() or text[k:k + 4] in ("true", "null") or text[k:k + 5] == "false"):
                        in_string = False
                        out.append(ch)
                    else:
                        out.append('\\"')
                else:
                    out.append('\\"')
            i += 1
            continue

        out.append(ch)
        i += 1
    return "".join(out)


def repair_malformed_judge_json(raw_text: str) -> tuple[str, bool]:
    """Attempt strictly syntactic JSON repair for judge LLM output (fences / unescaped inner quotes).

    Returns `(possibly_repaired_text, was_repaired)`. Never modifies valid JSON or alters semantic fields;
    if repaired text still fails `json.loads`, returns `(raw_text, False)` untouched.
    """
    if not isinstance(raw_text, str):
        return raw_text, False
    stripped = raw_text.strip()
    if not stripped:
        return raw_text, False

    candidate = stripped
    fenced = _CODE_FENCE_RE.match(stripped)
    if fenced:
        candidate = fenced.group(1).strip()

    if not (candidate.startswith("{") or candidate.startswith("[")):
        return raw_text, False

    # Already valid JSON (or only wrapped in markdown code fences).
    try:
        json.loads(candidate)
        if candidate != raw_text:
            return candidate, True
        return raw_text, False
    except json.JSONDecodeError:
        pass

    repaired = _escape_unescaped_inner_quotes(candidate)
    try:
        json.loads(repaired)
        return repaired, True
    except json.JSONDecodeError:
        return raw_text, False


def classify_ragas_exception(exc: Exception) -> str:
    """Explicitly distinguish judge output parsing failures from runtime/provider failures."""
    cls_name = type(exc).__name__.lower()
    msg = str(exc).lower()
    parse_signals = (
        "outputparserexception",
        "jsondecodeerror",
        "validationerror",
        "invalid json output",
        "output_parsing_failure",
        "failed to parse",
    )
    if any(sig in cls_name or sig in msg for sig in parse_signals):
        return "parse_failure"
    return "runtime_failure"


class _UsageAccumulator:
    """Thread-safe per-call usage accumulator fed by LangChain BaseCallbackHandler."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self.prompt_tokens = 0
        self.completion_tokens = 0
        self.total_tokens = 0
        self.calls = 0
        self.json_repairs = 0

    def reset(self) -> None:
        with self._lock:
            self.prompt_tokens = 0
            self.completion_tokens = 0
            self.total_tokens = 0
            self.calls = 0
            self.json_repairs = 0

    def add(self, prompt: int, completion: int, total: int) -> None:
        with self._lock:
            self.calls += 1
            self.prompt_tokens += max(0, prompt)
            self.completion_tokens += max(0, completion)
            self.total_tokens += max(0, total)

    def record_json_repair(self) -> None:
        with self._lock:
            self.json_repairs += 1

    def snapshot(self) -> tuple[int, int, int, int, int]:
        with self._lock:
            return self.prompt_tokens, self.completion_tokens, self.total_tokens, self.calls, self.json_repairs

RAGAS_METRIC_SPECS: list[dict[str, Any]] = [
    {
        "name": "faithfulness",
        "class": "ragas.metrics.Faithfulness",
        "inputs": ["user_input", "response", "generation_contexts"],
        "context_field": "generation_contexts",
        "requires_llm": True,
        "requires_embeddings": False,
        "requires_reference": False,
        "est_tokens_per_sample": 750,
    },
    {
        "name": "answer_relevancy",
        "class": "ragas.metrics.ResponseRelevancy",
        "inputs": ["user_input", "response"],
        "context_field": None,
        "requires_llm": True,
        "requires_embeddings": True,
        "requires_reference": False,
        "est_tokens_per_sample": 850,
    },
    {
        "name": "context_precision",
        "class": "ragas.metrics.LLMContextPrecisionWithReference",
        "inputs": ["user_input", "retrieved_contexts", "reference"],
        "context_field": "retrieved_contexts",
        "requires_llm": True,
        "requires_embeddings": False,
        "requires_reference": True,
        "est_tokens_per_sample": 750,
    },
    {
        "name": "context_recall",
        "class": "ragas.metrics.LLMContextRecall",
        "inputs": ["user_input", "retrieved_contexts", "reference"],
        "context_field": "retrieved_contexts",
        "requires_llm": True,
        "requires_embeddings": False,
        "requires_reference": True,
        "est_tokens_per_sample": 750,
    },
]


def resolve_ragas_contexts(metric_name: str, rec: dict[str, Any]) -> list[str]:
    """Separate final answer generation context (used by Faithfulness) from base retrieval context (used by CP/CR).

    Strictly distinguishes:
      - `generation_contexts` explicitly present (including empty list `[]`): NEVER falls back to `retrieved_contexts`.
      - `generation_contexts` key absent or `None` (legacy historical records): preserves compatibility by falling back to `retrieved_contexts`.
    """
    if metric_name == "faithfulness":
        if "generation_contexts" in rec and rec["generation_contexts"] is not None:
            gen = rec["generation_contexts"]
            if isinstance(gen, list):
                return [str(x) for x in gen if str(x).strip()]
            return []
    ret = rec.get("retrieved_contexts") or []
    return [str(x) for x in ret if str(x).strip()]


def is_explicitly_missing_generation_context(rec: dict[str, Any]) -> bool:
    """Return True iff `generation_contexts` is explicitly present on `rec` yet empty (no fallback allowed)."""
    if "generation_contexts" not in rec or rec["generation_contexts"] is None:
        return False
    gen = rec["generation_contexts"]
    if not isinstance(gen, list):
        return True
    return not any(str(x).strip() for x in gen)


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

        def _sanitize_chat_result(chat_result: Any) -> Any:
            for gen in getattr(chat_result, "generations", None) or []:
                msg = getattr(gen, "message", None)
                content = getattr(msg, "content", None) if msg is not None else None
                if isinstance(content, str):
                    repaired, changed = repair_malformed_judge_json(content)
                    if changed:
                        msg.content = repaired
                        if hasattr(gen, "text"):
                            gen.text = repaired
                        usage_acc.record_json_repair()
            return chat_result

        class _JsonRepairingChatOpenAI(ChatOpenAI):
            def _generate(self, messages: Any, stop: Any = None, run_manager: Any = None, **kwargs: Any) -> Any:
                res = super()._generate(messages, stop=stop, run_manager=run_manager, **kwargs)
                return _sanitize_chat_result(res)

            async def _agenerate(self, messages: Any, stop: Any = None, run_manager: Any = None, **kwargs: Any) -> Any:
                res = await super()._agenerate(messages, stop=stop, run_manager=run_manager, **kwargs)
                return _sanitize_chat_result(res)

        judge_key = os.environ.get(judge_cfg.get("api_key_env", "RAG_EVAL_JUDGE_API_KEY"), "")
        judge_url = os.environ.get(judge_cfg.get("base_url_env", "RAG_EVAL_JUDGE_BASE_URL"), "")
        emb_key = os.environ.get(emb_cfg.get("api_key_env", "RAG_EVAL_EMBED_API_KEY"), "") or judge_key
        emb_url = os.environ.get(emb_cfg.get("base_url_env", "RAG_EVAL_EMBED_BASE_URL"), "") or judge_url
        if not judge_key:
            raise RuntimeError("Missing judge model API key environment variable for LIVE RAGAS run.")

        llm = LangchainLLMWrapper(
            _JsonRepairingChatOpenAI(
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
                retrieved_contexts=resolve_ragas_contexts(metric_name, rec),
                reference=rec.get("reference_answer", ""),
            )
            val = float(metric_objs[metric_name].single_turn_score(sample))
            p_tok, c_tok, t_tok, subcalls, repairs = usage_acc.snapshot()
            if t_tok > 0 or repairs > 0:
                return val, {
                    "input_tokens": p_tok,
                    "output_tokens": c_tok,
                    "total_tokens": t_tok if t_tok > 0 else None,
                    "subcalls": subcalls,
                    "json_repairs": repairs,
                }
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
        missing_generation_context_count = 0
        missing_generation_context_cases: list[dict[str, str]] = []
        legacy_context_fallback_count = 0
        cached_count = 0
        json_repaired_count = 0
        parse_failed_count = 0
        runtime_failed_count = 0
        failed_cases: list[dict[str, str]] = []
        for rec in records:
            applicable, na_reason = is_ragas_metric_applicable(m_name, rec)
            if not applicable:
                na_count += 1
                na_cases.append({"case_id": rec["case_id"], "reason": na_reason})
                continue
            applicable_count += 1
            if m_name == "faithfulness":
                if is_explicitly_missing_generation_context(rec):
                    missing_generation_context_count += 1
                    missing_generation_context_cases.append({
                        "case_id": rec["case_id"],
                        "reason": (
                            f"generation_contexts is explicitly empty "
                            f"(source={rec.get('generation_context_source') or 'unspecified'}); fallback to retrieved_contexts is forbidden"
                        ),
                    })
                    continue
                if "generation_contexts" not in rec or rec["generation_contexts"] is None:
                    legacy_context_fallback_count += 1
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
                    json_repaired_count += int(usage_info.get("json_repairs") or 0)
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
                failure_type = classify_ragas_exception(exc)
                if failure_type == "parse_failure":
                    parse_failed_count += 1
                else:
                    runtime_failed_count += 1
                budget.record_actual(judge_name, est_tok, None, role="judge_llm", failed=True)
                failed_cases.append({
                    "case_id": rec["case_id"],
                    "failure_type": failure_type,
                    "error": f"{type(exc).__name__}: {exc}",
                })
        metric_summary: dict[str, Any] = {
            "context_source": spec.get("context_field"),
            "mean_score": round(sum(scores) / len(scores), 6) if scores else None,
            "applicable_count": applicable_count,
            "na_count": na_count,
            "na_cases": na_cases,
            "scored_count": len(scores),
            "scored_coverage": round(len(scores) / applicable_count, 4) if applicable_count > 0 else None,
            "cached_count": cached_count,
            "json_repaired_count": json_repaired_count,
            "failed_count": len(failed_cases),
            "parse_failed_count": parse_failed_count,
            "runtime_failed_count": runtime_failed_count,
            "failed_cases": failed_cases,
        }
        if m_name == "faithfulness":
            metric_summary["missing_generation_context_count"] = missing_generation_context_count
            metric_summary["missing_generation_context_cases"] = missing_generation_context_cases
            metric_summary["legacy_context_fallback_count"] = legacy_context_fallback_count
        summary[m_name] = metric_summary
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
