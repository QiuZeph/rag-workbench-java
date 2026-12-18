"""Pre-flight verification before running LIVE evaluation (zero model/LLM calls)."""
from __future__ import annotations

import json
import os
from pathlib import Path
from typing import Any, Callable

from .adapters.deepeval_adapter import is_deepeval_installed
from .adapters.ragas_adapter import is_ragas_installed


def run_preflight_checks(
    *,
    config: dict[str, Any],
    models_cfg: dict[str, Any],
    repo_root: Path,
    check_java: bool = False,
    health_fn: Callable[[], dict[str, Any]] | None = None,
    docs_fn: Callable[[], dict[str, Any]] | None = None,
) -> dict[str, Any]:
    """Verify env vars, optional frameworks, dataset/corpus manifest, and (optionally) Java LIVE status."""
    checks: list[dict[str, Any]] = []
    blockers: list[str] = []

    def add(name: str, ok: bool, detail: str, *, blocking: bool = True) -> None:
        checks.append({"check": name, "ok": ok, "blocking": blocking, "detail": detail})
        if not ok and blocking:
            blockers.append(f"{name}: {detail}")

    # 1. Model slots & environment variables (NEVER print secret values)
    for role_key in ("answer_model", "judge_model", "embedding_model"):
        slot = models_cfg.get(role_key) or {}
        m_name = slot.get("name", "")
        url_env = slot.get("base_url_env", "")
        key_env = slot.get("api_key_env", "")
        has_name = bool(m_name)
        has_url = bool(os.environ.get(url_env, "").strip()) if url_env else False
        has_key = bool(os.environ.get(key_env, "").strip()) if key_env else False
        # Note: answer_model is configured on Java side; only judge_model is strictly required by Python RAGAS.
        strict = role_key == "judge_model"
        add(
            f"model.{role_key}",
            has_name and (has_key if strict else True),
            f"name={m_name or 'MISSING'}, {url_env}={'SET' if has_url else 'UNSET'}, {key_env}={'SET' if has_key else 'UNSET'}, verified_compatible={slot.get('verified_compatible', False)}",
            blocking=strict,
        )

    # 2. Optional frameworks
    add("framework.ragas", is_ragas_installed(),
        "installed" if is_ragas_installed() else "NOT installed (see evaluation/requirements-optional.txt)", blocking=False)
    add("framework.deepeval", is_deepeval_installed(),
        "installed" if is_deepeval_installed() else "NOT installed (see evaluation/requirements-optional.txt)", blocking=False)

    # 3. Live triple-gate flags
    env_gate = os.environ.get("RAG_EVAL_ALLOW_LIVE", "").strip().lower() == "true"
    cfg_gate = bool(config.get("allow_live", False))
    add("gate.allow_live_config", cfg_gate, f"configs.allow_live={cfg_gate}", blocking=True)
    add("gate.env_RAG_EVAL_ALLOW_LIVE", env_gate, f"RAG_EVAL_ALLOW_LIVE={'true' if env_gate else 'UNSET/false'}", blocking=True)

    # 4. Corpus & dataset manifests
    corpus_manifest_path = repo_root / config["corpus_dir"] / "manifest.json"
    ds_manifest_path = repo_root / config["dataset_dir"] / "manifest.json"
    add("corpus.manifest", corpus_manifest_path.is_file(), str(corpus_manifest_path))
    add("dataset.manifest", ds_manifest_path.is_file(), str(ds_manifest_path))

    # 5. Live Java service & corpus ingestion check (when check_java=True)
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
                        if str(d.get("status", "INDEXED")).upper() == "INDEXED"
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
