from __future__ import annotations

import math
import threading
import time
from dataclasses import dataclass, field
from typing import Any, Callable, TypeVar

T = TypeVar("T")

SOFT_BUDGET_DISCLAIMER = (
    "Token budget enforcement is a SOFT pre-flight guard based on heuristic estimates (ceil(chars/4)) "
    "and post-call usage reconciliation where providers expose usage headers. Third-party frameworks "
    "(e.g. RAGAS / DeepEval) may issue multiple internal LLM calls per metric; do NOT treat this "
    "as a strict provider billing hard cap."
)


class BudgetExceededError(RuntimeError):
    """Raised when request or token budget is exhausted."""


class ExternalCallBlockedError(RuntimeError):
    """Raised when code attempts an outbound network/model call in offline or dry-run mode."""


def estimate_tokens(text: str | None) -> int:
    """Heuristic token estimator aligned with Java side: ceil(unicode code points / 4)."""
    if not text:
        return 0
    return max(1, math.ceil(len(text) / 4))


@dataclass
class BudgetConfig:
    max_samples: int = 50
    max_requests: int = 200
    max_total_tokens: int = 300_000
    max_concurrency: int = 2
    max_retries: int = 2
    base_backoff_ms: int = 500
    per_model_token_budget: dict[str, int] = field(default_factory=dict)

    @classmethod
    def from_dict(cls, raw: dict[str, Any] | None) -> BudgetConfig:
        raw = raw or {}
        return cls(
            max_samples=int(raw.get("max_samples", 50)),
            max_requests=int(raw.get("max_requests", 200)),
            max_total_tokens=int(raw.get("max_total_tokens", 300_000)),
            max_concurrency=max(1, int(raw.get("max_concurrency", 2))),
            max_retries=max(0, int(raw.get("max_retries", 2))),
            base_backoff_ms=max(10, int(raw.get("base_backoff_ms", 500))),
            per_model_token_budget={k: int(v) for k, v in (raw.get("per_model_token_budget") or {}).items()},
        )


class BudgetController:
    """Thread-safe governor separating estimated reservations from actual recorded token usage."""

    def __init__(self, config: BudgetConfig, mode: str = "offline", sleep_fn: Callable[[float], None] = time.sleep) -> None:
        self.config = config
        self.mode = mode
        self._sleep = sleep_fn
        self._lock = threading.Lock()
        self._sem = threading.Semaphore(config.max_concurrency)
        self.requests_used = 0
        self.estimated_tokens_reserved = 0
        self.actual_tokens_recorded = 0
        self.actual_input_tokens_recorded = 0
        self.actual_output_tokens_recorded = 0
        self.per_model_estimated: dict[str, int] = {}
        self.per_model_actual: dict[str, int] = {}
        self.per_model_input_actual: dict[str, int] = {}
        self.per_model_output_actual: dict[str, int] = {}
        self.role_stats: dict[str, dict[str, int]] = {}
        self.untracked_third_party_calls = 0
        self.failed_calls = 0
        self.cache_hits = 0
        self.retries_used = 0

    def ensure_live_allowed(self, target: str) -> None:
        if self.mode in ("offline", "dry-run"):
            raise ExternalCallBlockedError(f"Blocked external call to '{target}' in mode='{self.mode}'.")

    def effective_tokens(self) -> int:
        """Conservative consumption used for gating: sum of max(actual, pending_est) approximated as total_tracked."""
        return self.estimated_tokens_reserved + self.actual_tokens_recorded

    def reserve(self, model: str, est_tokens: int) -> None:
        """Check remaining request & token budget and reserve an estimate BEFORE an actual call."""
        with self._lock:
            if self.requests_used + 1 > self.config.max_requests:
                raise BudgetExceededError(f"Request budget exceeded ({self.requests_used}/{self.config.max_requests}).")
            projected_total = self.actual_tokens_recorded + self.estimated_tokens_reserved + est_tokens
            if projected_total > self.config.max_total_tokens:
                raise BudgetExceededError(
                    f"Total token budget exceeded ({projected_total}/{self.config.max_total_tokens})."
                )
            model_cap = self.config.per_model_token_budget.get(model)
            cur_model = self.per_model_actual.get(model, 0) + self.per_model_estimated.get(model, 0)
            if model_cap is not None and cur_model + est_tokens > model_cap:
                raise BudgetExceededError(
                    f"Model '{model}' token budget exceeded ({cur_model + est_tokens}/{model_cap})."
                )
            self.requests_used += 1
            self.estimated_tokens_reserved += est_tokens
            self.per_model_estimated[model] = self.per_model_estimated.get(model, 0) + est_tokens

    def _role_bucket(self, role: str) -> dict[str, int]:
        return self.role_stats.setdefault(
            role,
            {
                "calls": 0,
                "actual_input_tokens": 0,
                "actual_output_tokens": 0,
                "actual_total_tokens": 0,
                "estimated_unreconciled_tokens": 0,
                "unavailable_usage_calls": 0,
                "failed_calls": 0,
                "cache_hits": 0,
            },
        )

    def record_cache_hit(self, role: str) -> None:
        with self._lock:
            self.cache_hits += 1
            self._role_bucket(role)["cache_hits"] += 1

    def record_failure(self, role: str) -> None:
        with self._lock:
            self.failed_calls += 1
            self._role_bucket(role)["failed_calls"] += 1

    def record_aux_calls(self, role: str, calls: int, *, actual_tokens: int | None = None, est_tokens: int = 0) -> None:
        """Record embedding/rerank or sub-call counts surfaced by Java backend or callbacks."""
        if calls <= 0:
            return
        with self._lock:
            bucket = self._role_bucket(role)
            bucket["calls"] += calls
            if actual_tokens is not None and actual_tokens >= 0:
                bucket["actual_total_tokens"] += actual_tokens
            else:
                bucket["unavailable_usage_calls"] += calls
                if est_tokens > 0:
                    bucket["estimated_unreconciled_tokens"] += est_tokens

    def record_actual(
        self,
        model: str,
        est_reserved: int,
        actual_tokens: int | None,
        *,
        input_tokens: int | None = None,
        output_tokens: int | None = None,
        role: str | None = None,
        actual_subcalls: int = 1,
        failed: bool = False,
    ) -> None:
        """Release the pre-call reservation and record actual provider usage (never faking estimates as actual)."""
        with self._lock:
            bucket = self._role_bucket(role) if role else None
            if bucket is not None:
                bucket["calls"] += max(1, int(actual_subcalls))
                if failed:
                    bucket["failed_calls"] += 1
            if failed:
                self.failed_calls += 1

            resolved_total = actual_tokens
            if resolved_total is None and (input_tokens is not None or output_tokens is not None):
                resolved_total = max(0, int(input_tokens or 0)) + max(0, int(output_tokens or 0))

            if resolved_total is None or resolved_total < 0:
                self.untracked_third_party_calls += 1
                if bucket is not None:
                    bucket["unavailable_usage_calls"] += max(1, int(actual_subcalls))
                    bucket["estimated_unreconciled_tokens"] += max(0, int(est_reserved))
                return

            in_tok = max(0, int(input_tokens or 0))
            out_tok = max(0, int(output_tokens or 0))
            self.estimated_tokens_reserved = max(0, self.estimated_tokens_reserved - est_reserved)
            self.per_model_estimated[model] = max(0, self.per_model_estimated.get(model, 0) - est_reserved)
            self.actual_tokens_recorded += resolved_total
            self.actual_input_tokens_recorded += in_tok
            self.actual_output_tokens_recorded += out_tok
            self.per_model_actual[model] = self.per_model_actual.get(model, 0) + resolved_total
            if in_tok > 0:
                self.per_model_input_actual[model] = self.per_model_input_actual.get(model, 0) + in_tok
            if out_tok > 0:
                self.per_model_output_actual[model] = self.per_model_output_actual.get(model, 0) + out_tok
            if bucket is not None:
                bucket["actual_input_tokens"] += in_tok
                bucket["actual_output_tokens"] += out_tok
                bucket["actual_total_tokens"] += resolved_total

    def execute_with_retry(self, fn: Callable[[], T], is_retryable: Callable[[Exception], bool]) -> T:
        with self._sem:
            attempt = 0
            while True:
                try:
                    return fn()
                except Exception as exc:
                    if attempt >= self.config.max_retries or not is_retryable(exc):
                        raise
                    attempt += 1
                    with self._lock:
                        self.retries_used += 1
                    delay_s = (self.config.base_backoff_ms * (2 ** (attempt - 1))) / 1000.0
                    self._sleep(delay_s)

    def snapshot(self) -> dict[str, Any]:
        with self._lock:
            return {
                "requests_used": self.requests_used,
                "max_requests": self.config.max_requests,
                "estimated_tokens_unreconciled": self.estimated_tokens_reserved,
                "actual_tokens_recorded": self.actual_tokens_recorded,
                "actual_input_tokens_recorded": self.actual_input_tokens_recorded,
                "actual_output_tokens_recorded": self.actual_output_tokens_recorded,
                "effective_tokens_total": self.actual_tokens_recorded + self.estimated_tokens_reserved,
                "max_total_tokens": self.config.max_total_tokens,
                "per_model_estimated": dict(self.per_model_estimated),
                "per_model_actual": dict(self.per_model_actual),
                "per_model_input_actual": dict(self.per_model_input_actual),
                "per_model_output_actual": dict(self.per_model_output_actual),
                "by_role": {k: dict(v) for k, v in sorted(self.role_stats.items())},
                "untracked_third_party_calls": self.untracked_third_party_calls,
                "failed_calls": self.failed_calls,
                "cache_hits": self.cache_hits,
                "retries_used": self.retries_used,
                "soft_cap_disclaimer": SOFT_BUDGET_DISCLAIMER,
            }


def estimate_dry_run_cost(
    num_samples: int,
    models_cfg: dict[str, Any],
    include_ragas: bool = True,
    include_deepeval_llm: bool = False,
    ask_mode: str = "deep",
) -> dict[str, Any]:
    """Conservative token & cost estimate for dry-run mode (zero API calls)."""
    ans = models_cfg.get("answer_model", {})
    judge = models_cfg.get("judge_model", {})
    emb = models_cfg.get("embedding_model", {})
    rerank = models_cfg.get("rerank_model", {})

    if ask_mode == "basic":
        ans_calls = num_samples
        ans_in = num_samples * 1100
        ans_out = num_samples * 320
        java_emb_calls = num_samples * 2
        java_rerank_calls = num_samples * 2
    else:
        ans_calls = math.ceil(num_samples * 3.8)
        ans_in = num_samples * 3400
        ans_out = num_samples * 1100
        java_emb_calls = num_samples * 3
        java_rerank_calls = num_samples * 3

    # Approximately 80% of samples are applicable for RAGAS LLM metrics (excluding refuse/clarify N/A cases).
    applicable = max(1, math.ceil(num_samples * 0.8)) if num_samples > 0 else 0
    ragas_calls = applicable * 4 if include_ragas else 0
    ragas_in = applicable * 2400 if include_ragas else 0
    ragas_out = applicable * 600 if include_ragas else 0
    ragas_emb_calls = applicable * 2 if include_ragas else 0
    ragas_emb_tokens = applicable * 300 if include_ragas else 0
    emb_calls = java_emb_calls + ragas_emb_calls
    emb_tokens = java_emb_calls * 80 + ragas_emb_tokens

    de_calls = num_samples * 1 if include_deepeval_llm else 0
    de_in = num_samples * 1000 if include_deepeval_llm else 0
    de_out = num_samples * 250 if include_deepeval_llm else 0

    judge_calls = ragas_calls + de_calls
    judge_in = ragas_in + de_in
    judge_out = ragas_out + de_out

    ans_cost = (ans_in / 1000.0) * ans.get("est_input_cost_per_1k_usd", 0.0) + (ans_out / 1000.0) * ans.get("est_output_cost_per_1k_usd", 0.0)
    judge_cost = (judge_in / 1000.0) * judge.get("est_input_cost_per_1k_usd", 0.0) + (judge_out / 1000.0) * judge.get("est_output_cost_per_1k_usd", 0.0)
    emb_cost = (emb_tokens / 1000.0) * emb.get("est_input_cost_per_1k_usd", 0.0)

    ans_cost_cny = (ans_in / 1000.0) * ans.get("est_input_cost_per_1k_cny", 0.0) + (ans_out / 1000.0) * ans.get("est_output_cost_per_1k_cny", 0.0)
    judge_cost_cny = (judge_in / 1000.0) * judge.get("est_input_cost_per_1k_cny", 0.0) + (judge_out / 1000.0) * judge.get("est_output_cost_per_1k_cny", 0.0)
    emb_cost_cny = (emb_tokens / 1000.0) * emb.get("est_input_cost_per_1k_cny", 0.0)
    rerank_cost_cny = (java_rerank_calls / 1000.0) * rerank.get("est_cost_per_1k_calls_cny", 0.0)

    return {
        "num_samples": num_samples,
        "ask_mode": ask_mode,
        "estimated_requests": {
            "answer_model": ans_calls,
            "judge_model": judge_calls,
            "embedding_model": emb_calls,
            "rerank_model": java_rerank_calls,
            "total": ans_calls + judge_calls + emb_calls + java_rerank_calls,
        },
        "estimated_tokens": {
            ans.get("name", "answer_model"): {"input": ans_in, "output": ans_out, "total": ans_in + ans_out},
            judge.get("name", "judge_model"): {"input": judge_in, "output": judge_out, "total": judge_in + judge_out},
            emb.get("name", "embedding_model"): {"input": emb_tokens, "output": 0, "total": emb_tokens},
            "grand_total": ans_in + ans_out + judge_in + judge_out + emb_tokens,
        },
        "estimated_cost_usd": {
            "answer_model": round(ans_cost, 6),
            "judge_model": round(judge_cost, 6),
            "embedding_model": round(emb_cost, 6),
            "total": round(ans_cost + judge_cost + emb_cost, 6),
        },
        "estimated_cost_cny": {
            "answer_model": round(ans_cost_cny, 6),
            "judge_model": round(judge_cost_cny, 6),
            "embedding_model": round(emb_cost_cny, 6),
            "rerank_model": round(rerank_cost_cny, 6),
            "total": round(ans_cost_cny + judge_cost_cny + emb_cost_cny + rerank_cost_cny, 6),
        },
        "disclaimer": SOFT_BUDGET_DISCLAIMER + " Unit prices in config JSON are reference estimates; verify final billing in provider console.",
    }
