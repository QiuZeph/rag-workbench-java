from __future__ import annotations

import datetime as dt
import json
import os
import subprocess
from pathlib import Path
from typing import Any, Callable

from .adapters.deepeval_adapter import (
    DEEPEVAL_CANONICAL_BUSINESS_METRICS,
    compute_generalization_metrics,
    evaluate_agentic_case,
    evaluate_auxiliary_rules,
    evaluate_with_deepeval_live,
    has_actual_clarification_behavior,
    is_deepeval_installed,
)
from .adapters.ragas_adapter import evaluate_with_ragas
from .badcase import append_badcases, classify_badcase
from .budget import BudgetConfig, BudgetController, BudgetExceededError, estimate_dry_run_cost
from .cache import CheckpointStore, EvalCache, build_cache_key, compute_sample_hash
from .calibrated_eval import load_corpus_manifest
from .client import JavaEvalClient
from .models import EvalCase
from .preflight import run_preflight_checks
from .reporter import aggregate_report, write_reports
from .retrieval_metrics import score_retrieval, select_scheme_hits


def load_dataset(dataset_dir: Path, split: str = "all") -> list[EvalCase]:
    files: list[Path] = []
    if split in ("all", "dev_debug"):
        files.append(dataset_dir / "dev_debug.jsonl")
    if split in ("all", "val_select"):
        files.append(dataset_dir / "val_select.jsonl")
    if split in ("all", "test_holdout"):
        files.append(dataset_dir / "test_holdout.jsonl")
    cases: list[EvalCase] = []
    for p in files:
        if not p.is_file():
            continue
        for line in p.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if line:
                cases.append(EvalCase.from_dict(json.loads(line)))
    cases.sort(key=lambda c: c.case_id)
    return cases


def load_corpus_version(repo_root: Path, config: dict[str, Any]) -> str:
    mp = repo_root / config["corpus_dir"] / "manifest.json"
    if mp.is_file():
        try:
            return str(json.loads(mp.read_text(encoding="utf-8")).get("corpus_version", "unknown"))
        except (OSError, json.JSONDecodeError):
            pass
    return "unknown"


def load_corpus_filename_map(repo_root: Path, config: dict[str, Any]) -> dict[str, str]:
    """Map corpus filenames (from manifest.json) to canonical manifest doc_ids for LIVE retrieval scoring."""
    mp = repo_root / config["corpus_dir"] / "manifest.json"
    if not mp.is_file():
        return {}
    try:
        data = json.loads(mp.read_text(encoding="utf-8"))
        return {
            str(d["filename"]): str(d["doc_id"])
            for d in data.get("documents", [])
            if d.get("filename") and d.get("doc_id")
        }
    except (OSError, json.JSONDecodeError):
        return {}


def resolve_corpus_scope_doc_ids(
    repo_root: Path,
    config: dict[str, Any],
    docs_resp: dict[str, Any] | list[Any],
) -> dict[str, Any]:
    """Resolve uniform corpus-wide Java `docIds` from `corpus_dir/manifest.json` + `/api/docs`.

    Strictly includes ONLY manifest documents with `status=INDEXED` (never `ARCHIVED`, never unrelated
    historical documents, and NEVER per-case `reference_document_ids`), guaranteeing both corpus
    isolation and zero answer leakage.
    """
    mp = repo_root / config["corpus_dir"] / "manifest.json"
    if not mp.is_file():
        return {
            "enabled": False,
            "scope_doc_ids": [],
            "included_names": [],
            "excluded_archived_names": [],
            "excluded_unrelated_names": [],
            "missing_indexed_names": [],
        }
    manifest = json.loads(mp.read_text(encoding="utf-8"))
    manifest_docs = manifest.get("documents", [])
    expected_indexed = {
        str(d["filename"])
        for d in manifest_docs
        if str(d.get("status", "INDEXED")).upper() == "INDEXED" and d.get("filename")
    }
    expected_archived = {
        str(d["filename"])
        for d in manifest_docs
        if str(d.get("status", "")).upper() == "ARCHIVED" and d.get("filename")
    }

    items = docs_resp if isinstance(docs_resp, list) else (docs_resp.get("items") or docs_resp.get("documents") or [])
    scope_ids: list[str] = []
    included_names: list[str] = []
    seen_indexed_counts: dict[str, int] = {}
    excluded_archived: list[str] = []
    excluded_unrelated: list[str] = []
    for doc in items:
        did = str(doc.get("id") or "")
        name = str(doc.get("name") or doc.get("docName") or doc.get("filename") or "")
        status = str(doc.get("status") or "").lower()
        if not did or not name:
            continue
        if name in expected_indexed and status == "indexed":
            seen_indexed_counts[name] = seen_indexed_counts.get(name, 0) + 1
            scope_ids.append(did)
            included_names.append(name)
        elif name in expected_archived or status == "archived":
            excluded_archived.append(name)
        else:
            excluded_unrelated.append(name)

    # Sort deterministically for cache key stability
    paired = sorted(zip(included_names, scope_ids), key=lambda p: (p[0], p[1]))
    included_names = [p[0] for p in paired]
    scope_ids = [p[1] for p in paired]
    missing_indexed = sorted(expected_indexed - set(included_names))
    duplicate_indexed = sorted(name for name, cnt in seen_indexed_counts.items() if cnt > 1)
    return {
        "enabled": len(scope_ids) > 0 and not missing_indexed and not duplicate_indexed,
        "scope_doc_ids": scope_ids,
        "included_names": included_names,
        "excluded_archived_names": sorted(set(excluded_archived)),
        "excluded_unrelated_names": sorted(set(excluded_unrelated)),
        "missing_indexed_names": missing_indexed,
        "duplicate_indexed_names": duplicate_indexed,
    }


def _canonicalize_hits(hits: list[dict[str, Any]], filename_map: dict[str, str]) -> list[dict[str, Any]]:
    if not filename_map:
        return hits
    out: list[dict[str, Any]] = []
    for h in hits:
        doc_name = h.get("docName")
        canonical_id = filename_map.get(doc_name) if doc_name else None
        if canonical_id and canonical_id != h.get("docId"):
            nh = dict(h)
            nh["rawDocId"] = h.get("docId")
            nh["docId"] = canonical_id
            out.append(nh)
        else:
            out.append(h)
    return out


def git_commit_short(cwd: Path) -> str:
    try:
        out = subprocess.check_output(["git", "rev-parse", "--short", "HEAD"], cwd=str(cwd), stderr=subprocess.DEVNULL)
        return out.decode("utf-8").strip()
    except Exception:
        return "unknown"


def run_evaluation(
    *,
    config: dict[str, Any],
    models_cfg: dict[str, Any],
    mode: str,
    repo_root: Path,
    split: str | None = None,
    ask_mode: str | None = None,
    max_samples: int | None = None,
    case_ids: list[str] | None = None,
    run_id: str | None = None,
    resume: bool = False,
    allow_live_flag: bool = False,
    route_badcases: bool = False,
    skip_preflight: bool = False,
    client_override: Any | None = None,
    ragas_scorer_override: Callable[[str, dict[str, Any]], tuple[float, int | None]] | None = None,
    deepeval_scorer_override: Callable[[str, dict[str, Any]], tuple[float, int | None]] | None = None,
) -> dict[str, Any]:
    if mode not in ("offline", "dry-run", "live"):
        raise ValueError(f"Unsupported mode: {mode}")

    if mode == "live":
        env_ok = os.environ.get("RAG_EVAL_ALLOW_LIVE", "").strip().lower() == "true"
        if not (allow_live_flag and env_ok and config.get("allow_live", False)):
            raise PermissionError(
                "LIVE mode is disabled by default. To run live evaluation after explicit approval, "
                "set allow_live=true in config, export RAG_EVAL_ALLOW_LIVE=true, and pass --allow-live."
            )

    use_ragas = config.get("enable_ragas", True) is True
    dataset_dir = repo_root / config["dataset_dir"]
    effective_split = split or config.get("split", "all")
    cases = load_dataset(dataset_dir, effective_split)
    if case_ids:
        wanted = set(case_ids)
        cases = [c for c in cases if c.case_id in wanted]

    budget_cfg = BudgetConfig.from_dict(config.get("budget"))
    limit = max_samples if max_samples is not None else budget_cfg.max_samples
    cases = cases[: max(0, limit)]

    effective_ask_mode = (ask_mode or config.get("ask_mode") or "deep").strip().lower()
    if effective_ask_mode not in ("deep", "basic"):
        raise ValueError(f"Unsupported ask_mode: {effective_ask_mode}")
    experiment_id = str(config.get("experiment_id") or "")

    if mode == "dry-run":
        est = estimate_dry_run_cost(len(cases), models_cfg, include_ragas=use_ragas, ask_mode=effective_ask_mode)
        return {
            "mode": "dry-run",
            "ask_mode": effective_ask_mode,
            "experiment_id": experiment_id,
            "dataset_version": config.get("dataset_version"),
            "split": effective_split,
            "estimate": est,
        }

    budget = BudgetController(budget_cfg, mode=mode)
    client = client_override or JavaEvalClient(config.get("java_base_url", "http://127.0.0.1:8080"), mode=mode, budget=budget)

    if mode == "live" and not skip_preflight:
        pf = run_preflight_checks(
            config={**config, "split": effective_split},
            models_cfg=models_cfg,
            repo_root=repo_root,
            check_java=True,
            health_fn=lambda: client.get_health(allow_preflight=True),
            docs_fn=lambda: client.list_documents(allow_preflight=True),
        )
        if not pf["ready_for_live"]:
            raise RuntimeError("LIVE preflight failed: " + "; ".join(pf["blockers"]))

    effective_run_id = run_id or f"{mode}-{dt.datetime.now().strftime('%Y%m%d-%H%M%S')}"
    out_dir = repo_root / config["output_dir"] / effective_run_id
    cache_root = repo_root / config["cache_dir"]
    # Strictly isolate offline vs live namespaces, and execution cache vs judge score cache!
    exec_cache = EvalCache(cache_root, namespace=mode, sub_namespace="exec")
    judge_cache = EvalCache(cache_root, namespace=mode, sub_namespace="judge")

    checkpoint = CheckpointStore(out_dir / "checkpoint.jsonl")
    completed_map, checkpoint_rejected = checkpoint.load_completed(expected_mode=mode) if resume else ({}, 0)

    corpus_version = load_corpus_version(repo_root, config)
    filename_to_doc_id = load_corpus_filename_map(repo_root, config)
    corpus_scope: dict[str, Any] = {
        "enabled": False,
        "scope_doc_ids": [],
        "included_names": [],
        "excluded_archived_names": [],
        "excluded_unrelated_names": [],
        "missing_indexed_names": [],
        "duplicate_indexed_names": [],
    }
    enforce_corpus_scope = (
        mode == "live"
        and bool(config.get("restrict_to_corpus_docs", True))
        and (client_override is None or hasattr(client, "list_documents") or bool(config.get("restrict_to_corpus_docs", False)))
    )
    if enforce_corpus_scope:
        if not hasattr(client, "list_documents"):
            raise RuntimeError("Corpus scope isolation failed: client does not expose list_documents().")
        try:
            docs_resp = client.list_documents(allow_preflight=True)
        except Exception as exc:
            raise RuntimeError(f"Corpus scope isolation failed: could not fetch /api/docs ({type(exc).__name__}: {exc})") from exc
        corpus_scope = resolve_corpus_scope_doc_ids(repo_root, config, docs_resp)
        if corpus_scope.get("missing_indexed_names"):
            raise RuntimeError(
                f"Corpus scope isolation failed: missing INDEXED manifest documents in Java index: {corpus_scope['missing_indexed_names']}"
            )
        if corpus_scope.get("duplicate_indexed_names"):
            raise RuntimeError(
                f"Corpus scope isolation failed: duplicate INDEXED manifest documents in Java index: {corpus_scope['duplicate_indexed_names']}"
            )
        if not corpus_scope.get("scope_doc_ids"):
            raise RuntimeError("Corpus scope isolation failed: resolved scope_doc_ids is empty.")
    scope_doc_ids: list[str] | None = corpus_scope["scope_doc_ids"] if corpus_scope.get("enabled") else None
    fixture_path = repo_root / config["fixture_path"]
    fixture_runs: dict[str, dict[str, Any]] = {}
    if mode == "offline":
        fx_data = json.loads(fixture_path.read_text(encoding="utf-8"))
        fixture_runs = fx_data.get("runs", {})
        data_source = f"fixture:{fx_data.get('fixture_version', 'unknown')}"
    else:
        data_source = f"java:{config.get('java_base_url', '').rstrip('/')}"

    ans_model = models_cfg.get("answer_model", {}).get("name", "unknown")
    judge_model = models_cfg.get("judge_model", {}).get("name", "unknown")
    ret_cfg = config.get("retrieval_config", {})
    chunk_cfg = config.get("chunking_config", {})
    metric_version = config.get("metric_version", "v1")
    schemes = list(ret_cfg.get("schemes", ["bm25_only", "vector_only", "hybrid_linear", "hybrid_rrf", "hybrid_rrf_rerank"]))
    ks = [int(k) for k in ret_cfg.get("ks", [3, 5, 10])]

    records: list[dict[str, Any]] = []
    judge_inputs: list[dict[str, Any]] = []
    stopped_due_to_budget = False
    use_deepeval_for_business = mode == "live" and is_deepeval_installed() and deepeval_scorer_override is None

    def _collect_judge_input(case: EvalCase, rec: dict[str, Any]) -> None:
        """Also enforce the execution guard on cached/checkpointed records."""
        if mode == "live" and effective_ask_mode == "deep" and config.get("stop_on_execution_error"):
            diagnostics = rec.get("stage_call_diagnostics") or []
            failure = next((d.get("failureType") for d in diagnostics if d.get("failureType")), None)
            term = rec.get("actual_termination")
            if not failure:
                if rec.get("degraded_to_basic"):
                    failure = "degraded_to_basic"
                elif not term or not diagnostics:
                    failure = "missing agentic trace"
                elif term in ("timeout", "budget_exhausted", "budget_or_timeout", "retrieval_budget_exhausted", "error"):
                    failure = term
                elif not (rec.get("answer") or "").strip():
                    failure = "empty answer"
            if failure:
                raise RuntimeError(f"Execution stopped at {case.case_id}: {failure}")

        entry: dict[str, Any] = {
            "case_id": case.case_id,
            "dataset_version": case.dataset_version,
            "split": case.split,
            "category": case.category,
            "difficulty": case.difficulty,
            "ask_mode": rec.get("ask_mode", effective_ask_mode),
            "cache_key": rec["cache_key"],
            "synthetic_fixture": bool(rec.get("synthetic_fixture", False)),
            "expected_behavior": rec.get("expected_behavior", case.expected_behavior),
            "has_gold_docs": bool(rec.get("has_gold_docs", bool(case.reference_document_ids))),
            "reference_document_ids": list(rec.get("reference_document_ids", case.reference_document_ids)),
            "user_context": dict(rec.get("user_context", case.user_context)),
            "question": rec.get("question", case.question),
            "answer": rec.get("answer", ""),
            "evidence_level": rec.get("evidence_level", ""),
            "citations": rec.get("citations"),
            "citations_count": int(rec.get("citations_count") or 0),
            "agentic_summary": dict(rec.get("agentic_summary") or {}),
            "retrieved_contexts": rec.get("retrieved_contexts") or [],
            "reference_answer": rec.get("reference_answer", case.reference_answer),
            "tools_called": rec.get("tools_called") or [],
            "expected_tools": rec.get("expected_tools", case.expected_tools),
            "expected_termination": rec.get("expected_termination", case.expected_termination),
            "actual_termination": rec.get("actual_termination", ""),
            "degraded_to_basic": bool(rec.get("degraded_to_basic", False)),
            "degrade_reason": rec.get("degrade_reason"),
            "eval_case": case,
        }
        # Preserve the exact distinction between absent generation_contexts (legacy records) and explicit [].
        if "generation_contexts" in rec and rec["generation_contexts"] is not None:
            entry["generation_contexts"] = list(rec["generation_contexts"])
            entry["generation_context_source"] = rec.get("generation_context_source")
        judge_inputs.append(entry)

    for case in cases:
        s_hash = compute_sample_hash(
            question=case.question,
            reference_answer=case.reference_answer,
            reference_document_ids=case.reference_document_ids,
            user_context=case.user_context,
        )
        cache_ret_cfg = dict(ret_cfg)
        if scope_doc_ids:
            cache_ret_cfg["corpus_scope_doc_ids"] = list(scope_doc_ids)
        cache_key = build_cache_key(
            mode=mode,
            data_source=data_source,
            corpus_version=corpus_version,
            sample_hash=s_hash,
            case_id=case.case_id,
            dataset_version=case.dataset_version,
            answer_model=ans_model,
            judge_model=judge_model,
            prompt_version=config.get("prompt_version", "v1"),
            retrieval_config=cache_ret_cfg,
            chunking_config=chunk_cfg,
            metric_version=metric_version,
            ask_mode=effective_ask_mode,
            experiment_id=experiment_id,
        )
        if resume and case.case_id in completed_map and completed_map[case.case_id].get("cache_key") == cache_key:
            rec = dict(completed_map[case.case_id])
            rec["from_checkpoint"] = True
            budget.record_cache_hit("business_checkpoint")
            records.append(rec)
            _collect_judge_input(case, rec)
            continue

        cached = exec_cache.get(cache_key, expected_mode=mode)
        if cached is not None:
            rec = dict(cached)
            rec["from_cache"] = True
            budget.record_cache_hit("business_exec")
            records.append(rec)
            checkpoint.append(rec)
            _collect_judge_input(case, rec)
            continue

        try:
            if mode == "offline":
                fx = fixture_runs.get(case.case_id)
                if not fx:
                    continue
                ret_debug = fx["retrieve"]
                ask_res = fx["ask"]
                is_synth = True
            else:
                est_ret = 200
                budget.reserve(ans_model, est_ret)
                ret_kwargs: dict[str, Any] = dict(
                    query=case.question,
                    top_k=int(ret_cfg.get("top_k", 10)),
                    enable_glossary=bool(ret_cfg.get("enable_glossary", True)),
                    enable_hyde=bool(ret_cfg.get("enable_hyde", False)),
                    enable_rerank=bool(ret_cfg.get("enable_rerank", True)),
                    access_role=case.user_context.get("access_role"),
                    department=case.user_context.get("department"),
                )
                if scope_doc_ids:
                    ret_kwargs["doc_ids"] = scope_doc_ids
                ret_debug = client.retrieve_debug(**ret_kwargs)
                budget.record_actual(ans_model, est_ret, 0, role="retrieval_debug")
                if not ret_debug.get("cacheHit"):
                    budget.record_aux_calls("embedding", 1)
                    if bool(ret_cfg.get("enable_rerank", True)) and (ret_debug.get("finalTop") or []):
                        budget.record_aux_calls("rerank", 1)

                est_ask = 1400 if effective_ask_mode == "basic" else 2400
                budget.reserve(ans_model, est_ask)
                ask_kwargs: dict[str, Any] = dict(
                    question=case.question,
                    mode=effective_ask_mode,
                    top_k=5,
                    access_role=case.user_context.get("access_role"),
                    department=case.user_context.get("department"),
                )
                if scope_doc_ids:
                    ask_kwargs["doc_ids"] = scope_doc_ids
                ask_res = client.ask(**ask_kwargs)
                agentic_info = ask_res.get("agentic") or {}
                usage_info = ask_res.get("usage") or {}
                in_tok = usage_info.get("promptTokens") or agentic_info.get("actualPromptTokens")
                out_tok = usage_info.get("completionTokens") or agentic_info.get("actualCompletionTokens")
                actual_tok = usage_info.get("totalTokens") or agentic_info.get("actualTokens")
                subcalls = int(usage_info.get("modelCalls") or agentic_info.get("modelCalls") or 1)
                if actual_tok is not None and int(actual_tok) > 0:
                    budget.record_actual(
                        ans_model,
                        est_ask,
                        int(actual_tok),
                        input_tokens=int(in_tok) if in_tok is not None else None,
                        output_tokens=int(out_tok) if out_tok is not None else None,
                        role="business_llm",
                        actual_subcalls=subcalls,
                    )
                else:
                    # Never fabricate estimated tokens as actual consumption; keep estimate unreconciled.
                    budget.record_actual(ans_model, est_ask, None, role="business_llm", actual_subcalls=subcalls)
                budget.record_aux_calls("embedding", int(usage_info.get("embeddingCalls") or 0))
                budget.record_aux_calls("rerank", int(usage_info.get("rerankCalls") or 0))
                is_synth = False
        except BudgetExceededError:
            stopped_due_to_budget = True
            break

        retrieval_scores: dict[str, dict[str, float]] = {}
        if case.reference_document_ids:
            for scheme in schemes:
                hits = select_scheme_hits(
                    ret_debug,
                    scheme,
                    rrf_k=int(ret_cfg.get("rrf_k", 60)),
                    linear_bm25_weight=float(ret_cfg.get("linear_bm25_weight", 0.5)),
                )
                hits = _canonicalize_hits(hits, filename_to_doc_id)
                retrieval_scores[scheme] = score_retrieval(hits, case.reference_document_ids, ks=ks)

        if use_deepeval_for_business:
            # Avoid duplicate scoring: formal live runs evaluate the 5 business metrics once via DeepEval custom BaseMetric.
            agentic_metrics = [m.to_dict() for m in evaluate_auxiliary_rules(case, ask_res, ask_mode=effective_ask_mode)]
        else:
            agentic_metrics = [
                m.to_dict() for m in evaluate_agentic_case(
                    case, ask_res, ask_mode=effective_ask_mode, metric_version=metric_version
                )
            ]
        ag_meta = ask_res.get("agentic") or {}
        usage_meta = ask_res.get("usage") or {}
        compact_citations = [
            {"index": c.get("index"), "docId": c.get("docId"), "chunkId": c.get("chunkId"), "snippet": c.get("snippet")}
            for c in (ask_res.get("citations") or [])
        ]
        clar_meta = ag_meta.get("clarification") if isinstance(ag_meta.get("clarification"), dict) else None
        compact_agentic = {
            "terminationReason": ag_meta.get("terminationReason", ""),
            "degradedToBasic": bool(ag_meta.get("degradedToBasic", False)),
            "degradeReason": ag_meta.get("degradeReason"),
            "totalSlots": int(ag_meta.get("totalSlots") or 0),
            "coveredSlots": int(ag_meta.get("coveredSlots") or 0),
        }
        if clar_meta is not None:
            compact_agentic["clarification"] = clar_meta
        retrieved_contexts = [h.get("snippet", "") for h in (ret_debug.get("finalTop") or [])[:5]]
        final_gen_ev = ag_meta.get("finalGenerationEvidence") or []
        ev_level_upper = str(ask_res.get("evidenceLevel") or "").upper()
        term_reason = str(ag_meta.get("terminationReason") or "")
        # Distinguish pure clarification from partial-answer + clarification:
        # - Historical records without `clarification` default partialAnswerProvided=False (backward-compatible).
        # - When partialAnswerProvided=True, MUST preserve real final_generation_evidence instead of wiping it!
        partial_answer_provided = bool((clar_meta or {}).get("partialAnswerProvided", False))
        is_pure_clarification = term_reason == "clarification_needed" and not partial_answer_provided
        if ev_level_upper == "REFUSED" or is_pure_clarification:
            generation_contexts = []
            generation_evidence_ids = []
            generation_context_source = "none_refused_or_clarified"
        elif final_gen_ev:
            generation_contexts = [str(e.get("content") or "") for e in final_gen_ev if str(e.get("content") or "").strip()]
            generation_evidence_ids = [str(e.get("evidenceId")) for e in final_gen_ev if e.get("evidenceId")]
            generation_context_source = "final_generation_evidence"
        elif any(str(c.get("snippet") or "").strip() for c in compact_citations):
            generation_contexts = [str(c.get("snippet") or "") for c in compact_citations if str(c.get("snippet") or "").strip()]
            generation_evidence_ids = [f"{c.get('docId')}:{c.get('chunkId')}" for c in compact_citations if c.get("docId")]
            generation_context_source = "citations"
        else:
            generation_contexts = list(retrieved_contexts)
            generation_evidence_ids = []
            generation_context_source = "retrieved_contexts_fallback"
        answer_text = ask_res.get("answer", "")
        round_traces = ag_meta.get("roundTraces") or []
        stage_call_diagnostics = ag_meta.get("stageCallDiagnostics") or []
        tools_called = list(ask_res.get("toolsCalled") or [])
        if not tools_called:
            if ag_meta.get("retrievalsUsed", 0) > 0:
                tools_called.append("retrieve")
            if any(s.get("stage") == "rewrite" for s in (ag_meta.get("stages") or [])):
                tools_called.append("rewrite")

        rec = {
            "case_id": case.case_id,
            "mode": mode,
            "ask_mode": effective_ask_mode,
            "synthetic_fixture": is_synth,
            "data_source": data_source,
            "corpus_version": corpus_version,
            "split": case.split,
            "category": case.category,
            "domain_scenario": case.domain_scenario,
            "style_tags": list(case.style_tags),
            "unseen_doc_generalization": case.unseen_doc_generalization,
            "expected_behavior": case.expected_behavior,
            "has_gold_docs": bool(case.reference_document_ids),
            "reference_document_ids": list(case.reference_document_ids),
            "user_context": dict(case.user_context),
            "cache_key": cache_key,
            "from_cache": False,
            "question": case.question,
            "answer": answer_text,
            "evidence_level": ask_res.get("evidenceLevel", ""),
            "citations": compact_citations,
            "citations_count": len(compact_citations),
            "agentic_summary": compact_agentic,
            "clarification_triggered": (
                term_reason == "clarification_needed"
                or bool((clar_meta or {}).get("required", False))
            ),
            "actual_clarification_behavior": has_actual_clarification_behavior(answer_text),
            "plan_attempts": int(ag_meta.get("planAttempts") or (2 if ag_meta.get("degradedToBasic") else 1)),
            "retrieved_contexts": retrieved_contexts,
            "generation_contexts": generation_contexts,
            "generation_evidence_ids": generation_evidence_ids,
            "generation_sources": [{"docId": e.get("docId"), "chunkId": e.get("chunkId")}
                                   for e in final_gen_ev] if generation_context_source == "final_generation_evidence" else [],
            "generation_context_source": generation_context_source,
            "round_traces": round_traces,
            "stage_call_diagnostics": stage_call_diagnostics,
            "reference_answer": case.reference_answer,
            "tools_called": tools_called,
            "expected_tools": case.expected_tools,
            "expected_termination": case.expected_termination,
            "actual_termination": ag_meta.get("terminationReason", ""),
            "degraded_to_basic": bool(ag_meta.get("degradedToBasic", False)),
            "degrade_reason": ag_meta.get("degradeReason"),
            "degrade_stage": ag_meta.get("degradeStage"),
            "degrade_error_type": ag_meta.get("degradeErrorType"),
            "usage": usage_meta,
            "stage_timings_ms": ask_res.get("timingsMs") or {},
            "retrieval": retrieval_scores,
            "agentic_metrics": agentic_metrics,
        }
        exec_cache.put(cache_key, rec)
        checkpoint.append(rec)
        records.append(rec)
        _collect_judge_input(case, rec)

    ragas_result = None
    deepeval_result = None
    if mode == "live" and judge_inputs and not stopped_due_to_budget:
        if use_ragas:
            ragas_result = evaluate_with_ragas(
                judge_inputs, models_cfg, budget,
                mode="live", judge_cache=judge_cache, metric_version=metric_version,
                scorer_override=ragas_scorer_override,
            )
        else:
            ragas_result = {"status": "disabled_by_config", "framework": "ragas",
                            "total_candidate_samples": len(judge_inputs), "metrics": {}}
        deepeval_result = evaluate_with_deepeval_live(
            judge_inputs, models_cfg, budget,
            mode="live", judge_cache=judge_cache, metric_version=metric_version,
            scorer_override=deepeval_scorer_override,
        )
        per_case_de = deepeval_result.pop("per_case_results", None) or {}
        if use_deepeval_for_business and deepeval_result.get("status") == "completed":
            for rec in records:
                cid = rec["case_id"]
                de_metrics = per_case_de.get(cid) or []
                if de_metrics:
                    # Replace any pre-existing business metrics (e.g. from resumed checkpoint) with DeepEval single-source results.
                    kept = [m for m in rec.get("agentic_metrics", []) if m.get("name") not in DEEPEVAL_CANONICAL_BUSINESS_METRICS]
                    rec["agentic_metrics"] = kept + de_metrics
    elif mode != "live":
        ragas_result = {"status": "skipped_in_non_live_mode", "framework": "ragas", "total_candidate_samples": len(judge_inputs), "metrics": {}}
        deepeval_result = {"status": "skipped_in_non_live_mode", "framework": "deepeval", "total_candidate_samples": len(judge_inputs), "metrics": {}}

    badcases = [bc for rec in records if (bc := classify_badcase(rec)) is not None]
    if route_badcases and badcases:
        append_badcases(dataset_dir / "badcases_pool.jsonl", badcases, allow_holdout_reflow=False)

    metadata = {
        "mode": mode,
        "ask_mode": effective_ask_mode,
        "business_metrics_manager": "deepeval" if (use_deepeval_for_business and (deepeval_result or {}).get("status") == "completed") else "python_rule",
        "experiment_id": experiment_id,
        "data_source": data_source,
        "corpus_version": corpus_version,
        "corpus_scope_isolation": {
            "enabled": bool(corpus_scope.get("enabled")),
            "scope_doc_count": len(corpus_scope.get("scope_doc_ids") or []),
            "included_names": corpus_scope.get("included_names") or [],
            "excluded_archived_names": corpus_scope.get("excluded_archived_names") or [],
            "excluded_unrelated_count": len(corpus_scope.get("excluded_unrelated_names") or []),
            "missing_indexed_names": corpus_scope.get("missing_indexed_names") or [],
            "duplicate_indexed_names": corpus_scope.get("duplicate_indexed_names") or [],
        },
        "config_version": config.get("config_version"),
        "dataset_version": config.get("dataset_version"),
        "split": effective_split,
        "metric_version": metric_version,
        "prompt_version": config.get("prompt_version"),
        "answer_model": ans_model,
        "judge_model": judge_model if use_ragas else "disabled",
        "chunking_config": chunk_cfg,
        "retrieval_config": ret_cfg,
        "git_commit": git_commit_short(repo_root),
        "checkpoint_rejected_count": checkpoint_rejected,
        "stopped_due_to_budget": stopped_due_to_budget,
    }
    corpus_manifest = load_corpus_manifest(repo_root, config["corpus_dir"]) if config.get("corpus_dir") else None
    report = aggregate_report(
        run_id=effective_run_id,
        metadata=metadata,
        records=records,
        schemes=schemes,
        ks=ks,
        badcases=badcases,
        budget_snapshot=budget.snapshot(),
        ragas_result=ragas_result,
        deepeval_result=deepeval_result,
        generalization_metrics=compute_generalization_metrics(records),
        corpus_manifest=corpus_manifest,
    )
    paths = write_reports(out_dir, report, ks=ks)
    return {"mode": mode, "run_id": effective_run_id, "paths": paths, "report": report}
