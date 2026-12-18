"""Dataset quality, distribution, and anti-leakage auditor (never exposes holdout question text)."""
from __future__ import annotations

import json
import re
from collections import Counter
from pathlib import Path
from typing import Any

TUNED_DEV_CASE_IDS = frozenset({"ec-001", "ec-007", "ec-012", "ec-017", "ec-032"})
_PUNCT_RE = re.compile(r"[\s，。？！、：；“”\"'‘’（）()【】\[\]?.,!]+")


def _char_bigrams(text: str) -> set[str]:
    clean = _PUNCT_RE.sub("", (text or "").lower())
    if len(clean) < 2:
        return {clean} if clean else set()
    return {clean[i : i + 2] for i in range(len(clean) - 1)}


def _jaccard(a: set[str], b: set[str]) -> float:
    if not a or not b:
        return 0.0
    inter = len(a & b)
    union = len(a | b)
    return inter / union if union else 0.0


def audit_dataset(
    dataset_dir: Path,
    corpus_dir: Path,
    *,
    similarity_threshold: float = 0.45,
) -> dict[str, Any]:
    """Audit splits, semantic families, cross-split similarity, evidence snippets, and ACL/version tags."""
    split_files = [
        ("dev_debug", dataset_dir / "dev_debug.jsonl"),
        ("val_select", dataset_dir / "val_select.jsonl"),
        ("test_holdout", dataset_dir / "test_holdout.jsonl"),
    ]
    by_split: dict[str, list[dict[str, Any]]] = {}
    all_rows: list[dict[str, Any]] = []
    for split_name, path in split_files:
        rows: list[dict[str, Any]] = []
        if path.is_file():
            for line in path.read_text(encoding="utf-8").splitlines():
                line = line.strip()
                if line:
                    rows.append(json.loads(line))
        by_split[split_name] = rows
        all_rows.extend(rows)

    manifest_path = corpus_dir / "manifest.json"
    doc_texts: dict[str, str] = {}
    unseen_doc_ids: set[str] = set()
    restricted_docs: dict[str, tuple[str, list[str]]] = {}
    if manifest_path.is_file():
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        for d in manifest.get("documents", []):
            did = d["doc_id"]
            if d.get("generalization_holdout_doc"):
                unseen_doc_ids.add(did)
            roles = list(d.get("access_roles") or [])
            if "all" not in roles:
                restricted_docs[did] = (str(d.get("department", "")), roles)
            fp = corpus_dir / d["filename"]
            if fp.is_file() and d.get("ext") in ("md", "csv", "txt"):
                doc_texts[did] = fp.read_text(encoding="utf-8")

    # 1. Duplicates
    seen_ids: set[str] = set()
    dup_ids: list[str] = []
    seen_q: set[str] = set()
    dup_q_ids: list[str] = []
    for r in all_rows:
        cid = r["case_id"]
        if cid in seen_ids:
            dup_ids.append(cid)
        seen_ids.add(cid)
        nq = _PUNCT_RE.sub("", (r.get("question") or "").lower())
        if nq in seen_q:
            dup_q_ids.append(cid)
        seen_q.add(nq)

    # 2. Tuned 5 cases strictly in dev_debug
    tuned_splits = {
        r["case_id"]: r.get("split")
        for r in all_rows
        if r["case_id"] in TUNED_DEV_CASE_IDS
    }
    tuned_leakage = [cid for cid in TUNED_DEV_CASE_IDS if tuned_splits.get(cid) != "dev_debug"]

    # 3. Cross-split semantic_family overlap
    fam_by_split: dict[str, set[str]] = {
        sp: {r["semantic_family"] for r in rows if r.get("semantic_family")}
        for sp, rows in by_split.items()
    }
    cross_family_overlaps: list[dict[str, Any]] = []
    split_names = [sp for sp, rows in by_split.items() if rows]
    for i in range(len(split_names)):
        for j in range(i + 1, len(split_names)):
            s1, s2 = split_names[i], split_names[j]
            ov = sorted(fam_by_split[s1] & fam_by_split[s2])
            if ov:
                cross_family_overlaps.append({"splits": [s1, s2], "families": ov})

    # 4. Cross-split high bigram similarity (never return holdout question text!)
    high_sim_pairs: list[dict[str, Any]] = []
    max_cross_sim = 0.0
    for i in range(len(split_names)):
        for j in range(i + 1, len(split_names)):
            s1, s2 = split_names[i], split_names[j]
            bg1 = [(r["case_id"], _char_bigrams(r.get("question", ""))) for r in by_split[s1]]
            bg2 = [(r["case_id"], _char_bigrams(r.get("question", ""))) for r in by_split[s2]]
            for id1, b1 in bg1:
                for id2, b2 in bg2:
                    sim = _jaccard(b1, b2)
                    if sim > max_cross_sim:
                        max_cross_sim = sim
                    if sim >= similarity_threshold:
                        high_sim_pairs.append({"pair": [id1, id2], "splits": [s1, s2], "similarity": round(sim, 4)})

    # 5. Evidence verbatim & ACL / unseen-doc isolation checks
    snippet_mismatches: list[str] = []
    acl_inconsistencies: list[str] = []
    dev_unseen_doc_leaks: list[str] = []
    missing_ref_answers: list[str] = []
    for r in all_rows:
        cid = r["case_id"]
        if not (r.get("reference_answer") or "").strip():
            missing_ref_answers.append(cid)
        for ev in r.get("reference_evidence") or []:
            txt = doc_texts.get(ev.get("doc_id", ""))
            snip = ev.get("snippet") or ""
            if txt is not None and snip and snip not in txt:
                snippet_mismatches.append(f"{cid}:{ev.get('doc_id')}")
        for did in r.get("reference_document_ids") or []:
            if did in restricted_docs and r.get("expected_behavior") == "answer":
                dept, roles = restricted_docs[did]
                uc = r.get("user_context") or {}
                if uc.get("access_role") not in roles:
                    acl_inconsistencies.append(f"{cid}:role_mismatch({did})")
                if dept and uc.get("department") != dept:
                    acl_inconsistencies.append(f"{cid}:dept_mismatch({did})")
        if r.get("split") == "dev_debug":
            if set(r.get("reference_document_ids") or []) & unseen_doc_ids:
                dev_unseen_doc_leaks.append(cid)

    # 6. Per-split distribution summary (safe to display without exposing holdout text)
    distributions: dict[str, Any] = {}
    for sp, rows in by_split.items():
        if not rows:
            continue
        distributions[sp] = {
            "count": len(rows),
            "unseen_doc_count": sum(1 for r in rows if r.get("unseen_doc_generalization")),
            "by_category": dict(sorted(Counter(r.get("category", "") for r in rows).items())),
            "by_domain_scenario": dict(sorted(Counter(r.get("domain_scenario", "") for r in rows).items())),
            "by_difficulty": dict(sorted(Counter(r.get("difficulty", "") for r in rows).items())),
            "by_expected_behavior": dict(sorted(Counter(r.get("expected_behavior", "") for r in rows).items())),
        }

    passed = not (
        dup_ids
        or dup_q_ids
        or tuned_leakage
        or cross_family_overlaps
        or high_sim_pairs
        or snippet_mismatches
        or acl_inconsistencies
        or dev_unseen_doc_leaks
        or missing_ref_answers
    )
    return {
        "passed": passed,
        "total_cases": len(all_rows),
        "splits": {sp: len(rows) for sp, rows in by_split.items()},
        "unseen_holdout_docs": sorted(unseen_doc_ids),
        "checks": {
            "duplicate_case_ids": dup_ids,
            "duplicate_questions": dup_q_ids,
            "tuned_5_leakage": tuned_leakage,
            "cross_split_semantic_family_overlaps": cross_family_overlaps,
            "cross_split_high_similarity_pairs": high_sim_pairs,
            "max_cross_split_bigram_similarity": round(max_cross_sim, 4),
            "snippet_mismatches": snippet_mismatches,
            "acl_inconsistencies": acl_inconsistencies,
            "dev_unseen_doc_leaks": dev_unseen_doc_leaks,
            "missing_reference_answers": missing_ref_answers,
        },
        "distributions": distributions,
    }
