"""Offline unit tests and historical replay checks for v2 calibrated evaluation.

Zero network calls, zero API calls, zero reads of independent holdout sets or generalization docs.
"""
from __future__ import annotations

import copy
import json
import sys
import tempfile
import unittest
from pathlib import Path

EVAL_ROOT = Path(__file__).resolve().parents[1]
REPO_ROOT = EVAL_ROOT.parent
sys.path.insert(0, str(EVAL_ROOT / "src"))

from rag_eval.calibrated_eval import (
    CALIBRATED_EVAL_VERSION,
    audit_claim_citations,
    check_gold_reachability,
    evaluate_record_calibrated,
    evaluate_records_calibrated,
    is_pure_clarification,
    load_corpus_manifest,
    render_calibrated_markdown,
    replay_report,
)
from rag_eval.cli import main as cli_main
from rag_eval.reporter import aggregate_report, write_reports


def _sample_manifest() -> dict:
    return {
        "corpus_version": "v-test",
        "documents": [
            {
                "doc_id": "doc-active",
                "filename": "active_policy.md",
                "status": "INDEXED",
                "department": "general",
                "access_roles": ["all"],
            },
            {
                "doc_id": "doc-archived",
                "filename": "old_policy_v1.md",
                "status": "ARCHIVED",
                "department": "general",
                "access_roles": ["all"],
            },
            {
                "doc_id": "doc-secret",
                "filename": "secret_sop.md",
                "status": "INDEXED",
                "department": "legal",
                "access_roles": ["admin"],
            },
        ],
    }


def _base_record(**overrides) -> dict:
    rec = {
        "case_id": "syn-001",
        "split": "dev_debug",
        "category": "single_doc_fact",
        "ask_mode": "deep",
        "expected_behavior": "answer",
        "expected_termination": "all_slots_supported",
        "actual_termination": "all_slots_supported",
        "expected_tools": ["retrieve"],
        "tools_called": ["retrieve"],
        "has_gold_docs": True,
        "reference_document_ids": ["doc-active"],
        "user_context": {"access_role": "employee", "department": "general"},
        "style_tags": ["sufficient_context"],
        "question": "常规退货期限是多少天？",
        "reference_answer": "普通商品支持 7 天无理由退货。",
        "answer": "普通商品签收后支持 7 天无理由退货[1]。",
        "evidence_level": "normal",
        "citations": [{"index": 1, "docId": "d1", "chunkId": "c1", "snippet": "7天"}],
        "citations_count": 1,
        "generation_contexts": ["普通商品签收后支持 7 天无理由退货。"],
        "generation_evidence_ids": ["d1:v1:c1"],
        "generation_sources": [{"docId": "d1", "chunkId": "c1"}],
        "generation_context_source": "final_generation_evidence",
        "agentic_summary": {
            "terminationReason": "all_slots_supported",
            "degradedToBasic": False,
            "totalSlots": 1,
            "coveredSlots": 1,
        },
        "degraded_to_basic": False,
        "stage_call_diagnostics": [{"stage": "plan", "round": 0}],
        "round_traces": [
            {
                "round": 1,
                "slots": [
                    {
                        "slotId": "s1",
                        "factQuestion": "普通商品无理由退货期限是多少天？",
                        "status": "SUPPORTED",
                        "evidenceIds": ["d1:v1:c1"],
                    }
                ],
                "verifiedClaims": [
                    {
                        "claimId": "c1",
                        "slotId": "s1",
                        "conclusion": "普通商品签收后支持 7 天无理由退货。",
                        "validEvidenceIds": ["d1:v1:c1"],
                        "boundInAnswer": True,
                    }
                ],
                "verificationFailures": [],
                "rewriteQueries": None,
            }
        ],
        "retrieval": {
            "hybrid_rrf_rerank": {"mrr": 1.0, "recall@5": 1.0, "hit_rate@5": 1.0},
        },
        "agentic_metrics": [
            {"name": "task_completion", "score": 1.0, "passed": True, "threshold": 1.0, "reason": "Produced grounded answer"},
            {"name": "tool_correctness", "score": 1.0, "passed": True, "threshold": 1.0, "reason": "matched 1/1"},
            {"name": "slot_coverage", "score": 1.0, "passed": True, "threshold": 0.8, "reason": "covered 1/1 slots"},
            {"name": "citation_validity", "score": 1.0, "passed": True, "threshold": 1.0, "reason": "1/1 valid citations"},
            {"name": "termination_reason", "score": 1.0, "passed": True, "threshold": 1.0, "reason": "actual=all_slots_supported"},
            {"name": "conflict_and_clarification", "score": 1.0, "passed": True, "threshold": 1.0, "reason": "ok"},
        ],
    }
    rec.update(overrides)
    return rec


class TestCalibration1ClarificationAndSubquestions(unittest.TestCase):
    def test_pure_clarification_cannot_get_full_score_when_answer_expected(self) -> None:
        rec = _base_record(
            case_id="syn-clar-fail",
            expected_behavior="answer",
            expected_termination="no_new_evidence",
            actual_termination="clarification_needed",
            style_tags=["partial_evidence"],
            reference_answer="普通退货由买家承担运费；保价费无相关依据。",
            answer="请问您的订单是否参与大促活动？目前信息不足无法判断。",
            citations=[],
            citations_count=0,
            generation_contexts=[],
            generation_evidence_ids=[],
            generation_sources=[],
            generation_context_source="none_refused_or_clarified",
            agentic_summary={"terminationReason": "clarification_needed", "totalSlots": 2, "coveredSlots": 0},
            round_traces=[
                {
                    "round": 1,
                    "slots": [
                        {"slotId": "s1", "factQuestion": "非质量问题退货运费谁承担？", "status": "MISSING", "evidenceIds": []},
                        {"slotId": "s2", "factQuestion": "保价费如何计算？", "status": "MISSING", "evidenceIds": []},
                    ],
                    "verifiedClaims": [],
                }
            ],
        )
        self.assertTrue(is_pure_clarification(rec))
        res = evaluate_record_calibrated(rec, corpus_manifest=_sample_manifest())
        self.assertEqual(res["metrics"]["task_completion"]["score"], 0.0)
        self.assertFalse(res["metrics"]["task_completion"]["passed"])
        self.assertEqual(res["metrics"]["evidence_coverage"]["score"], 0.0)
        self.assertEqual(res["metrics"]["subquestion_handling_rate"]["score"], 0.0)
        self.assertIn("pure_clarification_on_answerable", res["v2_badcase_labels"])
        # Legacy metric on original record stays untouched
        self.assertEqual(rec["agentic_metrics"][0]["score"], 1.0)

    def test_partial_answer_with_clarification_is_not_pure_clarification(self) -> None:
        rec = _base_record(
            actual_termination="clarification_needed",
            agentic_summary={
                "terminationReason": "clarification_needed",
                "totalSlots": 1,
                "coveredSlots": 1,
                "clarification": {"required": True, "partialAnswerProvided": True},
            },
        )
        self.assertFalse(is_pure_clarification(rec))

    def test_distinguishes_evidence_coverage_vs_subquestion_handling_and_blocks_blanket_missing_credit(self) -> None:
        # 1) Legitimate partial-evidence case with explicit disclosure of the missing topic -> evidence=0.5, handling=1.0
        partial_ok = _base_record(
            case_id="syn-part-ok",
            expected_termination="no_new_evidence",
            actual_termination="max_rounds_reached",
            style_tags=["partial_evidence"],
            reference_answer="偏远地区报销上限 35 元；顺丰冷链额外补贴未找到相关依据。",
            answer="偏远地区退货运费报销上限 35 元[1]。关于顺丰冷链退货额外补贴，当前文档中未找到相关证据，无法确认。",
            agentic_summary={"terminationReason": "max_rounds_reached", "totalSlots": 2, "coveredSlots": 1},
            round_traces=[
                {
                    "round": 1,
                    "slots": [
                        {"slotId": "s1", "factQuestion": "偏远地区退货运费报销上限是多少？", "status": "SUPPORTED", "evidenceIds": ["d1:v1:c1"]},
                        {"slotId": "s2", "factQuestion": "顺丰冷链退货是否有额外补贴？", "status": "MISSING", "evidenceIds": []},
                    ],
                    "verifiedClaims": [
                        {"claimId": "c1", "slotId": "s1", "conclusion": "偏远地区退货运费报销上限 35 元。", "validEvidenceIds": ["d1:v1:c1"], "boundInAnswer": True}
                    ],
                }
            ],
        )
        r_ok = evaluate_record_calibrated(partial_ok, corpus_manifest=_sample_manifest())
        self.assertEqual(r_ok["metrics"]["evidence_coverage"]["score"], 0.5)
        self.assertFalse(r_ok["metrics"]["evidence_coverage"]["passed"])
        self.assertEqual(r_ok["metrics"]["subquestion_handling_rate"]["score"], 1.0)
        self.assertTrue(r_ok["metrics"]["subquestion_handling_rate"]["passed"])
        self.assertEqual(r_ok["metrics"]["task_completion"]["score"], 1.0)
        self.assertTrue(r_ok["metrics"]["task_completion"]["passed"])

        # 2) Expected partial-evidence case where answer NEVER mentions the missing topic -> handling=0.5, task=0.5
        partial_silent = copy.deepcopy(partial_ok)
        partial_silent["case_id"] = "syn-part-silent"
        partial_silent["answer"] = "偏远地区退货运费报销上限 35 元[1]。其他细节暂未提及。"
        r_silent = evaluate_record_calibrated(partial_silent, corpus_manifest=_sample_manifest())
        self.assertEqual(r_silent["metrics"]["subquestion_handling_rate"]["score"], 0.5)
        self.assertFalse(r_silent["metrics"]["subquestion_handling_rate"]["passed"])
        self.assertEqual(r_silent["metrics"]["task_completion"]["score"], 0.5)
        self.assertFalse(r_silent["metrics"]["task_completion"]["passed"])

        # 3) Fully answerable case (NOT partial_evidence, reachable gold) where model claims missing evidence -> NO blanket full credit!
        unjustified = _base_record(
            case_id="syn-unjust-miss",
            expected_termination="all_slots_supported",
            actual_termination="max_rounds_reached",
            style_tags=["sufficient_context"],
            reference_answer="享受 30 天价保，但政府消费券差额不参与价保。",
            answer="618 活动商品享 30 天价保[1]，政府消费券差额不参与价保[1]。关于第 20 天是否在价保申请期限内，材料中未找到相关证据，无法确认。",
            agentic_summary={"terminationReason": "max_rounds_reached", "totalSlots": 3, "coveredSlots": 2},
            round_traces=[
                {
                    "round": 1,
                    "slots": [
                        {"slotId": "s1", "factQuestion": "活动商品是否享 30 天价保？", "status": "SUPPORTED", "evidenceIds": ["d1:v1:c1"]},
                        {"slotId": "s2", "factQuestion": "第 20 天是否在价保申请期限内？", "status": "MISSING", "evidenceIds": []},
                        {"slotId": "s3", "factQuestion": "政府消费券差额是否参与价保？", "status": "SUPPORTED", "evidenceIds": ["d1:v1:c1"]},
                    ],
                    "verifiedClaims": [
                        {"claimId": "c1", "slotId": "s1", "conclusion": "活动商品享 30 天价保。", "validEvidenceIds": ["d1:v1:c1"], "boundInAnswer": True},
                        {"claimId": "c3", "slotId": "s3", "conclusion": "政府消费券差额不参与价保。", "validEvidenceIds": ["d1:v1:c1"], "boundInAnswer": True},
                    ],
                }
            ],
        )
        r_unjust = evaluate_record_calibrated(unjustified, corpus_manifest=_sample_manifest())
        self.assertAlmostEqual(r_unjust["metrics"]["evidence_coverage"]["score"], 2 / 3, places=4)
        self.assertAlmostEqual(r_unjust["metrics"]["subquestion_handling_rate"]["score"], 2 / 3, places=4)
        self.assertEqual(r_unjust["metrics"]["task_completion"]["score"], 0.5)
        self.assertFalse(r_unjust["metrics"]["task_completion"]["passed"])
        self.assertIn("unjustified_missing_evidence_claim", r_unjust["v2_badcase_labels"])


class TestCalibration2ConditionalToolScore(unittest.TestCase):
    def test_waives_optional_rewrite_only_when_all_satisfied_in_round_1_with_evidence(self) -> None:
        rec = _base_record(
            expected_tools=["retrieve", "rewrite"],
            tools_called=["retrieve"],
            agentic_metrics=[
                {"name": "task_completion", "score": 1.0, "passed": True, "threshold": 1.0, "reason": "ok"},
                {"name": "tool_correctness", "score": 0.5, "passed": False, "threshold": 1.0, "reason": "matched 1/2"},
                {"name": "slot_coverage", "score": 1.0, "passed": True, "threshold": 0.8, "reason": "1/1"},
                {"name": "citation_validity", "score": 1.0, "passed": True, "threshold": 1.0, "reason": "1/1"},
                {"name": "termination_reason", "score": 1.0, "passed": True, "threshold": 1.0, "reason": "ok"},
                {"name": "conflict_and_clarification", "score": 1.0, "passed": True, "threshold": 1.0, "reason": "ok"},
            ],
        )
        res = evaluate_record_calibrated(rec, corpus_manifest=_sample_manifest())
        self.assertEqual(res["metrics"]["tool_correctness"]["score"], 1.0)
        self.assertTrue(res["metrics"]["tool_correctness"]["passed"])
        self.assertTrue(res["metrics"]["tool_correctness"]["details"].get("conditional_rewrite_waived"))

        # Negative 1: rewrite stage was attempted in diagnostics -> must NOT waive
        rec_attempted = copy.deepcopy(rec)
        rec_attempted["stage_call_diagnostics"].append({"stage": "rewrite", "round": 1})
        res_att = evaluate_record_calibrated(rec_attempted, corpus_manifest=_sample_manifest())
        self.assertEqual(res_att["metrics"]["tool_correctness"]["score"], 0.5)
        self.assertFalse(res_att["metrics"]["tool_correctness"]["passed"])

        # Negative 2: took 2 rounds -> must NOT waive
        rec_2rounds = copy.deepcopy(rec)
        rec_2rounds["round_traces"].append(copy.deepcopy(rec_2rounds["round_traces"][0]))
        rec_2rounds["round_traces"][1]["round"] = 2
        res_2r = evaluate_record_calibrated(rec_2rounds, corpus_manifest=_sample_manifest())
        self.assertEqual(res_2r["metrics"]["tool_correctness"]["score"], 0.5)

        # Negative 3: missing non-rewrite tool -> must NOT waive
        rec_no_ret = copy.deepcopy(rec)
        rec_no_ret["tools_called"] = []
        res_nr = evaluate_record_calibrated(rec_no_ret, corpus_manifest=_sample_manifest())
        self.assertEqual(res_nr["metrics"]["tool_correctness"]["score"], 0.5)

        # Negative 4: round 1 had no evidence -> must NOT waive
        rec_no_ev = copy.deepcopy(rec)
        rec_no_ev["round_traces"][0]["slots"][0]["evidenceIds"] = []
        rec_no_ev["round_traces"][0]["verifiedClaims"] = []
        res_nev = evaluate_record_calibrated(rec_no_ev, corpus_manifest=_sample_manifest())
        self.assertEqual(res_nev["metrics"]["tool_correctness"]["score"], 0.5)

        # Negative 5: empty / missing stage_call_diagnostics -> treated as unknown, must NOT waive
        for empty_diag in ([], None):
            rec_empty_diag = copy.deepcopy(rec)
            rec_empty_diag["stage_call_diagnostics"] = empty_diag
            res_ed = evaluate_record_calibrated(rec_empty_diag, corpus_manifest=_sample_manifest())
            self.assertEqual(res_ed["metrics"]["tool_correctness"]["score"], 0.5)
            self.assertFalse(res_ed["metrics"]["tool_correctness"]["passed"])
            self.assertEqual(
                res_ed["metrics"]["tool_correctness"]["details"].get("rewrite_diagnostics_status"),
                "unknown",
            )

        # Negative 6: multi-slot round 1 where only s1 has evidence and s2 lacks evidence -> must NOT waive (no `any` shortcut)
        rec_two_slots_partial_ev = copy.deepcopy(rec)
        rec_two_slots_partial_ev["agentic_summary"]["totalSlots"] = 2
        rec_two_slots_partial_ev["agentic_summary"]["coveredSlots"] = 2
        rec_two_slots_partial_ev["round_traces"][0]["slots"].append({
            "slotId": "s2",
            "factQuestion": "偏远地区退货运费上限是多少？",
            "status": "SUPPORTED",
            "evidenceIds": [],
        })
        res_pe = evaluate_record_calibrated(rec_two_slots_partial_ev, corpus_manifest=_sample_manifest())
        self.assertEqual(res_pe["metrics"]["tool_correctness"]["score"], 0.5)
        self.assertFalse(res_pe["metrics"]["tool_correctness"]["passed"])
        self.assertEqual(
            res_pe["metrics"]["tool_correctness"]["details"].get("missing_round1_slot_evidence"),
            ["s2"],
        )

        # Negative 7: s2 has raw slot evidenceIds but NO verified claim validEvidenceIds -> must NOT waive
        rec_two_slots_no_claim = copy.deepcopy(rec_two_slots_partial_ev)
        rec_two_slots_no_claim["round_traces"][0]["slots"][1]["evidenceIds"] = ["d1:v1:c1"]
        res_nc = evaluate_record_calibrated(rec_two_slots_no_claim, corpus_manifest=_sample_manifest())
        self.assertEqual(res_nc["metrics"]["tool_correctness"]["score"], 0.5)
        self.assertFalse(res_nc["metrics"]["tool_correctness"]["passed"])
        self.assertEqual(
            res_nc["metrics"]["tool_correctness"]["details"].get("missing_round1_slot_evidence"),
            ["s2"],
        )

        # Positive multi-slot: when EVERY required slot has both slot evidenceIds and verifiedClaims evidence -> waive
        rec_two_slots_ok = copy.deepcopy(rec_two_slots_no_claim)
        rec_two_slots_ok["round_traces"][0]["verifiedClaims"].append({
            "claimId": "c2",
            "slotId": "s2",
            "conclusion": "偏远地区最高报销 35 元。",
            "validEvidenceIds": ["d1:v1:c1"],
            "boundInAnswer": True,
        })
        res_ok2 = evaluate_record_calibrated(rec_two_slots_ok, corpus_manifest=_sample_manifest())
        self.assertEqual(res_ok2["metrics"]["tool_correctness"]["score"], 1.0)
        self.assertTrue(res_ok2["metrics"]["tool_correctness"]["passed"])
        self.assertTrue(res_ok2["metrics"]["tool_correctness"]["details"].get("conditional_rewrite_waived"))


class TestCalibration3CandidatesVsRequiredAndMultiSubject(unittest.TestCase):
    def test_unselected_verified_candidate_is_never_penalized(self) -> None:
        # Both boundInAnswer=False (new Java) and boundInAnswer=None (historical) extra candidate on covered slot
        for bound_flag in (False, None):
            rec = _base_record(
                answer="除定制商品外，生鲜食品和已拆封一次性个人护理用品不支持七天无理由退货[1]。",
                citations=[
                    {"index": 1, "docId": "d1", "chunkId": "c1", "snippet": "生鲜"},
                    {"index": 2, "docId": "d2", "chunkId": "c2", "snippet": "保温杯"},
                ],
                citations_count=2,
                generation_evidence_ids=["d1:v1:c1", "d2:v1:c2"],
                generation_sources=[{"docId": "d1", "chunkId": "c1"}, {"docId": "d2", "chunkId": "c2"}],
                round_traces=[
                    {
                        "round": 1,
                        "slots": [{"slotId": "s1", "factQuestion": "除定制商品外还有哪些不支持退货？", "status": "SUPPORTED", "evidenceIds": ["d1:v1:c1", "d2:v1:c2"]}],
                        "verifiedClaims": [
                            {
                                "claimId": "c1",
                                "slotId": "s1",
                                "conclusion": "除定制商品外，生鲜食品和已拆封一次性个人护理用品不支持七天无理由退货。",
                                "validEvidenceIds": ["d1:v1:c1"],
                                "boundInAnswer": True if bound_flag is False else None,
                            },
                            {
                                "claimId": "c2",
                                "slotId": "s1",
                                "conclusion": "定制刻字保温杯（SKU-CUP03）下单确认刻字后不支持七天无理由退货。",
                                "validEvidenceIds": ["d2:v1:c2", "d1:v1:c1"],
                                "boundInAnswer": bound_flag,
                            },
                        ],
                    }
                ],
            )
            audit = audit_claim_citations(rec)
            self.assertTrue(audit["auditable"])
            self.assertEqual(audit["verified_candidate_count"], 2)
            self.assertEqual(audit["required_assertion_count"], 1)
            self.assertEqual(audit["unselected_candidate_count"], 1)
            self.assertEqual(audit["uncited_required_assertion_count"], 0)
            self.assertEqual(audit["required_assertion_citation_coverage"], 1.0)
            self.assertFalse(audit["multi_subject_citation_omission"]["detected"])

    def test_multi_subject_citation_omission_is_listed_separately(self) -> None:
        rec = _base_record(
            case_id="syn-multi-subj",
            answer="产品甲价格为 199 元，保修 12 个月；产品乙价格为 399 元，保修 24 个月[3][4]。",
            citations=[
                {"index": 3, "docId": "d3", "chunkId": "c3", "snippet": "产品乙价格"},
                {"index": 4, "docId": "d4", "chunkId": "c4", "snippet": "产品乙保修"},
            ],
            citations_count=2,
            generation_evidence_ids=["d1:v1:c1", "d2:v1:c2", "d3:v1:c3", "d4:v1:c4"],
            generation_sources=[
                {"docId": "d1", "chunkId": "c1"},
                {"docId": "d2", "chunkId": "c2"},
                {"docId": "d3", "chunkId": "c3"},
                {"docId": "d4", "chunkId": "c4"},
            ],
            round_traces=[
                {
                    "round": 1,
                    "slots": [
                        {"slotId": "s1", "factQuestion": "产品甲的价格是多少？", "status": "SUPPORTED", "evidenceIds": ["d1:v1:c1"]},
                        {"slotId": "s2", "factQuestion": "产品甲的保修期是多久？", "status": "SUPPORTED", "evidenceIds": ["d2:v1:c2"]},
                        {"slotId": "s3", "factQuestion": "产品乙的价格是多少？", "status": "SUPPORTED", "evidenceIds": ["d3:v1:c3"]},
                        {"slotId": "s4", "factQuestion": "产品乙的保修期是多久？", "status": "SUPPORTED", "evidenceIds": ["d4:v1:c4"]},
                    ],
                    "verifiedClaims": [
                        {"claimId": "c1", "slotId": "s1", "conclusion": "产品甲价格为 199 元。", "validEvidenceIds": ["d1:v1:c1"]},
                        {"claimId": "c2", "slotId": "s2", "conclusion": "产品甲保修 12 个月。", "validEvidenceIds": ["d2:v1:c2"]},
                        {"claimId": "c3", "slotId": "s3", "conclusion": "产品乙价格为 399 元。", "validEvidenceIds": ["d3:v1:c3"]},
                        {"claimId": "c4", "slotId": "s4", "conclusion": "产品乙保修 24 个月。", "validEvidenceIds": ["d4:v1:c4"]},
                    ],
                }
            ],
        )
        audit = audit_claim_citations(rec)
        self.assertEqual(audit["required_assertion_count"], 4)
        self.assertEqual(audit["uncited_required_assertion_count"], 2)
        self.assertEqual(audit["required_assertion_citation_coverage"], 0.5)
        ms = audit["multi_subject_citation_omission"]
        self.assertTrue(ms["detected"])
        self.assertEqual(ms["cited_subjects"], ["产品乙"])
        self.assertEqual(ms["omitted_subjects"], ["产品甲"])
        self.assertEqual(ms["omitted_slots"], ["s1", "s2"])

    def test_required_assertion_requires_valid_markers_and_full_same_sentence_co_citation(self) -> None:
        base_multi = _base_record(
            answer="合并结论[1][2]。",
            citations=[
                {"index": 1, "docId": "d1", "chunkId": "c1", "snippet": "依据1"},
                {"index": 2, "docId": "d2", "chunkId": "c2", "snippet": "依据2"},
            ],
            citations_count=2,
            generation_evidence_ids=["d1:v1:c1", "d2:v1:c2"],
            generation_sources=[{"docId": "d1", "chunkId": "c1"}, {"docId": "d2", "chunkId": "c2"}],
            round_traces=[
                {
                    "round": 1,
                    "slots": [{"slotId": "s1", "factQuestion": "合并规则是什么？", "status": "SUPPORTED", "evidenceIds": ["d1:v1:c1", "d2:v1:c2"]}],
                    "verifiedClaims": [
                        {
                            "claimId": "c1",
                            "slotId": "s1",
                            "conclusion": "合并结论。",
                            "validEvidenceIds": ["d1:v1:c1", "d2:v1:c2"],
                            "boundInAnswer": True,
                        }
                    ],
                }
            ],
        )
        # Valid complete same-sentence co-citation -> 1.0
        ok = audit_claim_citations(base_multi)
        self.assertEqual(ok["required_assertion_citation_coverage"], 1.0)
        self.assertEqual(ok["partial_co_citation_count"], 0)
        self.assertEqual(ok["invalid_citations"], [])

        # Counterexample 1: boundInAnswer=True + only 1 of 2 citations -> partial missing, NOT 1.0
        partial = copy.deepcopy(base_multi)
        partial["answer"] = "合并结论[1]。"
        a_partial = audit_claim_citations(partial)
        self.assertEqual(a_partial["cited_required_assertion_count"], 0)
        self.assertEqual(a_partial["partial_co_citation_count"], 1)
        self.assertEqual(a_partial["required_assertion_citation_coverage"], 0.0)
        r_partial = evaluate_record_calibrated(partial, corpus_manifest=_sample_manifest())
        self.assertFalse(r_partial["metrics"]["required_assertion_citation_coverage"]["passed"])

        # Counterexample 2: boundInAnswer=True + split across two sentences ("甲[1]。乙[2]。") -> NOT same-sentence co-citation
        split_sent = copy.deepcopy(base_multi)
        split_sent["answer"] = "依据甲[1]。依据乙[2]。"
        a_split = audit_claim_citations(split_sent)
        self.assertEqual(a_split["cited_required_assertion_count"], 0)
        self.assertEqual(a_split["partial_co_citation_count"], 1)
        self.assertEqual(a_split["required_assertion_citation_coverage"], 0.0)

        # Counterexample 3: boundInAnswer=True + zero citations -> uncited, NOT exempted
        uncited = copy.deepcopy(base_multi)
        uncited["answer"] = "合并结论。"
        a_uncited = audit_claim_citations(uncited)
        self.assertEqual(a_uncited["cited_required_assertion_count"], 0)
        self.assertEqual(a_uncited["uncited_required_assertion_count"], 1)
        self.assertEqual(a_uncited["required_assertion_citation_coverage"], 0.0)

        # Counterexample 4: boundInAnswer=True + misplaced mid-sentence marker -> invalid & NOT exempted
        misplaced = copy.deepcopy(base_multi)
        misplaced["answer"] = "合并[1]结论[2]。"
        a_mis = audit_claim_citations(misplaced)
        self.assertIn("misplaced:1", a_mis["invalid_citations"])
        self.assertEqual(a_mis["cited_required_assertion_count"], 0)
        self.assertEqual(a_mis["required_assertion_citation_coverage"], 0.0)
        r_mis = evaluate_record_calibrated(misplaced, corpus_manifest=_sample_manifest())
        self.assertFalse(r_mis["metrics"]["required_assertion_citation_coverage"]["passed"])

        # Counterexample 5: boundInAnswer=True + citation mapping mismatch -> invalid & NOT exempted
        bad_map = copy.deepcopy(base_multi)
        bad_map["citations"][1]["docId"] = "wrong-doc"
        a_bm = audit_claim_citations(bad_map)
        self.assertIn("2", a_bm["invalid_citations"])
        self.assertEqual(a_bm["cited_required_assertion_count"], 0)
        self.assertEqual(a_bm["partial_co_citation_count"], 1)
        self.assertEqual(a_bm["required_assertion_citation_coverage"], 0.0)

    def test_explicit_bound_false_required_assertion_cannot_borrow_same_source_from_other_slot(self) -> None:
        rec = _base_record(
            answer="槽位一的结论[1][2]。",
            citations=[
                {"index": 1, "docId": "d1", "chunkId": "c1", "snippet": "共享证据1"},
                {"index": 2, "docId": "d2", "chunkId": "c2", "snippet": "证据2"},
            ],
            citations_count=2,
            generation_evidence_ids=["d1:v1:c1", "d2:v1:c2"],
            generation_sources=[{"docId": "d1", "chunkId": "c1"}, {"docId": "d2", "chunkId": "c2"}],
            round_traces=[
                {
                    "round": 1,
                    "slots": [
                        {"slotId": "s1", "factQuestion": "槽位一问题？", "status": "SUPPORTED", "evidenceIds": ["d1:v1:c1", "d2:v1:c2"]},
                        {"slotId": "s2", "factQuestion": "槽位二问题？", "status": "SUPPORTED", "evidenceIds": ["d1:v1:c1"]},
                    ],
                    "verifiedClaims": [
                        {
                            "claimId": "c1",
                            "slotId": "s1",
                            "conclusion": "槽位一的结论。",
                            "validEvidenceIds": ["d1:v1:c1", "d2:v1:c2"],
                            "boundInAnswer": True,
                        },
                        {
                            "claimId": "c2",
                            "slotId": "s2",
                            "conclusion": "槽位二的结论。",
                            "validEvidenceIds": ["d1:v1:c1"],
                            "boundInAnswer": False,
                        },
                    ],
                }
            ],
        )
        audit = audit_claim_citations(rec)
        self.assertEqual(audit["required_assertion_count"], 2)
        self.assertEqual(audit["cited_required_assertion_count"], 1)
        self.assertEqual(audit["uncited_required_assertion_count"], 1)
        self.assertEqual(audit["required_assertion_citation_coverage"], 0.5)
        self.assertEqual(audit["uncited_required_assertions"][0]["claim"], "c2")
        self.assertEqual(audit["uncited_required_assertions"][0]["citation_status"], "unbound_required_assertion")

        # Non-required unselected candidate with boundInAnswer=False on an ALREADY-covered non-conflict slot stays unpenalized
        rec_unselected = copy.deepcopy(rec)
        rec_unselected["round_traces"][0]["slots"] = [rec_unselected["round_traces"][0]["slots"][0]]
        rec_unselected["round_traces"][0]["verifiedClaims"][1]["slotId"] = "s1"
        audit_unsel = audit_claim_citations(rec_unselected)
        self.assertEqual(audit_unsel["required_assertion_count"], 1)
        self.assertEqual(audit_unsel["unselected_candidate_count"], 1)
        self.assertEqual(audit_unsel["required_assertion_citation_coverage"], 1.0)


class TestCalibration4GoldReachabilityAndReportPreservation(unittest.TestCase):
    def test_gold_reachability_archived_and_acl_preserve_raw_scores(self) -> None:
        manifest = _sample_manifest()
        r_ok = _base_record(case_id="syn-reach", reference_document_ids=["doc-active"], retrieval={"hybrid_rrf_rerank": {"mrr": 1.0, "recall@5": 1.0, "hit_rate@5": 1.0}})
        r_arch = _base_record(
            case_id="syn-arch",
            reference_document_ids=["doc-active", "doc-archived"],
            retrieval={"hybrid_rrf_rerank": {"mrr": 1.0, "recall@5": 0.5, "hit_rate@5": 1.0}},
            agentic_metrics=[
                {"name": "task_completion", "score": 0.5, "passed": False, "threshold": 1.0, "reason": "missing archived fact"},
                {"name": "tool_correctness", "score": 1.0, "passed": True, "threshold": 1.0, "reason": "ok"},
                {"name": "slot_coverage", "score": 0.5, "passed": False, "threshold": 0.8, "reason": "1/2"},
                {"name": "citation_validity", "score": 1.0, "passed": True, "threshold": 1.0, "reason": "ok"},
                {"name": "termination_reason", "score": 0.0, "passed": False, "threshold": 1.0, "reason": "max_rounds"},
                {"name": "conflict_and_clarification", "score": 1.0, "passed": True, "threshold": 1.0, "reason": "ok"},
            ],
        )
        r_acl_refuse = _base_record(
            case_id="syn-acl-ref",
            expected_behavior="refuse",
            expected_termination="no_new_evidence",
            actual_termination="max_rounds_reached",
            reference_document_ids=["doc-secret"],
            user_context={"access_role": "employee", "department": "general"},
            answer="知识库中未找到相关内容。",
            evidence_level="REFUSED",
            citations=[],
            citations_count=0,
            generation_contexts=[],
            generation_evidence_ids=[],
            generation_sources=[],
            generation_context_source="none_refused_or_clarified",
            round_traces=[{"round": 1, "slots": [{"slotId": "s1", "factQuestion": "口令？", "status": "MISSING"}], "verifiedClaims": []}],
            retrieval={"hybrid_rrf_rerank": {"mrr": 0.0, "recall@5": 0.0, "hit_rate@5": 0.0}},
        )

        self.assertEqual(check_gold_reachability(r_arch, manifest)["status"], "partially_unreachable")
        self.assertEqual(check_gold_reachability(r_acl_refuse, manifest)["status"], "expected_acl_refusal")

        # ACL-denied on answerable case must flag acl_denied_on_answerable (never expand permissions)
        r_acl_bad = _base_record(case_id="syn-acl-bad", expected_behavior="answer", reference_document_ids=["doc-secret"])
        reach_bad = check_gold_reachability(r_acl_bad, manifest)
        self.assertTrue(reach_bad["unexpected_unreachable"])
        self.assertEqual(reach_bad["unreachable_docs"][0]["reason"], "acl_denied_on_answerable")

        report = aggregate_report(
            run_id="demo-reach",
            metadata={"mode": "offline", "corpus_version": "v-test", "metric_version": "metrics-v1.5.0"},
            records=[r_ok, r_arch, r_acl_refuse],
            schemes=["hybrid_rrf_rerank"],
            ks=[5],
            badcases=[],
            budget_snapshot={},
            corpus_manifest=manifest,
        )
        # Raw retrieval scores strictly preserved: mean recall@5 over all 3 = (1.0 + 0.5 + 0.0) / 3 = 0.5
        self.assertAlmostEqual(report["retrieval_comparison"]["hybrid_rrf_rerank"]["recall@5"], 0.5, places=4)
        gr = report["calibrated_eval"]["gold_reachability"]
        self.assertTrue(gr["raw_scores_preserved"])
        self.assertEqual(gr["raw_retrieval_comparison"]["hybrid_rrf_rerank"]["recall@5"], 0.5)
        # Reachable-only retrieval subset includes only syn-reach -> recall@5 = 1.0
        self.assertEqual(gr["reachable_only_retrieval_comparison"]["hybrid_rrf_rerank"]["recall@5"], 1.0)
        # Raw task_completion on r_arch preserved as 0.5; reachable-only task_completion includes r_ok + r_acl_refuse -> 1.0
        self.assertAlmostEqual(report["calibrated_eval"]["metrics"]["task_completion"]["mean_score"], (1.0 + 0.5 + 1.0) / 3, places=4)
        self.assertEqual(gr["reachable_only_metrics"]["task_completion"]["mean_score"], 1.0)
        self.assertEqual(gr["reachable_only_metrics"]["task_completion"]["scored_count"], 2)

    def test_no_manifest_is_unknown_and_excluded_from_reachable_subsets_and_invalid_manifest_raises(self) -> None:
        rec = _base_record(case_id="syn-no-manifest", reference_document_ids=["doc-active"])
        reach = check_gold_reachability(rec, None)
        self.assertFalse(reach["manifest_checked"])
        self.assertEqual(reach["status"], "unknown")
        self.assertTrue(reach["reachability_unknown"])
        self.assertEqual(reach["reachable_doc_ids"], [])
        self.assertEqual(reach["unknown_doc_ids"], ["doc-active"])
        self.assertFalse(reach["retrieval_fully_reachable"])

        cal = evaluate_records_calibrated(
            [rec],
            schemes=["hybrid_rrf_rerank"],
            ks=[5],
            corpus_manifest=None,
        )
        gr = cal["gold_reachability"]
        self.assertFalse(gr["manifest_checked"])
        self.assertEqual(gr["unknown_reachability_count"], 1)
        self.assertEqual(gr["retrieval_fully_reachable_count"], 0)
        self.assertEqual(gr["reachable_only_retrieval_comparison"]["hybrid_rrf_rerank"], {})
        self.assertEqual(gr["reachable_only_metrics"]["task_completion"]["scored_count"], 0)
        self.assertIsNone(gr["reachable_only_metrics"]["task_completion"]["mean_score"])
        # Raw scores strictly preserved
        self.assertEqual(gr["raw_retrieval_comparison"]["hybrid_rrf_rerank"]["recall@5"], 1.0)

        # Explicitly passing invalid manifest structures must raise ValueError
        for bad_manifest in ({}, {"documents": "bad"}, {"documents": [{"filename": "x.md"}]}, "not-a-dict", []):
            with self.assertRaises(ValueError):
                check_gold_reachability(rec, bad_manifest)  # type: ignore[arg-type]
            with self.assertRaises(ValueError):
                replay_report({"run_id": "bad", "records": [rec]}, corpus_manifest=bad_manifest)  # type: ignore[arg-type]

        # Explicit CLI --corpus-manifest with nonexistent/corrupt/invalid/empty manifest must raise
        with tempfile.TemporaryDirectory() as td:
            rep_path = Path(td) / "report.json"
            rep_path.write_text(json.dumps({"run_id": "r1", "records": [rec]}), encoding="utf-8")
            bad_json = Path(td) / "bad.json"
            bad_json.write_text("{not valid json", encoding="utf-8")
            bad_schema = Path(td) / "bad_schema.json"
            bad_schema.write_text(json.dumps({"corpus_version": "v1"}), encoding="utf-8")

            with self.assertRaises(FileNotFoundError):
                load_corpus_manifest(Path(td), Path(td) / "missing.json", strict=True)
            with self.assertRaises(FileNotFoundError):
                cli_main(["--replay-report", str(rep_path), "--corpus-manifest", str(Path(td) / "missing.json")])
            with self.assertRaises(ValueError):
                cli_main(["--replay-report", str(rep_path), "--corpus-manifest", str(bad_json)])
            with self.assertRaises(ValueError):
                cli_main(["--replay-report", str(rep_path), "--corpus-manifest", str(bad_schema)])
            with self.assertRaises(ValueError):
                cli_main(["--replay-report", str(rep_path), "--corpus-manifest", ""])

    def test_access_policy_alignment_role_and_department_counterexamples(self) -> None:
        manifest = {
            "corpus_version": "v-acl",
            "documents": [
                {"doc_id": "doc-legal-all", "filename": "legal_all.md", "status": "INDEXED", "department": "legal", "access_roles": ["all"]},
                {"doc_id": "doc-general-all", "filename": "general_all.md", "status": "INDEXED", "department": "general", "access_roles": ["all"]},
                {"doc_id": "doc-default-null", "filename": "default_null.md", "status": "INDEXED", "department": None, "access_roles": None},
                {"doc_id": "doc-legal-lead", "filename": "legal_lead.md", "status": "INDEXED", "department": "legal", "access_roles": ["legal_lead"]},
                {"doc_id": "doc-legal-empty-roles", "filename": "legal_empty.md", "status": "INDEXED", "department": "legal", "access_roles": []},
            ],
        }

        # 1) `all` role CANNOT bypass department mismatch (employee/general -> legal/all MUST be denied)
        r_all_dept = _base_record(
            reference_document_ids=["doc-legal-all"],
            user_context={"access_role": "employee", "department": "general"},
        )
        res_all_dept = check_gold_reachability(r_all_dept, manifest)
        self.assertEqual(res_all_dept["status"], "fully_unreachable")
        self.assertEqual(res_all_dept["unreachable_docs"][0]["reason"], "acl_denied_on_answerable")

        # 2) `general` is NOT a wildcard (employee/legal -> general/all and null->general MUST be denied)
        r_gen = _base_record(
            reference_document_ids=["doc-general-all", "doc-default-null"],
            user_context={"access_role": "employee", "department": "legal"},
        )
        res_gen = check_gold_reachability(r_gen, manifest)
        self.assertEqual(res_gen["status"], "fully_unreachable")
        self.assertEqual(len(res_gen["unreachable_docs"]), 2)

        # 3) `admin` ONLY skips role, NOT department (admin/general -> legal/legal_lead MUST be denied)
        r_admin_wrong_dept = _base_record(
            reference_document_ids=["doc-legal-lead"],
            user_context={"access_role": "admin", "department": "general"},
        )
        res_awd = check_gold_reachability(r_admin_wrong_dept, manifest)
        self.assertEqual(res_awd["status"], "fully_unreachable")

        # 4) `admin` in matching department skips role (including non-admin role and empty access_roles=[])
        r_admin_same_dept = _base_record(
            reference_document_ids=["doc-legal-lead", "doc-legal-empty-roles"],
            user_context={"access_role": "admin", "department": "legal"},
        )
        res_asd = check_gold_reachability(r_admin_same_dept, manifest)
        self.assertEqual(res_asd["status"], "fully_reachable")

        # 5) department="all" or "" clears department filter (effectiveFilters), still enforces role
        r_dept_all_ok = _base_record(
            reference_document_ids=["doc-legal-all"],
            user_context={"access_role": "employee", "department": "all"},
        )
        self.assertEqual(check_gold_reachability(r_dept_all_ok, manifest)["status"], "fully_reachable")

        r_dept_all_denied_role = _base_record(
            reference_document_ids=["doc-legal-empty-roles"],
            user_context={"access_role": "employee", "department": ""},
        )
        self.assertEqual(check_gold_reachability(r_dept_all_denied_role, manifest)["status"], "fully_unreachable")

        # 6) Invalid role name raises ValueError (matching AccessPolicy.ROLE_NAME)
        r_bad_role = _base_record(
            reference_document_ids=["doc-general-all"],
            user_context={"access_role": "bad role!", "department": "general"},
        )
        with self.assertRaises(ValueError):
            check_gold_reachability(r_bad_role, manifest)

    def test_partial_gold_unreachability_does_not_exonerate_all_missing_slots_and_lists_uncertain_separately(self) -> None:
        manifest = _sample_manifest()
        # Question has 1 reachable doc (doc-active) + 1 archived doc (doc-archived), 2 missing slots, legacy tc=1.0
        rec_partial = _base_record(
            case_id="syn-partial-unreach-missing",
            reference_document_ids=["doc-active", "doc-archived"],
            expected_termination="all_slots_supported",
            actual_termination="max_rounds_reached",
            style_tags=["sufficient_context"],
            agentic_summary={"terminationReason": "max_rounds_reached", "totalSlots": 2, "coveredSlots": 1},
            round_traces=[
                {
                    "round": 1,
                    "slots": [
                        {"slotId": "s1", "factQuestion": "现行政策条款是什么？", "status": "SUPPORTED", "evidenceIds": ["d1:v1:c1"]},
                        {"slotId": "s2", "factQuestion": "另一项政策条款是什么？", "status": "MISSING", "evidenceIds": []},
                    ],
                    "verifiedClaims": [
                        {"claimId": "c1", "slotId": "s1", "conclusion": "普通商品签收后支持 7 天无理由退货。", "validEvidenceIds": ["d1:v1:c1"], "boundInAnswer": True}
                    ],
                }
            ],
        )
        res = evaluate_record_calibrated(rec_partial, corpus_manifest=manifest)
        sh_det = res["metrics"]["subquestion_handling_rate"]["details"]
        # Must NOT assert s2 is definitively gold_unreachable_missing when doc-active was still reachable
        self.assertEqual(sh_det["gold_unreachable_missing_slots"], [])
        self.assertEqual(sh_det["uncertain_missing_slots"], ["s2"])
        # Legacy tc=1.0 must NOT silently pass with unattributed missing slot
        self.assertEqual(res["metrics"]["task_completion"]["score"], 0.5)
        self.assertFalse(res["metrics"]["task_completion"]["passed"])
        self.assertIn("uncertain_gold_unreachable_missing", res["v2_badcase_labels"])

        cal = evaluate_records_calibrated([rec_partial], corpus_manifest=manifest)
        self.assertEqual(len(cal["summary"]["uncertain_missing_cases"]), 1)
        self.assertEqual(cal["summary"]["uncertain_missing_cases"][0]["uncertain_missing_slots"], ["s2"])
        self.assertEqual(len(cal["summary"]["gold_unreachable_missing_cases"]), 0)

        # Contrast: when ALL gold docs are archived (fully_unreachable), missing slot IS attributed to gold_unreachable
        rec_full_unreach = copy.deepcopy(rec_partial)
        rec_full_unreach["case_id"] = "syn-full-unreach-missing"
        rec_full_unreach["reference_document_ids"] = ["doc-archived"]
        res_full = evaluate_record_calibrated(rec_full_unreach, corpus_manifest=manifest)
        sh_full = res_full["metrics"]["subquestion_handling_rate"]["details"]
        self.assertEqual(sh_full["gold_unreachable_missing_slots"], ["s2"])
        self.assertEqual(sh_full["uncertain_missing_slots"], [])

    def test_write_reports_and_cli_replay_keep_original_untouched_and_emit_separate_v2_files(self) -> None:
        manifest = _sample_manifest()
        rec = _base_record()
        before = copy.deepcopy(rec)
        report = aggregate_report(
            run_id="demo-write",
            metadata={"mode": "offline", "corpus_version": "v-test", "metric_version": "metrics-v1.5.0"},
            records=[rec],
            schemes=["hybrid_rrf_rerank"],
            ks=[5],
            badcases=[],
            budget_snapshot={},
            corpus_manifest=manifest,
        )
        self.assertEqual(report["records"], [before])
        with tempfile.TemporaryDirectory() as td:
            out_dir = Path(td) / "run1"
            paths = write_reports(out_dir, report, ks=[5])
            self.assertIn("calibrated_json", paths)
            self.assertIn("calibrated_markdown", paths)
            self.assertTrue(Path(paths["calibrated_json"]).is_file())
            self.assertTrue(Path(paths["calibrated_markdown"]).is_file())
            v2_json = json.loads(Path(paths["calibrated_json"]).read_text(encoding="utf-8"))
            self.assertEqual(v2_json["version"], CALIBRATED_EVAL_VERSION)
            self.assertIn("legacy_preserved", v2_json)
            self.assertIn("新版校正评测", Path(paths["markdown"]).read_text(encoding="utf-8"))
            self.assertIn("新版校正评测报告", Path(paths["calibrated_markdown"]).read_text(encoding="utf-8"))

            # CLI --replay-report must NOT mutate original report.json and must write separate v2 files
            orig_bytes = Path(paths["json"]).read_bytes()
            manifest_path = Path(td) / "manifest.json"
            manifest_path.write_text(json.dumps(manifest), encoding="utf-8")
            replay_dir = Path(td) / "replay_out"
            rc = cli_main([
                "--replay-report", str(paths["json"]),
                "--corpus-manifest", str(manifest_path),
                "--replay-out", str(replay_dir),
            ])
            self.assertEqual(rc, 0)
            self.assertEqual(Path(paths["json"]).read_bytes(), orig_bytes)
            self.assertTrue((replay_dir / "report_v2.json").is_file())
            self.assertTrue((replay_dir / "report_v2.md").is_file())


class TestHistoricalReportReplay(unittest.TestCase):
    """Read-only replay of the two authorized historical reports without modifying originals."""

    def test_replay_dev6_strict_v2_and_bailian20_val_v3_readonly(self) -> None:
        dev6_path = REPO_ROOT / "evaluation" / "runs" / "dev6-strict-v2" / "report.json"
        val20_path = REPO_ROOT / "evaluation" / "runs" / "bailian20-val-v3" / "report.json"
        self.assertTrue(dev6_path.is_file())
        self.assertTrue(val20_path.is_file())

        dev6_raw = json.loads(dev6_path.read_text(encoding="utf-8"))
        dev6_snapshot = copy.deepcopy(dev6_raw)
        dev6_replayed = replay_report(dev6_raw, repo_root=REPO_ROOT)
        self.assertEqual(dev6_raw, dev6_snapshot)  # Never mutates input report

        dev6_cal = dev6_replayed["calibrated_eval"]
        self.assertEqual(dev6_replayed["legacy_preserved"]["python_rule_metrics"]["tool_correctness"]["mean_score"], 0.8333)
        self.assertEqual(dev6_cal["metrics"]["tool_correctness"]["mean_score"], 1.0)
        self.assertEqual(dev6_cal["summary"]["conditional_rewrite_waived_count"], 2)
        self.assertEqual(dev6_cal["metrics"]["evidence_coverage"]["mean_score"], 0.9)
        self.assertEqual(dev6_cal["metrics"]["subquestion_handling_rate"]["mean_score"], 1.0)
        self.assertEqual(dev6_cal["citation_diagnostics"]["multi_subject_citation_omission_count"], 1)
        self.assertEqual(dev6_cal["gold_reachability"]["unexpected_unreachable_count"], 0)

        val20_raw = json.loads(val20_path.read_text(encoding="utf-8"))
        val20_snapshot = copy.deepcopy(val20_raw)
        val20_replayed = replay_report(val20_raw, repo_root=REPO_ROOT)
        self.assertEqual(val20_raw, val20_snapshot)

        val20_cal = val20_replayed["calibrated_eval"]
        # Legacy scores preserved verbatim
        self.assertEqual(val20_replayed["legacy_preserved"]["python_rule_metrics"]["task_completion"]["mean_score"], 0.95)
        self.assertEqual(val20_cal["gold_reachability"]["raw_retrieval_comparison"]["hybrid_rrf_rerank"]["recall@5"], 0.8676)
        # Calibrated v2 catches pure clarification + unjustified missing-evidence claim
        self.assertEqual(val20_cal["summary"]["pure_clarification_on_answerable_count"], 1)
        self.assertEqual(len(val20_cal["summary"]["unjustified_missing_cases"]), 1)
        self.assertEqual(val20_cal["metrics"]["task_completion"]["mean_score"], 0.875)
        self.assertEqual(val20_cal["metrics"]["task_completion"]["pass_rate"], 0.8)
        # Unselected verified candidate is NOT penalized; historical ec-085 c4 (only 1 of 2 sources cited) must reflect partial missing
        self.assertGreaterEqual(val20_cal["citation_diagnostics"]["total_unselected_candidates_not_penalized"], 1)
        self.assertGreaterEqual(val20_cal["citation_diagnostics"]["total_partial_co_citations"], 1)
        ec085 = next(c for c in val20_cal["cases"] if c["case_id"] == "ec-085")
        self.assertEqual(ec085["citation_audit"]["partial_co_citation_count"], 1)
        self.assertEqual(ec085["citation_audit"]["partial_co_citation_assertions"][0]["claim"], "c4")
        self.assertEqual(ec085["citation_audit"]["cited_required_assertion_count"], 4)
        self.assertEqual(ec085["citation_audit"]["required_assertion_count"], 5)
        self.assertEqual(ec085["citation_audit"]["required_assertion_citation_coverage"], 0.8)
        self.assertFalse(ec085["metrics"]["required_assertion_citation_coverage"]["passed"])
        self.assertLess(val20_cal["metrics"]["required_assertion_citation_coverage"]["mean_score"], 1.0)
        self.assertEqual(val20_cal["metrics"]["required_assertion_citation_coverage"]["mean_score"], 0.9846)
        # ec-088 has partially unreachable gold docs (doc-as-v2 reachable, doc-as-v1 archived): missing slot s2 must be listed as uncertain, not confirmed gold_unreachable
        ec088 = next(c for c in val20_cal["cases"] if c["case_id"] == "ec-088")
        self.assertEqual(ec088["metrics"]["subquestion_handling_rate"]["details"]["gold_unreachable_missing_slots"], [])
        self.assertEqual(ec088["metrics"]["subquestion_handling_rate"]["details"]["uncertain_missing_slots"], ["s2"])
        self.assertEqual(len(val20_cal["summary"]["uncertain_missing_cases"]), 1)
        # Corpus manifest gold reachability catches archived docs + expected ACL refusal while preserving raw scores
        self.assertEqual(val20_cal["gold_reachability"]["unexpected_unreachable_count"], 2)
        self.assertEqual(val20_cal["gold_reachability"]["expected_acl_refusal_with_gold_count"], 1)
        self.assertGreater(
            val20_cal["gold_reachability"]["reachable_only_retrieval_comparison"]["hybrid_rrf_rerank"]["recall@5"],
            val20_cal["gold_reachability"]["raw_retrieval_comparison"]["hybrid_rrf_rerank"]["recall@5"],
        )
        # Markdown renders cleanly
        md = render_calibrated_markdown(val20_cal, run_id="bailian20-val-v3", standalone=True)
        self.assertIn("多主体引用遗漏（单列）", md)
        self.assertIn("保留原始成绩", md)


if __name__ == "__main__":
    unittest.main(verbosity=2)
