from __future__ import annotations

import json
from pathlib import Path
from typing import Any

BADCASE_TAXONOMY = {
    "acl_leak": "权限越权泄漏",
    "missing_citation": "无依据回答/缺少引用",
    "clarification_missed": "缺失用户条件未澄清",
    "conflict_unresolved": "冲突未合理消歧或缺少双边引用",
    "ineffective_retrieval_loop": "无效重复检索循环",
    "bad_termination": "终止条件异常",
    "low_slot_coverage": "事实槽覆盖不足",
    "tool_mismatch": "工具调用不符合预期",
    "task_failed": "任务未完成/行为不符",
}


def classify_badcase(case_record: dict[str, Any]) -> dict[str, Any] | None:
    """Inspect a completed case record and classify root cause if any metric failed."""
    metrics = {m["name"]: m for m in case_record.get("agentic_metrics", [])}
    failed = [m for m in metrics.values() if not m.get("passed", True)]
    if not failed:
        return None

    labels: list[str] = []
    tc = metrics.get("task_completion", {})
    if not tc.get("passed", True) and "ACL leak" in tc.get("reason", ""):
        labels.append("acl_leak")
    elif not tc.get("passed", True):
        labels.append("task_failed")

    if not metrics.get("citation_validity", {}).get("passed", True):
        labels.append("missing_citation")
    cc = metrics.get("conflict_and_clarification", {})
    if not cc.get("passed", True):
        labels.append("clarification_missed" if case_record.get("expected_behavior") == "clarify" else "conflict_unresolved")
    if not metrics.get("ineffective_retrieval_efficiency", {}).get("passed", True):
        labels.append("ineffective_retrieval_loop")
    if not metrics.get("termination_reason", {}).get("passed", True):
        labels.append("bad_termination")
    if not metrics.get("slot_coverage", {}).get("passed", True):
        labels.append("low_slot_coverage")
    if not metrics.get("tool_correctness", {}).get("passed", True):
        labels.append("tool_mismatch")

    return {
        "case_id": case_record["case_id"],
        "split": case_record.get("split", "unknown"),
        "category": case_record.get("category", "unknown"),
        "labels": labels or ["task_failed"],
        "failed_metrics": [{"name": m["name"], "score": m["score"], "reason": m["reason"]} for m in failed],
        "routed_to": "dev_debug_badcases_pool",
        "holdout_leakage_note": (
            "Originated from test_holdout; logged for inspection ONLY and NEVER copied into dev_debug.jsonl."
            if case_record.get("split") == "test_holdout"
            else "Eligible for dev_debug iteration."
        ),
    }


def append_badcases(pool_path: Path, badcases: list[dict[str, Any]], *, allow_holdout_reflow: bool = False) -> int:
    """Append classified bad cases to badcases_pool.jsonl while preventing test_holdout leakage."""
    pool_path.parent.mkdir(parents=True, exist_ok=True)
    written = 0
    with pool_path.open("a", encoding="utf-8") as fh:
        for bc in badcases:
            if bc.get("split") == "test_holdout" and not allow_holdout_reflow:
                # Never leak holdout samples into training/debug reflow pool by default.
                continue
            fh.write(json.dumps(bc, ensure_ascii=False) + "\n")
            written += 1
    return written
