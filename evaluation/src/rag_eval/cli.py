from __future__ import annotations

import argparse
import json
from pathlib import Path

from .budget import BudgetConfig, BudgetController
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
    return p


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    repo_root = Path.cwd()
    config = json.loads((repo_root / args.config).read_text(encoding="utf-8"))
    models_cfg = json.loads((repo_root / args.models).read_text(encoding="utf-8"))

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
