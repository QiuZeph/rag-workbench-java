from __future__ import annotations

import csv
import json
import math
from pathlib import Path
from typing import Any


def percentile(values: list[float], p: float) -> float:
    if not values:
        return 0.0
    s = sorted(values)
    k = (len(s) - 1) * (p / 100.0)
    f = math.floor(k)
    c = math.ceil(k)
    if f == c:
        return float(s[int(k)])
    return float(s[f] + (s[c] - s[f]) * (k - f))


def mean(values: list[float]) -> float:
    return sum(values) / len(values) if values else 0.0


def aggregate_report(
    *,
    run_id: str,
    metadata: dict[str, Any],
    records: list[dict[str, Any]],
    schemes: list[str],
    ks: list[int],
    badcases: list[dict[str, Any]],
    budget_snapshot: dict[str, Any],
    ragas_result: dict[str, Any] | None = None,
    deepeval_result: dict[str, Any] | None = None,
) -> dict[str, Any]:
    scheme_summary: dict[str, dict[str, float]] = {}
    for scheme in schemes:
        buckets: dict[str, list[float]] = {}
        for rec in records:
            if not rec.get("has_gold_docs"):
                continue
            scores = (rec.get("retrieval") or {}).get(scheme) or {}
            for k_name, val in scores.items():
                buckets.setdefault(k_name, []).append(float(val))
        scheme_summary[scheme] = {k_name: round(mean(vals), 4) for k_name, vals in sorted(buckets.items())}

    overall_metrics: dict[str, list[float]] = {}
    overall_pass: dict[str, list[float]] = {}
    overall_framework: dict[str, str] = {}
    by_category: dict[str, dict[str, list[float]]] = {}
    latencies: list[float] = []
    tokens_list: list[float] = []
    calls_list: list[float] = []

    for rec in records:
        cat = rec.get("category", "unknown")
        by_category.setdefault(cat, {})
        for m in rec.get("agentic_metrics", []):
            name = m["name"]
            overall_metrics.setdefault(name, []).append(float(m["score"]))
            overall_pass.setdefault(name, []).append(1.0 if m.get("passed") else 0.0)
            overall_framework[name] = m.get("framework", "python_rule")
            by_category[cat].setdefault(name, []).append(float(m["score"]))
            if name == "efficiency_stats":
                det = m.get("details") or {}
                latencies.append(float(det.get("latency_ms", 0.0)))
                tokens_list.append(float(det.get("tokens", 0.0)))
                calls_list.append(float(det.get("model_calls", 0.0)))

    rule_summary = {
        name: {
            "framework": overall_framework.get(name, "python_rule"),
            "scored_count": len(vals),
            "mean_score": round(mean(vals), 4),
            "pass_rate": round(mean(overall_pass.get(name, [])), 4),
        }
        for name, vals in sorted(overall_metrics.items())
    }
    category_summary = {
        cat: {name: round(mean(vals), 4) for name, vals in sorted(m_map.items())}
        for cat, m_map in sorted(by_category.items())
    }

    return {
        "run_id": run_id,
        "disclaimer": (
            "OFFLINE/SYNTHETIC EVALUATION RESULT. NOT REAL LLM/PRODUCTION METRICS."
            if metadata.get("mode") != "live"
            else "LIVE EVALUATION RESULT."
        ),
        "metadata": metadata,
        "counts": {
            "total_evaluated": len(records),
            "answerable_with_gold": sum(1 for r in records if r.get("has_gold_docs")),
            "badcase_count": len(badcases),
            "cache_hits": sum(1 for r in records if r.get("from_cache")),
            "checkpoint_hits": sum(1 for r in records if r.get("from_checkpoint")),
        },
        "retrieval_comparison": scheme_summary,
        "python_rule_metrics": rule_summary,
        "ragas": ragas_result or {"status": "skipped_in_non_live_mode", "metrics": {}},
        "deepeval": deepeval_result or {"status": "skipped_in_non_live_mode", "metrics": {}},
        "by_category": category_summary,
        "efficiency": {
            "latency_ms_p50": round(percentile(latencies, 50), 2),
            "latency_ms_p95": round(percentile(latencies, 95), 2),
            "total_tokens": int(sum(tokens_list)),
            "mean_tokens_per_case": round(mean(tokens_list), 1),
            "total_model_calls": int(sum(calls_list)),
        },
        "budget": budget_snapshot,
        "badcases": badcases,
        "records": records,
    }


def write_reports(out_dir: Path, report: dict[str, Any], ks: list[int]) -> dict[str, str]:
    out_dir.mkdir(parents=True, exist_ok=True)
    json_path = out_dir / "report.json"
    csv_path = out_dir / "cases.csv"
    md_path = out_dir / "report.md"

    json_path.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")

    fieldnames = ["case_id", "mode", "split", "category", "expected_behavior", "from_cache", "from_checkpoint",
                  "task_completion", "citation_validity", "termination_reason", "slot_coverage", "tool_correctness",
                  "ineffective_retrieval_efficiency", "conflict_and_clarification", "latency_ms", "tokens"]
    with csv_path.open("w", encoding="utf-8-sig", newline="") as fh:
        writer = csv.DictWriter(fh, fieldnames=fieldnames)
        writer.writeheader()
        for rec in report.get("records", []):
            mm = {m["name"]: m for m in rec.get("agentic_metrics", [])}
            eff = mm.get("efficiency_stats", {}).get("details", {})
            writer.writerow({
                "case_id": rec["case_id"],
                "mode": rec.get("mode", ""),
                "split": rec.get("split", ""),
                "category": rec.get("category", ""),
                "expected_behavior": rec.get("expected_behavior", ""),
                "from_cache": rec.get("from_cache", False),
                "from_checkpoint": rec.get("from_checkpoint", False),
                "task_completion": mm.get("task_completion", {}).get("score", ""),
                "citation_validity": mm.get("citation_validity", {}).get("score", ""),
                "termination_reason": mm.get("termination_reason", {}).get("score", ""),
                "slot_coverage": mm.get("slot_coverage", {}).get("score", ""),
                "tool_correctness": mm.get("tool_correctness", {}).get("score", ""),
                "ineffective_retrieval_efficiency": mm.get("ineffective_retrieval_efficiency", {}).get("score", ""),
                "conflict_and_clarification": mm.get("conflict_and_clarification", {}).get("score", ""),
                "latency_ms": eff.get("latency_ms", ""),
                "tokens": eff.get("tokens", ""),
            })

    meta = report["metadata"]
    lines = [
        f"# 评测报告：`{report['run_id']}`",
        "",
        f"> **声明**：{report['disclaimer']}",
        "",
        "## 1. 实验元信息",
        f"- 运行模式：`{meta.get('mode')}` | 数据源：`{meta.get('data_source')}` | 语料版本：`{meta.get('corpus_version')}`",
        f"- 数据集版本：`{meta.get('dataset_version')}` | Git Commit：`{meta.get('git_commit')}` | Checkpoint 拒绝数：`{meta.get('checkpoint_rejected_count', 0)}`",
        f"- 回答模型：`{meta.get('answer_model')}` | 裁判模型：`{meta.get('judge_model')}` | Prompt 版本：`{meta.get('prompt_version')}`",
        f"- 样本数：{report['counts']['total_evaluated']}（金标检索 {report['counts']['answerable_with_gold']}，执行缓存命中 {report['counts']['cache_hits']}，断点命中 {report['counts']['checkpoint_hits']}，Bad Case {report['counts']['badcase_count']}）",
        "",
        "## 2. 检索方案对照（5 方案）",
        "| 方案 | MRR | " + " | ".join(f"R@{k} | P@{k} | Hit@{k} | NDCG@{k}" for k in ks) + " |",
        "| :--- | :---: | " + " | ".join(":---: | :---: | :---: | :---:" for _ in ks) + " |",
    ]
    for scheme, vals in report.get("retrieval_comparison", {}).items():
        row = [scheme, f"{vals.get('mrr', 0.0):.4f}"]
        for k in ks:
            row.extend([
                f"{vals.get(f'recall@{k}', 0.0):.4f}",
                f"{vals.get(f'precision@{k}', 0.0):.4f}",
                f"{vals.get(f'hit_rate@{k}', 0.0):.4f}",
                f"{vals.get(f'ndcg@{k}', 0.0):.4f}",
            ])
        lines.append("| " + " | ".join(row) + " |")

    lines.extend([
        "",
        "## 3. 普通 Python 确定性规则指标（`python_rule`，非 DeepEval 框架）",
        "| 指标 | 层级 | 评分样本数 | 均值 | 通过率 |",
        "| :--- | :---: | :---: | :---: | :---: |",
    ])
    for name, vals in report.get("python_rule_metrics", {}).items():
        lines.append(f"| `{name}` | `{vals['framework']}` | {vals['scored_count']} | {vals['mean_score']:.4f} | {vals['pass_rate']:.2%} |")

    rg = report.get("ragas") or {}
    lines.extend(["", f"## 4. RAGAS 框架指标（状态：`{rg.get('status')}`）"])
    if rg.get("metrics"):
        lines.extend(["| 指标 | 评分样本数 | 缓存命中 | 失败数 | 均值 |", "| :--- | :---: | :---: | :---: | :---: |"])
        for m_name, mv in rg["metrics"].items():
            ms = "N/A" if mv.get("mean_score") is None else f"{mv['mean_score']:.4f}"
            lines.append(f"| `{m_name}` | {mv.get('scored_count', 0)} | {mv.get('cached_count', 0)} | {mv.get('failed_count', 0)} | {ms} |")
    elif rg.get("reason"):
        lines.append(f"> {rg['reason']}")

    de = report.get("deepeval") or {}
    lines.extend(["", f"## 5. DeepEval 框架指标（状态：`{de.get('status')}`）"])
    if de.get("metrics"):
        lines.extend(["| 指标 | 层级 | 评分样本数 | 缓存命中 | 失败数 | 均值 |", "| :--- | :---: | :---: | :---: | :---: | :---: |"])
        for m_name, mv in de["metrics"].items():
            ms = "N/A" if mv.get("mean_score") is None else f"{mv['mean_score']:.4f}"
            lines.append(f"| `{m_name}` | `{mv.get('tier', '')}` | {mv.get('scored_count', 0)} | {mv.get('cached_count', 0)} | {mv.get('failed_count', 0)} | {ms} |")
    elif de.get("reason"):
        lines.append(f"> {de['reason']}")

    eff = report["efficiency"]
    bud = report["budget"]
    lines.extend([
        "",
        "## 6. 效率与预算统计（区分预估与实际）",
        f"- 延迟：P50 = `{eff['latency_ms_p50']} ms`，P95 = `{eff['latency_ms_p95']} ms`",
        f"- 业务样本 Token 汇总：`{eff['total_tokens']}`（均值 `{eff['mean_tokens_per_case']}` / 题），总模型调用 `{eff['total_model_calls']}` 次",
        f"- 预算控制：请求 `{bud.get('requests_used')}/{bud.get('max_requests')}` | 实际记录 Token `{bud.get('actual_tokens_recorded')}` | 未核销预估 Token `{bud.get('estimated_tokens_unreconciled')}` | 第三方未透出 usage 调用 `{bud.get('untracked_third_party_calls')}`",
        f"- > **软上限声明**：{bud.get('soft_cap_disclaimer', '')}",
        "",
        "## 7. Bad Case 列表",
        "",
    ])
    if not report.get("badcases"):
        lines.append("无 Bad Case。")
    else:
        for bc in report["badcases"]:
            lines.append(f"- `{bc['case_id']}`（{bc['split']} / {bc['category']}）：标签 `{bc['labels']}` — {bc['holdout_leakage_note']}")

    md_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return {"json": str(json_path), "csv": str(csv_path), "markdown": str(md_path)}
