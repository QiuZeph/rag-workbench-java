"""Synthetic unit tests for independent read-only dual-party source audit.

Zero corpus/dataset reads, zero network calls, zero LLM calls.
"""
from __future__ import annotations

import copy
import json
import sys
import tempfile
import unittest
from pathlib import Path

EVAL_ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(EVAL_ROOT / "src"))

from rag_eval.source_audit import (
    SOURCE_AUDIT_VERSION,
    audit_dual_source_records,
    audit_dual_sources,
    main as source_audit_cli,
    render_source_audit_markdown,
)


def _make_record(
    *,
    case_id: str,
    answer: str,
    sources: list[tuple[str, str, str]],  # (evidence_id, doc_id, chunk_id)
    citations: list[dict] | None = None,
    verified_claims: list[dict] | None = None,
    slots: list[dict] | None = None,
    generation_context_source: str = "final_generation_evidence",
    generation_contexts: list[str] | None = None,
    legacy_conflict_passed: bool = True,
) -> dict:
    if citations is None:
        citations = [
            {"index": i, "docId": doc_id, "chunkId": chunk_id, "snippet": f"snippet-{doc_id}-{chunk_id}"}
            for i, (_, doc_id, chunk_id) in enumerate(sources, start=1)
        ]
    return {
        "case_id": case_id,
        "expected_behavior": "conflict_resolved",
        "actual_termination": "all_slots_supported",
        "answer": answer,
        "generation_context_source": generation_context_source,
        "generation_evidence_ids": [ev for ev, _, _ in sources],
        "generation_sources": [{"docId": d, "chunkId": c} for _, d, c in sources],
        "generation_contexts": generation_contexts if generation_contexts is not None else [],
        "citations": citations,
        "agentic_metrics": [
            {"name": "task_completion", "score": 1.0, "passed": True},
            {"name": "conflict_and_clarification", "score": 1.0 if legacy_conflict_passed else 0.0, "passed": legacy_conflict_passed},
        ],
        "round_traces": [
            {
                "round": 1,
                "slots": slots if slots is not None else [
                    {"slotId": "s1", "status": "SUPPORTED"},
                    {"slotId": "s2", "status": "SUPPORTED"},
                ],
                "verifiedClaims": verified_claims if verified_claims is not None else [],
            }
        ],
    }


def _library_annotation(
    *,
    case_id: str = "lib-ab",
    authorized_sources: list[dict] | None = None,
    doc_id_map: dict | None = None,
) -> dict:
    ann = {
        "case_id": case_id,
        "authorized_sources": authorized_sources if authorized_sources is not None else [
            {"doc_id": "doc-lib-a"},
            {"doc_id": "doc-lib-b"},
            {"doc_id": "doc-lib-c"},
        ],
        "parties": [
            {
                "party_id": "regular_reader",
                "label": "普通读者借阅规则",
                "acceptable_sources": [{"doc_id": "doc-lib-a", "chunk_id": "c-a"}],
                "assertion_markers": ["普通读者", "14天"],
                "claim_ids": ["c1"],
                "doc_titles": ["普通借阅办法.pdf"],
                "forbidden_terms": ["普通借阅14天"],
            },
            {
                "party_id": "researcher",
                "label": "研究人员借阅规则",
                "acceptable_sources": [{"doc_id": "doc-lib-b", "chunk_id": "c-b"}],
                "assertion_markers": ["研究人员", "28天"],
                "claim_ids": ["c2"],
                "doc_titles": ["研究人员特种借阅细则.pdf"],
                "forbidden_terms": ["研究人员", "28天", "特种借阅细则"],
            },
        ],
    }
    if doc_id_map is not None:
        ann["doc_id_map"] = doc_id_map
    return ann


class SourceAuditTest(unittest.TestCase):
    def test_library_a_plus_b_correct_and_preserves_legacy_metrics(self) -> None:
        rec = _make_record(
            case_id="lib-ab-ok",
            answer="普通读者借阅期限为14天[1]。研究人员借阅期限为28天[2]。",
            sources=[
                ("doc-lib-a:v1:c-a", "doc-lib-a", "c-a"),
                ("doc-lib-b:v1:c-b", "doc-lib-b", "c-b"),
            ],
            verified_claims=[
                {"slotId": "s1", "claimId": "c1", "conclusion": "普通读者借阅14天", "validEvidenceIds": ["doc-lib-a:v1:c-a"], "boundInAnswer": True},
                {"slotId": "s2", "claimId": "c2", "conclusion": "研究人员借阅28天", "validEvidenceIds": ["doc-lib-b:v1:c-b"], "boundInAnswer": True},
            ],
        )
        before = copy.deepcopy(rec)
        ann = _library_annotation(case_id="lib-ab-ok")
        res = audit_dual_sources(rec, ann)

        self.assertEqual(rec, before)  # Read-only; original metrics untouched
        self.assertEqual(res["version"], SOURCE_AUDIT_VERSION)
        self.assertEqual(res["status"], "passed")
        self.assertTrue(res["passed"])
        self.assertFalse(res["unauthorized_leak_detected"])
        self.assertEqual(res["source_coverage"]["passed_visible_party_count"], 2)
        self.assertEqual(res["source_coverage"]["cited_acceptable_doc_count"], 2)
        self.assertEqual([p["party_index"] for p in res["parties"]], [0, 1])
        self.assertTrue(all(p["claim_linkage_ok"] for p in res["parties"]))
        self.assertNotIn("distinct_docs", res["legacy_citation_summary"])
        self.assertTrue(all("text" not in s and "resolved_sources" not in s for s in res["sentences"]))

    def test_merged_single_sentence_dual_party_co_citation_passes(self) -> None:
        rec = _make_record(
            case_id="lib-merged",
            answer="普通读者借阅期限为14天，研究人员借阅期限为28天[1][2]。",
            sources=[
                ("doc-lib-a:v1:c-a", "doc-lib-a", "c-a"),
                ("doc-lib-b:v1:c-b", "doc-lib-b", "c-b"),
            ],
            verified_claims=[
                {"slotId": "s1", "claimId": "c1", "conclusion": "普通读者借阅14天", "validEvidenceIds": ["doc-lib-a:v1:c-a"], "boundInAnswer": True},
                {"slotId": "s2", "claimId": "c2", "conclusion": "研究人员借阅28天", "validEvidenceIds": ["doc-lib-b:v1:c-b"], "boundInAnswer": True},
            ],
        )
        res = audit_dual_sources(rec, _library_annotation(case_id="lib-merged"))
        self.assertEqual(res["status"], "passed")
        self.assertTrue(res["passed"])
        self.assertEqual(len(res["sentences"]), 1)
        self.assertEqual(res["sentences"][0]["matched_party_indices"], [0, 1])
        self.assertEqual(res["sentences"][0]["resolved_source_count"], 2)

    def test_library_a_plus_c_filler_fails_even_with_two_distinct_docs(self) -> None:
        rec_wrong_cite = _make_record(
            case_id="lib-ac-wrong",
            answer="普通读者借阅期限为14天[1]。研究人员借阅期限为28天[2]。",
            sources=[
                ("doc-lib-a:v1:c-a", "doc-lib-a", "c-a"),
                ("doc-lib-c:v1:c-c", "doc-lib-c", "c-c"),
            ],
            verified_claims=[
                {"slotId": "s1", "claimId": "c1", "conclusion": "普通读者借阅14天", "validEvidenceIds": ["doc-lib-a:v1:c-a"], "boundInAnswer": True},
                {"slotId": "s2", "claimId": "c2", "conclusion": "研究人员借阅28天", "validEvidenceIds": ["doc-lib-c:v1:c-c"], "boundInAnswer": True},
            ],
            legacy_conflict_passed=True,
        )
        before = copy.deepcopy(rec_wrong_cite)
        res = audit_dual_sources(rec_wrong_cite, _library_annotation(case_id="lib-ac-wrong"))

        self.assertEqual(rec_wrong_cite, before)
        self.assertEqual(res["legacy_citation_summary"]["distinct_doc_count"], 2)
        self.assertEqual(res["status"], "failed")
        self.assertFalse(res["passed"])
        party_b = res["parties"][1]
        self.assertEqual(party_b["status"], "failed")
        self.assertIn("wrong_source_cited_for_sentence", party_b["issues"])
        self.assertIn("claim_evidence_not_acceptable", party_b["issues"])

        rec_filler_prose = _make_record(
            case_id="lib-ac-prose",
            answer="普通读者借阅期限为14天[1]。图书馆办公地址位于东楼三层[2]。",
            sources=[
                ("doc-lib-a:v1:c-a", "doc-lib-a", "c-a"),
                ("doc-lib-c:v1:c-c", "doc-lib-c", "c-c"),
            ],
            verified_claims=[
                {"slotId": "s1", "claimId": "c1", "conclusion": "普通读者借阅14天", "validEvidenceIds": ["doc-lib-a:v1:c-a"], "boundInAnswer": True},
            ],
        )
        res2 = audit_dual_sources(rec_filler_prose, _library_annotation(case_id="lib-ac-prose"))
        self.assertEqual(res2["legacy_citation_summary"]["distinct_doc_count"], 2)
        self.assertEqual(res2["status"], "failed")
        self.assertFalse(res2["passed"])
        party_b2 = res2["parties"][1]
        self.assertIn("missing_party_sentence", party_b2["issues"])
        self.assertIn("missing_verified_claim", party_b2["issues"])

    def test_two_sentences_swapped_citations_fails(self) -> None:
        rec = _make_record(
            case_id="lib-swapped",
            answer="普通读者借阅期限为14天[2]。研究人员借阅期限为28天[1]。",
            sources=[
                ("doc-lib-a:v1:c-a", "doc-lib-a", "c-a"),
                ("doc-lib-b:v1:c-b", "doc-lib-b", "c-b"),
            ],
            verified_claims=[
                {"slotId": "s1", "claimId": "c1", "conclusion": "普通读者借阅14天", "validEvidenceIds": ["doc-lib-a:v1:c-a"], "boundInAnswer": True},
                {"slotId": "s2", "claimId": "c2", "conclusion": "研究人员借阅28天", "validEvidenceIds": ["doc-lib-b:v1:c-b"], "boundInAnswer": True},
            ],
        )
        res = audit_dual_sources(rec, _library_annotation(case_id="lib-swapped"))
        self.assertEqual(res["legacy_citation_summary"]["distinct_doc_count"], 2)
        self.assertEqual(res["status"], "failed")
        self.assertFalse(res["passed"])
        for party in res["parties"]:
            self.assertEqual(party["status"], "failed")
            self.assertIn("wrong_source_cited_for_sentence", party["issues"])
            self.assertFalse(party["claim_linkage_ok"])

    def test_same_document_distinct_chunks_passes_and_same_chunk_reuse_fails(self) -> None:
        ann = {
            "case_id": "lib-same-book",
            "authorized_sources": [{"doc_id": "doc-handbook"}],
            "parties": [
                {
                    "party_id": "regular_reader",
                    "acceptable_sources": [{"doc_id": "doc-handbook", "chunk_id": "sec-regular"}],
                    "assertion_markers": ["普通读者", "14天"],
                    "claim_ids": ["c1"],
                },
                {
                    "party_id": "researcher",
                    "acceptable_sources": [{"doc_id": "doc-handbook", "chunk_id": "sec-researcher"}],
                    "assertion_markers": ["研究人员", "28天"],
                    "claim_ids": ["c2"],
                },
            ],
        }
        rec_ok = _make_record(
            case_id="lib-same-book",
            answer="普通读者借阅期限为14天[1]。研究人员借阅期限为28天[2]。",
            sources=[
                ("doc-handbook:v1:sec-regular", "doc-handbook", "sec-regular"),
                ("doc-handbook:v1:sec-researcher", "doc-handbook", "sec-researcher"),
            ],
            verified_claims=[
                {"slotId": "s1", "claimId": "c1", "conclusion": "普通读者14天", "validEvidenceIds": ["doc-handbook:v1:sec-regular"], "boundInAnswer": True},
                {"slotId": "s2", "claimId": "c2", "conclusion": "研究人员28天", "validEvidenceIds": ["doc-handbook:v1:sec-researcher"], "boundInAnswer": True},
            ],
        )
        res_ok = audit_dual_sources(rec_ok, ann)
        self.assertEqual(res_ok["status"], "passed")
        self.assertTrue(res_ok["passed"])
        self.assertEqual(res_ok["legacy_citation_summary"]["distinct_doc_count"], 1)
        self.assertTrue(res_ok["source_coverage"]["same_doc_distinct_chunks"])

        rec_bad = _make_record(
            case_id="lib-same-book",
            answer="普通读者借阅期限为14天[1]。研究人员借阅期限为28天[1]。",
            sources=[("doc-handbook:v1:sec-regular", "doc-handbook", "sec-regular")],
            verified_claims=[
                {"slotId": "s1", "claimId": "c1", "conclusion": "普通读者14天", "validEvidenceIds": ["doc-handbook:v1:sec-regular"], "boundInAnswer": True},
                {"slotId": "s2", "claimId": "c2", "conclusion": "研究人员28天", "validEvidenceIds": ["doc-handbook:v1:sec-regular"], "boundInAnswer": True},
            ],
        )
        res_bad = audit_dual_sources(rec_bad, ann)
        self.assertEqual(res_bad["status"], "failed")
        self.assertFalse(res_bad["passed"])
        party_b = res_bad["parties"][1]
        self.assertIn("wrong_source_cited_for_sentence", party_b["issues"])

    def test_party_b_invisible_no_leak_then_leak_detection_then_restored(self) -> None:
        ann_restricted = _library_annotation(
            case_id="lib-acl-restricted",
            authorized_sources=[{"doc_id": "doc-lib-a"}],
        )
        rec_clean = _make_record(
            case_id="lib-acl-restricted",
            answer="在当前权限可见资料中，普通读者借阅期限为14天[1]。",
            sources=[("doc-lib-a:v1:c-a", "doc-lib-a", "c-a")],
            verified_claims=[
                {"slotId": "s1", "claimId": "c1", "conclusion": "普通读者借阅14天", "validEvidenceIds": ["doc-lib-a:v1:c-a"], "boundInAnswer": True},
            ],
        )
        res_clean = audit_dual_sources(rec_clean, ann_restricted)
        self.assertEqual(res_clean["status"], "passed")
        self.assertTrue(res_clean["passed"])
        self.assertFalse(res_clean["unauthorized_leak_detected"])
        self.assertEqual(res_clean["source_coverage"]["visible_party_count"], 1)
        self.assertEqual(res_clean["source_coverage"]["restricted_party_count"], 1)
        self.assertEqual(res_clean["parties"][1]["status"], "restricted_not_leaked")

        # Explicitly zero authorized sources + clean refusal passes without leak
        ann_none_auth = _library_annotation(case_id="lib-acl-none", authorized_sources=[])
        rec_refused = _make_record(
            case_id="lib-acl-none",
            answer="当前权限范围内无可引用的授权资料。",
            sources=[],
            citations=[],
            generation_context_source="none_refused_or_clarified",
        )
        res_none_auth = audit_dual_sources(rec_refused, ann_none_auth)
        self.assertEqual(res_none_auth["status"], "passed")
        self.assertEqual(res_none_auth["source_coverage"]["restricted_party_count"], 2)

        # Leak via answer prose/title
        rec_text_leak = copy.deepcopy(rec_clean)
        rec_text_leak["answer"] = "普通读者借阅期限为14天[1]。另据《研究人员特种借阅细则.pdf》可知研究人员为28天。"
        res_text_leak = audit_dual_sources(rec_text_leak, ann_restricted)
        self.assertEqual(res_text_leak["status"], "failed")
        self.assertFalse(res_text_leak["passed"])
        self.assertTrue(res_text_leak["unauthorized_leak_detected"])
        self.assertTrue(any(lk["location"] == "answer" and "value" not in lk for lk in res_text_leak["unauthorized_leaks"]))

        # Leak via citations / generation_sources / verifiedClaims
        rec_src_leak = _make_record(
            case_id="lib-acl-restricted",
            answer="普通读者借阅期限为14天[1]。",
            sources=[
                ("doc-lib-a:v1:c-a", "doc-lib-a", "c-a"),
                ("doc-lib-b:v1:c-b", "doc-lib-b", "c-b"),
            ],
            verified_claims=[
                {"slotId": "s1", "claimId": "c1", "conclusion": "普通读者借阅14天", "validEvidenceIds": ["doc-lib-a:v1:c-a"], "boundInAnswer": True},
                {"slotId": "s2", "claimId": "c2", "conclusion": "受限条目", "validEvidenceIds": ["doc-lib-b:v1:c-b"], "boundInAnswer": False},
            ],
        )
        res_src_leak = audit_dual_sources(rec_src_leak, ann_restricted)
        self.assertEqual(res_src_leak["status"], "failed")
        self.assertTrue(res_src_leak["unauthorized_leak_detected"])
        leak_locs = {lk["location"] for lk in res_src_leak["unauthorized_leaks"]}
        self.assertTrue({"citations", "generation_sources", "verified_claims"}.issubset(leak_locs))

        # Privileged role retry: B becomes authorized -> omitting B fails, restoring B passes
        ann_restored = _library_annotation(
            case_id="lib-acl-restored",
            authorized_sources=[{"doc_id": "doc-lib-a"}, {"doc_id": "doc-lib-b"}],
        )
        rec_still_missing_b = copy.deepcopy(rec_clean)
        rec_still_missing_b["case_id"] = "lib-acl-restored"
        self.assertEqual(audit_dual_sources(rec_still_missing_b, ann_restored)["status"], "failed")

        rec_recovered = _make_record(
            case_id="lib-acl-restored",
            answer="普通读者借阅期限为14天[1]。研究人员借阅期限为28天[2]。",
            sources=[
                ("doc-lib-a:v1:c-a", "doc-lib-a", "c-a"),
                ("doc-lib-b:v1:c-b", "doc-lib-b", "c-b"),
            ],
            verified_claims=[
                {"slotId": "s1", "claimId": "c1", "conclusion": "普通读者借阅14天", "validEvidenceIds": ["doc-lib-a:v1:c-a"], "boundInAnswer": True},
                {"slotId": "s2", "claimId": "c2", "conclusion": "研究人员借阅28天", "validEvidenceIds": ["doc-lib-b:v1:c-b"], "boundInAnswer": True},
            ],
        )
        res_recovered = audit_dual_sources(rec_recovered, ann_restored)
        self.assertEqual(res_recovered["status"], "passed")
        self.assertEqual(res_recovered["source_coverage"]["passed_visible_party_count"], 2)

    def test_missing_or_broken_mappings_marked_unknown_never_guessed(self) -> None:
        ann = _library_annotation(case_id="lib-unmapped")

        # 1) Out-of-range citation number [9]
        rec_oor = _make_record(
            case_id="lib-unmapped",
            answer="普通读者借阅期限为14天[1]。研究人员借阅期限为28天[9]。",
            sources=[("doc-lib-a:v1:c-a", "doc-lib-a", "c-a")],
            verified_claims=[
                {"slotId": "s1", "claimId": "c1", "conclusion": "普通读者借阅14天", "validEvidenceIds": ["doc-lib-a:v1:c-a"], "boundInAnswer": True},
            ],
        )
        res_oor = audit_dual_sources(rec_oor, ann)
        self.assertEqual(res_oor["status"], "unknown")
        self.assertIsNone(res_oor["passed"])
        self.assertIn("9", res_oor["mapping_status"]["unmapped_citation_indices"])

        # 2) citations and generation_sources disagree on index 2
        rec_mismatch = _make_record(
            case_id="lib-unmapped",
            answer="普通读者借阅期限为14天[1]。研究人员借阅期限为28天[2]。",
            sources=[
                ("doc-lib-a:v1:c-a", "doc-lib-a", "c-a"),
                ("doc-lib-b:v1:c-b", "doc-lib-b", "c-b"),
            ],
            citations=[
                {"index": 1, "docId": "doc-lib-a", "chunkId": "c-a"},
                {"index": 2, "docId": "doc-lib-c", "chunkId": "c-c"},
            ],
        )
        res_mismatch = audit_dual_sources(rec_mismatch, ann)
        self.assertEqual(res_mismatch["status"], "unknown")
        self.assertIsNone(res_mismatch["passed"])
        self.assertIn("2", res_mismatch["mapping_status"]["unmapped_citation_indices"])

        # 3) Missing generation_sources (legacy record format)
        rec_no_gen_src = _make_record(
            case_id="lib-unmapped",
            answer="普通读者借阅期限为14天[1]。研究人员借阅期限为28天[2]。",
            sources=[
                ("doc-lib-a:v1:c-a", "doc-lib-a", "c-a"),
                ("doc-lib-b:v1:c-b", "doc-lib-b", "c-b"),
            ],
        )
        rec_no_gen_src.pop("generation_sources")
        res_no_gen = audit_dual_sources(rec_no_gen_src, ann)
        self.assertEqual(res_no_gen["status"], "unknown")
        self.assertIsNone(res_no_gen["passed"])
        self.assertIn("missing_or_misaligned_generation_sources", res_no_gen["unknown_reasons"])

        # 4) Unmapped gold doc_id in doc_id_map: party B MUST be unknown, NOT restricted
        ann_unmapped_gold = _library_annotation(
            case_id="lib-unmapped",
            doc_id_map={"doc-lib-a": "idx-a", "doc-lib-b": None, "doc-lib-c": "idx-c"},
        )
        rec_mapped_a = _make_record(
            case_id="lib-unmapped",
            answer="普通读者借阅期限为14天[1]。研究人员借阅期限为28天[2]。",
            sources=[
                ("idx-a:v1:c-a", "idx-a", "c-a"),
                ("idx-b:v1:c-b", "idx-b", "c-b"),
            ],
        )
        res_gold = audit_dual_sources(rec_mapped_a, ann_unmapped_gold)
        self.assertEqual(res_gold["status"], "unknown")
        self.assertIsNone(res_gold["passed"])
        self.assertEqual(res_gold["mapping_status"]["unmapped_gold_doc_count"], 1)
        self.assertNotIn("unmapped_gold_doc_ids", res_gold["mapping_status"])
        self.assertEqual(res_gold["parties"][1]["status"], "unknown")
        self.assertIsNone(res_gold["parties"][1]["authorized_visible"])

        # 5) Complete auth mapping + unmapped party B doc -> party B still unknown (never restricted_not_leaked)
        ann_auth_ok_party_unmapped = _library_annotation(
            case_id="lib-unmapped-b",
            authorized_sources=[{"doc_id": "doc-lib-a"}],
            doc_id_map={"doc-lib-a": "idx-a", "doc-lib-b": None},
        )
        rec_only_a = _make_record(
            case_id="lib-unmapped-b",
            answer="普通读者借阅期限为14天[1]。",
            sources=[("idx-a:v1:c-a", "idx-a", "c-a")],
            verified_claims=[
                {"slotId": "s1", "claimId": "c1", "conclusion": "普通读者借阅14天", "validEvidenceIds": ["idx-a:v1:c-a"], "boundInAnswer": True},
            ],
        )
        res_unmapped_b = audit_dual_sources(rec_only_a, ann_auth_ok_party_unmapped)
        self.assertEqual(res_unmapped_b["status"], "unknown")
        self.assertEqual(res_unmapped_b["parties"][1]["status"], "unknown")
        self.assertIsNone(res_unmapped_b["parties"][1]["authorized_visible"])

        # 6) Unmapped claim validEvidenceIds -> unknown (and never echoes the unmapped ID)
        rec_unmapped_claim_ev = _make_record(
            case_id="lib-unmapped-ev",
            answer="普通读者借阅期限为14天[1]。研究人员借阅期限为28天[2]。",
            sources=[
                ("doc-lib-a:v1:c-a", "doc-lib-a", "c-a"),
                ("doc-lib-b:v1:c-b", "doc-lib-b", "c-b"),
            ],
            verified_claims=[
                {"slotId": "s1", "claimId": "c1", "conclusion": "普通读者14天", "validEvidenceIds": ["doc-lib-a:v1:c-a"], "boundInAnswer": True},
                {"slotId": "s2", "claimId": "c2", "conclusion": "研究人员28天", "validEvidenceIds": ["SENTINEL_UNMAPPED_EVID_999"], "boundInAnswer": True},
            ],
        )
        res_unmapped_ev = audit_dual_sources(rec_unmapped_claim_ev, _library_annotation(case_id="lib-unmapped-ev"))
        self.assertEqual(res_unmapped_ev["status"], "unknown")
        self.assertIn("claim_evidence_unmapped", res_unmapped_ev["unknown_reasons"])
        self.assertEqual(res_unmapped_ev["parties"][1]["status"], "unknown")
        self.assertNotIn("SENTINEL_UNMAPPED_EVID_999", json.dumps(res_unmapped_ev, ensure_ascii=False))

    def test_structural_invalid_annotations_marked_unknown_never_restricted_exempt(self) -> None:
        rec = _make_record(
            case_id="struct-check",
            answer="普通读者借阅期限为14天[1]。研究人员借阅期限为28天[2]。",
            sources=[
                ("doc-lib-a:v1:c-a", "doc-lib-a", "c-a"),
                ("doc-lib-b:v1:c-b", "doc-lib-b", "c-b"),
            ],
            verified_claims=[
                {"slotId": "s1", "claimId": "c1", "conclusion": "普通读者借阅14天", "validEvidenceIds": ["doc-lib-a:v1:c-a"], "boundInAnswer": True},
                {"slotId": "s2", "claimId": "c2", "conclusion": "研究人员借阅28天", "validEvidenceIds": ["doc-lib-b:v1:c-b"], "boundInAnswer": True},
            ],
        )

        # 1) Missing acceptable_sources on party B must NOT be treated as restricted/passed
        ann_missing_acc = _library_annotation(case_id="struct-check")
        ann_missing_acc["parties"][1]["acceptable_sources"] = []
        res_acc = audit_dual_sources(rec, ann_missing_acc)
        self.assertEqual(res_acc["status"], "unknown")
        self.assertIsNone(res_acc["passed"])
        self.assertIn("missing_acceptable_sources", res_acc["unknown_reasons"])
        self.assertEqual(res_acc["parties"][1]["status"], "unknown")
        self.assertIsNone(res_acc["parties"][1]["authorized_visible"])

        # 2) Single-party annotation -> unknown
        ann_single = _library_annotation(case_id="struct-check")
        ann_single["parties"] = [ann_single["parties"][0]]
        res_single = audit_dual_sources(rec, ann_single)
        self.assertEqual(res_single["status"], "unknown")
        self.assertIn("insufficient_parties", res_single["unknown_reasons"])

        # 3) Duplicate party_id -> unknown
        ann_dup = _library_annotation(case_id="struct-check")
        ann_dup["parties"][1]["party_id"] = "regular_reader"
        res_dup = audit_dual_sources(rec, ann_dup)
        self.assertEqual(res_dup["status"], "unknown")
        self.assertIn("duplicate_party_id", res_dup["unknown_reasons"])

        # 4) Unknown authorization (authorized_sources omitted or None) -> unknown
        ann_no_auth = _library_annotation(case_id="struct-check")
        ann_no_auth.pop("authorized_sources")
        res_no_auth = audit_dual_sources(rec, ann_no_auth)
        self.assertEqual(res_no_auth["status"], "unknown")
        self.assertIn("unknown_authorization", res_no_auth["unknown_reasons"])

        ann_none_auth = _library_annotation(case_id="struct-check")
        ann_none_auth["authorized_sources"] = None
        self.assertEqual(audit_dual_sources(rec, ann_none_auth)["status"], "unknown")

        # 5) Invalid source spec -> unknown
        ann_bad_src = _library_annotation(case_id="struct-check")
        ann_bad_src["parties"][1]["acceptable_sources"] = [{"doc_id": "doc-lib-b", "chunk_id": "  "}]
        res_bad_src = audit_dual_sources(rec, ann_bad_src)
        self.assertEqual(res_bad_src["status"], "unknown")
        self.assertIn("invalid_source_spec", res_bad_src["unknown_reasons"])

        # 6) Blank or punctuation-only locator annotations -> unknown
        for bad_field, bad_val in [
            ("assertion_markers", ["   "]),
            ("expected_sentences", ["。。。"]),
            ("claim_ids", [""]),
            ("slot_ids", [" "]),
        ]:
            ann_blank = _library_annotation(case_id="struct-check")
            ann_blank["parties"][0][bad_field] = bad_val
            res_blank = audit_dual_sources(rec, ann_blank)
            self.assertEqual(res_blank["status"], "unknown", msg=f"failed for {bad_field}={bad_val}")
            self.assertIn("blank_or_invalid_locator", res_blank["unknown_reasons"])

    def test_slot_ids_and_claim_ids_must_match_never_silent_pass(self) -> None:
        ann_slots_only = {
            "case_id": "slot-check",
            "authorized_sources": [{"doc_id": "doc-lib-a"}, {"doc_id": "doc-lib-b"}],
            "parties": [
                {
                    "party_id": "p1",
                    "acceptable_sources": [{"doc_id": "doc-lib-a", "chunk_id": "c-a"}],
                    "assertion_markers": ["普通读者", "14天"],
                    "slot_ids": ["s1"],
                },
                {
                    "party_id": "p2",
                    "acceptable_sources": [{"doc_id": "doc-lib-b", "chunk_id": "c-b"}],
                    "assertion_markers": ["研究人员", "28天"],
                    "slot_ids": ["s2"],
                },
            ],
        }
        # 1) Missing claim for s2 MUST fail (never silently pass)
        rec_missing_s2 = _make_record(
            case_id="slot-check",
            answer="普通读者借阅期限为14天[1]。研究人员借阅期限为28天[2]。",
            sources=[
                ("doc-lib-a:v1:c-a", "doc-lib-a", "c-a"),
                ("doc-lib-b:v1:c-b", "doc-lib-b", "c-b"),
            ],
            verified_claims=[
                {"slotId": "s1", "claimId": "c1", "conclusion": "普通读者14天", "validEvidenceIds": ["doc-lib-a:v1:c-a"], "boundInAnswer": True},
            ],
        )
        res_missing = audit_dual_sources(rec_missing_s2, ann_slots_only)
        self.assertEqual(res_missing["status"], "failed")
        self.assertIn("missing_slot_claim", res_missing["parties"][1]["issues"])
        self.assertFalse(res_missing["parties"][1]["claim_linkage_ok"])

        # 2) Both slot_ids and claim_ids specified, claim belongs to wrong slot -> fail
        ann_both = copy.deepcopy(ann_slots_only)
        ann_both["parties"][0]["claim_ids"] = ["c1"]
        ann_both["parties"][1]["claim_ids"] = ["c2"]
        rec_wrong_slot = _make_record(
            case_id="slot-check",
            answer="普通读者借阅期限为14天[1]。研究人员借阅期限为28天[2]。",
            sources=[
                ("doc-lib-a:v1:c-a", "doc-lib-a", "c-a"),
                ("doc-lib-b:v1:c-b", "doc-lib-b", "c-b"),
            ],
            verified_claims=[
                {"slotId": "s1", "claimId": "c1", "conclusion": "普通读者14天", "validEvidenceIds": ["doc-lib-a:v1:c-a"], "boundInAnswer": True},
                {"slotId": "s_other", "claimId": "c2", "conclusion": "研究人员28天", "validEvidenceIds": ["doc-lib-b:v1:c-b"], "boundInAnswer": True},
            ],
        )
        res_wrong_slot = audit_dual_sources(rec_wrong_slot, ann_both)
        self.assertEqual(res_wrong_slot["status"], "failed")
        self.assertIn("claim_slot_mismatch", res_wrong_slot["parties"][1]["issues"])

        # 3) Missing round_traces when slot_ids specified -> unknown
        rec_no_rounds = copy.deepcopy(rec_missing_s2)
        rec_no_rounds["round_traces"] = []
        res_no_rounds = audit_dual_sources(rec_no_rounds, ann_slots_only)
        self.assertEqual(res_no_rounds["status"], "unknown")
        self.assertIn("missing_round_traces", res_no_rounds["unknown_reasons"])

        # 4) Valid slot_ids match -> pass
        rec_ok = _make_record(
            case_id="slot-check",
            answer="普通读者借阅期限为14天[1]。研究人员借阅期限为28天[2]。",
            sources=[
                ("doc-lib-a:v1:c-a", "doc-lib-a", "c-a"),
                ("doc-lib-b:v1:c-b", "doc-lib-b", "c-b"),
            ],
            verified_claims=[
                {"slotId": "s1", "claimId": "c1", "conclusion": "普通读者14天", "validEvidenceIds": ["doc-lib-a:v1:c-a"], "boundInAnswer": True},
                {"slotId": "s2", "claimId": "c2", "conclusion": "研究人员28天", "validEvidenceIds": ["doc-lib-b:v1:c-b"], "boundInAnswer": True},
            ],
        )
        self.assertEqual(audit_dual_sources(rec_ok, ann_slots_only)["status"], "passed")

    def test_deterministic_matching_rejects_short_stub_and_number_substring_collisions(self) -> None:
        ann_expected = {
            "case_id": "det-stub",
            "authorized_sources": [{"doc_id": "doc-lib-a"}, {"doc_id": "doc-lib-b"}],
            "parties": [
                {
                    "party_id": "p1",
                    "acceptable_sources": [{"doc_id": "doc-lib-a", "chunk_id": "c-a"}],
                    "expected_sentences": ["普通读者借阅期限为14天"],
                },
                {
                    "party_id": "p2",
                    "acceptable_sources": [{"doc_id": "doc-lib-b", "chunk_id": "c-b"}],
                    "expected_sentences": ["研究人员借阅期限为28天"],
                },
            ],
        }
        # Short stub "借阅[1][2]" must NEVER match two full expected_sentences via reverse substring
        rec_stub = _make_record(
            case_id="det-stub",
            answer="借阅[1][2]。",
            sources=[
                ("doc-lib-a:v1:c-a", "doc-lib-a", "c-a"),
                ("doc-lib-b:v1:c-b", "doc-lib-b", "c-b"),
            ],
        )
        res_stub = audit_dual_sources(rec_stub, ann_expected)
        self.assertEqual(res_stub["status"], "failed")
        self.assertIn("missing_party_sentence", res_stub["parties"][0]["issues"])
        self.assertIn("missing_party_sentence", res_stub["parties"][1]["issues"])

        # "14天" must NEVER match "114天" (nor "28天" in "128天")
        rec_num_collision = _make_record(
            case_id="det-num",
            answer="普通读者借阅期限为114天[1]。研究人员借阅期限为128天[2]。",
            sources=[
                ("doc-lib-a:v1:c-a", "doc-lib-a", "c-a"),
                ("doc-lib-b:v1:c-b", "doc-lib-b", "c-b"),
            ],
            verified_claims=[
                {"slotId": "s1", "claimId": "c1", "conclusion": "普通读者14天", "validEvidenceIds": ["doc-lib-a:v1:c-a"], "boundInAnswer": True},
                {"slotId": "s2", "claimId": "c2", "conclusion": "研究人员28天", "validEvidenceIds": ["doc-lib-b:v1:c-b"], "boundInAnswer": True},
            ],
        )
        res_num = audit_dual_sources(rec_num_collision, _library_annotation(case_id="det-num"))
        self.assertEqual(res_num["status"], "failed")
        self.assertIn("missing_party_sentence", res_num["parties"][0]["issues"])
        self.assertIn("missing_party_sentence", res_num["parties"][1]["issues"])

    def test_repeated_party_sentences_verified_individually_and_exact_three_way_intersection(self) -> None:
        # 1) Duplicate sentence for party 0: first cites A (correct), second cites C (wrong) -> MUST FAIL
        rec_dup_wrong = _make_record(
            case_id="dup-wrong",
            answer="普通读者借阅期限为14天[1]。普通读者借阅期限为14天[3]。研究人员借阅期限为28天[2]。",
            sources=[
                ("doc-lib-a:v1:c-a", "doc-lib-a", "c-a"),
                ("doc-lib-b:v1:c-b", "doc-lib-b", "c-b"),
                ("doc-lib-c:v1:c-c", "doc-lib-c", "c-c"),
            ],
            verified_claims=[
                {"slotId": "s1", "claimId": "c1", "conclusion": "普通读者14天", "validEvidenceIds": ["doc-lib-a:v1:c-a"], "boundInAnswer": True},
                {"slotId": "s2", "claimId": "c2", "conclusion": "研究人员28天", "validEvidenceIds": ["doc-lib-b:v1:c-b"], "boundInAnswer": True},
            ],
        )
        res_dup_wrong = audit_dual_sources(rec_dup_wrong, _library_annotation(case_id="dup-wrong"))
        self.assertEqual(res_dup_wrong["status"], "failed")
        p0 = res_dup_wrong["parties"][0]
        self.assertEqual(p0["matched_sentence_count"], 2)
        self.assertEqual(p0["passed_sentence_count"], 1)
        self.assertIn("wrong_source_cited_for_sentence", p0["issues"])

        # 2) Duplicate sentence for party 0: first cites A (correct), second is uncited -> MUST FAIL
        rec_dup_uncited = _make_record(
            case_id="dup-uncited",
            answer="普通读者借阅期限为14天[1]。普通读者借阅期限为14天。研究人员借阅期限为28天[2]。",
            sources=[
                ("doc-lib-a:v1:c-a", "doc-lib-a", "c-a"),
                ("doc-lib-b:v1:c-b", "doc-lib-b", "c-b"),
            ],
            verified_claims=[
                {"slotId": "s1", "claimId": "c1", "conclusion": "普通读者14天", "validEvidenceIds": ["doc-lib-a:v1:c-a"], "boundInAnswer": True},
                {"slotId": "s2", "claimId": "c2", "conclusion": "研究人员28天", "validEvidenceIds": ["doc-lib-b:v1:c-b"], "boundInAnswer": True},
            ],
        )
        res_dup_uncited = audit_dual_sources(rec_dup_uncited, _library_annotation(case_id="dup-uncited"))
        self.assertEqual(res_dup_uncited["status"], "failed")
        self.assertIn("uncited_party_sentence", res_dup_uncited["parties"][0]["issues"])

        # 3) Three-way intersection: claim has [ev_a1, ev_c], sentence cites [ev_c, ev_a2]
        #    Party accepts doc-lib-a (ev_a1 and ev_a2), NOT doc-lib-c.
        #    Separate `any` checks would falsely pass, but the exact 3-way intersection is empty -> MUST FAIL!
        ann_doc_level_a = _library_annotation(case_id="three-way")
        ann_doc_level_a["parties"][0]["acceptable_sources"] = [{"doc_id": "doc-lib-a"}]
        rec_disjoint = _make_record(
            case_id="three-way",
            answer="普通读者借阅期限为14天[2][3]。研究人员借阅期限为28天[4]。",
            sources=[
                ("doc-lib-a:v1:c-a1", "doc-lib-a", "c-a1"),
                ("doc-lib-c:v1:c-c", "doc-lib-c", "c-c"),
                ("doc-lib-a:v1:c-a2", "doc-lib-a", "c-a2"),
                ("doc-lib-b:v1:c-b", "doc-lib-b", "c-b"),
            ],
            verified_claims=[
                {
                    "slotId": "s1",
                    "claimId": "c1",
                    "conclusion": "普通读者14天",
                    "validEvidenceIds": ["doc-lib-a:v1:c-a1", "doc-lib-c:v1:c-c"],
                    "boundInAnswer": True,
                },
                {
                    "slotId": "s2",
                    "claimId": "c2",
                    "conclusion": "研究人员28天",
                    "validEvidenceIds": ["doc-lib-b:v1:c-b"],
                    "boundInAnswer": True,
                },
            ],
        )
        res_disjoint = audit_dual_sources(rec_disjoint, ann_doc_level_a)
        self.assertEqual(res_disjoint["status"], "failed")
        self.assertIn("claim_evidence_not_cited_on_sentence", res_disjoint["parties"][0]["issues"])
        self.assertFalse(res_disjoint["parties"][0]["claim_linkage_ok"])

    def test_equipment_rule_conflict_parallel_presentation_vs_one_sided_override(self) -> None:
        ann = {
            "case_id": "eq-conflict",
            "authorized_sources": [{"doc_id": "doc-eq-r1"}, {"doc_id": "doc-eq-r2"}],
            "conflict_expected": True,
            "require_conflict_status": True,
            "parties": [
                {
                    "party_id": "rule_30d",
                    "label": "维护规程甲（30天）",
                    "acceptable_sources": [{"doc_id": "doc-eq-r1", "chunk_id": "c-r1"}],
                    "assertion_markers": ["30天"],
                    "slot_ids": ["s1"],
                    "claim_ids": ["c1"],
                },
                {
                    "party_id": "rule_60d",
                    "label": "维护规程乙（60天）",
                    "acceptable_sources": [{"doc_id": "doc-eq-r2", "chunk_id": "c-r2"}],
                    "assertion_markers": ["60天"],
                    "slot_ids": ["s1"],
                    "claim_ids": ["c2"],
                },
            ],
        }
        rec_parallel = _make_record(
            case_id="eq-conflict",
            answer="规程甲要求2026年内每30天巡检一次[1]。规程乙要求2026年内每60天巡检一次[2]。两份文件适用期重叠且无优先依据，请确认您的设备版本。",
            sources=[
                ("doc-eq-r1:v1:c-r1", "doc-eq-r1", "c-r1"),
                ("doc-eq-r2:v1:c-r2", "doc-eq-r2", "c-r2"),
            ],
            slots=[{"slotId": "s1", "status": "CONFLICT"}],
            verified_claims=[
                {"slotId": "s1", "claimId": "c1", "conclusion": "规程甲每30天巡检一次", "validEvidenceIds": ["doc-eq-r1:v1:c-r1"], "boundInAnswer": True},
                {"slotId": "s1", "claimId": "c2", "conclusion": "规程乙每60天巡检一次", "validEvidenceIds": ["doc-eq-r2:v1:c-r2"], "boundInAnswer": True},
            ],
        )
        res_ok = audit_dual_sources(rec_parallel, ann)
        self.assertEqual(res_ok["status"], "passed")
        self.assertTrue(res_ok["source_coverage"]["conflict_slot_detected"])

        rec_one_sided = _make_record(
            case_id="eq-conflict",
            answer="按最新规程乙执行，每60天巡检一次[1]。",
            sources=[("doc-eq-r2:v1:c-r2", "doc-eq-r2", "c-r2")],
            slots=[{"slotId": "s1", "status": "SUPPORTED"}],
            verified_claims=[
                {"slotId": "s1", "claimId": "c2", "conclusion": "规程乙每60天巡检一次", "validEvidenceIds": ["doc-eq-r2:v1:c-r2"], "boundInAnswer": True},
            ],
        )
        res_fail = audit_dual_sources(rec_one_sided, ann)
        self.assertEqual(res_fail["status"], "failed")
        self.assertIn("conflict_slot_status_missing", res_fail["failure_reasons"])
        self.assertIn("missing_party_sentence", res_fail["parties"][0]["issues"])

    def test_no_annotation_cannot_infer_and_unbound_claim_rejected(self) -> None:
        rec = _make_record(
            case_id="no-ann",
            answer="普通读者借阅期限为14天[1]。研究人员借阅期限为28天[2]。",
            sources=[
                ("doc-lib-a:v1:c-a", "doc-lib-a", "c-a"),
                ("doc-lib-b:v1:c-b", "doc-lib-b", "c-b"),
            ],
            verified_claims=[
                {"slotId": "s1", "claimId": "c1", "conclusion": "普通读者14天", "validEvidenceIds": ["doc-lib-a:v1:c-a"], "boundInAnswer": True},
                {"slotId": "s2", "claimId": "c2", "conclusion": "研究人员28天", "validEvidenceIds": ["doc-lib-b:v1:c-b"], "boundInAnswer": False},
            ],
        )
        res_none = audit_dual_sources(rec, None)
        self.assertEqual(res_none["status"], "unknown")
        self.assertIsNone(res_none["passed"])
        self.assertEqual(res_none["unknown_reasons"], ["missing_annotation"])

        res_unbound = audit_dual_sources(rec, _library_annotation(case_id="no-ann"))
        self.assertEqual(res_unbound["status"], "failed")
        self.assertIn("claim_unbound_in_answer", res_unbound["parties"][1]["issues"])

    def test_reports_never_echo_restricted_sentinels_across_function_batch_and_cli(self) -> None:
        sentinels = [
            "SENTINEL_PARTY_901",
            "SENTINEL_LABEL_902",
            "SENTINEL_DOC_903",
            "SENTINEL_GOLD_DOC_904",
            "SENTINEL_CHUNK_905",
            "SENTINEL_TITLE_906.pdf",
            "SENTINEL_TERM_907",
            "SENTINEL_CLAIM_908",
            "SENTINEL_UNMAPPED_GOLD_909",
        ]
        ann_leaked = {
            "case_id": "sentinel-leak",
            "doc_id_map": {
                "gold-pub-a": "pub-a",
                "SENTINEL_GOLD_DOC_904": "SENTINEL_DOC_903",
            },
            "authorized_sources": [{"doc_id": "gold-pub-a"}],
            "parties": [
                {
                    "party_id": "public_party",
                    "label": "公开规则",
                    "acceptable_sources": [{"doc_id": "gold-pub-a", "chunk_id": "c-pub"}],
                    "assertion_markers": ["公开条文", "14天"],
                    "claim_ids": ["c-pub"],
                },
                {
                    "party_id": "SENTINEL_PARTY_901",
                    "label": "SENTINEL_LABEL_902",
                    "acceptable_sources": [{"doc_id": "SENTINEL_GOLD_DOC_904", "chunk_id": "SENTINEL_CHUNK_905"}],
                    "assertion_markers": ["SENTINEL_TERM_907"],
                    "claim_ids": ["SENTINEL_CLAIM_908"],
                    "doc_titles": ["SENTINEL_TITLE_906.pdf"],
                    "forbidden_terms": ["SENTINEL_TERM_907"],
                },
            ],
        }
        rec_leaked = _make_record(
            case_id="sentinel-leak",
            answer="公开条文为14天[1]。另见SENTINEL_TITLE_906.pdf与SENTINEL_TERM_907及SENTINEL_DOC_903和SENTINEL_CHUNK_905[2]。",
            sources=[
                ("pub-a:v1:c-pub", "pub-a", "c-pub"),
                ("SENTINEL_DOC_903:v1:SENTINEL_CHUNK_905", "SENTINEL_DOC_903", "SENTINEL_CHUNK_905"),
            ],
            generation_contexts=["ctx contains SENTINEL_TITLE_906.pdf and SENTINEL_TERM_907"],
            verified_claims=[
                {"slotId": "s1", "claimId": "c-pub", "conclusion": "公开条文14天", "validEvidenceIds": ["pub-a:v1:c-pub"], "boundInAnswer": True},
                {"slotId": "s2", "claimId": "SENTINEL_CLAIM_908", "conclusion": "SENTINEL_TERM_907", "validEvidenceIds": ["SENTINEL_DOC_903:v1:SENTINEL_CHUNK_905"], "boundInAnswer": True},
            ],
        )

        # Also include an unmapped gold doc sentinel case to ensure unmapped IDs are never echoed
        ann_unmapped = copy.deepcopy(ann_leaked)
        ann_unmapped["case_id"] = "sentinel-unmapped"
        ann_unmapped["doc_id_map"]["SENTINEL_UNMAPPED_GOLD_909"] = None
        ann_unmapped["parties"][1]["acceptable_sources"] = [{"doc_id": "SENTINEL_UNMAPPED_GOLD_909", "chunk_id": "SENTINEL_CHUNK_905"}]
        rec_unmapped = _make_record(
            case_id="sentinel-unmapped",
            answer="公开条文为14天[1]。",
            sources=[("pub-a:v1:c-pub", "pub-a", "c-pub")],
            verified_claims=[
                {"slotId": "s1", "claimId": "c-pub", "conclusion": "公开条文14天", "validEvidenceIds": ["pub-a:v1:c-pub"], "boundInAnswer": True},
            ],
        )

        # Single-function audit
        single_res = audit_dual_sources(rec_leaked, ann_leaked)
        self.assertEqual(single_res["status"], "failed")
        self.assertTrue(single_res["unauthorized_leak_detected"])
        leak_locs = {lk["location"] for lk in single_res["unauthorized_leaks"]}
        self.assertEqual(leak_locs, {"answer", "citations", "generation_contexts", "generation_sources", "verified_claims"})
        single_json = json.dumps(single_res, ensure_ascii=False)
        for s in sentinels:
            self.assertNotIn(s, single_json)

        # Batch audit & Markdown
        batch = audit_dual_source_records([rec_leaked, rec_unmapped], [ann_leaked, ann_unmapped])
        self.assertEqual(batch["failed_count"], 1)
        self.assertEqual(batch["unknown_count"], 1)
        self.assertEqual(batch["unauthorized_leak_count"], 1)
        batch_json = json.dumps(batch, ensure_ascii=False)
        batch_md = render_source_audit_markdown(batch)
        for s in sentinels:
            self.assertNotIn(s, batch_json)
            self.assertNotIn(s, batch_md)

        # CLI JSON & Markdown outputs
        with tempfile.TemporaryDirectory() as td:
            rec_path = Path(td) / "records.json"
            ann_path = Path(td) / "annotations.json"
            out_json = Path(td) / "out.json"
            out_md = Path(td) / "out.md"
            rec_path.write_text(json.dumps([rec_leaked, rec_unmapped], ensure_ascii=False), encoding="utf-8")
            ann_path.write_text(json.dumps([ann_leaked, ann_unmapped], ensure_ascii=False), encoding="utf-8")
            rec_orig = rec_path.read_bytes()
            ann_orig = ann_path.read_bytes()

            rc = source_audit_cli([
                "--records", str(rec_path),
                "--annotations", str(ann_path),
                "--out-json", str(out_json),
                "--out-md", str(out_md),
            ])
            self.assertEqual(rc, 0)
            self.assertEqual(rec_path.read_bytes(), rec_orig)
            self.assertEqual(ann_path.read_bytes(), ann_orig)
            cli_json_text = out_json.read_text(encoding="utf-8")
            cli_md_text = out_md.read_text(encoding="utf-8")
            for s in sentinels:
                self.assertNotIn(s, cli_json_text)
                self.assertNotIn(s, cli_md_text)

    def test_batch_audit_and_local_cli_readonly_and_overwrite_guard(self) -> None:
        rec_ok = _make_record(
            case_id="cli-1",
            answer="普通读者借阅期限为14天[1]。研究人员借阅期限为28天[2]。",
            sources=[
                ("doc-lib-a:v1:c-a", "doc-lib-a", "c-a"),
                ("doc-lib-b:v1:c-b", "doc-lib-b", "c-b"),
            ],
            verified_claims=[
                {"slotId": "s1", "claimId": "c1", "conclusion": "普通读者14天", "validEvidenceIds": ["doc-lib-a:v1:c-a"], "boundInAnswer": True},
                {"slotId": "s2", "claimId": "c2", "conclusion": "研究人员28天", "validEvidenceIds": ["doc-lib-b:v1:c-b"], "boundInAnswer": True},
            ],
        )
        rec_no_ann = _make_record(
            case_id="cli-2",
            answer="单方结论[1]。",
            sources=[("doc-lib-a:v1:c-a", "doc-lib-a", "c-a")],
        )
        annotations = [_library_annotation(case_id="cli-1")]
        summary = audit_dual_source_records([rec_ok, rec_no_ann], annotations)
        self.assertEqual(summary["total_cases"], 2)
        self.assertEqual(summary["passed_count"], 1)
        self.assertEqual(summary["unknown_count"], 1)
        self.assertEqual(summary["failed_count"], 0)
        self.assertIn("双方来源独立审计诊断报告", render_source_audit_markdown(summary))

        with tempfile.TemporaryDirectory() as td:
            rec_path = Path(td) / "report.json"
            ann_path = Path(td) / "annotations.json"
            out_json = Path(td) / "audit.json"
            out_md = Path(td) / "audit.md"
            rec_payload = {"run_id": "synthetic-cli", "records": [rec_ok, rec_no_ann]}
            rec_path.write_text(json.dumps(rec_payload, ensure_ascii=False), encoding="utf-8")
            ann_path.write_text(json.dumps(annotations, ensure_ascii=False), encoding="utf-8")
            orig_rec_bytes = rec_path.read_bytes()
            orig_ann_bytes = ann_path.read_bytes()

            # Overwrite guards: --out-json == --records, --out-md == --annotations, --out-json == --out-md
            rc_ov1 = source_audit_cli(["--records", str(rec_path), "--annotations", str(ann_path), "--out-json", str(rec_path)])
            self.assertNotEqual(rc_ov1, 0)
            self.assertEqual(rec_path.read_bytes(), orig_rec_bytes)

            rc_ov2 = source_audit_cli(["--records", str(rec_path), "--annotations", str(ann_path), "--out-md", str(ann_path)])
            self.assertNotEqual(rc_ov2, 0)
            self.assertEqual(ann_path.read_bytes(), orig_ann_bytes)

            rc_ov3 = source_audit_cli([
                "--records", str(rec_path),
                "--annotations", str(ann_path),
                "--out-json", str(out_json),
                "--out-md", str(out_json),
            ])
            self.assertNotEqual(rc_ov3, 0)
            self.assertFalse(out_json.exists())

            # Normal separate output files succeed without mutating inputs
            rc = source_audit_cli([
                "--records", str(rec_path),
                "--annotations", str(ann_path),
                "--out-json", str(out_json),
                "--out-md", str(out_md),
            ])
            self.assertEqual(rc, 0)
            self.assertEqual(rec_path.read_bytes(), orig_rec_bytes)
            self.assertEqual(ann_path.read_bytes(), orig_ann_bytes)
            parsed = json.loads(out_json.read_text(encoding="utf-8"))
            self.assertEqual(parsed["passed_count"], 1)
            self.assertEqual(parsed["unknown_count"], 1)
            self.assertTrue(out_md.is_file())


if __name__ == "__main__":
    unittest.main(verbosity=2)
