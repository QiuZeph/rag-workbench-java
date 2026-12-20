"""Synthetic process checks; no corpus, provider or judge is needed."""
import copy
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "src"))
from rag_eval.trace_audit import audit_record, audit_records
from rag_eval.reporter import aggregate_report, write_reports


class TraceAuditTest(unittest.TestCase):
    def setUp(self):
        self.rec = {
            "case_id": "sample", "expected_behavior": "answer", "actual_termination": "all_slots_supported",
            "expected_tools": ["retrieve", "rewrite"], "tools_called": ["retrieve"],
            "stage_call_diagnostics": [{"stage": "plan"}],
            "agentic_metrics": [{"name": "task_completion", "passed": True, "score": 1.0}],
            "generation_context_source": "final_generation_evidence",
            "generation_evidence_ids": ["a", "b"],
            "generation_sources": [{"docId": "A", "chunkId": "1"}, {"docId": "B", "chunkId": "1"}],
            "answer": "合并结论[1][2]。",
            "citations": [{"index": 2, "docId": "B", "chunkId": "1"}, {"index": 1, "docId": "A", "chunkId": "1"}],
            "round_traces": [{"round": 1, "verificationFailures": [{"slotId": "old", "reason": "unit_mismatch:5"}]},
                             {"round": 2, "slots": [{"slotId": "x", "status": "SUPPORTED"}],
                              "verifiedClaims": [{"slotId": "x", "claimId": "c", "validEvidenceIds": ["a", "b"]}]}],
        }

    def test_alignment_and_separate_review_without_score_changes(self):
        before = copy.deepcopy(self.rec)
        report = aggregate_report(run_id="demo", metadata={}, records=[self.rec], schemes=[], ks=[5],
                                  badcases=[], budget_snapshot={})
        with TemporaryDirectory() as folder:
            write_reports(Path(folder), report, [5])
            self.assertIn("review_optional_rewrite", (Path(folder)/"report.md").read_text(encoding="utf8"))
        self.assertEqual(report["trace_audit"]["rule_counts"], {"unit_mismatch": 1})
        self.assertEqual(report["trace_audit"]["cases"][0]["flags"], ["review_optional_rewrite"])
        self.assertEqual(report["records"], [before])
        self.assertFalse(report["badcases"])

    def test_distinct_sentences_do_not_count_as_joint_support(self):
        self.rec["answer"] = "甲[1]。乙[2]。"
        self.assertIn("review_claim_sources", audit_record(self.rec)["flags"])
        self.rec["answer"] = "甲乙[1][2][9]。"
        self.rec["citations"][0]["docId"] = "A"
        self.assertEqual(audit_record(self.rec)["citation_links"]["invalid"], ["2", "9"])

    def test_shared_chunk_is_not_proof_of_binding_and_misalignment_is_unknown(self):
        claims = self.rec["round_traces"][-1]["verifiedClaims"]
        claims[0]["boundInAnswer"] = True
        claims.append({"slotId": "other", "claimId": "c", "validEvidenceIds": ["a"], "boundInAnswer": False})
        result = audit_record(self.rec)
        self.assertIn("review_unbound_claim", result["flags"])
        self.assertEqual([c["bound_in_answer"] for c in result["citation_links"]["links"]], [True, False])
        self.rec["generation_sources"].pop()
        self.assertIsNone(audit_record(self.rec)["citation_links"])

    def test_absent_history_not_counted_as_zero_failures(self):
        old = audit_records([{"case_id": "legacy"}])
        self.assertEqual(old["trace_count"], 0)
        self.assertIsNone(old["cases"][0]["rule_hits"])
        self.assertEqual(old["citation_audited_count"], 0)

    def test_missing_claims_and_clarification(self):
        self.rec["actual_termination"] = "clarification_needed"
        self.rec["round_traces"][-1]["slots"][0]["status"] = "MISSING"
        self.rec["generation_context_source"] = "none_refused_or_clarified"
        flags = audit_record(self.rec)["flags"]
        self.assertEqual(flags, ["pass_but_only_clarified", "pass_with_unresolved_slots"])

    def test_rewrite_model_attempt_is_not_retrieval(self):
        self.rec["stage_call_diagnostics"].append({"stage": "rewrite"})
        item = audit_record(self.rec)
        self.assertEqual((item["rewrite_attempts"], item["rewrite_queries"]), (1, 0))
        self.assertNotIn("review_optional_rewrite", item["flags"])
