from __future__ import annotations

import hashlib
import json
from pathlib import Path
from typing import Any


def compute_sample_hash(
    *,
    question: str,
    reference_answer: str,
    reference_document_ids: list[str],
    user_context: dict[str, Any],
) -> str:
    """Stable SHA-256 fingerprint of a dataset case's semantic payload."""
    payload = {
        "question": question,
        "reference_answer": reference_answer,
        "reference_document_ids": sorted(reference_document_ids),
        "user_context": user_context,
    }
    encoded = json.dumps(payload, sort_keys=True, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    return hashlib.sha256(encoded).hexdigest()


def build_cache_key(
    *,
    mode: str,
    data_source: str,
    corpus_version: str,
    sample_hash: str,
    case_id: str,
    dataset_version: str,
    answer_model: str,
    judge_model: str,
    prompt_version: str,
    retrieval_config: dict[str, Any],
    chunking_config: dict[str, Any],
    metric_version: str,
    ask_mode: str = "deep",
    experiment_id: str = "",
) -> str:
    """Deterministic SHA-256 execution cache key isolating mode, ask_mode, data source, corpus, sample & config."""
    payload = {
        "mode": mode,
        "ask_mode": ask_mode,
        "experiment_id": experiment_id,
        "data_source": data_source,
        "corpus_version": corpus_version,
        "sample_hash": sample_hash,
        "case_id": case_id,
        "dataset_version": dataset_version,
        "answer_model": answer_model,
        "judge_model": judge_model,
        "prompt_version": prompt_version,
        "retrieval_config": retrieval_config,
        "chunking_config": chunking_config,
        "metric_version": metric_version,
    }
    encoded = json.dumps(payload, sort_keys=True, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    return hashlib.sha256(encoded).hexdigest()


def build_judge_cache_key(
    *,
    exec_cache_key: str,
    framework: str,
    metric_name: str,
    judge_model: str,
    embedding_model: str,
    metric_version: str,
) -> str:
    """Separate cache key for an individual judge metric score, enabling independent single-metric retry."""
    payload = {
        "exec_cache_key": exec_cache_key,
        "framework": framework,
        "metric_name": metric_name,
        "judge_model": judge_model,
        "embedding_model": embedding_model,
        "metric_version": metric_version,
    }
    encoded = json.dumps(payload, sort_keys=True, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    return hashlib.sha256(encoded).hexdigest()


class EvalCache:
    """Namespace-isolated JSON-file cache (`cache_dir/<namespace>/<key>.json`).

    Strictly refuses to return synthetic/offline records when queried in a `live` namespace.
    """

    def __init__(self, cache_dir: Path, namespace: str = "offline", sub_namespace: str = "exec") -> None:
        self.namespace = namespace
        self.sub_namespace = sub_namespace
        self.root = Path(cache_dir) / namespace / sub_namespace
        self.root.mkdir(parents=True, exist_ok=True)

    def _path(self, key: str) -> Path:
        return self.root / f"{key}.json"

    def get(self, key: str, *, expected_mode: str | None = None) -> dict[str, Any] | None:
        p = self._path(key)
        if not p.is_file():
            return None
        try:
            data = json.loads(p.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            return None
        if expected_mode is not None:
            rec_mode = data.get("mode")
            if rec_mode != expected_mode:
                return None
            if expected_mode == "live" and data.get("synthetic_fixture", False):
                return None
        return data

    def put(self, key: str, value: dict[str, Any]) -> None:
        p = self._path(key)
        p.write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding="utf-8")


class CheckpointStore:
    """Append-only JSONL checkpoint store with strict mode & synthetic-fixture verification."""

    def __init__(self, checkpoint_path: Path) -> None:
        self.path = Path(checkpoint_path)
        self.path.parent.mkdir(parents=True, exist_ok=True)

    def load_completed(self, expected_mode: str) -> tuple[dict[str, dict[str, Any]], int]:
        """Return (valid_completed_by_case_id, rejected_count) matching expected_mode."""
        completed: dict[str, dict[str, Any]] = {}
        rejected = 0
        if not self.path.is_file():
            return completed, 0
        for line in self.path.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if not line:
                continue
            try:
                rec = json.loads(line)
            except json.JSONDecodeError:
                rejected += 1
                continue
            rec_mode = rec.get("mode")
            if rec_mode != expected_mode:
                rejected += 1
                continue
            if expected_mode == "live" and rec.get("synthetic_fixture", False):
                rejected += 1
                continue
            cid = rec.get("case_id")
            if cid:
                completed[cid] = rec
        return completed, rejected

    def append(self, record: dict[str, Any]) -> None:
        with self.path.open("a", encoding="utf-8") as fh:
            fh.write(json.dumps(record, ensure_ascii=False) + "\n")
