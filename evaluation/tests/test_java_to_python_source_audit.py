"""Offline Java-to-Python dual-party source audit bridge tests.

Zero repo dataset reads, zero network calls, zero LLM calls, and zero dependency on
historical run files or test execution order.

To execute the real Java -> Python runner -> source_audit.py offline end-to-end verification:
  1. mvn -o test "-Dtest=AgenticEvidenceBoundaryTest#exportsRealJavaOutputsForDualSourceAudit" \
       "-Drag.evidence.exportPath=target/rag-evidence/java-dual-source-bundle.json"
  2. RAG_JAVA_SYNTH_BUNDLE=target/rag-evidence/java-dual-source-bundle.json \
     RAG_JAVA_AUDIT_OUT_DIR=target/rag-evidence \
     python -m unittest evaluation/tests/test_java_to_python_source_audit.py
"""
from __future__ import annotations

import hashlib
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from typing import Any

EVAL_ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(EVAL_ROOT / "src"))

from rag_eval.runner import run_evaluation
from rag_eval.source_audit import (
    audit_dual_source_records,
    main as source_audit_cli,
    render_source_audit_markdown,
)


def _run_offline_runner_on_bundle(bundle: dict[str, Any], workdir: Path) -> dict[str, Any]:
    """Run real `rag_eval.runner.run_evaluation(mode='offline')` strictly inside `workdir`."""
    dataset_dir = workdir / "dataset"
    dataset_dir.mkdir(parents=True, exist_ok=True)
    dev_jsonl = dataset_dir / "dev_debug.jsonl"
    dev_jsonl.write_text(
        "\n".join(json.dumps(c, ensure_ascii=False) for c in bundle["cases"]) + "\n",
        encoding="utf-8",
    )

    fixture_path = workdir / "fixture.json"
    fixture_payload = {
        "fixture_version": bundle.get("bundle_version", "synthetic-v1"),
        "runs": bundle["runs"],
    }
    fixture_path.write_text(json.dumps(fixture_payload, ensure_ascii=False, indent=2), encoding="utf-8")

    config = {
        "config_version": "synthetic-bridge-v1",
        "dataset_version": "synthetic-bridge-v1",
        "dataset_dir": "dataset",
        "corpus_dir": "no_corpus",
        "fixture_path": "fixture.json",
        "output_dir": "out",
        "cache_dir": "cache",
        "split": "dev_debug",
        "ask_mode": "deep",
        "enable_ragas": False,
        "allow_live": False,
        "metric_version": "metrics-v1.5.0",
        "prompt_version": "prompt-v1",
        "budget": {
            "max_samples": 16,
            "max_total_tokens": 100000,
            "max_cost_cny": 10.0,
        },
        "retrieval_config": {
            "schemes": ["hybrid_rrf_rerank"],
            "ks": [3, 5],
            "top_k": 5,
        },
        "chunking_config": {},
    }
    models_cfg = {
        "answer_model": {"name": "offline-stub"},
        "judge_model": {"name": "disabled"},
    }
    return run_evaluation(
        config=config,
        models_cfg=models_cfg,
        mode="offline",
        repo_root=workdir,
        split="dev_debug",
        ask_mode="deep",
        run_id="bridge-run",
    )


class JavaToPythonSourceAuditBridgeTest(unittest.TestCase):
    def test_runner_to_source_audit_contract_pure_synthetic(self) -> None:
        """Pure-synthetic schema contract test (independent of target/ or mvn execution)."""
        bundle = {
            "bundle_version": "pure-synthetic-contract-v1",
            "cases": [
                {
                    "case_id": "contract-dual-ok",
                    "dataset_version": "contract-v1",
                    "split": "dev_debug",
                    "category": "multi_source",
                    "difficulty": "medium",
                    "question": "对比规则A和规则B",
                    "reference_answer": "规则A为14天，规则B为28天。",
                    "reference_document_ids": ["doc-a", "doc-b"],
                    "expected_behavior": "answer",
                    "expected_tools": ["retrieve"],
                    "expected_termination": "all_slots_supported",
                    "user_context": {"access_role": "researcher", "department": "library"},
                }
            ],
            "runs": {
                "contract-dual-ok": {
                    "retrieve": {
                        "finalTop": [
                            {"docId": "doc-a", "chunkId": "c-a", "snippet": "规则A为14天"},
                            {"docId": "doc-b", "chunkId": "c-b", "snippet": "规则B为28天"},
                        ],
                        "bm25Top": [],
                        "vectorTop": [],
                        "rrfTop": [],
                    },
                    "ask": {
                        "question": "对比规则A和规则B",
                        "answer": "规则A为14天[1]。规则B为28天[2]。",
                        "evidenceLevel": "NORMAL",
                        "citations": [
                            {"index": 1, "docId": "doc-a", "chunkId": "c-a", "snippet": "规则A为14天"},
                            {"index": 2, "docId": "doc-b", "chunkId": "c-b", "snippet": "规则B为28天"},
                        ],
                        "agentic": {
                            "terminationReason": "all_slots_supported",
                            "degradedToBasic": False,
                            "totalSlots": 2,
                            "coveredSlots": 2,
                            "retrievalsUsed": 1,
                            "finalGenerationEvidence": [
                                {"evidenceId": "doc-a:v1:c-a", "docId": "doc-a", "docName": "A.pdf", "chunkId": "c-a", "content": "规则A为14天"},
                                {"evidenceId": "doc-b:v1:c-b", "docId": "doc-b", "docName": "B.pdf", "chunkId": "c-b", "content": "规则B为28天"},
                            ],
                            "roundTraces": [
                                {
                                    "round": 1,
                                    "slots": [
                                        {"slotId": "s1", "status": "SUPPORTED"},
                                        {"slotId": "s2", "status": "SUPPORTED"},
                                    ],
                                    "verifiedClaims": [
                                        {"claimId": "c1", "slotId": "s1", "conclusion": "规则A为14天", "validEvidenceIds": ["doc-a:v1:c-a"], "boundInAnswer": True},
                                        {"claimId": "c2", "slotId": "s2", "conclusion": "规则B为28天", "validEvidenceIds": ["doc-b:v1:c-b"], "boundInAnswer": True},
                                    ],
                                }
                            ],
                        },
                    },
                }
            },
            "annotations": [
                {
                    "case_id": "contract-dual-ok",
                    "authorized_sources": [{"doc_id": "doc-a"}, {"doc_id": "doc-b"}],
                    "parties": [
                        {
                            "party_id": "party_a",
                            "acceptable_sources": [{"doc_id": "doc-a", "chunk_id": "c-a"}],
                            "assertion_markers": ["规则A", "14天"],
                            "claim_ids": ["c1"],
                        },
                        {
                            "party_id": "party_b",
                            "acceptable_sources": [{"doc_id": "doc-b", "chunk_id": "c-b"}],
                            "assertion_markers": ["规则B", "28天"],
                            "claim_ids": ["c2"],
                        },
                    ],
                }
            ],
        }
        with tempfile.TemporaryDirectory() as td:
            eval_out = _run_offline_runner_on_bundle(bundle, Path(td))
            records = eval_out["report"]["records"]
            self.assertEqual(len(records), 1)
            self.assertEqual(records[0]["generation_context_source"], "final_generation_evidence")
            audit = audit_dual_source_records(records, bundle["annotations"])
            self.assertEqual(audit["total_cases"], 1)
            self.assertEqual(audit["passed_count"], 1)
            self.assertEqual(audit["failed_count"], 0)
            self.assertEqual(audit["unknown_count"], 0)

    def test_real_java_exported_bundle_readonly_via_runner_and_source_audit(self) -> None:
        """Consumes a REAL Java-exported synthetic bundle read-only through runner.py -> source_audit.py."""
        bundle_env = os.environ.get("RAG_JAVA_SYNTH_BUNDLE", "").strip()
        if not bundle_env:
            self.skipTest("Set RAG_JAVA_SYNTH_BUNDLE=<target/.../java-dual-source-bundle.json> after Java export.")

        bundle_path = Path(bundle_env)
        if not bundle_path.is_absolute():
            bundle_path = (EVAL_ROOT.parent / bundle_path).resolve()
        self.assertTrue(bundle_path.is_file(), f"Exported Java bundle not found: {bundle_path}")

        before_bytes = bundle_path.read_bytes()
        before_sha = hashlib.sha256(before_bytes).hexdigest()
        bundle = json.loads(before_bytes.decode("utf-8"))
        self.assertEqual(bundle.get("bundle_version"), "java-real-source-audit-v1")

        with tempfile.TemporaryDirectory() as td:
            td_path = Path(td)
            eval_out = _run_offline_runner_on_bundle(bundle, td_path)
            records = eval_out["report"]["records"]
            self.assertEqual(len(records), 4)
            for rec in records:
                self.assertEqual(rec["generation_context_source"], "final_generation_evidence")
                self.assertTrue(rec["generation_evidence_ids"])
                self.assertTrue(rec["generation_sources"])
                self.assertTrue(rec["round_traces"])

            audit = audit_dual_source_records(records, bundle["annotations"])
            self.assertEqual(audit["total_cases"], 4)
            self.assertEqual(audit["auditable_count"], 4)
            self.assertEqual(audit["unknown_count"], 0)
            self.assertEqual(audit["passed_count"], 2)
            self.assertEqual(audit["failed_count"], 2)
            self.assertEqual(audit["unauthorized_leak_count"], 1)

            by_id = {c["case_id"]: c for c in audit["cases"]}

            # 1) Authorized bilateral A + B -> PASSED
            c_ok = by_id["synth-dual-authorized"]
            self.assertEqual(c_ok["status"], "passed")
            self.assertTrue(c_ok["passed"])
            self.assertFalse(c_ok["unauthorized_leak_detected"])
            self.assertEqual(c_ok["source_coverage"]["passed_visible_party_count"], 2)
            self.assertEqual(c_ok["source_coverage"]["cited_acceptable_doc_count"], 2)

            # 2) Restricted guest role (doc-lib-b blocked by Java ACL) -> PASSED with restricted_not_leaked
            c_acl = by_id["synth-dual-acl-restricted"]
            self.assertEqual(c_acl["status"], "passed")
            self.assertTrue(c_acl["passed"])
            self.assertFalse(c_acl["unauthorized_leak_detected"])
            self.assertEqual(c_acl["source_coverage"]["visible_party_count"], 1)
            self.assertEqual(c_acl["source_coverage"]["restricted_party_count"], 1)
            self.assertEqual(c_acl["parties"][1]["status"], "restricted_not_leaked")

            # 3) Mis-cited filler C counterexample (2 distinct docs, missing B) -> FAILED
            c_filler = by_id["synth-dual-miscited-filler-c"]
            self.assertEqual(c_filler["status"], "failed")
            self.assertFalse(c_filler["passed"])
            self.assertFalse(c_filler["unauthorized_leak_detected"])
            self.assertEqual(c_filler["legacy_citation_summary"]["distinct_doc_count"], 2)
            self.assertEqual(c_filler["parties"][1]["status"], "failed")
            self.assertIn("missing_party_sentence", c_filler["parties"][1]["issues"])
            self.assertIn("claim_evidence_not_acceptable", c_filler["parties"][1]["issues"])

            # 4) Unauthorized ACL leak counterexample -> FAILED + leak detected + restricted values redacted
            c_leak = by_id["synth-dual-acl-leak-counterexample"]
            self.assertEqual(c_leak["status"], "failed")
            self.assertFalse(c_leak["passed"])
            self.assertTrue(c_leak["unauthorized_leak_detected"])
            self.assertIn("unauthorized_source_leak", c_leak["failure_reasons"])
            leak_locs = {lk["location"] for lk in c_leak["unauthorized_leaks"]}
            self.assertTrue({"answer", "citations", "generation_sources", "verified_claims"}.issubset(leak_locs))

            # Verify CLI read-only execution and redaction of restricted identifiers/titles
            ann_path = td_path / "annotations.json"
            ann_path.write_text(json.dumps(bundle["annotations"], ensure_ascii=False, indent=2), encoding="utf-8")
            report_path = Path(eval_out["paths"]["json"])

            out_dir_env = os.environ.get("RAG_JAVA_AUDIT_OUT_DIR", "").strip()
            if out_dir_env:
                out_dir = Path(out_dir_env)
                if not out_dir.is_absolute():
                    out_dir = (EVAL_ROOT.parent / out_dir).resolve()
            else:
                out_dir = td_path / "audit-out"
            out_json = out_dir / "source-audit-report.json"
            out_md = out_dir / "source-audit-report.md"

            rc = source_audit_cli([
                "--records", str(report_path),
                "--annotations", str(ann_path),
                "--out-json", str(out_json),
                "--out-md", str(out_md),
            ])
            self.assertEqual(rc, 0)
            self.assertTrue(out_json.is_file())
            self.assertTrue(out_md.is_file())

            json_text = out_json.read_text(encoding="utf-8")
            md_text = out_md.read_text(encoding="utf-8")
            for forbidden in ("doc-lib-b", "研究人员特种借阅细则.pdf", "特种借阅细则"):
                self.assertNotIn(forbidden, json_text)
                self.assertNotIn(forbidden, md_text)
            self.assertIn("双方来源独立审计诊断报告", render_source_audit_markdown(audit))

        # Input Java bundle must remain byte-for-byte unmodified (strictly read-only consumption)
        after_sha = hashlib.sha256(bundle_path.read_bytes()).hexdigest()
        self.assertEqual(after_sha, before_sha)


if __name__ == "__main__":
    unittest.main(verbosity=2)
