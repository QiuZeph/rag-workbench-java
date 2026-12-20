from __future__ import annotations

import argparse
import json
from pathlib import Path

from .budget import BudgetConfig, BudgetController
from .calibrated_eval import load_corpus_manifest, replay_report, write_calibrated_reports
from .client import JavaEvalClient
from .leakage import audit_dataset
from .preflight import run_preflight_checks
from .runner import run_evaluation


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(prog="rag-eval", description="Independent RAGAS + DeepEval evaluation CLI for rag-workbench-java")
    p.add_argument("--config", default="evaluation/configs/default.json", help="Path to evaluation config JSON")
    p.add_argument("--models", default="evaluation/configs/models.json", help="Path to model registry JSON")
    p.add_argument("--mode", choices=["offline", "dry-run", "live"], default=None, help="Execution mode (default from config)")
    p.add_argument("--split", choices=["all", "dev_debug", "val_select", "test_holdout"], default=None, help="Dataset split")
    p.add_argument("--ask-mode", choices=["deep", "basic"], default=None, help="QA mode for controlled experiments (deep=Agentic RAG, basic=Basic RAG)")
    p.add_argument("--max-samples", type=int, default=None, help="Cap number of evaluated samples")
    p.add_argument("--case-ids", default=None, help="Comma-separated case_ids to evaluate (optional)")
    p.add_argument("--run-id", default=None, help="Explicit run identifier (useful with --resume)")
    p.add_argument("--resume", action="store_true", help="Resume from checkpoint.jsonl if present")
    p.add_argument("--allow-live", action="store_true", help="Required flag for live mode (also needs RAG_EVAL_ALLOW_LIVE=true)")
    p.add_argument("--route-badcases", action="store_true", help="Append dev_debug bad cases to badcases_pool.jsonl")
    p.add_argument("--preflight", action="store_true", help="Run pre-flight readiness checks without calling any LLM")
    p.add_argument("--check-java", action="store_true", help="During --preflight, also probe Java /api/health and /api/docs")
    p.add_argument("--audit-dataset", action="store_true", help="Run offline dataset quality & anti-leakage audit (no holdout text printed)")
    p.add_argument("--replay-report", default=None, help="Path to an existing report.json to replay offline with v2 calibrated evaluation (read-only on source)")
    p.add_argument("--corpus-manifest", default=None, help="Optional corpus manifest.json path for --replay-report gold reachability audit")
    p.add_argument("--replay-out", default=None, help="Optional output directory to write standalone report_v2.json and report_v2.md (never modifies original report)")
    return p


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    repo_root = Path.cwd()

    if args.replay_report:
        src_path = Path(args.replay_report)
        if not src_path.is_absolute():
            src_path = repo_root / src_path
        raw_report = json.loads(src_path.read_text(encoding="utf-8"))
        manifest = (
            load_corpus_manifest(repo_root, args.corpus_manifest, strict=True)
            if args.corpus_manifest is not None
            else None
        )
        payload = replay_report(raw_report, corpus_manifest=manifest, repo_root=repo_root)
        if args.replay_out:
            out_dir = Path(args.replay_out)
            if not out_dir.is_absolute():
                out_dir = repo_root / out_dir
            paths = write_calibrated_reports(out_dir, payload)
            print(f"Replayed '{payload['run_id']}' ({payload['version']}). Reports: {paths}")
        else:
            print(json.dumps(payload, ensure_ascii=False, indent=2))
        return 0

    config = json.loads((repo_root / args.config).read_text(encoding="utf-8"))
    models_cfg = json.loads((repo_root / args.models).read_text(encoding="utf-8"))

    if args.split:
        config["split"] = args.split

    if args.audit_dataset:
        report = audit_dataset(repo_root / config["dataset_dir"], repo_root / config["corpus_dir"])
        print(json.dumps(report, ensure_ascii=False, indent=2))
        return 0 if report["passed"] else 2

    if args.preflight:
        client = None
        if args.check_java:
            budget = BudgetController(BudgetConfig(max_retries=0), mode="offline")
            client = JavaEvalClient(config.get("java_base_url", "http://127.0.0.1:8080"), mode="offline", budget=budget, timeout_s=5.0)
        pf = run_preflight_checks(
            config=config,
            models_cfg=models_cfg,
            repo_root=repo_root,
            check_java=args.check_java,
            health_fn=(lambda: client.get_health(allow_preflight=True)) if client else None,
            docs_fn=(lambda: client.list_documents(allow_preflight=True)) if client else None,
        )
        print(json.dumps(pf, ensure_ascii=False, indent=2))
        return 0 if pf["ready_for_live"] else 2

    mode = args.mode or config.get("mode", "offline")
    case_ids = [s.strip() for s in args.case_ids.split(",") if s.strip()] if args.case_ids else None
    res = run_evaluation(
        config=config,
        models_cfg=models_cfg,
        mode=mode,
        repo_root=repo_root,
        split=args.split,
        ask_mode=args.ask_mode,
        max_samples=args.max_samples,
        case_ids=case_ids,
        run_id=args.run_id,
        resume=args.resume,
        allow_live_flag=args.allow_live,
        route_badcases=args.route_badcases,
    )
    if mode == "dry-run":
        print(json.dumps(res, ensure_ascii=False, indent=2))
    else:
        print(f"Completed run '{res['run_id']}' ({mode}). Reports: {res['paths']}")
    return 0
