from __future__ import annotations

import csv
import json
import math
from pathlib import Path
from typing import Any

from .calibrated_eval import (
    evaluate_records_calibrated,
    render_calibrated_markdown,
    write_calibrated_reports,
)
from .trace_audit import audit_records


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
    generalization_metrics: dict[str, Any] | None = None,
    corpus_manifest: dict[str, Any] | None = None,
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
    overall_na: dict[str, int] = {}
    overall_framework: dict[str, str] = {}
    by_category: dict[str, dict[str, list[float]]] = {}
    latencies: list[float] = []
    tokens_list: list[float] = []
    prompt_tokens_list: list[float] = []
    completion_tokens_list: list[float] = []
    calls_list: list[float] = []

    for rec in records:
        cat = rec.get("category", "unknown")
        by_category.setdefault(cat, {})
        for m in rec.get("agentic_metrics", []):
            name = m["name"]
            det = m.get("details") or {}
            overall_framework[name] = m.get("framework", "python_rule")
            if det.get("applicable") is False:
                overall_na[name] = overall_na.get(name, 0) + 1
                continue
            overall_metrics.setdefault(name, []).append(float(m["score"]))
            overall_pass.setdefault(name, []).append(1.0 if m.get("passed") else 0.0)
            by_category[cat].setdefault(name, []).append(float(m["score"]))
            if name == "efficiency_stats":
                latencies.append(float(det.get("latency_ms", 0.0)))
                tokens_list.append(float(det.get("tokens", 0.0)))
                prompt_tokens_list.append(float(det.get("prompt_tokens", 0.0)))
                completion_tokens_list.append(float(det.get("completion_tokens", 0.0)))
                calls_list.append(float(det.get("model_calls", 0.0)))

    all_metric_names = sorted(set(overall_metrics.keys()) | set(overall_na.keys()))
    rule_summary = {
        name: {
            "framework": overall_framework.get(name, "python_rule"),
            "scored_count": len(overall_metrics.get(name, [])),
            "na_count": overall_na.get(name, 0),
            "mean_score": round(mean(overall_metrics[name]), 4) if overall_metrics.get(name) else None,
            "pass_rate": round(mean(overall_pass[name]), 4) if overall_pass.get(name) else None,
        }
        for name in all_metric_names
    }
    category_summary = {
        cat: {name: round(mean(vals), 4) for name, vals in sorted(m_map.items())}
        for cat, m_map in sorted(by_category.items())
    }

    calibrated_eval = evaluate_records_calibrated(
        records,
        metadata=metadata,
        legacy_python_rule_metrics=rule_summary,
        legacy_retrieval_comparison=scheme_summary,
        schemes=schemes,
        ks=ks,
        corpus_manifest=corpus_manifest,
    )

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
        "generalization_metrics": generalization_metrics or {},
        "by_category": category_summary,
        "efficiency": {
            "latency_ms_p50": round(percentile(latencies, 50), 2),
            "latency_ms_p95": round(percentile(latencies, 95), 2),
            "total_tokens": int(sum(tokens_list)),
            "total_prompt_tokens": int(sum(prompt_tokens_list)),
            "total_completion_tokens": int(sum(completion_tokens_list)),
            "mean_tokens_per_case": round(mean(tokens_list), 1),
            "total_model_calls": int(sum(calls_list)),
        },
        "budget": budget_snapshot,
        "trace_audit": audit_records(records),
        "calibrated_eval": calibrated_eval,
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
        "## 3. 普通 Python 确定性规则指标（`python_rule`，区分流程完成与业务任务完成）",
        "| 指标 | 层级 | 有效样本数 | N/A 数 | 均值 | 通过率 |",
        "| :--- | :---: | :---: | :---: | :---: | :---: |",
    ])
    for name, vals in report.get("python_rule_metrics", {}).items():
        ms = "N/A" if vals.get("mean_score") is None else f"{vals['mean_score']:.4f}"
        pr = "N/A" if vals.get("pass_rate") is None else f"{vals['pass_rate']:.2%}"
        lines.append(f"| `{name}` | `{vals['framework']}` | {vals['scored_count']} | {vals.get('na_count', 0)} | {ms} | {pr} |")

    rg = report.get("ragas") or {}
    lines.extend(["", f"## 4. RAGAS 框架指标（状态：`{rg.get('status')}`）"])
    if rg.get("metrics"):
        lines.extend([
            "| 指标 | 适用样本数 | N/A 数 | 有效评分样本数 | 评分覆盖率 | 解析失败 | 运行失败 | JSON修复 | 缓存命中 | 均值（仅有效样本） |",
            "| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |",
        ])
        for m_name, mv in rg["metrics"].items():
            ms = "N/A" if mv.get("mean_score") is None else f"{mv['mean_score']:.4f}"
            cov = mv.get("scored_coverage")
            cov_s = "N/A" if cov is None else f"{cov:.1%}"
            lines.append(
                f"| `{m_name}` | {mv.get('applicable_count', mv.get('scored_count', 0))} | {mv.get('na_count', 0)} "
                f"| {mv.get('scored_count', 0)} | {cov_s} | {mv.get('parse_failed_count', 0)} "
                f"| {mv.get('runtime_failed_count', 0)} | {mv.get('json_repaired_count', 0)} "
                f"| {mv.get('cached_count', 0)} | {ms} |"
            )
        faith_mv = rg["metrics"].get("faithfulness") or {}
        if faith_mv.get("missing_generation_context_count", 0) > 0:
            missing_ids = [c.get("case_id", "") for c in (faith_mv.get("missing_generation_context_cases") or [])]
            lines.append(
                f"- `faithfulness` 缺少实际生成上下文（未回退检索上下文）：{faith_mv['missing_generation_context_count']} 例（`{', '.join(missing_ids)}`）"
            )
        if faith_mv.get("legacy_context_fallback_count", 0) > 0:
            lines.append(
                f"- `faithfulness` 历史记录兼容回退（无 `generation_contexts` 字段）：{faith_mv['legacy_context_fallback_count']} 例"
            )
    elif rg.get("reason"):
        lines.append(f"> {rg['reason']}")

    de = report.get("deepeval") or {}
    lines.extend(["", f"## 5. DeepEval 框架指标（状态：`{de.get('status')}`，业务指标管理：`{meta.get('business_metrics_manager', 'python_rule')}`）"])
    if de.get("metrics"):
        lines.extend([
            "| 指标 | 对应业务指标 | 层级 | 适用样本数 | N/A 数 | 评分样本数 | 通过率 | 缓存命中 | 失败数 | 均值 |",
            "| :--- | :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |",
        ])
        for m_name, mv in de["metrics"].items():
            ms = "N/A" if mv.get("mean_score") is None else f"{mv['mean_score']:.4f}"
            pr = "N/A" if mv.get("pass_rate") is None else f"{mv['pass_rate']:.2%}"
            lines.append(
                f"| `{m_name}` | `{mv.get('canonical_metric', '')}` | `{mv.get('tier', '')}` "
                f"| {mv.get('applicable_count', mv.get('scored_count', 0))} | {mv.get('na_count', 0)} "
                f"| {mv.get('scored_count', 0)} | {pr} | {mv.get('cached_count', 0)} | {mv.get('failed_count', 0)} | {ms} |"
            )
    elif de.get("reason"):
        lines.append(f"> {de['reason']}")

    gm = report.get("generalization_metrics") or {}
    if gm:
        cl = gm.get("clarification") or {}
        ps = gm.get("plan_stability") or {}
        rc = gm.get("refusal_and_citation_boundaries") or {}
        dg = gm.get("document_generalization") or {}
        lines.extend([
            "",
            "## 6. 泛化专项指标（过度澄清 / 规划稳定性 / 拒答引用边界 / 新文档泛化）",
            f"- 误澄清率：`{cl.get('false_clarification_rate')}`（{cl.get('false_clarification_count', 0)}/{cl.get('sufficient_context_count', 0)}） | 必要澄清召回率：`{cl.get('necessary_clarification_recall')}`（{cl.get('necessary_clarification_hits', 0)}/{cl.get('must_clarify_count', 0)}）",
            f"- 首次规划成功率：`{ps.get('first_try_plan_success_rate')}` | 纠错重试成功率：`{ps.get('plan_repair_success_rate')}` | 规划降级率：`{ps.get('plan_degradation_rate')}`",
            f"- 纯拒答零引用率：`{rc.get('pure_refusal_zero_citation_rate')}` | 部分证据有效引用率：`{rc.get('partial_evidence_valid_citation_rate')}` | 相似不适用通过率：`{rc.get('similar_inapplicable_pass_rate')}` | 冲突双引用率：`{rc.get('conflict_dual_citation_rate')}`",
            f"- 新文档泛化子集：`n={dg.get('unseen_docs_subset', {}).get('count', 0)}`, task={dg.get('unseen_docs_subset', {}).get('task_completion_rate')}, cit={dg.get('unseen_docs_subset', {}).get('citation_validity_rate')} | 已知文档子集：`n={dg.get('seen_docs_subset', {}).get('count', 0)}`",
        ])

    eff = report["efficiency"]
    bud = report["budget"]
    lines.extend([
        "",
        "## 6. 效率与预算统计（严格区分实际消耗、预估消耗与无法获取的消耗）",
        f"- 延迟：P50 = `{eff['latency_ms_p50']} ms`，P95 = `{eff['latency_ms_p95']} ms`",
        f"- 业务样本 Token 汇总：`{eff['total_tokens']}`（输入 `{eff.get('total_prompt_tokens', 0)}` / 输出 `{eff.get('total_completion_tokens', 0)}`，均值 `{eff['mean_tokens_per_case']}` / 题），总模型调用 `{eff['total_model_calls']}` 次",
        f"- 预算控制：请求 `{bud.get('requests_used')}/{bud.get('max_requests')}` | 实际记录 Token `{bud.get('actual_tokens_recorded')}`（输入 `{bud.get('actual_input_tokens_recorded', 0)}` / 输出 `{bud.get('actual_output_tokens_recorded', 0)}`） | 未核销预估 Token `{bud.get('estimated_tokens_unreconciled')}` | 无法获取 usage 调用 `{bud.get('untracked_third_party_calls')}` | 重试 `{bud.get('retries_used', 0)}` | 失败 `{bud.get('failed_calls', 0)}` | 缓存命中 `{bud.get('cache_hits', 0)}`",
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

    audit = report.get("trace_audit")
    if audit:
        lines.extend(["", "## 8. 流程复核（不计入评分）", "",
                      f"含逐轮记录 {audit['trace_count']} 题，可核对引用 {audit['citation_audited_count']} 题。",
                      "同句引用仅表示来源编号共同出现。未覆盖的断言可能未用于回答，需要人工复核。缺少轨迹时不推断通过或失败。",
                      f"规则触发次数（含同题多轮） `{audit['rule_counts']}`"])
        for item in audit["cases"]:
            if item["flags"]:
                lines.append(f"- `{item['case_id']}` — {', '.join(item['flags'])}")

    calibrated = report.get("calibrated_eval")
    if calibrated:
        lines.append(
            render_calibrated_markdown(
                calibrated,
                run_id=str(report.get("run_id", "unknown")),
                metadata=meta,
                ks=ks,
                standalone=False,
            ).rstrip("\n")
        )

    md_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    out_paths = {"json": str(json_path), "csv": str(csv_path), "markdown": str(md_path)}
    if calibrated:
        replay_payload = {
            "run_id": report.get("run_id", "unknown"),
            "version": calibrated.get("version"),
            "baseline_metric_version": calibrated.get("baseline_metric_version"),
            "source_metadata": {
                "mode": meta.get("mode"),
                "ask_mode": meta.get("ask_mode"),
                "dataset_version": meta.get("dataset_version"),
                "split": meta.get("split"),
                "corpus_version": meta.get("corpus_version"),
                "answer_model": meta.get("answer_model"),
                "judge_model": meta.get("judge_model"),
                "git_commit": meta.get("git_commit"),
            },
            "legacy_preserved": {
                "counts": report.get("counts") or {},
                "python_rule_metrics": report.get("python_rule_metrics") or {},
                "retrieval_comparison": report.get("retrieval_comparison") or {},
                "badcase_count": len(report.get("badcases") or []),
                "badcase_ids": [b.get("case_id") for b in (report.get("badcases") or [])],
            },
            "calibrated_eval": calibrated,
        }
        out_paths.update(write_calibrated_reports(out_dir, replay_payload, ks=ks))
    return out_paths
