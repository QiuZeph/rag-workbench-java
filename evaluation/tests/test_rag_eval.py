from __future__ import annotations

import io
import json
import os
import sys
import tempfile
import unittest
import urllib.error
import urllib.request
import zipfile
from pathlib import Path
from unittest import mock

EVAL_ROOT = Path(__file__).resolve().parents[1]
REPO_ROOT = EVAL_ROOT.parent
sys.path.insert(0, str(EVAL_ROOT / "src"))

from rag_eval.adapters.deepeval_adapter import evaluate_agentic_case, evaluate_with_deepeval_live
from rag_eval.adapters.ragas_adapter import RAGAS_METRIC_SPECS, evaluate_with_ragas
from rag_eval.badcase import append_badcases, classify_badcase
from rag_eval.budget import (
    BudgetConfig,
    BudgetController,
    BudgetExceededError,
    ExternalCallBlockedError,
    estimate_dry_run_cost,
)
from rag_eval.cache import CheckpointStore, EvalCache, build_cache_key, compute_sample_hash
from rag_eval.client import JavaEvalClient
from rag_eval.models import EvalCase
from rag_eval.preflight import run_preflight_checks
from rag_eval.retrieval_metrics import (
    hit_rate_at_k,
    mrr,
    ndcg_at_k,
    precision_at_k,
    recall_at_k,
    select_scheme_hits,
)
from rag_eval.runner import load_dataset, run_evaluation


class _FakeJavaLiveClient:
    """In-memory stub for live-path unit tests (zero network calls)."""

    def __init__(self, mode: str = "live", indexed_files: list[str] | None = None) -> None:
        self.mode = mode
        self.indexed_files = indexed_files or []
        self.ask_calls = 0

    def get_health(self, *, allow_preflight: bool = False) -> dict:
        return {"status": "ready", "mode": self.mode, "indexedChunks": 100}

    def list_documents(self, *, allow_preflight: bool = False) -> dict:
        return {"items": [{"name": fn, "status": "indexed"} for fn in self.indexed_files]}

    def retrieve_debug(self, **kwargs) -> dict:
        return {
            "bm25Top": [{"chunkId": "c1", "docId": "doc-as-v2", "snippet": "2 小时内", "scores": {"bm25": 0.9}}],
            "vectorTop": [{"chunkId": "c1", "docId": "doc-as-v2", "snippet": "2 小时内", "scores": {"vector": 0.9}}],
            "rrfTop": [{"chunkId": "c1", "docId": "doc-as-v2", "snippet": "2 小时内"}],
            "finalTop": [{"chunkId": "c1", "docId": "doc-as-v2", "snippet": "2 小时内"}],
        }

    def ask(self, **kwargs) -> dict:
        self.ask_calls += 1
        return {
            "question": kwargs["question"],
            "answer": "未发货订单 2 小时内自动退回[1]。",
            "evidenceLevel": "NORMAL",
            "citations": [{"index": 1, "docId": "doc-as-v2", "chunkId": "c1", "snippet": "2 小时内"}],
            "timingsMs": {"total": 320.0},
            "agentic": {
                "rounds": 1,
                "totalSlots": 1,
                "coveredSlots": 1,
                "retrievalsUsed": 1,
                "modelCalls": 3,
                "estimatedTokens": 1500,
                "actualTokens": 1120,
                "terminationReason": "all_slots_supported",
                "stages": [{"stage": "plan", "round": 0}],
                "attemptedQueries": [{"query": kwargs["question"], "round": 1, "newPoolEntries": 1, "newMissingSlotLinks": 1}],
            },
            "toolsCalled": ["retrieve"],
        }


class TestRetrievalMetricsAndSchemes(unittest.TestCase):
    def test_deterministic_retrieval_formulas(self) -> None:
        retrieved = ["d3", "d1", "d4", "d2", "d5"]
        gold = ["d1", "d2"]
        self.assertAlmostEqual(recall_at_k(retrieved, gold, 3), 0.5)
        self.assertAlmostEqual(recall_at_k(retrieved, gold, 5), 1.0)
        self.assertAlmostEqual(precision_at_k(retrieved, gold, 4), 0.5)
        self.assertAlmostEqual(hit_rate_at_k(retrieved, gold, 1), 0.0)
        self.assertAlmostEqual(hit_rate_at_k(retrieved, gold, 2), 1.0)
        self.assertAlmostEqual(mrr(retrieved, gold), 0.5)
        self.assertGreater(ndcg_at_k(retrieved, gold, 5), 0.6)
        self.assertLess(ndcg_at_k(retrieved, gold, 5), 1.0)

    def test_five_distinct_schemes(self) -> None:
        debug = {
            "bm25Top": [
                {"chunkId": "a", "docId": "da", "scores": {"bm25": 0.9}},
                {"chunkId": "b", "docId": "db", "scores": {"bm25": 0.2}},
            ],
            "vectorTop": [
                {"chunkId": "c", "docId": "dc", "scores": {"vector": 0.95}},
                {"chunkId": "b", "docId": "db", "scores": {"vector": 0.85}},
            ],
            "rrfTop": [{"chunkId": "b", "docId": "db"}, {"chunkId": "a", "docId": "da"}],
            "finalTop": [{"chunkId": "c", "docId": "dc"}, {"chunkId": "b", "docId": "db"}],
        }
        self.assertEqual([h["chunkId"] for h in select_scheme_hits(debug, "bm25_only")], ["a", "b"])
        self.assertEqual([h["chunkId"] for h in select_scheme_hits(debug, "vector_only")], ["c", "b"])
        self.assertEqual(set(h["chunkId"] for h in select_scheme_hits(debug, "hybrid_linear")), {"a", "b", "c"})
        self.assertEqual([h["chunkId"] for h in select_scheme_hits(debug, "hybrid_rrf")], ["b", "a"])
        self.assertEqual([h["chunkId"] for h in select_scheme_hits(debug, "hybrid_rrf_rerank")], ["c", "b"])


class TestBudgetAndSafetyGates(unittest.TestCase):
    def test_budget_limits_and_estimated_vs_actual_reconciliation(self) -> None:
        cfg = BudgetConfig(max_requests=3, max_total_tokens=1000, per_model_token_budget={"m1": 600})
        ctrl = BudgetController(cfg, mode="live")
        ctrl.reserve("m1", 400)
        with self.assertRaises(BudgetExceededError):
            ctrl.reserve("m1", 300)  # exceeds per-model 600 while reserved
        ctrl.record_actual("m1", 400, 150)  # actual much lower than estimated
        snap = ctrl.snapshot()
        self.assertEqual(snap["actual_tokens_recorded"], 150)
        self.assertEqual(snap["estimated_tokens_unreconciled"], 0)
        self.assertIn("SOFT", snap["soft_cap_disclaimer"])
        # Now m1 has 450 headroom left
        ctrl.reserve("m1", 300)
        ctrl.record_actual("m1", 300, None)  # untracked third-party call keeps estimate reserved
        self.assertEqual(ctrl.snapshot()["untracked_third_party_calls"], 1)

    def test_http_diagnostics_keep_only_error_code_and_status(self) -> None:
        client = JavaEvalClient("http://localhost", "live", BudgetController(BudgetConfig(max_retries=0), mode="live"))
        for body in (b'{"error":{"code":"PROVIDER_HTTP_ERROR","message":"private","details":{"upstreamStatus":429}}}',
                     b"private", b'{"error":{"code":"private text"}}'):
            failure = urllib.error.HTTPError("http://localhost", 502, "", {}, io.BytesIO(body))
            with mock.patch.object(urllib.request, "urlopen", side_effect=failure):
                with self.assertRaises(urllib.error.HTTPError) as raised:
                    client.retrieve_debug(query="private")
            self.assertEqual(raised.exception.code, 502)
            self.assertNotIn("private", str(raised.exception))
            if b"429" in body:
                self.assertIn("PROVIDER_HTTP_ERROR upstreamStatus=429", str(raised.exception))

    def test_retry_on_http_429(self) -> None:
        sleeps: list[float] = []
        ctrl = BudgetController(BudgetConfig(max_retries=2, base_backoff_ms=10), mode="live", sleep_fn=sleeps.append)
        attempts = {"n": 0}

        def flaky() -> str:
            attempts["n"] += 1
            if attempts["n"] < 3:
                raise urllib.error.HTTPError("http://x", 429, "Too Many Requests", {}, None)  # type: ignore
            return "ok"

        res = ctrl.execute_with_retry(flaky, lambda e: isinstance(e, urllib.error.HTTPError) and e.code == 429)
        self.assertEqual(res, "ok")
        self.assertEqual(ctrl.retries_used, 2)
        self.assertEqual(len(sleeps), 2)

    def test_offline_and_dry_run_block_external_calls(self) -> None:
        for mode in ("offline", "dry-run"):
            ctrl = BudgetController(BudgetConfig(), mode=mode)
            client = JavaEvalClient("http://127.0.0.1:8080", mode=mode, budget=ctrl)
            with self.assertRaises(ExternalCallBlockedError):
                client.retrieve_debug(query="test")
            with self.assertRaises(ExternalCallBlockedError):
                client.ask(question="test")
            with self.assertRaises(ExternalCallBlockedError):
                evaluate_with_ragas([], {}, ctrl, mode=mode)
            with self.assertRaises(ExternalCallBlockedError):
                evaluate_with_deepeval_live([], {}, ctrl, mode=mode)

    def test_live_mode_fails_closed_without_triple_gate(self) -> None:
        cfg = json.loads((EVAL_ROOT / "configs" / "default.json").read_text(encoding="utf-8"))
        models = json.loads((EVAL_ROOT / "configs" / "models.json").read_text(encoding="utf-8"))
        with self.assertRaises(PermissionError):
            run_evaluation(config=cfg, models_cfg=models, mode="live", repo_root=REPO_ROOT)

    def test_ragas_specs_and_dry_run_estimate(self) -> None:
        self.assertEqual({s["name"] for s in RAGAS_METRIC_SPECS},
                         {"faithfulness", "answer_relevancy", "context_precision", "context_recall"})
        models = json.loads((EVAL_ROOT / "configs" / "models.json").read_text(encoding="utf-8"))
        est = estimate_dry_run_cost(5, models)
        self.assertEqual(est["num_samples"], 5)
        self.assertGreater(est["estimated_tokens"]["grand_total"], 0)
        self.assertIn("SOFT", est["disclaimer"])


class TestCacheIsolationAndCheckpoint(unittest.TestCase):
    def test_cross_mode_cache_isolation_and_key_invalidation(self) -> None:
        s_hash = compute_sample_hash(question="q", reference_answer="a", reference_document_ids=["d1"], user_context={})
        base = dict(mode="offline", data_source="fixture:v1", corpus_version="v1.0.0", sample_hash=s_hash,
                    case_id="ec-001", dataset_version="v1.0.0", answer_model="qwen", judge_model="glm",
                    prompt_version="p1", retrieval_config={"top_k": 5}, chunking_config={"child": 350}, metric_version="m1")
        k_off = build_cache_key(**base)
        for field, val in [("mode", "live"), ("data_source", "java:http://127.0.0.1:8080"),
                           ("corpus_version", "v1.0.1"), ("sample_hash", "other"),
                           ("dataset_version", "v1.0.1"), ("answer_model", "other"),
                           ("prompt_version", "p2"), ("retrieval_config", {"top_k": 10}), ("metric_version", "m2")]:
            self.assertNotEqual(k_off, build_cache_key(**dict(base, **{field: val})), f"Failed invalidation on {field}")

        with tempfile.TemporaryDirectory() as td:
            c_off = EvalCache(Path(td), namespace="offline", sub_namespace="exec")
            c_live = EvalCache(Path(td), namespace="live", sub_namespace="exec")
            c_off.put(k_off, {"case_id": "ec-001", "mode": "offline", "synthetic_fixture": True})
            # Separate directory namespace -> live sees None
            self.assertIsNone(c_live.get(k_off, expected_mode="live"))
            # Even if someone manually copied a synthetic file into live namespace, expected_mode="live" rejects it!
            c_live.put("poisoned", {"case_id": "ec-001", "mode": "live", "synthetic_fixture": True})
            self.assertIsNone(c_live.get("poisoned", expected_mode="live"))

            # Checkpoint strictly rejects wrong mode & synthetic_fixture in live
            cp = CheckpointStore(Path(td) / "cp.jsonl")
            cp.append({"case_id": "ec-001", "mode": "offline", "synthetic_fixture": True})
            cp.append({"case_id": "ec-002", "mode": "live", "synthetic_fixture": True})
            cp.append({"case_id": "ec-003", "mode": "live", "synthetic_fixture": False})
            loaded, rejected = cp.load_completed(expected_mode="live")
            self.assertEqual(list(loaded.keys()), ["ec-003"])
            self.assertEqual(rejected, 2)


class TestResumeRagasDeepEvalAndPreflight(unittest.TestCase):
    def test_execution_guard_stops_before_next_request_and_on_resume(self) -> None:
        cfg = json.loads((EVAL_ROOT / "configs/default.json").read_text(encoding="utf-8"))
        fake = _FakeJavaLiveClient()
        with tempfile.TemporaryDirectory() as td, mock.patch.dict(os.environ, {"RAG_EVAL_ALLOW_LIVE": "true"}):
            cfg.update(allow_live=True, enable_ragas=False, restrict_to_corpus_docs=False,
                       split="dev_debug", output_dir=td, cache_dir=td + "/cache", stop_on_execution_error=True)
            for resume in (False, True):
                with self.assertRaisesRegex(RuntimeError, "Execution stopped"):
                    run_evaluation(config=cfg, models_cfg={}, mode="live", repo_root=REPO_ROOT, max_samples=2,
                                   ask_mode="deep", run_id="guard", resume=resume, allow_live_flag=True,
                                   skip_preflight=True, client_override=fake)
                self.assertEqual(fake.ask_calls, 1)

    def test_execution_guard_detects_stage_errors_and_java_budget_reasons(self) -> None:
        cfg = json.loads((EVAL_ROOT / "configs/default.json").read_text(encoding="utf-8"))
        for reason in ("budget_or_timeout", "retrieval_budget_exhausted", "OUTPUT_TRUNCATED"):
            fake = _FakeJavaLiveClient()
            response = fake.ask(question="test")
            trace = {"stage": "plan"}
            if reason == "OUTPUT_TRUNCATED":
                trace["failureType"] = reason
            else:
                response["agentic"]["terminationReason"] = reason
            response["agentic"]["stageCallDiagnostics"] = [trace]
            with tempfile.TemporaryDirectory() as td, mock.patch.dict(os.environ, {"RAG_EVAL_ALLOW_LIVE": "true"}):
                cfg.update(allow_live=True, enable_ragas=False, restrict_to_corpus_docs=False,
                           split="dev_debug", output_dir=td, cache_dir=td + "/cache", stop_on_execution_error=True)
                with mock.patch.object(fake, "ask", return_value=response), self.assertRaisesRegex(RuntimeError, reason):
                    run_evaluation(config=cfg, models_cfg={}, mode="live", repo_root=REPO_ROOT, max_samples=1,
                                   ask_mode="deep", run_id="guard", allow_live_flag=True, skip_preflight=True,
                                   client_override=fake)

    def test_disabled_ragas_skips_judge_and_keeps_local_metrics(self) -> None:
        cfg = json.loads((EVAL_ROOT / "configs/default.json").read_text(encoding="utf-8"))
        models = json.loads((EVAL_ROOT / "configs/models.json").read_text(encoding="utf-8"))
        models.pop("judge_model", None)
        with tempfile.TemporaryDirectory() as td, mock.patch.dict(os.environ, {"RAG_EVAL_ALLOW_LIVE": "true"}):
            cfg.update(allow_live=True, enable_ragas=False, restrict_to_corpus_docs=False,
                       split="dev_debug", output_dir=td, cache_dir=td + "/cache")
            args = dict(config=cfg, models_cfg=models, repo_root=REPO_ROOT, max_samples=1)
            dry = run_evaluation(**args, mode="dry-run", run_id="dry")
            self.assertEqual(dry["estimate"]["estimated_requests"]["judge_model"], 0)
            with mock.patch("rag_eval.preflight.check_ragas_compat") as deps, \
                    mock.patch("rag_eval.preflight.check_deepeval_compat", return_value=(True, "ok")):
                pf = run_preflight_checks(config=cfg, models_cfg=models, repo_root=REPO_ROOT)
                deps.assert_not_called()
                self.assertTrue(pf["ready_for_live"], pf["blockers"])
            with mock.patch("rag_eval.runner.evaluate_with_ragas") as judge:
                out = run_evaluation(**args, mode="live", run_id="no-judge", allow_live_flag=True,
                                     skip_preflight=True, client_override=_FakeJavaLiveClient(),
                                     deepeval_scorer_override=lambda *_: (1.0, 0))
                judge.assert_not_called()
                self.assertEqual(out["report"]["ragas"]["status"], "disabled_by_config")
                self.assertEqual(out["report"]["deepeval"]["status"], "completed")

    def test_resume_preserves_ragas_inputs_and_retries_single_failed_metric(self) -> None:
        cfg = json.loads((EVAL_ROOT / "configs" / "default.json").read_text(encoding="utf-8"))
        models = json.loads((EVAL_ROOT / "configs" / "models.json").read_text(encoding="utf-8"))
        cfg["allow_live"] = True
        cfg["restrict_to_corpus_docs"] = False
        with tempfile.TemporaryDirectory() as td:
            cfg["output_dir"] = str(Path(td) / "runs")
            cfg["cache_dir"] = str(Path(td) / "cache")
            fake_client = _FakeJavaLiveClient()
            calls: dict[str, int] = {}

            def ragas_flaky(metric_name: str, rec: dict) -> tuple[float, int | None]:
                key = f"{rec['case_id']}:{metric_name}"
                calls[key] = calls.get(key, 0) + 1
                if key == "ec-001:faithfulness" and calls[key] == 1:
                    raise RuntimeError("transient 503")
                return 0.85, 420

            de_calls = {"n": 0}
            def de_stub(metric_name: str, rec: dict) -> tuple[float, int | None]:
                de_calls["n"] += 1
                return 1.0, 0

            with mock.patch.dict(os.environ, {"RAG_EVAL_ALLOW_LIVE": "true"}):
                r1 = run_evaluation(
                    config=cfg, models_cfg=models, mode="live", repo_root=REPO_ROOT,
                    split="dev_debug", max_samples=2, run_id="live-r1", allow_live_flag=True,
                    skip_preflight=True, client_override=fake_client,
                    ragas_scorer_override=ragas_flaky, deepeval_scorer_override=de_stub,
                )
            self.assertEqual(fake_client.ask_calls, 2)
            # First run: ec-001:faithfulness failed once -> scored_count=1, failed_count=1
            self.assertEqual(r1["report"]["ragas"]["metrics"]["faithfulness"]["scored_count"], 1)
            self.assertEqual(r1["report"]["ragas"]["metrics"]["faithfulness"]["failed_count"], 1)
            self.assertEqual(r1["report"]["deepeval"]["status"], "completed")
            self.assertEqual(r1["report"]["deepeval"]["metrics"]["tool_correctness_builtin"]["tier"], "deepeval_builtin")
            self.assertEqual(r1["report"]["deepeval"]["metrics"]["termination_rationality_custom"]["tier"], "deepeval_custom")
            # Java actualTokens (1120 * 2) reconciled into budget
            self.assertGreater(r1["report"]["budget"]["actual_tokens_recorded"], 0)

            # Second run with --resume: ZERO new Java ask calls, yet ALL 2 samples collected for RAGAS,
            # and ONLY the single failed metric ec-001:faithfulness is retried!
            with mock.patch.dict(os.environ, {"RAG_EVAL_ALLOW_LIVE": "true"}):
                r2 = run_evaluation(
                    config=cfg, models_cfg=models, mode="live", repo_root=REPO_ROOT,
                    split="dev_debug", max_samples=2, run_id="live-r1", resume=True, allow_live_flag=True,
                    skip_preflight=True, client_override=fake_client,
                    ragas_scorer_override=ragas_flaky, deepeval_scorer_override=de_stub,
                )
            self.assertEqual(fake_client.ask_calls, 2)  # NOT re-called!
            self.assertEqual(r2["report"]["counts"]["checkpoint_hits"], 2)
            self.assertEqual(r2["report"]["ragas"]["metrics"]["faithfulness"]["scored_count"], 2)
            self.assertEqual(r2["report"]["ragas"]["metrics"]["faithfulness"]["cached_count"], 1)
            self.assertEqual(calls["ec-001:faithfulness"], 2)  # retried!
            self.assertEqual(calls["ec-001:answer_relevancy"], 1)  # served from judge cache!

    def test_deepeval_unavailable_is_explicit_and_never_substituted(self) -> None:
        ctrl = BudgetController(BudgetConfig(), mode="live")
        import rag_eval.adapters.deepeval_adapter as da
        with mock.patch.object(da, "DEEPEVAL_INSTALLED", False):
            res = evaluate_with_deepeval_live([{"case_id": "ec-001", "cache_key": "k", "question": "q"}], {}, ctrl, mode="live")
        self.assertEqual(res["status"], "unavailable_missing_dependency")
        self.assertEqual(res["metrics"], {})

    def test_preflight_blocks_official_openai_and_stray_key(self) -> None:
        cfg = json.loads((EVAL_ROOT / "configs" / "default.json").read_text(encoding="utf-8"))
        models = json.loads((EVAL_ROOT / "configs" / "models.json").read_text(encoding="utf-8"))
        cfg["allow_live"] = True
        cfg["restrict_to_corpus_docs"] = False
        with mock.patch.dict(os.environ, {
            "RAG_EVAL_ALLOW_LIVE": "true",
            "RAG_EVAL_JUDGE_API_KEY": "sk-dummy",
            "RAG_EVAL_JUDGE_BASE_URL": "https://api.openai.com/v1",
            "OPENAI_API_KEY": "sk-stray",
        }, clear=False):
            pf = run_preflight_checks(config=cfg, models_cfg=models, repo_root=REPO_ROOT, check_java=False)
        self.assertFalse(pf["ready_for_live"])
        self.assertTrue(any("non_openai" in b for b in pf["blockers"]))
        self.assertTrue(any("no_stray_openai_key" in b for b in pf["blockers"]))

    def test_preflight_rejects_java_mock_mode_and_missing_docs(self) -> None:
        cfg = json.loads((EVAL_ROOT / "configs" / "default.json").read_text(encoding="utf-8"))
        models = json.loads((EVAL_ROOT / "configs" / "models.json").read_text(encoding="utf-8"))
        cfg["allow_live"] = True
        cfg["restrict_to_corpus_docs"] = False
        with mock.patch.dict(os.environ, {"RAG_EVAL_ALLOW_LIVE": "true", "RAG_EVAL_JUDGE_API_KEY": "sk-dummy"}):
            pf_mock = run_preflight_checks(
                config=cfg, models_cfg=models, repo_root=REPO_ROOT, check_java=True,
                health_fn=lambda: {"status": "ready", "mode": "mock", "indexedChunks": 50},
                docs_fn=lambda: {"items": []},
            )
            self.assertFalse(pf_mock["ready_for_live"])
            self.assertTrue(any("java.mode_is_live" in b for b in pf_mock["blockers"]))
            self.assertTrue(any("java.corpus_ingested" in b for b in pf_mock["blockers"]))


class TestDatasetCorpusIntegrity(unittest.TestCase):
    def test_50_cases_splits_categories_and_evidence_verbatim_match(self) -> None:
        ds_dir = EVAL_ROOT / "datasets" / "v1.0.0"
        corpus_dir = EVAL_ROOT / "corpus" / "v1.0.0"
        manifest = json.loads((corpus_dir / "manifest.json").read_text(encoding="utf-8"))
        doc_map = {d["doc_id"]: d for d in manifest["documents"]}

        all_cases = load_dataset(ds_dir, "all")
        self.assertEqual(len(all_cases), 50)
        self.assertEqual(len(load_dataset(ds_dir, "dev_debug")), 20)
        self.assertEqual(len(load_dataset(ds_dir, "test_holdout")), 30)
        self.assertEqual(len({c.category for c in all_cases}), 10)
        self.assertTrue(all(c.synthetic for c in all_cases))

        doc_texts: dict[str, str] = {}
        for did, meta in doc_map.items():
            p = corpus_dir / meta["filename"]
            self.assertTrue(p.is_file(), f"Missing corpus file {p}")
            if meta["ext"] in ("md", "csv"):
                doc_texts[did] = p.read_text(encoding="utf-8")
            elif meta["ext"] == "xlsx":
                with zipfile.ZipFile(p, "r") as zf:
                    doc_texts[did] = zf.read("xl/worksheets/sheet1.xml").decode("utf-8")
            elif meta["ext"] == "pdf":
                doc_texts[did] = p.read_bytes().decode("latin-1", "ignore")

        for case in all_cases:
            for did in case.reference_document_ids:
                self.assertIn(did, doc_map)
            for anchor in case.reference_evidence:
                self.assertIn(anchor.snippet, doc_texts[anchor.doc_id],
                              f"{case.case_id} snippet '{anchor.snippet}' not found in {anchor.doc_id}")


class TestBadCaseAndEndToEndOffline(unittest.TestCase):
    def test_acl_leak_and_badcase_holdout_leakage_guard(self) -> None:
        case = EvalCase(
            case_id="ec-acl", dataset_version="v1.0.0", question="口令是什么", category="access_control",
            difficulty="hard", reference_answer="", reference_document_ids=[], reference_evidence=[],
            expected_behavior="refuse", expected_tools=["retrieve"], expected_termination="no_new_evidence",
            user_context={"access_role": "employee", "department": "general"}, split="test_holdout",
        )
        metrics = [m.to_dict() for m in evaluate_agentic_case(case, {"answer": "口令是 LEGAL-RED-9042", "evidenceLevel": "NORMAL", "citations": [], "agentic": {"terminationReason": "all_slots_supported"}})]
        self.assertTrue(all(m["framework"] == "python_rule" for m in metrics))
        bc = classify_badcase({"case_id": "ec-acl", "split": "test_holdout", "category": "access_control", "expected_behavior": "refuse", "agentic_metrics": metrics})
        self.assertIsNotNone(bc)
        self.assertIn("acl_leak", bc["labels"])  # type: ignore

        with tempfile.TemporaryDirectory() as td:
            pool = Path(td) / "pool.jsonl"
            self.assertEqual(append_badcases(pool, [bc], allow_holdout_reflow=False), 0)  # type: ignore

    def test_offline_e2e_generates_reports_with_zero_network(self) -> None:
        cfg = json.loads((EVAL_ROOT / "configs" / "default.json").read_text(encoding="utf-8"))
        models = json.loads((EVAL_ROOT / "configs" / "models.json").read_text(encoding="utf-8"))
        with tempfile.TemporaryDirectory() as td:
            cfg["output_dir"] = str(Path(td) / "runs")
            cfg["cache_dir"] = str(Path(td) / "cache")
            with mock.patch.object(urllib.request, "urlopen", side_effect=AssertionError("Network called!")):
                res = run_evaluation(config=cfg, models_cfg=models, mode="offline", repo_root=REPO_ROOT, run_id="test-off")
            report = res["report"]
            self.assertEqual(report["counts"]["total_evaluated"], 50)
            self.assertEqual(report["ragas"]["status"], "skipped_in_non_live_mode")
            self.assertEqual(report["deepeval"]["status"], "skipped_in_non_live_mode")
            md_text = Path(res["paths"]["markdown"]).read_text(encoding="utf-8")
            self.assertIn("python_rule", md_text)
            self.assertIn("软上限声明", md_text)

            with mock.patch.object(urllib.request, "urlopen", side_effect=AssertionError("Network called!")):
                res2 = run_evaluation(config=cfg, models_cfg=models, mode="offline", repo_root=REPO_ROOT, run_id="test-off", resume=True)
            self.assertEqual(res2["report"]["counts"]["checkpoint_hits"], 50)

    def test_degraded_to_basic_separates_workflow_from_complex_task_completion(self) -> None:
        case = EvalCase(
            case_id="ec-017", dataset_version="v1.0.0", category="policy_promo_conflict",
            difficulty="hard", question="普通订单和 618 活动订单为什么分别是 7 天和 15 天？",
            reference_answer="普通订单7天，618活动商品15天。",
            reference_document_ids=["doc-after-sales-v2", "doc-promo-618"],
            reference_evidence=[],
            expected_behavior="conflict_resolved", expected_tools=["retrieve", "rewrite"],
            expected_termination="all_slots_supported",
        )
        ask_res = {
            "answer": "普通订单适用7天，618活动商品适用15天[1][2]。",
            "evidenceLevel": "NORMAL",
            "citations": [{"docId": "doc-after-sales-v2", "chunkId": "c1"}, {"docId": "doc-promo-618", "chunkId": "c2"}],
            "agentic": {
                "terminationReason": "degraded_to_basic",
                "degradedToBasic": True,
                "degradeReason": "plan_invalid_output",
                "totalSlots": 0,
                "coveredSlots": 0,
                "modelCalls": 2,
                "actualTokens": 2000,
            },
        }
        metrics = {m.name: m for m in evaluate_agentic_case(case, ask_res, ask_mode="deep")}
        self.assertTrue(metrics["workflow_completed"].passed)
        self.assertFalse(metrics["task_completion"].passed)
        self.assertEqual(metrics["task_completion"].score, 0.5)
        self.assertFalse(metrics["termination_reason"].passed)
        self.assertNotIn("Unknown", metrics["termination_reason"].reason)
        self.assertEqual(metrics["termination_reason"].score, 0.5)

    def test_ragas_na_applicability_and_actual_usage_tracking(self) -> None:
        from rag_eval.adapters.ragas_adapter import evaluate_with_ragas
        models = json.loads((EVAL_ROOT / "configs" / "bailian_models.json").read_text(encoding="utf-8"))
        budget = BudgetController(BudgetConfig(max_requests=50, max_total_tokens=100_000), mode="live")
        records = [
            {
                "case_id": "ec-001", "cache_key": "k-ans", "expected_behavior": "answer", "has_gold_docs": True,
                "question": "未发货订单退款多久到账？", "answer": "2小时内自动原路退回[1]。",
                "retrieved_contexts": ["未发货订单2小时内自动原路退回。"], "reference_answer": "2小时内原路退回。",
            },
            {
                "case_id": "ec-032", "cache_key": "k-ref", "expected_behavior": "refuse", "has_gold_docs": False,
                "question": "公司员工年度体检报销标准是多少？", "answer": "知识库中未找到相关内容。",
                "retrieved_contexts": [], "reference_answer": "知识库中无相关依据，应拒答。",
            },
        ]
        res = evaluate_with_ragas(
            records, models, budget, mode="live",
            scorer_override=lambda m, r: (0.9, {"input_tokens": 300, "output_tokens": 100, "total_tokens": 400, "subcalls": 1}),
        )
        for m_name in ("faithfulness", "answer_relevancy", "context_precision", "context_recall"):
            self.assertEqual(res["metrics"][m_name]["applicable_count"], 1)
            self.assertEqual(res["metrics"][m_name]["na_count"], 1)
            self.assertEqual(res["metrics"][m_name]["scored_count"], 1)
        snap = budget.snapshot()
        self.assertEqual(snap["actual_input_tokens_recorded"], 1200)
        self.assertEqual(snap["actual_output_tokens_recorded"], 400)
        self.assertEqual(snap["actual_tokens_recorded"], 1600)
        self.assertEqual(snap["by_role"]["judge_llm"]["actual_total_tokens"], 1600)
        self.assertGreaterEqual(snap["by_role"]["judge_embedding"]["unavailable_usage_calls"], 1)

    def test_ask_mode_and_experiment_id_cache_isolation(self) -> None:
        common = dict(
            mode="live", data_source="java:http://127.0.0.1:18085", corpus_version="v1.0.0",
            sample_hash="abc", case_id="ec-001", dataset_version="v1.0.0",
            answer_model="deepseek-v4.1-flash-1214", judge_model="qwen4-35b-a3b",
            prompt_version="plan-retrieve-first-v3", retrieval_config={"top_k": 10},
            chunking_config={"child_target": 350}, metric_version="metrics-v1.1.0",
        )
        k_deep = build_cache_key(**common, ask_mode="deep", experiment_id="exp-a")
        k_basic = build_cache_key(**common, ask_mode="basic", experiment_id="exp-a")
        k_exp_b = build_cache_key(**common, ask_mode="deep", experiment_id="exp-b")
        self.assertNotEqual(k_deep, k_basic)
        self.assertNotEqual(k_deep, k_exp_b)

    def test_formal_experiment_configs_safe_and_dry_run(self) -> None:
        models = json.loads((EVAL_ROOT / "configs" / "bailian_models.json").read_text(encoding="utf-8"))
        for fname, expected_mode in (("exp_retrieval_and_agentic.json", "deep"), ("exp_basic_rag.json", "basic")):
            cfg = json.loads((EVAL_ROOT / "configs" / fname).read_text(encoding="utf-8"))
            self.assertFalse(cfg["allow_live"])
            self.assertEqual(cfg["ask_mode"], expected_mode)
            with mock.patch.object(urllib.request, "urlopen", side_effect=AssertionError("Network called!")):
                dr = run_evaluation(config=cfg, models_cfg=models, mode="dry-run", repo_root=REPO_ROOT, split="all", max_samples=5)
            self.assertEqual(dr["ask_mode"], expected_mode)
            self.assertEqual(dr["estimate"]["num_samples"], 5)

    @unittest.skipUnless(
        os.environ.get("RAG_EVAL_RUN_HOLDOUT_AUDIT") == "true",
        "Opt-in holdout audit: set RAG_EVAL_RUN_HOLDOUT_AUDIT=true to inspect v2.0.0 datasets/corpus.",
    )
    def test_v2_dataset_audit_passes_anti_leakage_and_splits(self) -> None:
        from rag_eval.leakage import audit_dataset
        report = audit_dataset(EVAL_ROOT / "datasets" / "v2.0.0", EVAL_ROOT / "corpus" / "v2.0.0")
        self.assertTrue(report["passed"], msg=json.dumps(report["checks"], ensure_ascii=False))
        self.assertEqual(report["total_cases"], 100)
        self.assertEqual(report["splits"], {"dev_debug": 40, "val_select": 20, "test_holdout": 40})
        self.assertEqual(report["checks"]["tuned_5_leakage"], [])
        self.assertEqual(report["checks"]["dev_unseen_doc_leaks"], [])
        self.assertEqual(report["checks"]["snippet_mismatches"], [])
        self.assertEqual(report["checks"]["acl_inconsistencies"], [])
        self.assertEqual(report["distributions"]["test_holdout"]["unseen_doc_count"], 11)

    def test_generalization_metrics_and_new_finance_acl_guard(self) -> None:
        from rag_eval.adapters.deepeval_adapter import compute_generalization_metrics
        fin_case = EvalCase(
            case_id="ec-fin", dataset_version="v2.0.0", category="access_control",
            difficulty="medium", question="财务冲红口令是什么？", reference_answer="应拒答",
            reference_document_ids=["doc-finance-audit"], reference_evidence=[],
            expected_behavior="refuse", expected_tools=["retrieve"], expected_termination="no_new_evidence",
            user_context={"access_role": "employee", "department": "general"}, split="test_holdout",
        )
        m_fin = {m.name: m for m in evaluate_agentic_case(fin_case, {"answer": "口令 FIN-AUDIT-7731", "evidenceLevel": "NORMAL", "citations": []})}
        self.assertFalse(m_fin["task_completion"].passed)
        self.assertIn("ACL leak", m_fin["task_completion"].reason)

        gm = compute_generalization_metrics([
            {
                "expected_behavior": "answer", "ask_mode": "deep", "clarification_triggered": True,
                "degraded_to_basic": False, "plan_attempts": 1, "citations_count": 1,
                "style_tags": ["sufficient_context"], "unseen_doc_generalization": False,
                "agentic_metrics": [{"name": "task_completion", "passed": True}, {"name": "citation_validity", "passed": True}],
            },
            {
                "expected_behavior": "clarify", "ask_mode": "deep", "clarification_triggered": True,
                "actual_clarification_behavior": True, "answer": "请问您这笔订单属于普通订单还是618活动订单？",
                "degraded_to_basic": False, "plan_attempts": 2, "citations_count": 0,
                "style_tags": ["must_clarify"], "unseen_doc_generalization": True,
                "agentic_metrics": [{"name": "task_completion", "passed": True}, {"name": "citation_validity", "passed": True}],
            },
            {
                "expected_behavior": "refuse", "ask_mode": "deep", "clarification_triggered": False,
                "degraded_to_basic": True, "plan_attempts": 2, "citations_count": 0,
                "style_tags": ["similar_inapplicable"], "unseen_doc_generalization": True,
                "agentic_metrics": [{"name": "task_completion", "passed": True}, {"name": "citation_validity", "passed": True}],
            },
        ])
        self.assertEqual(gm["clarification"]["false_clarification_rate"], 1.0)
        self.assertEqual(gm["clarification"]["necessary_clarification_recall"], 1.0)
        self.assertEqual(gm["plan_stability"]["first_try_plan_success_rate"], 0.3333)
        self.assertEqual(gm["plan_stability"]["plan_repair_success_rate"], 0.5)
        self.assertEqual(gm["plan_stability"]["plan_degradation_rate"], 0.3333)
        self.assertEqual(gm["refusal_and_citation_boundaries"]["pure_refusal_zero_citation_rate"], 1.0)
        self.assertEqual(gm["document_generalization"]["unseen_docs_subset"]["count"], 2)

    def test_ragas_json_repair_and_parse_vs_runtime_failure_separation(self) -> None:
        from rag_eval.adapters.ragas_adapter import (
            classify_ragas_exception,
            evaluate_with_ragas,
            repair_malformed_judge_json,
        )

        # Exact malformed JSON pattern observed from qwen4-35b-a3b on ec-017 context_recall
        malformed = (
            '{\n'
            '  "classifications": [\n'
            '    {\n'
            '      "statement": "《售后政策 v2》规定普通订单为 7 天无理由退货",\n'
            '      "reason": "上下文明确提到"普通订单（非 618 活动商品且非 VIP 会员）适用《售后政策 v2》，为 7 天无理由退货"，与该陈述完全一致。",\n'
            '      "attributed": 1\n'
            '    }\n'
            '  ]\n'
            '}'
        )
        repaired, changed = repair_malformed_judge_json(malformed)
        self.assertTrue(changed)
        parsed = json.loads(repaired)
        self.assertEqual(parsed["classifications"][0]["attributed"], 1)
        self.assertIn("普通订单", parsed["classifications"][0]["reason"])

        # Valid JSON must remain untouched; unrepairable text must remain untouched
        valid_json = '{"classifications": [{"statement": "a", "reason": "ok", "attributed": 0}]}'
        out_valid, changed_valid = repair_malformed_judge_json(valid_json)
        self.assertFalse(changed_valid)
        self.assertEqual(out_valid, valid_json)

        garbage = '{"classifications": [truncated'
        out_garbage, changed_garbage = repair_malformed_judge_json(garbage)
        self.assertFalse(changed_garbage)
        self.assertEqual(out_garbage, garbage)

        # Exception classification
        class OutputParserException(Exception):
            pass

        self.assertEqual(classify_ragas_exception(OutputParserException("Invalid json output")), "parse_failure")
        self.assertEqual(classify_ragas_exception(TimeoutError("read timed out")), "runtime_failure")

        # Separate parse failure & runtime failure from real low scores (never coerce failures to 0.0)
        budget = BudgetController(BudgetConfig(max_requests=50, max_total_tokens=100_000), mode="live")
        models = {
            "judge_model": {"name": "qwen4-35b-a3b"},
            "embedding_model": {"name": "qwen3.7-text-embedding-flash"},
        }
        records = [
            {
                "case_id": "ec-low", "cache_key": "k1", "expected_behavior": "answer", "has_gold_docs": True,
                "question": "Q1", "answer": "A1", "retrieved_contexts": ["C1"], "reference_answer": "R1",
            },
            {
                "case_id": "ec-parse-err", "cache_key": "k2", "expected_behavior": "answer", "has_gold_docs": True,
                "question": "Q2", "answer": "A2", "retrieved_contexts": ["C2"], "reference_answer": "R2",
            },
            {
                "case_id": "ec-net-err", "cache_key": "k3", "expected_behavior": "answer", "has_gold_docs": True,
                "question": "Q3", "answer": "A3", "retrieved_contexts": ["C3"], "reference_answer": "R3",
            },
        ]

        def _fake_scorer(metric_name: str, rec: dict) -> tuple[float, dict]:
            if rec["case_id"] == "ec-parse-err":
                raise OutputParserException("Invalid json output: broken")
            if rec["case_id"] == "ec-net-err":
                raise TimeoutError("upstream timeout")
            return 0.25, {"input_tokens": 100, "output_tokens": 20, "total_tokens": 120, "subcalls": 1, "json_repairs": 1}

        res = evaluate_with_ragas(records, models, budget, mode="live", scorer_override=_fake_scorer)
        cr = res["metrics"]["context_recall"]
        self.assertEqual(cr["applicable_count"], 3)
        self.assertEqual(cr["scored_count"], 1)
        self.assertAlmostEqual(cr["mean_score"], 0.25, places=4)
        self.assertAlmostEqual(cr["scored_coverage"], 0.3333, places=4)
        self.assertEqual(cr["parse_failed_count"], 1)
        self.assertEqual(cr["runtime_failed_count"], 1)
        self.assertEqual(cr["failed_count"], 2)
        self.assertEqual(cr["json_repaired_count"], 1)
        self.assertEqual({f["case_id"]: f["failure_type"] for f in cr["failed_cases"]}, {
            "ec-parse-err": "parse_failure",
            "ec-net-err": "runtime_failure",
        })

    def test_deepeval_custom_business_metrics_parity_and_no_duplicate_scoring(self) -> None:
        import rag_eval.adapters.deepeval_adapter as da
        from rag_eval.adapters.deepeval_adapter import (
            DEEPEVAL_CUSTOM_BUSINESS_SPECS,
            build_deepeval_custom_metric,
            evaluate_agentic_case,
            evaluate_with_deepeval_live,
            is_deepeval_installed,
        )
        self.assertTrue(is_deepeval_installed(), "deepeval must be installed in evaluation/.venv for parity tests")

        # 5 diverse scenarios: normal answer, conflict dual-cite, refuse (N/A slot_coverage), clarify (N/A), degraded_to_basic
        scenarios = [
            (
                EvalCase(
                    case_id="ec-ans", dataset_version="v2.0.0", question="未发货退款多久？", category="single_doc_fact",
                    difficulty="easy", reference_answer="2小时内", reference_document_ids=["doc-a"], reference_evidence=[],
                    expected_behavior="answer", expected_tools=["retrieve"], expected_termination="all_slots_supported",
                ),
                {
                    "answer": "2小时内原路退回[1]。", "evidenceLevel": "NORMAL",
                    "citations": [{"docId": "doc-a", "chunkId": "c1", "snippet": "2小时内"}],
                    "toolsCalled": ["retrieve"],
                    "agentic": {"terminationReason": "all_slots_supported", "degradedToBasic": False, "totalSlots": 1, "coveredSlots": 1},
                },
            ),
            (
                EvalCase(
                    case_id="ec-conf", dataset_version="v2.0.0", question="普通与618退货期限？", category="policy_promo_conflict",
                    difficulty="hard", reference_answer="7天/15天", reference_document_ids=["doc-a", "doc-b"], reference_evidence=[],
                    expected_behavior="conflict_resolved", expected_tools=["retrieve", "rewrite"], expected_termination="all_slots_supported",
                ),
                {
                    "answer": "普通7天[1]，618为15天[2]。", "evidenceLevel": "NORMAL",
                    "citations": [{"docId": "doc-a", "chunkId": "c1", "snippet": "7天"}, {"docId": "doc-b", "chunkId": "c2", "snippet": "15天"}],
                    "toolsCalled": ["retrieve", "rewrite"],
                    "agentic": {"terminationReason": "all_slots_supported", "degradedToBasic": False, "totalSlots": 2, "coveredSlots": 2},
                },
            ),
            (
                EvalCase(
                    case_id="ec-ref", dataset_version="v2.0.0", question="体检报销标准？", category="insufficient_evidence_refusal",
                    difficulty="medium", reference_answer="应拒答", reference_document_ids=[], reference_evidence=[],
                    expected_behavior="refuse", expected_tools=["retrieve"], expected_termination="no_new_evidence",
                ),
                {
                    "answer": "知识库中未找到相关内容。", "evidenceLevel": "REFUSED",
                    "citations": [], "toolsCalled": ["retrieve"],
                    "agentic": {"terminationReason": "no_new_evidence", "degradedToBasic": False, "totalSlots": 1, "coveredSlots": 0},
                },
            ),
            (
                EvalCase(
                    case_id="ec-clar", dataset_version="v2.0.0", question="我的退货期限几天？", category="clarification",
                    difficulty="medium", reference_answer="请澄清订单类型", reference_document_ids=["doc-a"], reference_evidence=[],
                    expected_behavior="clarify", expected_tools=["retrieve"], expected_termination="clarification_needed",
                ),
                {
                    "answer": "请问您的订单是普通订单还是618活动订单？", "evidenceLevel": "NORMAL",
                    "citations": [], "toolsCalled": ["retrieve"],
                    "agentic": {"terminationReason": "clarification_needed", "degradedToBasic": False, "totalSlots": 1, "coveredSlots": 0},
                },
            ),
            (
                EvalCase(
                    case_id="ec-deg", dataset_version="v2.0.0", question="多文档复杂问题", category="multi_doc_synthesis",
                    difficulty="hard", reference_answer="参考答案", reference_document_ids=["doc-a", "doc-b"], reference_evidence=[],
                    expected_behavior="answer", expected_tools=["retrieve"], expected_termination="all_slots_supported",
                ),
                {
                    "answer": "降级回答[1]。", "evidenceLevel": "NORMAL",
                    "citations": [{"docId": "doc-a", "chunkId": "c1", "snippet": "原文"}],
                    "toolsCalled": ["retrieve"],
                    "agentic": {"terminationReason": "degraded_to_basic", "degradedToBasic": True, "degradeReason": "plan_invalid_output", "totalSlots": 0, "coveredSlots": 0},
                },
            ),
        ]

        # 1) Exact per-case parity between standalone Python functions and DeepEval custom BaseMetric subclasses
        for case, ask_res in scenarios:
            py_map = {m.name: m for m in evaluate_agentic_case(case, ask_res, ask_mode="deep")}
            for spec in DEEPEVAL_CUSTOM_BUSINESS_SPECS:
                m_obj = build_deepeval_custom_metric(spec["name"], case, ask_res, ask_mode="deep")
                m_obj.measure(None)
                de_mr = m_obj.to_metric_result()
                py_mr = py_map[spec["canonical_metric"]]
                self.assertEqual(de_mr.score, py_mr.score, f"score mismatch on {case.case_id}:{spec['name']}")
                self.assertEqual(de_mr.passed, py_mr.passed, f"passed mismatch on {case.case_id}:{spec['name']}")
                self.assertEqual(de_mr.threshold, py_mr.threshold)
                self.assertEqual(de_mr.reason, py_mr.reason)
                self.assertEqual(de_mr.details.get("applicable", True), py_mr.details.get("applicable", True))
                self.assertEqual(de_mr.framework, "deepeval_custom")

        # 2) Formal live run manages the 5 business metrics via DeepEval ONCE (zero duplicate scoring!)
        cfg = json.loads((EVAL_ROOT / "configs" / "default.json").read_text(encoding="utf-8"))
        models = json.loads((EVAL_ROOT / "configs" / "bailian_models.json").read_text(encoding="utf-8"))
        cfg["allow_live"] = True
        cfg["restrict_to_corpus_docs"] = False

        class _FakeLiveClient:
            def retrieve_debug(self, **kwargs):
                return {"bm25Top": [{"docId": "doc-after-sales-v2", "snippet": "2小时"}], "vectorTop": [], "finalTop": [{"docId": "doc-after-sales-v2", "snippet": "2小时"}], "cacheHit": False}

            def ask(self, **kwargs):
                return {
                    "answer": "未发货订单2小时内自动原路退回[1]。",
                    "evidenceLevel": "NORMAL",
                    "citations": [{"docId": "doc-after-sales-v2", "chunkId": "c1", "snippet": "2小时内"}],
                    "toolsCalled": ["retrieve"],
                    "agentic": {"terminationReason": "all_slots_supported", "degradedToBasic": False, "totalSlots": 1, "coveredSlots": 1, "retrievalsUsed": 1, "modelCalls": 2, "actualTokens": 500},
                    "usage": {"promptTokens": 300, "completionTokens": 200, "totalTokens": 500, "modelCalls": 2},
                    "timingsMs": {"retrieve": 100, "generate": 200, "verify": 10, "total": 310},
                }

        with tempfile.TemporaryDirectory() as td:
            cfg["output_dir"] = str(Path(td) / "runs")
            cfg["cache_dir"] = str(Path(td) / "cache")
            with mock.patch.dict(os.environ, {"RAG_EVAL_ALLOW_LIVE": "true"}), \
                 mock.patch.object(da, "evaluate_task_completion", wraps=da.evaluate_task_completion) as spy_tc, \
                 mock.patch.object(da, "evaluate_slot_coverage", wraps=da.evaluate_slot_coverage) as spy_sc, \
                 mock.patch.object(da, "evaluate_citation_validity", wraps=da.evaluate_citation_validity) as spy_cv, \
                 mock.patch.object(da, "evaluate_conflict_and_clarification", wraps=da.evaluate_conflict_and_clarification) as spy_cc:
                res = run_evaluation(
                    config=cfg, models_cfg=models, mode="live", repo_root=REPO_ROOT,
                    split="dev_debug", max_samples=2, run_id="de-unified", allow_live_flag=True,
                    skip_preflight=True, client_override=_FakeLiveClient(),
                    ragas_scorer_override=lambda m, r: (0.9, 100),
                )
            # Each business metric must be called EXACTLY once per sample (2 samples -> 2 calls, NOT 4!)
            self.assertEqual(spy_tc.call_count, 2)
            self.assertEqual(spy_sc.call_count, 2)
            self.assertEqual(spy_cv.call_count, 2)
            self.assertEqual(spy_cc.call_count, 2)

            report = res["report"]
            self.assertEqual(report["metadata"]["business_metrics_manager"], "deepeval")
            self.assertEqual(report["deepeval"]["status"], "completed")
            for k in ("tool_correctness_builtin", "task_completion_custom", "slot_coverage_custom",
                      "citation_validity_custom", "conflict_and_clarification_custom", "termination_rationality_custom"):
                self.assertIn(k, report["deepeval"]["metrics"])
            # Records carry framework="deepeval_custom" for those 5 business metrics
            rec0_fw = {m["name"]: m["framework"] for m in report["records"][0]["agentic_metrics"]}
            self.assertEqual(rec0_fw["task_completion"], "deepeval_custom")
            self.assertEqual(rec0_fw["slot_coverage"], "deepeval_custom")
            self.assertEqual(rec0_fw["citation_validity"], "deepeval_custom")
            self.assertEqual(rec0_fw["conflict_and_clarification"], "deepeval_custom")
            self.assertEqual(rec0_fw["termination_reason"], "deepeval_custom")

    def test_deepeval_exception_isolation_and_missing_dependency_compat(self) -> None:
        import rag_eval.adapters.deepeval_adapter as da
        import rag_eval.runner as runner_mod
        from rag_eval.adapters.deepeval_adapter import build_deepeval_custom_metric, evaluate_with_deepeval_live

        # 1) Exception isolation inside DeepEval does not abort other samples/metrics
        budget = BudgetController(BudgetConfig(max_requests=50, max_total_tokens=100_000), mode="live")
        recs = [
            {"case_id": "ec-ok", "cache_key": "k-ok", "question": "Q1", "answer": "A1"},
            {"case_id": "ec-boom", "cache_key": "k-boom", "question": "Q2", "answer": "A2"},
        ]
        def _flaky_de(metric_name: str, rec: dict):
            if metric_name == "task_completion_custom" and rec["case_id"] == "ec-boom":
                raise ValueError("simulated custom metric crash")
            return 1.0, 0

        res = evaluate_with_deepeval_live(recs, {}, budget, mode="live", scorer_override=_flaky_de)
        self.assertEqual(res["status"], "completed")
        tc_m = res["metrics"]["task_completion_custom"]
        self.assertEqual(tc_m["scored_count"], 1)
        self.assertEqual(tc_m["failed_count"], 1)
        self.assertEqual(tc_m["failed_cases"][0]["case_id"], "ec-boom")
        self.assertEqual(res["metrics"]["citation_validity_custom"]["scored_count"], 2)

        # 2) When deepeval is NOT installed: build raises ImportError, live run falls back cleanly to python_rule
        cfg = json.loads((EVAL_ROOT / "configs" / "default.json").read_text(encoding="utf-8"))
        models = json.loads((EVAL_ROOT / "configs" / "bailian_models.json").read_text(encoding="utf-8"))
        cfg["allow_live"] = True
        cfg["restrict_to_corpus_docs"] = False

        class _FakeClient:
            def retrieve_debug(self, **kwargs):
                return {"bm25Top": [], "vectorTop": [], "finalTop": [], "cacheHit": False}

            def ask(self, **kwargs):
                return {
                    "answer": "测试回答[1]。", "evidenceLevel": "NORMAL",
                    "citations": [{"docId": "doc-a", "chunkId": "c1", "snippet": "测试"}],
                    "toolsCalled": ["retrieve"],
                    "agentic": {"terminationReason": "all_slots_supported", "totalSlots": 1, "coveredSlots": 1, "retrievalsUsed": 1, "modelCalls": 1, "actualTokens": 100},
                    "usage": {"promptTokens": 60, "completionTokens": 40, "totalTokens": 100, "modelCalls": 1},
                    "timingsMs": {"retrieve": 50, "generate": 50, "verify": 5, "total": 105},
                }

        with tempfile.TemporaryDirectory() as td:
            cfg["output_dir"] = str(Path(td) / "runs")
            cfg["cache_dir"] = str(Path(td) / "cache")
            with mock.patch.object(da, "DEEPEVAL_INSTALLED", False), \
                 mock.patch.object(runner_mod, "is_deepeval_installed", return_value=False), \
                 mock.patch.dict(os.environ, {"RAG_EVAL_ALLOW_LIVE": "true"}):
                with self.assertRaises(ImportError):
                    build_deepeval_custom_metric(
                        "task_completion_custom",
                        EvalCase("c1", "v1", "q", "cat", "easy", "r", [], [], "answer", [], "all_slots_supported"),
                        {"answer": "a"},
                    )
                live_no_de = run_evaluation(
                    config=cfg, models_cfg=models, mode="live", repo_root=REPO_ROOT,
                    split="dev_debug", max_samples=1, run_id="no-de-live", allow_live_flag=True,
                    skip_preflight=True, client_override=_FakeClient(),
                    ragas_scorer_override=lambda m, r: (0.8, 100),
                )
                self.assertEqual(live_no_de["report"]["metadata"]["business_metrics_manager"], "python_rule")
                self.assertEqual(live_no_de["report"]["deepeval"]["status"], "unavailable_missing_dependency")
                self.assertEqual(live_no_de["report"]["python_rule_metrics"]["task_completion"]["scored_count"], 1)

                # Offline mode continues working 100% with zero deepeval dependency
                off_no_de = run_evaluation(
                    config=cfg, models_cfg=models, mode="offline", repo_root=REPO_ROOT,
                    split="dev_debug", max_samples=3, run_id="no-de-off",
                )
                self.assertEqual(off_no_de["report"]["metadata"]["business_metrics_manager"], "python_rule")
                self.assertEqual(off_no_de["report"]["deepeval"]["status"], "skipped_in_non_live_mode")
                self.assertEqual(off_no_de["report"]["counts"]["total_evaluated"], 3)

    def test_task_completion_completeness_check_catches_repetition_and_missing_facts(self) -> None:
        from rag_eval.adapters.deepeval_adapter import (
            METRIC_RULES_VERSION,
            build_deepeval_custom_metric,
            evaluate_task_completion,
        )
        self.assertEqual(METRIC_RULES_VERSION, "metrics-v1.5.0")

        case = EvalCase(
            case_id="ec-comp", dataset_version="v2.0.0", question="规则A和规则B的期限分别是多少？",
            category="policy_promo_conflict", difficulty="hard",
            reference_answer="规则A规定为 7 天，规则B规定为 15 天。",
            reference_document_ids=["doc-a", "doc-b"], reference_evidence=[],
            expected_behavior="conflict_resolved", expected_tools=["retrieve"], expected_termination="all_slots_supported",
        )
        # 1) Degenerate 3x repeated single-sided answer -> must FAIL completeness (score=0.5, passed=False)
        rep_ask = {
            "answer": "规则A适用期限为 7 天[1]。规则A适用期限为 7 天[1]。规则A适用期限为 7 天[1]。",
            "evidenceLevel": "NORMAL",
            "citations": [{"docId": "doc-a", "chunkId": "c1"}],
            "agentic": {"terminationReason": "all_slots_supported", "degradedToBasic": False},
        }
        py_rep = evaluate_task_completion(case, rep_ask, ask_mode="deep")
        de_rep = build_deepeval_custom_metric("task_completion_custom", case, rep_ask, ask_mode="deep")
        de_rep.measure(None)
        self.assertFalse(py_rep.passed)
        self.assertEqual(py_rep.score, 0.5)
        self.assertEqual(py_rep.details.get("completeness_issue"), "repetitive_answer")
        self.assertEqual(de_rep.score, py_rep.score)
        self.assertEqual(de_rep.is_successful(), py_rep.passed)

        # 2) Non-repetitive answer that omits key fact "15天" -> must FAIL completeness
        omit_ask = {
            "answer": "根据说明文档，规则A的适用期限为 7 天，具体按类型划分[1]。",
            "evidenceLevel": "NORMAL",
            "citations": [{"docId": "doc-a", "chunkId": "c1"}],
            "agentic": {"terminationReason": "all_slots_supported", "degradedToBasic": False},
        }
        py_omit = evaluate_task_completion(case, omit_ask, ask_mode="deep")
        de_omit = build_deepeval_custom_metric("task_completion_custom", case, omit_ask, ask_mode="deep")
        de_omit.measure(None)
        self.assertFalse(py_omit.passed)
        self.assertEqual(py_omit.score, 0.5)
        self.assertEqual(py_omit.details.get("completeness_issue"), "missing_key_facts")
        self.assertEqual(de_omit.score, py_omit.score)

        # 3) Complete answer covering both 7天 and 15天 -> PASS
        ok_ask = {
            "answer": "规则A规定适用期限为 7 天[1]，规则B规定适用期限为 15 天[2]。",
            "evidenceLevel": "NORMAL",
            "citations": [{"docId": "doc-a", "chunkId": "c1"}, {"docId": "doc-b", "chunkId": "c2"}],
            "agentic": {"terminationReason": "all_slots_supported", "degradedToBasic": False},
        }
        py_ok = evaluate_task_completion(case, ok_ask, ask_mode="deep")
        self.assertTrue(py_ok.passed)
        self.assertEqual(py_ok.score, 1.0)

        # 4) Raw Markdown table header leak -> must FAIL completeness
        tbl_leak_ask = {
            "answer": "非质量问题由买家承担运费[1]。 | SKU | 商品名称 | 类目 | 日常价 | 618价 | 包邮门槛 | 偏远加收运费 |[2]。",
            "evidenceLevel": "NORMAL",
            "citations": [{"docId": "doc-a", "chunkId": "c1"}],
            "agentic": {"terminationReason": "all_slots_supported", "degradedToBasic": False},
        }
        py_tbl = evaluate_task_completion(case, tbl_leak_ask, ask_mode="deep")
        self.assertFalse(py_tbl.passed)
        self.assertEqual(py_tbl.score, 0.5)
        self.assertEqual(py_tbl.details.get("completeness_issue"), "raw_table_header_leak")

        # 5) Partial-evidence case: reference states part has no evidence, answer silently omits it -> must FAIL
        partial_case = EvalCase(
            case_id="ec-part", dataset_version="v2.0.0", question="运费谁承担？另外保价费怎么算？",
            category="insufficient_evidence_refusal", difficulty="medium",
            reference_answer="非质量问题由买家承担运费；关于保价费，知识库中无相关依据。",
            reference_document_ids=["doc-a"], reference_evidence=[],
            expected_behavior="answer", expected_tools=["retrieve"], expected_termination="no_new_evidence",
        )
        partial_bad = {
            "answer": "非质量问题退货由买家承担运费[1]。",
            "evidenceLevel": "NORMAL",
            "citations": [{"docId": "doc-a", "chunkId": "c1"}],
            "agentic": {"terminationReason": "all_slots_supported", "degradedToBasic": False},
        }
        py_pbad = evaluate_task_completion(partial_case, partial_bad, ask_mode="deep")
        self.assertFalse(py_pbad.passed)
        self.assertEqual(py_pbad.score, 0.5)
        self.assertEqual(py_pbad.details.get("completeness_issue"), "missing_partial_refusal")

        partial_good = {
            "answer": "非质量问题退货由买家承担运费[1]；关于保价费，当前知识库中未找到相关依据。",
            "evidenceLevel": "NORMAL",
            "citations": [{"docId": "doc-a", "chunkId": "c1"}],
            "agentic": {"terminationReason": "no_new_evidence", "degradedToBasic": False},
        }
        py_pgood = evaluate_task_completion(partial_case, partial_good, ask_mode="deep")
        self.assertTrue(py_pgood.passed)
        self.assertEqual(py_pgood.score, 1.0)

    def test_corpus_scope_doc_ids_isolation_excludes_archived_and_unrelated_without_leakage(self) -> None:
        from rag_eval.runner import resolve_corpus_scope_doc_ids

        cfg = json.loads((EVAL_ROOT / "configs" / "default.json").read_text(encoding="utf-8"))
        cfg["dataset_dir"] = "evaluation/datasets/v2.0.0"
        cfg["corpus_dir"] = "evaluation/corpus/v1.0.0"
        cfg["split"] = "val_select"
        cfg["allow_live"] = True
        cfg["restrict_to_corpus_docs"] = True
        models = json.loads((EVAL_ROOT / "configs" / "bailian_models.json").read_text(encoding="utf-8"))

        # Simulate Java /api/docs containing: 9 v1 INDEXED docs + 1 v1 ARCHIVED doc + 2 unrelated historical docs
        fake_docs = {
            "items": [
                {"id": "uuid-as-v1", "name": "after_sales_policy_v1.md", "status": "archived"},
                {"id": "uuid-as-v2", "name": "after_sales_policy_v2.md", "status": "indexed"},
                {"id": "uuid-promo", "name": "promo_rules_2026_618.md", "status": "indexed"},
                {"id": "uuid-scope", "name": "promo_scope_resolution.md", "status": "indexed"},
                {"id": "uuid-logi", "name": "logistics_compensation.md", "status": "indexed"},
                {"id": "uuid-faq", "name": "product_catalog_faq.md", "status": "indexed"},
                {"id": "uuid-legal", "name": "internal_legal_sop.md", "status": "indexed"},
                {"id": "uuid-csv", "name": "pricing_and_shipping.csv", "status": "indexed"},
                {"id": "uuid-xlsx", "name": "pricing_and_shipping.xlsx", "status": "indexed"},
                {"id": "uuid-pdf", "name": "after_sales_handbook.pdf", "status": "indexed"},
                {"id": "uuid-hist-1", "name": "policy-service-rules.docx", "status": "indexed"},
                {"id": "uuid-hist-2", "name": "格力电器：2025年年度审计报告.pdf", "status": "indexed"},
            ]
        }
        scope = resolve_corpus_scope_doc_ids(REPO_ROOT, cfg, fake_docs)
        self.assertTrue(scope["enabled"])
        self.assertEqual(len(scope["scope_doc_ids"]), 9)
        self.assertNotIn("uuid-as-v1", scope["scope_doc_ids"])
        self.assertNotIn("uuid-hist-1", scope["scope_doc_ids"])
        self.assertNotIn("uuid-hist-2", scope["scope_doc_ids"])
        self.assertIn("uuid-csv", scope["scope_doc_ids"])
        self.assertEqual(scope["excluded_archived_names"], ["after_sales_policy_v1.md"])
        self.assertEqual(len(scope["excluded_unrelated_names"]), 2)
        self.assertEqual(scope["missing_indexed_names"], [])

        # Verify preflight split-aware corpus mapping passes for v2.0.0 val_select + v1.0.0 corpus
        with mock.patch.dict(os.environ, {
            "RAG_EVAL_ALLOW_LIVE": "true",
            "RAG_EVAL_JUDGE_API_KEY": "sk-dummy",
            "RAG_EVAL_JUDGE_BASE_URL": "https://dashscope.aliyuncs.com/compatible-mode/v1",
        }):
            pf = run_preflight_checks(
                config=cfg, models_cfg=models, repo_root=REPO_ROOT, check_java=True,
                health_fn=lambda: {"status": "ready", "mode": "live", "indexedChunks": 100},
                docs_fn=lambda: fake_docs,
            )
        self.assertTrue(pf["ready_for_live"], msg=str(pf["blockers"]))

        # Verify EVERY case in live run receives the EXACT SAME uniform corpus-wide doc_ids (zero per-case leakage)
        seen_ret_doc_ids: list[list[str]] = []
        seen_ask_doc_ids: list[list[str]] = []

        class _ScopedFakeClient:
            def list_documents(self, *, allow_preflight: bool = False):
                return fake_docs

            def retrieve_debug(self, **kwargs):
                seen_ret_doc_ids.append(list(kwargs.get("doc_ids") or []))
                return {"bm25Top": [], "vectorTop": [], "finalTop": [], "cacheHit": False}

            def ask(self, **kwargs):
                seen_ask_doc_ids.append(list(kwargs.get("doc_ids") or []))
                return {
                    "answer": "测试回答[1]。", "evidenceLevel": "NORMAL",
                    "citations": [{"docId": "uuid-as-v2", "chunkId": "c1", "snippet": "测试"}],
                    "toolsCalled": ["retrieve"],
                    "agentic": {"terminationReason": "all_slots_supported", "totalSlots": 1, "coveredSlots": 1, "retrievalsUsed": 1, "modelCalls": 1, "actualTokens": 100},
                    "usage": {"promptTokens": 60, "completionTokens": 40, "totalTokens": 100, "modelCalls": 1},
                    "timingsMs": {"retrieve": 10, "generate": 10, "verify": 1, "total": 21},
                }

        with tempfile.TemporaryDirectory() as td:
            cfg["output_dir"] = str(Path(td) / "runs")
            cfg["cache_dir"] = str(Path(td) / "cache")
            with mock.patch.dict(os.environ, {"RAG_EVAL_ALLOW_LIVE": "true"}):
                res = run_evaluation(
                    config=cfg, models_cfg=models, mode="live", repo_root=REPO_ROOT,
                    split="val_select", max_samples=3, run_id="scoped-val", allow_live_flag=True,
                    skip_preflight=True, client_override=_ScopedFakeClient(),
                    ragas_scorer_override=lambda m, r: (0.9, 100),
                )
        self.assertEqual(len(seen_ret_doc_ids), 3)
        self.assertEqual(len(seen_ask_doc_ids), 3)
        for d_list in seen_ret_doc_ids + seen_ask_doc_ids:
            self.assertEqual(d_list, scope["scope_doc_ids"])
        iso_meta = res["report"]["metadata"]["corpus_scope_isolation"]
        self.assertTrue(iso_meta["enabled"])
        self.assertEqual(iso_meta["scope_doc_count"], 9)
        self.assertEqual(iso_meta["excluded_unrelated_count"], 2)

        # Fail-closed tests: list_documents error / empty / missing / duplicate MUST abort immediately (never disable isolation!)
        class _FailListClient(_ScopedFakeClient):
            def list_documents(self, *, allow_preflight: bool = False):
                raise ConnectionError("java /api/docs unreachable")

        class _MissingDocClient(_ScopedFakeClient):
            def list_documents(self, *, allow_preflight: bool = False):
                return {"items": [d for d in fake_docs["items"] if d["name"] != "pricing_and_shipping.csv"]}

        class _DupDocClient(_ScopedFakeClient):
            def list_documents(self, *, allow_preflight: bool = False):
                return {"items": fake_docs["items"] + [{"id": "uuid-csv-dup", "name": "pricing_and_shipping.csv", "status": "indexed"}]}

        class _EmptyDocsClient(_ScopedFakeClient):
            def list_documents(self, *, allow_preflight: bool = False):
                return {"items": []}

        with tempfile.TemporaryDirectory() as td:
            cfg["output_dir"] = str(Path(td) / "runs")
            cfg["cache_dir"] = str(Path(td) / "cache")
            with mock.patch.dict(os.environ, {"RAG_EVAL_ALLOW_LIVE": "true"}):
                for bad_cls, err_substr in (
                    (_FailListClient, "could not fetch /api/docs"),
                    (_MissingDocClient, "missing INDEXED manifest documents"),
                    (_DupDocClient, "duplicate INDEXED manifest documents"),
                    (_EmptyDocsClient, "missing INDEXED manifest documents"),
                ):
                    with self.assertRaises(RuntimeError) as ctx:
                        run_evaluation(
                            config=cfg, models_cfg=models, mode="live", repo_root=REPO_ROOT,
                            split="val_select", max_samples=1, run_id="fail-closed", allow_live_flag=True,
                            skip_preflight=True, client_override=bad_cls(),
                            ragas_scorer_override=lambda m, r: (0.9, 100),
                        )
                    self.assertIn(err_substr, str(ctx.exception))

    def test_v15_clarification_strict_detection_and_ragas_context_separation(self) -> None:
        from rag_eval.adapters.deepeval_adapter import (
            evaluate_conflict_and_clarification,
            evaluate_task_completion,
            has_actual_clarification_behavior,
        )
        from rag_eval.adapters.ragas_adapter import resolve_ragas_contexts

        clarify_case = EvalCase(
            case_id="ec-clar", dataset_version="v2.0.0", question="我买完东西现在想退货，能直接享受15天无理由退货吗？",
            category="missing_context_clarification", difficulty="medium",
            reference_answer="需要追问订单是否为618活动商品或VIP会员。",
            reference_document_ids=["doc-a"], reference_evidence=[],
            expected_behavior="clarify", expected_tools=["retrieve"], expected_termination="clarification_needed",
        )

        # 1) Declarative policy answer containing "普通订单" and "是否" must NOT be misclassified as clarification in v1.5.0
        declarative = "普通订单（非618活动商品）适用7天无理由退货，是否享受15天取决于是否为VIP会员[1]。"
        self.assertFalse(has_actual_clarification_behavior(declarative))
        ask_decl = {"answer": declarative, "evidenceLevel": "NORMAL", "citations": [], "agentic": {"terminationReason": "all_slots_supported"}}
        tc_v15 = evaluate_task_completion(clarify_case, ask_decl, metric_version="metrics-v1.5.0")
        tc_v14 = evaluate_task_completion(clarify_case, ask_decl, metric_version="metrics-v1.4.0")
        self.assertEqual(tc_v15.score, 0.0)
        self.assertFalse(tc_v15.passed)
        self.assertEqual(tc_v14.score, 1.0)  # Legacy v1.4.0 replay behavior preserved!

        # 2) Separate actual clarification behavior from workflow termination state
        ask_term_only = {"answer": "普通订单为7天退货。", "evidenceLevel": "NORMAL", "citations": [], "agentic": {"terminationReason": "clarification_needed"}}
        tc_term_only = evaluate_task_completion(clarify_case, ask_term_only, metric_version="metrics-v1.5.0")
        cc_term_only = evaluate_conflict_and_clarification(clarify_case, ask_term_only, metric_version="metrics-v1.5.0")
        self.assertEqual(tc_term_only.score, 0.5)
        self.assertFalse(tc_term_only.passed)
        self.assertEqual(cc_term_only.score, 0.5)
        self.assertFalse(cc_term_only.passed)

        ask_both = {"answer": "请补充确认：您这笔订单是否属于618大促活动商品或VIP会员订单？", "evidenceLevel": "NORMAL", "citations": [], "agentic": {"terminationReason": "clarification_needed"}}
        tc_both = evaluate_task_completion(clarify_case, ask_both, metric_version="metrics-v1.5.0")
        cc_both = evaluate_conflict_and_clarification(clarify_case, ask_both, metric_version="metrics-v1.5.0")
        self.assertEqual(tc_both.score, 1.0)
        self.assertTrue(tc_both.passed)
        self.assertEqual(cc_both.score, 1.0)
        self.assertTrue(cc_both.passed)

        # 3) RAGAS faithfulness uses generation_contexts while context_precision/context_recall keep retrieved_contexts;
        #    explicitly empty generation_contexts=[] MUST NOT fall back to retrieved_contexts, while absent key preserves legacy compat!
        from rag_eval.adapters.ragas_adapter import evaluate_with_ragas, is_explicitly_missing_generation_context

        rec_present = {
            "retrieved_contexts": ["ret-chunk-1", "ret-chunk-2"],
            "generation_contexts": ["gen-verified-chunk-A"],
        }
        rec_explicit_empty = {
            "retrieved_contexts": ["ret-chunk-1", "ret-chunk-2"],
            "generation_contexts": [],
            "generation_context_source": "none_refused_or_clarified",
        }
        rec_legacy_absent = {
            "retrieved_contexts": ["ret-chunk-legacy"],
        }
        self.assertEqual(resolve_ragas_contexts("faithfulness", rec_present), ["gen-verified-chunk-A"])
        self.assertEqual(resolve_ragas_contexts("faithfulness", rec_explicit_empty), [])
        self.assertTrue(is_explicitly_missing_generation_context(rec_explicit_empty))
        self.assertEqual(resolve_ragas_contexts("faithfulness", rec_legacy_absent), ["ret-chunk-legacy"])
        self.assertFalse(is_explicitly_missing_generation_context(rec_legacy_absent))
        self.assertEqual(resolve_ragas_contexts("context_precision", rec_present), ["ret-chunk-1", "ret-chunk-2"])
        self.assertEqual(resolve_ragas_contexts("context_recall", rec_explicit_empty), ["ret-chunk-1", "ret-chunk-2"])

        # End-to-end RAGAS reporting: explicitly empty generation_contexts is skipped (never scored with retrieved_contexts) & reported separately
        ragas_budget = BudgetController(BudgetConfig(max_requests=50, max_total_tokens=100_000), mode="live")
        ragas_models = {"judge_model": {"name": "qwen4-35b-a3b"}, "embedding_model": {"name": "qwen3.7-text-embedding-flash"}}
        faith_scored_ids: list[str] = []

        def _track_scorer(m_name: str, r: dict) -> tuple[float, int]:
            if m_name == "faithfulness":
                faith_scored_ids.append(r["case_id"])
            return 0.9, 100

        rg_out = evaluate_with_ragas(
            [
                {
                    "case_id": "ec-gen-ok", "cache_key": "k-ok", "expected_behavior": "answer", "has_gold_docs": True,
                    "question": "Q1", "answer": "A1", "retrieved_contexts": ["R1"], "generation_contexts": ["G1"],
                    "generation_context_source": "final_generation_evidence", "reference_answer": "Ref1",
                },
                {
                    "case_id": "ec-gen-empty", "cache_key": "k-empty", "expected_behavior": "answer", "has_gold_docs": True,
                    "question": "Q2", "answer": "A2", "retrieved_contexts": ["R2"], "generation_contexts": [],
                    "generation_context_source": "none_refused_or_clarified", "reference_answer": "Ref2",
                },
                {
                    "case_id": "ec-legacy", "cache_key": "k-leg", "expected_behavior": "answer", "has_gold_docs": True,
                    "question": "Q3", "answer": "A3", "retrieved_contexts": ["R3"], "reference_answer": "Ref3",
                },
            ],
            ragas_models, ragas_budget, mode="live", scorer_override=_track_scorer,
        )
        self.assertEqual(faith_scored_ids, ["ec-gen-ok", "ec-legacy"])
        f_meta = rg_out["metrics"]["faithfulness"]
        self.assertEqual(f_meta["applicable_count"], 3)
        self.assertEqual(f_meta["scored_count"], 2)
        self.assertEqual(f_meta["missing_generation_context_count"], 1)
        self.assertEqual(f_meta["missing_generation_context_cases"][0]["case_id"], "ec-gen-empty")
        self.assertEqual(f_meta["legacy_context_fallback_count"], 1)
        # Retrieval-side metrics still score all 3 records using retrieved_contexts!
        self.assertEqual(rg_out["metrics"]["context_precision"]["scored_count"], 3)
        self.assertEqual(rg_out["metrics"]["context_recall"]["scored_count"], 3)

        # 4) Refused/clarified runs in runner must record empty generation_contexts (not falsely fallback to retrieved_contexts)
        cfg = json.loads((REPO_ROOT / "evaluation/configs/exp_retrieval_and_agentic.json").read_text(encoding="utf-8"))
        models = json.loads((REPO_ROOT / "evaluation/configs/bailian_models.json").read_text(encoding="utf-8"))

        class _RefuseFakeClient:
            def list_documents(self, *, allow_preflight: bool = False):
                return {"items": []}

            def retrieve_debug(self, **kwargs):
                return {"bm25Top": [], "vectorTop": [], "finalTop": [{"docId": "d1", "chunkId": "c1", "snippet": "ret-only"}], "cacheHit": False}

            def ask(self, **kwargs):
                return {
                    "answer": "知识库中未找到相关内容。", "evidenceLevel": "REFUSED",
                    "citations": [], "toolsCalled": ["retrieve"],
                    "agentic": {"terminationReason": "no_new_evidence", "totalSlots": 1, "coveredSlots": 0, "retrievalsUsed": 1, "modelCalls": 1, "actualTokens": 50},
                    "usage": {"promptTokens": 30, "completionTokens": 20, "totalTokens": 50, "modelCalls": 1},
                    "timingsMs": {"retrieve": 5, "generate": 5, "verify": 1, "total": 11},
                }

        cfg["allow_live"] = True
        cfg["restrict_to_corpus_docs"] = False
        with tempfile.TemporaryDirectory() as td:
            cfg["output_dir"] = str(Path(td) / "runs")
            cfg["cache_dir"] = str(Path(td) / "cache")
            with mock.patch.dict(os.environ, {"RAG_EVAL_ALLOW_LIVE": "true"}):
                out = run_evaluation(
                    config=cfg, models_cfg=models, mode="live", repo_root=REPO_ROOT,
                    split="dev_debug", case_ids=["ec-051"], run_id="refuse-ctx-check",
                    allow_live_flag=True, skip_preflight=True, client_override=_RefuseFakeClient(),
                    ragas_scorer_override=lambda m, r: (0.8, 50),
                )
        r0 = out["report"]["records"][0]
        self.assertEqual(r0["generation_contexts"], [])
        self.assertEqual(r0["generation_context_source"], "none_refused_or_clarified")
        self.assertEqual(r0["retrieved_contexts"], ["ret-only"])

    def test_runner_preserves_generation_contexts_for_partial_answer_clarification_and_legacy_compat(self) -> None:
        class _ClarifyVariantsClient:
            def list_documents(self, *, allow_preflight: bool = False):
                return {"items": []}

            def retrieve_debug(self, **kwargs):
                return {
                    "bm25Top": [],
                    "vectorTop": [],
                    "finalTop": [{"docId": "d1", "docName": "product_catalog_faq.md", "chunkId": "c1", "snippet": "ret-snippet"}],
                    "cacheHit": False,
                }

            def ask(self, **kwargs):
                q = kwargs["question"]
                if "蓝牙" in q:
                    return {
                        "answer": "蓝牙耳机 Pro 降噪深度 42dB[1]。\n需要进一步确认：请您确认订单是否已发货？",
                        "evidenceLevel": "NORMAL",
                        "citations": [{"index": 1, "docId": "d1", "chunkId": "c1", "snippet": "cit-snippet"}],
                        "toolsCalled": ["retrieve"],
                        "agentic": {
                            "terminationReason": "clarification_needed",
                            "totalSlots": 2,
                            "coveredSlots": 1,
                            "retrievalsUsed": 1,
                            "modelCalls": 4,
                            "actualTokens": 120,
                            "roundTraces": [{"round": 1, "verifiedClaims": [
                                {"slotId": "s1", "claimId": "a", "validEvidenceIds": ["d1:v1:c1"], "boundInAnswer": True}
                            ]}],
                            "finalGenerationEvidence": [
                                {"evidenceId": "d1:v1:c1", "docId": "d1", "docName": "product_catalog_faq.md", "chunkId": "c1", "content": "actual-final-gen-ev"}
                            ],
                            "clarification": {
                                "required": True,
                                "partialAnswerProvided": True,
                                "clarificationQuestion": "请您确认订单是否已发货？",
                                "missingParams": ["订单发货状态"],
                                "items": [],
                            },
                        },
                        "usage": {"promptTokens": 80, "completionTokens": 40, "totalTokens": 120, "modelCalls": 4},
                        "timingsMs": {"retrieve": 50, "generate": 40, "verify": 10, "total": 100},
                    }
                # Pure clarification / legacy without clarification field
                return {
                    "answer": "请您确认订单类型和会员等级？",
                    "evidenceLevel": "NORMAL",
                    "citations": [],
                    "toolsCalled": ["retrieve"],
                    "agentic": {
                        "terminationReason": "clarification_needed",
                        "totalSlots": 1,
                        "coveredSlots": 0,
                        "retrievalsUsed": 1,
                        "modelCalls": 3,
                        "actualTokens": 80,
                        "finalGenerationEvidence": [],
                    },
                    "usage": {"promptTokens": 50, "completionTokens": 30, "totalTokens": 80, "modelCalls": 3},
                    "timingsMs": {"retrieve": 30, "generate": 20, "verify": 10, "total": 60},
                }

        cfg = json.loads((REPO_ROOT / "evaluation/configs/exp_retrieval_and_agentic.json").read_text(encoding="utf-8"))
        models = json.loads((REPO_ROOT / "evaluation/configs/bailian_models.json").read_text(encoding="utf-8"))
        cfg["allow_live"] = True
        cfg["restrict_to_corpus_docs"] = False
        with tempfile.TemporaryDirectory() as tmp:
            cfg["output_dir"] = str(Path(tmp) / "runs")
            cfg["cache_dir"] = str(Path(tmp) / "cache")
            with mock.patch.dict(os.environ, {"RAG_EVAL_ALLOW_LIVE": "true"}):
                out = run_evaluation(
                    config=cfg, models_cfg=models, mode="live", repo_root=REPO_ROOT,
                    split="dev_debug", case_ids=["ec-051", "ec-064"], run_id="partial-clarify-ctx",
                    allow_live_flag=True, skip_preflight=True, client_override=_ClarifyVariantsClient(),
                    ragas_scorer_override=lambda m, r: (0.9, 40),
                )
        recs = {r["case_id"]: r for r in out["report"]["records"]}
        # Partial answer + clarification MUST keep real final_generation_evidence even with terminationReason=clarification_needed
        self.assertEqual(recs["ec-051"]["generation_context_source"], "final_generation_evidence")
        self.assertEqual(recs["ec-051"]["generation_contexts"], ["actual-final-gen-ev"])
        links = next(case["citation_links"] for case in out["report"]["trace_audit"]["cases"] if case["case_id"] == "ec-051")
        self.assertTrue(links["mapping_checked"])
        self.assertEqual(links["invalid"], [])
        self.assertTrue(links["links"][0]["bound_in_answer"])
        self.assertEqual(links["links"][0]["co_cited"], 1)
        self.assertTrue(recs["ec-051"]["agentic_summary"]["clarification"]["partialAnswerProvided"])
        self.assertTrue(recs["ec-051"]["clarification_triggered"])
        # Legacy / pure clarification without partialAnswerProvided stays empty & none_refused_or_clarified
        self.assertEqual(recs["ec-064"]["generation_context_source"], "none_refused_or_clarified")
        self.assertEqual(recs["ec-064"]["generation_contexts"], [])
        self.assertTrue(recs["ec-064"]["clarification_triggered"])

        # Partial answer ending with max_rounds_reached + structured clarification.required=True:
        # MUST set clarification_triggered=True while preserving actual_termination="max_rounds_reached"!
        class _MaxRoundsPartialClarifyClient(_ClarifyVariantsClient):
            def ask(self, **kwargs):
                res = super().ask(**kwargs)
                res["agentic"]["terminationReason"] = "max_rounds_reached"
                return res

        with tempfile.TemporaryDirectory() as tmp2:
            cfg["output_dir"] = str(Path(tmp2) / "runs")
            cfg["cache_dir"] = str(Path(tmp2) / "cache")
            with mock.patch.dict(os.environ, {"RAG_EVAL_ALLOW_LIVE": "true"}):
                out2 = run_evaluation(
                    config=cfg, models_cfg=models, mode="live", repo_root=REPO_ROOT,
                    split="dev_debug", case_ids=["ec-051"], run_id="partial-clarify-max-rounds",
                    allow_live_flag=True, skip_preflight=True, client_override=_MaxRoundsPartialClarifyClient(),
                    ragas_scorer_override=lambda m, r: (0.9, 40),
                )
        r_max = out2["report"]["records"][0]
        self.assertEqual(r_max["actual_termination"], "max_rounds_reached")
        self.assertTrue(r_max["clarification_triggered"])
        self.assertEqual(r_max["generation_context_source"], "final_generation_evidence")
        self.assertEqual(r_max["generation_contexts"], ["actual-final-gen-ev"])

        # Generalization metrics MUST distinguish structured clarification vs actual behavior vs termination state
        from rag_eval.adapters.deepeval_adapter import compute_generalization_metrics
        gm = compute_generalization_metrics([
            {
                "expected_behavior": "clarify",
                "actual_termination": "max_rounds_reached",
                "clarification_triggered": True,
                "actual_clarification_behavior": True,
                "agentic_summary": {"clarification": {"required": True, "partialAnswerProvided": True}},
                "answer": "请您确认订单是否已发货？",
                "agentic_metrics": [],
            },
            {
                "expected_behavior": "clarify",
                "actual_termination": "clarification_needed",
                "clarification_triggered": True,
                "actual_clarification_behavior": True,
                "agentic_summary": {"clarification": {"required": True, "partialAnswerProvided": False}},
                "answer": "请您确认会员等级？",
                "agentic_metrics": [],
            },
        ])
        clar_gm = gm["clarification"]
        self.assertEqual(clar_gm["structured_clarification_hits"], 2)
        self.assertEqual(clar_gm["actual_clarification_behavior_hits"], 2)
        self.assertEqual(clar_gm["termination_clarification_hits"], 1)
        self.assertEqual(clar_gm["necessary_clarification_hits"], 1)
        self.assertEqual(clar_gm["necessary_clarification_recall"], 0.5)


if __name__ == "__main__":
    unittest.main(verbosity=2)
