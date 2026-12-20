"""Pre-flight verification before running LIVE evaluation (zero model/LLM calls)."""
from __future__ import annotations

import json
import os
from pathlib import Path
from typing import Any, Callable


def check_ragas_compat() -> tuple[bool, str]:
    """Verify RAGAS + langchain-openai are installed and expose expected 0.2.x symbols (no network)."""
    try:
        import ragas  # type: ignore
        import langchain_openai  # type: ignore
        from ragas.dataset_schema import SingleTurnSample  # type: ignore
        from ragas.embeddings import LangchainEmbeddingsWrapper  # type: ignore
        from ragas.llms import LangchainLLMWrapper  # type: ignore
        from ragas.metrics import (  # type: ignore
            Faithfulness,
            LLMContextPrecisionWithReference,
            LLMContextRecall,
            ResponseRelevancy,
        )
        for cls in (Faithfulness, ResponseRelevancy, LLMContextPrecisionWithReference, LLMContextRecall):
            if not hasattr(cls, "single_turn_score"):
                return False, f"ragas {ragas.__version__}: {cls.__name__} missing single_turn_score"
        _ = (SingleTurnSample, LangchainEmbeddingsWrapper, LangchainLLMWrapper, langchain_openai)
        import importlib.metadata
        lco_ver = importlib.metadata.version("langchain-openai")
        return True, f"ragas=={ragas.__version__}, langchain-openai=={lco_ver} (compatible)"
    except ImportError as exc:
        return False, f"NOT installed ({exc}); see evaluation/requirements-optional.txt"
    except Exception as exc:
        return False, f"Incompatible API ({type(exc).__name__}: {exc})"


def check_deepeval_compat() -> tuple[bool, str]:
    """Verify DeepEval is installed and exposes expected 2.x symbols (no network)."""
    try:
        import deepeval  # type: ignore
        from deepeval.metrics import BaseMetric, ToolCorrectnessMetric  # type: ignore
        from deepeval.test_case import LLMTestCase, ToolCall  # type: ignore
        if not hasattr(ToolCorrectnessMetric, "measure"):
            return False, f"deepeval {deepeval.__version__}: ToolCorrectnessMetric missing measure"
        _ = (BaseMetric, LLMTestCase, ToolCall)
        return True, f"deepeval=={deepeval.__version__} (compatible)"
    except ImportError as exc:
        return False, f"NOT installed ({exc}); see evaluation/requirements-optional.txt"
    except Exception as exc:
        return False, f"Incompatible API ({type(exc).__name__}: {exc})"


def run_preflight_checks(
    *,
    config: dict[str, Any],
    models_cfg: dict[str, Any],
    repo_root: Path,
    check_java: bool = False,
    require_frameworks: bool = True,
    health_fn: Callable[[], dict[str, Any]] | None = None,
    docs_fn: Callable[[], dict[str, Any]] | None = None,
) -> dict[str, Any]:
    """Verify env vars, framework compat, non-OpenAI endpoint guard, corpus mapping, and Java LIVE status."""
    checks: list[dict[str, Any]] = []
    blockers: list[str] = []

    def add(name: str, ok: bool, detail: str, *, blocking: bool = True) -> None:
        checks.append({"check": name, "ok": ok, "blocking": blocking, "detail": detail})
        if not ok and blocking:
            blockers.append(f"{name}: {detail}")

    allow_official_openai = bool(config.get("allow_official_openai_endpoint", False))

    use_ragas = config.get("enable_ragas", True) is True
    # 1. Model slots & environment variables (NEVER print secret values)
    for role_key in ("answer_model", "judge_model", "embedding_model"):
        if role_key == "judge_model" and not use_ragas:
            continue
        slot = models_cfg.get(role_key) or {}
        m_name = slot.get("name", "")
        url_env = slot.get("base_url_env", "")
        key_env = slot.get("api_key_env", "")
        url_val = os.environ.get(url_env, "").strip() if url_env else ""
        has_key = bool(os.environ.get(key_env, "").strip()) if key_env else False
        strict = role_key == "judge_model"
        add(
            f"model.{role_key}",
            bool(m_name) and (has_key if strict else True),
            f"name={m_name or 'MISSING'}, {url_env}={'SET' if url_val else 'UNSET'}, {key_env}={'SET' if has_key else 'UNSET'}, verified_compatible={slot.get('verified_compatible', False)}",
            blocking=strict,
        )
        if role_key in ("judge_model", "embedding_model"):
            if strict and not url_val:
                add(f"endpoint.{role_key}_explicit", False,
                    f"{url_env} is UNSET; explicit OpenAI-compatible base_url is required to prevent accidental api.openai.com calls",
                    blocking=True)
            elif url_val and "api.openai.com" in url_val.lower() and not allow_official_openai:
                add(f"endpoint.{role_key}_non_openai", False,
                    f"{url_env} points to official api.openai.com (set allow_official_openai_endpoint=true if intentional)",
                    blocking=True)

    # Guard against stray OPENAI_API_KEY causing default third-party calls
    if os.environ.get("OPENAI_API_KEY", "").strip() and not allow_official_openai:
        add("endpoint.no_stray_openai_key", False,
            "OPENAI_API_KEY is set in environment while allow_official_openai_endpoint=false; unset it to avoid accidental default calls",
            blocking=True)
    else:
        add("endpoint.no_stray_openai_key", True, "OPENAI_API_KEY not set (or explicitly allowed)", blocking=True)

    # 2. Required frameworks for full LIVE evaluation (blocking when require_frameworks=True)
    if use_ragas:
        rg_ok, rg_detail = check_ragas_compat()
    de_ok, de_detail = check_deepeval_compat()
    if use_ragas:
        add("framework.ragas", rg_ok, rg_detail, blocking=require_frameworks)
    add("framework.deepeval", de_ok, de_detail, blocking=require_frameworks)

    # 3. Live triple-gate flags (default OFF)
    env_gate = os.environ.get("RAG_EVAL_ALLOW_LIVE", "").strip().lower() == "true"
    cfg_gate = bool(config.get("allow_live", False))
    add("gate.allow_live_config", cfg_gate, f"configs.allow_live={cfg_gate}", blocking=True)
    add("gate.env_RAG_EVAL_ALLOW_LIVE", env_gate, f"RAG_EVAL_ALLOW_LIVE={'true' if env_gate else 'UNSET/false'}", blocking=True)

    # 4. Corpus & dataset manifests + reference mapping check
    corpus_manifest_path = repo_root / config["corpus_dir"] / "manifest.json"
    ds_manifest_path = repo_root / config["dataset_dir"] / "manifest.json"
    add("corpus.manifest", corpus_manifest_path.is_file(), str(corpus_manifest_path))
    add("dataset.manifest", ds_manifest_path.is_file(), str(ds_manifest_path))
    if corpus_manifest_path.is_file():
        cm = json.loads(corpus_manifest_path.read_text(encoding="utf-8"))
        known_ids = {d["doc_id"] for d in cm.get("documents", [])}
        missing_refs: set[str] = set()
        split_filter = str(config.get("split") or "all").strip().lower()
        split_files = {
            "dev_debug": ("dev_debug.jsonl",),
            "val_select": ("val_select.jsonl",),
            "test_holdout": ("test_holdout.jsonl",),
        }.get(split_filter, ("dev_debug.jsonl", "val_select.jsonl", "test_holdout.jsonl"))
        for fn in split_files:
            dp = repo_root / config["dataset_dir"] / fn
            if not dp.is_file():
                continue
            for line in dp.read_text(encoding="utf-8").splitlines():
                if not line.strip():
                    continue
                row = json.loads(line)
                for did in row.get("reference_document_ids", []):
                    if did not in known_ids:
                        missing_refs.add(did)
        add("dataset.corpus_mapping", len(missing_refs) == 0,
            f"split={split_filter}, known_corpus_docs={len(known_ids)}, missing_refs={sorted(missing_refs)}", blocking=True)

    # 5. Live Java service & corpus ingestion check
    if check_java:
        if health_fn is None or docs_fn is None:
            add("java.client", False, "No health_fn/docs_fn supplied")
        else:
            try:
                health = health_fn()
                j_mode = str(health.get("mode", "")).lower()
                j_status = str(health.get("status", "")).lower()
                indexed_chunks = int(health.get("indexedChunks", 0))
                add("java.mode_is_live", j_mode == "live",
                    f"Java /api/health mode='{j_mode}' (MUST be 'live', NOT 'mock')", blocking=True)
                add("java.status_ready", j_status == "ready",
                    f"Java /api/health status='{j_status}', indexedChunks={indexed_chunks}", blocking=True)
                add("java.indexed_chunks", indexed_chunks > 0,
                    f"indexedChunks={indexed_chunks}", blocking=True)
            except Exception as exc:
                add("java.health_reachable", False, f"{type(exc).__name__}: {exc}", blocking=True)

            try:
                docs_resp = docs_fn()
                items = docs_resp.get("items") or []
                indexed_names = {d.get("name") for d in items if str(d.get("status", "")).lower() == "indexed"}
                expected_files: list[str] = []
                if corpus_manifest_path.is_file():
                    cm = json.loads(corpus_manifest_path.read_text(encoding="utf-8"))
                    expected_files = [
                        d["filename"] for d in cm.get("documents", [])
                        if str(d.get("status", "INDEXED")).upper() == "INDEXED" and d.get("ext") != "csv"
                    ]
                missing = [fn for fn in expected_files if fn not in indexed_names]
                add("java.corpus_ingested", len(missing) == 0 and len(expected_files) > 0,
                    f"indexed={len(indexed_names)}, missing_expected={missing}", blocking=True)
            except Exception as exc:
                add("java.docs_reachable", False, f"{type(exc).__name__}: {exc}", blocking=True)

    return {
        "ready_for_live": len(blockers) == 0,
        "blocker_count": len(blockers),
        "blockers": blockers,
        "checks": checks,
    }
