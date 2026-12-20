"""Read-only process diagnostics. Never used to change benchmark scores or labels."""
from __future__ import annotations

from collections import Counter
import re

_MARKS = re.compile(r"((?:\[\d+\][ \t]*)+)(?=[。！？.!?；;\n]|$)")


def _citation_links(record, last):
    # Never reconstruct final prompt order from retrieval ranks or the compact citation list.
    ids = record.get("generation_evidence_ids") or []
    if not ids or record.get("generation_context_source") != "final_generation_evidence":
        return None
    claims = last.get("verifiedClaims") or []
    if not claims or len(set(ids)) != len(ids) or not all(ids):
        return None
    sources = record.get("generation_sources")
    returned = {c["index"]: (c.get("docId"), c.get("chunkId"))
                for c in record.get("citations") or [] if isinstance(c.get("index"), int)}
    # Old reports do not carry the index-to-document mapping. Label those as text-only.
    if sources is not None and len(sources) != len(ids):
        return None  # Missing prompt IDs invalidate all positional joins.
    check_mapping = bool(sources)
    invalid, groups = set(), []
    for group in _MARKS.findall(record.get("answer") or ""):
        linked = set()
        for mark in re.findall(r"\[(\d+)\]", group):
            if len(mark) > 9:
                invalid.add("out_of_range")
                continue
            index = int(mark)
            if not 1 <= index <= len(ids):
                invalid.add(str(index))
                continue
            if check_mapping:
                src = sources[index - 1]
                key = (src.get("docId"), src.get("chunkId"))
                if not all(key) or returned.get(index) != key:
                    invalid.add(str(index))
                    continue
            linked.add(ids[index - 1])
        groups.append(linked)
    links = []
    for claim in claims:
        needed = set(claim.get("validEvidenceIds") or [])
        if not needed:
            continue
        # Co-citation is only a review signal. It does not prove the prose entails the claim.
        best = max((len(needed & group) for group in groups), default=0)
        links.append({"slot": claim.get("slotId"), "claim": claim.get("claimId"),
                      "required": len(needed), "co_cited": best, "bound_in_answer": claim.get("boundInAnswer"),
                      "outside_prompt": len(needed.difference(ids))})
    return {"mapping_checked": check_mapping, "invalid": sorted(invalid), "links": links}


def audit_record(rec):
    rounds = rec.get("round_traces") or []
    last = rounds[-1] if rounds else {}
    flags = []
    failures = []
    for trace in rounds:
        for failure in trace.get("verificationFailures") or []:
            failures.append({"round": trace.get("round"), "slot": failure.get("slotId"),
                             "claim": failure.get("claimId"),
                             "rule": (failure.get("reason") or "unknown").split(":", 1)[0].split("(", 1)[0]})
    links = _citation_links(rec, last)
    if links:
        if links["invalid"]:
            flags.append("invalid_citation_mapping")
        if any(row["bound_in_answer"] is False for row in links["links"]):
            flags.append("review_unbound_claim")
        if any(row["co_cited"] < row["required"] for row in links["links"]):
            flags.append("review_claim_sources")
    term = rec.get("actual_termination")
    expected = rec.get("expected_behavior")
    task = next((m for m in rec.get("agentic_metrics", []) if m.get("name") == "task_completion"), {})
    if task.get("passed") and expected in ("answer", "conflict_resolved"):
        if term == "clarification_needed" and not rec.get("generation_contexts"):
            flags.append("pass_but_only_clarified")
        if any(s.get("status") in ("MISSING", "FAILED") for s in last.get("slots") or []):
            flags.append("pass_with_unresolved_slots")
    # Distinguish a model rewrite attempt from a dispatched retrieval. Missing traces stay N/A.
    diagnostics = rec.get("stage_call_diagnostics") or []
    attempts = sum(d.get("stage") == "rewrite" for d in diagnostics) if diagnostics else None
    queries = sum(len(t.get("rewriteQueries") or []) for t in rounds) if rounds else None
    if ("rewrite" in (rec.get("expected_tools") or []) and "rewrite" not in (rec.get("tools_called") or [])
            and term == "all_slots_supported" and task.get("passed") and attempts == 0 and queries == 0):
        flags.append("review_optional_rewrite")
    return {"case_id": rec.get("case_id"), "flags": flags, "rule_hits": failures if rounds else None,
            "rewrite_attempts": attempts, "rewrite_queries": queries, "citation_links": links}


def audit_records(records):
    cases = [audit_record(r) for r in records]
    counts = Counter(hit["rule"] for case in cases for hit in case["rule_hits"] or [])
    return {"trace_count": sum(c["rule_hits"] is not None for c in cases),
            "citation_audited_count": sum(c["citation_links"] is not None for c in cases),
            "rule_counts": dict(counts), "cases": cases}
