"""Independent read-only dual-party source attribution audit.

Pure diagnostic layer over existing Python evaluation record fields:
- Never mutates input records or legacy metrics.
- Never infers party source expectations without explicit valid annotations.
- Marks structural gaps, unknown authorization, unmapped mappings, invalid
  sources, or blank locators as `unknown` (never exempted as `restricted`).
- Uses deterministic boundary-aware annotation matching (no fuzzy bigrams or
  reverse-substring heuristics; cannot guarantee recognizing arbitrary paraphrases).
- Enforces authorized visibility boundaries fail-closed and omits raw restricted
  values/text/IDs/labels from default reports.
- Domain-agnostic: zero hardcoded industry or entity rules.

Usage as a library:
    from rag_eval.source_audit import audit_dual_sources, audit_dual_source_records

Usage as a local CLI entry point:
    python -m rag_eval.source_audit --records records.json --annotations annotations.json
"""
from __future__ import annotations

import argparse
import json
import os
import re
import sys
from pathlib import Path
from typing import Any

SOURCE_AUDIT_VERSION = "source-audit-v1.1.0"

_CITATION_CLAUSE_RE = re.compile(r"(?:[。．！？!?；;\n]|(?<!\d)\.(?!\d))+")
_TRAILING_CITATION_SUFFIX_RE = re.compile(r"(?:[ \t]*\[\d+\])+[ \t]*\Z")
_CITATION_NUM_RE = re.compile(r"\[(\d+)\]")
_NON_WORD_OR_STRAY_DOT_RE = re.compile(r"(?<!\d)\.|\.(?!\d)|[^\u4e00-\u9fffA-Za-z0-9.]")
_CJK_ADJACENT_SPACE_RE = re.compile(r"(?<=[\u4e00-\u9fff]) | (?=[\u4e00-\u9fff])")


def _norm_deterministic(text: str) -> str:
    s = _NON_WORD_OR_STRAY_DOT_RE.sub(" ", (text or "").lower())
    s = " ".join(s.split())
    return _CJK_ADJACENT_SPACE_RE.sub("", s)


def _deterministic_contains(needle: str, haystack: str) -> bool:
    n = _norm_deterministic(needle)
    h = _norm_deterministic(haystack)
    if not n or not h:
        return False
    prefix = r"(?<![a-z0-9])(?<!\d\.)" if (n[0].isascii() and n[0].isalnum()) else ""
    suffix = r"(?![a-z0-9])(?!\.\d)" if (n[-1].isascii() and n[-1].isalnum()) else ""
    return bool(re.search(prefix + re.escape(n) + suffix, h))


def _sentence_matches_expected(sentence_text: str, expected: str) -> bool:
    return _deterministic_contains(expected, sentence_text)


def _sentence_matches_markers(sentence_text: str, markers: list[str]) -> bool:
    if not markers:
        return False
    return all(_deterministic_contains(m, sentence_text) for m in markers)


def _normalize_source_spec(raw: Any) -> dict[str, Any] | None:
    if isinstance(raw, str):
        doc_id = raw.strip()
        return {"doc_id": doc_id, "chunk_ids": []} if doc_id else None
    if not isinstance(raw, dict):
        return None
    raw_doc = raw.get("doc_id") if "doc_id" in raw else raw.get("docId")
    if not isinstance(raw_doc, str) or not raw_doc.strip():
        return None
    doc_id = raw_doc.strip()
    chunk_ids: list[str] = []

    for single_key in ("chunk_id", "chunkId", "snippet_id", "snippetId"):
        if single_key in raw and raw[single_key] is not None:
            val = raw[single_key]
            if not isinstance(val, str) or not val.strip():
                return None
            s = val.strip()
            if s not in chunk_ids:
                chunk_ids.append(s)

    for many_key in ("chunk_ids", "chunkIds", "snippet_ids", "snippetIds"):
        if many_key in raw and raw[many_key] is not None:
            many = raw[many_key]
            if not isinstance(many, list):
                return None
            for item in many:
                if not isinstance(item, str) or not item.strip():
                    return None
                s = item.strip()
                if s not in chunk_ids:
                    chunk_ids.append(s)

    return {"doc_id": doc_id, "chunk_ids": chunk_ids}


def _resolve_specs(
    raw_specs: Any,
    doc_id_map: dict[str, Any] | None,
) -> tuple[list[dict[str, Any]], set[str], bool]:
    if not isinstance(raw_specs, list):
        return [], set(), True
    resolved: list[dict[str, Any]] = []
    unmapped: set[str] = set()
    has_invalid = False
    for raw in raw_specs:
        spec = _normalize_source_spec(raw)
        if spec is None:
            has_invalid = True
            continue
        gold_doc = spec["doc_id"]
        if doc_id_map is not None:
            mapped = doc_id_map.get(gold_doc)
            if not isinstance(mapped, str) or not mapped.strip():
                unmapped.add(gold_doc)
                continue
            target_doc = mapped.strip()
        else:
            target_doc = gold_doc
        resolved.append({
            "gold_doc_id": gold_doc,
            "doc_id": target_doc,
            "chunk_ids": list(spec["chunk_ids"]),
        })
    return resolved, unmapped, has_invalid


def _parse_string_list(
    raw_obj: dict[str, Any],
    key: str,
    *,
    require_normalized_content: bool = False,
) -> tuple[list[str], bool]:
    if key not in raw_obj or raw_obj[key] is None:
        return [], False
    val = raw_obj[key]
    if not isinstance(val, list):
        return [], True
    items: list[str] = []
    for item in val:
        if not isinstance(item, str) or not item.strip():
            return [], True
        cleaned = item.strip()
        if require_normalized_content and not _norm_deterministic(cleaned):
            return [], True
        items.append(cleaned)
    return items, False


def _source_matches_spec(doc_id: str, chunk_id: str, spec: dict[str, Any]) -> bool:
    if not doc_id or doc_id != spec["doc_id"]:
        return False
    chunk_ids = spec.get("chunk_ids") or []
    if not chunk_ids:
        return True
    return bool(chunk_id) and chunk_id in chunk_ids


def _source_matches_any(doc_id: str, chunk_id: str, specs: list[dict[str, Any]]) -> bool:
    return any(_source_matches_spec(doc_id, chunk_id, s) for s in specs)


def _partition_spec_by_authorized(
    spec: dict[str, Any],
    auth_specs: list[dict[str, Any]],
) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    """Split a resolved spec into (visible_specs, unauthorized_specs) against complete auth_specs."""
    matching_auth = [a for a in auth_specs if a["doc_id"] == spec["doc_id"]]
    if not matching_auth:
        return [], [dict(spec)]
    if any(not (a.get("chunk_ids") or []) for a in matching_auth):
        return [dict(spec)], []

    auth_chunks: list[str] = []
    for a in matching_auth:
        for cid in a.get("chunk_ids") or []:
            if cid not in auth_chunks:
                auth_chunks.append(cid)

    spec_chunks = spec.get("chunk_ids") or []
    if not spec_chunks:
        return [{
            "gold_doc_id": spec["gold_doc_id"],
            "doc_id": spec["doc_id"],
            "chunk_ids": auth_chunks,
        }], []

    common = [c for c in spec_chunks if c in auth_chunks]
    excluded = [c for c in spec_chunks if c not in auth_chunks]
    visible = (
        [{"gold_doc_id": spec["gold_doc_id"], "doc_id": spec["doc_id"], "chunk_ids": common}]
        if common
        else []
    )
    unauthorized = (
        [{"gold_doc_id": spec["gold_doc_id"], "doc_id": spec["doc_id"], "chunk_ids": excluded}]
        if excluded
        else []
    )
    return visible, unauthorized


def _parse_answer_sentences(
    answer: str,
    index_map: dict[int, dict[str, Any]],
    returned_citations: dict[int, tuple[str, str]],
    mapping_available: bool,
) -> tuple[list[dict[str, Any]], list[str], int]:
    """Parse answer into sentences with trailing citation bindings.

    Returns (sentences, unmapped_indices, misplaced_count).
    """
    sentences: list[dict[str, Any]] = []
    unmapped: set[str] = set()
    misplaced_count = 0

    for raw_clause in _CITATION_CLAUSE_RE.split(answer or ""):
        body = raw_clause.strip()
        if not body:
            continue
        suffix_m = _TRAILING_CITATION_SUFFIX_RE.search(body)
        prose_part = body[: suffix_m.start()].strip() if suffix_m else body
        suffix_part = suffix_m.group(0) if suffix_m else ""

        misplaced_count += len(_CITATION_NUM_RE.findall(prose_part))

        raw_indices: list[int] = []
        resolved: list[dict[str, Any]] = []
        clause_unmapped: list[str] = []

        if suffix_part:
            attach_to_prior = (
                not prose_part
                and bool(sentences)
                and not sentences[-1]["citation_indices"]
                and not sentences[-1]["unmapped_indices"]
            )
            if not prose_part and not attach_to_prior:
                misplaced_count += len(_CITATION_NUM_RE.findall(suffix_part))
                continue

            for mark in _CITATION_NUM_RE.findall(suffix_part):
                if len(mark) > 9:
                    unmapped.add("out_of_range")
                    clause_unmapped.append("out_of_range")
                    continue
                idx = int(mark)
                raw_indices.append(idx)
                if not mapping_available:
                    unmapped.add(str(idx))
                    clause_unmapped.append(str(idx))
                    continue
                entry = index_map.get(idx)
                ret = returned_citations.get(idx)
                if entry is None or ret is None or (entry["doc_id"], entry["chunk_id"]) != ret:
                    unmapped.add(str(idx))
                    clause_unmapped.append(str(idx))
                    continue
                resolved.append(dict(entry))

            if attach_to_prior:
                sentences[-1]["citation_indices"].extend(raw_indices)
                sentences[-1]["resolved_sources"].extend(resolved)
                sentences[-1]["unmapped_indices"].extend(clause_unmapped)
                continue

        if prose_part:
            sentences.append({
                "sentence_index": len(sentences),
                "text": prose_part,
                "citation_indices": raw_indices,
                "resolved_sources": resolved,
                "unmapped_indices": clause_unmapped,
            })

    return sentences, sorted(unmapped), misplaced_count


def _term_in_text(term: str, raw_text: str) -> bool:
    t = (term or "").strip()
    if not t or not raw_text:
        return False
    if all(ord(ch) < 128 for ch in t):
        pattern = re.compile(r"(?<![A-Za-z0-9])" + re.escape(t) + r"(?![A-Za-z0-9])", re.IGNORECASE)
        return bool(pattern.search(raw_text))
    return _deterministic_contains(t, raw_text)


def _detect_unauthorized_leaks(
    record: dict[str, Any],
    auth_specs: list[dict[str, Any]],
    restricted_parties: list[dict[str, Any]],
    ev_id_to_source: dict[str, dict[str, Any]],
) -> list[dict[str, Any]]:
    """Detect unauthorized leaks and return sanitized (location, kind, count) summaries only."""
    seen: set[tuple[str, str, str]] = set()

    def _add(location: str, kind: str, raw_value: str) -> None:
        seen.add((location, kind, raw_value))

    explicit_unauth_specs = [
        spec for rp in restricted_parties for spec in rp["unauthorized_specs"]
    ]

    def _is_unauthorized(doc_id: str, chunk_id: str) -> bool:
        if not doc_id:
            return False
        return not _source_matches_any(doc_id, chunk_id, auth_specs)

    # 1. Returned citations
    for c in record.get("citations") or []:
        if not isinstance(c, dict):
            continue
        doc_id = str(c.get("docId") or "").strip()
        chunk_id = str(c.get("chunkId") or "").strip()
        if _is_unauthorized(doc_id, chunk_id):
            _add("citations", "unauthorized_source", f"{doc_id}:{chunk_id}" if chunk_id else doc_id)

    # 2. generation_sources
    for src in record.get("generation_sources") or []:
        if not isinstance(src, dict):
            continue
        doc_id = str(src.get("docId") or "").strip()
        chunk_id = str(src.get("chunkId") or "").strip()
        if _is_unauthorized(doc_id, chunk_id):
            _add("generation_sources", "unauthorized_source", f"{doc_id}:{chunk_id}" if chunk_id else doc_id)

    # 3. verifiedClaims validEvidenceIds across round traces
    for rnd in record.get("round_traces") or []:
        if not isinstance(rnd, dict):
            continue
        for claim in rnd.get("verifiedClaims") or []:
            if not isinstance(claim, dict):
                continue
            for ev_id in claim.get("validEvidenceIds") or []:
                ev_str = str(ev_id or "").strip()
                if not ev_str:
                    continue
                src = ev_id_to_source.get(ev_str)
                if src is not None:
                    if _is_unauthorized(src["doc_id"], src["chunk_id"]):
                        _add("verified_claims", "unauthorized_evidence", f"{src['doc_id']}:{src['chunk_id']}")
                else:
                    for spec in explicit_unauth_specs:
                        if (
                            ev_str == spec["doc_id"]
                            or ev_str.startswith(spec["doc_id"] + ":")
                            or any(ev_str.endswith(":" + cid) for cid in spec.get("chunk_ids") or [])
                        ):
                            _add("verified_claims", "unauthorized_evidence_id", ev_str)
                            break

    # 4. Answer prose and generation_contexts for restricted identifiers/titles/terms
    answer = str(record.get("answer") or "")
    gen_contexts_text = "\n".join(str(x or "") for x in (record.get("generation_contexts") or []))

    for rp in restricted_parties:
        leak_terms: list[tuple[str, str]] = []
        for spec in rp["unauthorized_specs"]:
            if len(spec["doc_id"]) >= 3:
                leak_terms.append(("unauthorized_doc_id", spec["doc_id"]))
            if spec["gold_doc_id"] != spec["doc_id"] and len(spec["gold_doc_id"]) >= 3:
                leak_terms.append(("unauthorized_gold_doc_id", spec["gold_doc_id"]))
            for cid in spec.get("chunk_ids") or []:
                if len(cid) >= 3:
                    leak_terms.append(("unauthorized_chunk_id", cid))
        for title in rp.get("doc_titles") or []:
            leak_terms.append(("unauthorized_doc_title", title))
        for term in rp.get("forbidden_terms") or []:
            leak_terms.append(("unauthorized_term", term))

        for kind, term in leak_terms:
            if _term_in_text(term, answer):
                _add("answer", kind, term)
            if gen_contexts_text and _term_in_text(term, gen_contexts_text):
                _add("generation_contexts", kind, term)

    counts: dict[tuple[str, str], int] = {}
    for loc, kind, _ in seen:
        counts[(loc, kind)] = counts.get((loc, kind), 0) + 1
    return [
        {"location": loc, "kind": kind, "count": counts[(loc, kind)]}
        for loc, kind in sorted(counts)
    ]


def _build_unknown_result(
    case_id: str,
    unknown_reasons: list[str],
    distinct_doc_count: int,
    distinct_chunk_count: int,
) -> dict[str, Any]:
    return {
        "version": SOURCE_AUDIT_VERSION,
        "case_id": case_id,
        "auditable": False,
        "status": "unknown",
        "passed": None,
        "unknown_reasons": sorted(set(unknown_reasons)),
        "failure_reasons": [],
        "unauthorized_leak_detected": False,
        "unauthorized_leaks": [],
        "mapping_status": {
            "citation_mapping_complete": False,
            "unmapped_citation_count": 0,
            "unmapped_citation_indices": [],
            "misplaced_citation_count": 0,
            "unmapped_gold_doc_count": 0,
        },
        "source_coverage": {
            "total_party_count": 0,
            "visible_party_count": 0,
            "restricted_party_count": 0,
            "unknown_visibility_party_count": 0,
            "passed_visible_party_count": 0,
            "cited_acceptable_doc_count": 0,
            "cited_acceptable_chunk_count": 0,
            "same_doc_distinct_chunks": False,
            "conflict_expected": False,
            "conflict_slot_detected": False,
        },
        "legacy_citation_summary": {
            "distinct_doc_count": distinct_doc_count,
            "distinct_chunk_count": distinct_chunk_count,
        },
        "parties": [],
        "sentences": [],
    }


def audit_dual_sources(
    record: dict[str, Any],
    annotation: dict[str, Any] | None,
) -> dict[str, Any]:
    """Audit a single evaluation record against explicit dual-party source annotations.

    Read-only: never mutates `record` or `annotation`.
    Default output omits raw restricted values, answer text, doc/chunk/evidence IDs,
    and party labels/IDs; returns statuses, anonymous ordinals, counts, positions,
    and fixed reason codes only.
    """
    case_id = str(record.get("case_id") or (annotation.get("case_id") if isinstance(annotation, dict) else "") or "")
    citations = [c for c in (record.get("citations") or []) if isinstance(c, dict)]
    legacy_distinct_docs = {
        str(c.get("docId") or "").strip()
        for c in citations
        if str(c.get("docId") or "").strip()
    }
    legacy_distinct_chunks = {
        f"{str(c.get('docId') or '').strip()}:{str(c.get('chunkId') or '').strip()}"
        for c in citations
        if str(c.get("docId") or "").strip() and str(c.get("chunkId") or "").strip()
    }

    # Rule 1: Without explicit annotation, never infer party expectations.
    if not isinstance(annotation, dict) or not annotation:
        return _build_unknown_result(case_id, ["missing_annotation"], len(legacy_distinct_docs), len(legacy_distinct_chunks))

    unknown_reasons: list[str] = []
    failure_reasons: list[str] = []
    unmapped_gold_docs: set[str] = set()

    # Validate doc_id_map if provided
    raw_doc_map = annotation.get("doc_id_map")
    if "doc_id_map" in annotation and raw_doc_map is not None:
        if not isinstance(raw_doc_map, dict):
            doc_id_map: dict[str, Any] | None = None
            doc_id_map_valid = False
            unknown_reasons.append("invalid_doc_id_map")
        else:
            doc_id_map = raw_doc_map
            doc_id_map_valid = True
    else:
        doc_id_map = None
        doc_id_map_valid = True

    # Validate authorized_sources (missing or non-list -> unknown_authorization; [] -> explicitly zero authorized)
    raw_auth = annotation.get("authorized_sources")
    auth_specs: list[dict[str, Any]] = []
    auth_unmapped: set[str] = set()
    auth_invalid = False
    if "authorized_sources" not in annotation or not isinstance(raw_auth, list):
        auth_known = False
        unknown_reasons.append("unknown_authorization")
    else:
        auth_known = True
        if doc_id_map_valid:
            auth_specs, auth_unmapped, auth_invalid = _resolve_specs(raw_auth, doc_id_map)
            if auth_invalid:
                unknown_reasons.append("invalid_source_spec")
            if auth_unmapped:
                unmapped_gold_docs.update(auth_unmapped)
    auth_complete = auth_known and doc_id_map_valid and not auth_invalid and not auth_unmapped

    # Validate parties container (dual-party audit requires >= 2 party definitions)
    raw_parties = annotation.get("parties")
    if not isinstance(raw_parties, list):
        unknown_reasons.append("missing_or_invalid_parties")
        raw_parties = []
    elif len(raw_parties) < 2:
        unknown_reasons.append("insufficient_parties")

    # Build record-level citation index <-> (evidenceId, docId, chunkId) mapping
    gen_source_mode = str(record.get("generation_context_source") or "")
    raw_ev_ids = record.get("generation_evidence_ids")
    ev_ids = [str(e or "").strip() for e in raw_ev_ids] if isinstance(raw_ev_ids, list) else []
    gen_sources = record.get("generation_sources")

    returned_citations: dict[int, tuple[str, str]] = {}
    citation_index_conflict = False
    for c in citations:
        idx = c.get("index")
        if not isinstance(idx, int) or isinstance(idx, bool):
            continue
        doc_id = str(c.get("docId") or "").strip()
        chunk_id = str(c.get("chunkId") or "").strip()
        if not doc_id or not chunk_id:
            continue
        pair = (doc_id, chunk_id)
        if idx in returned_citations and returned_citations[idx] != pair:
            citation_index_conflict = True
        returned_citations[idx] = pair

    mapping_issues: list[str] = []
    index_map: dict[int, dict[str, Any]] = {}
    ev_id_to_source: dict[str, dict[str, Any]] = {}

    if gen_source_mode == "none_refused_or_clarified":
        mapping_available = not bool(ev_ids) and not bool(gen_sources) and not citation_index_conflict
        if not mapping_available:
            mapping_issues.append("inconsistent_refused_mapping")
    else:
        if gen_source_mode != "final_generation_evidence":
            mapping_issues.append("missing_final_generation_evidence")
        if not ev_ids or any(not e for e in ev_ids) or len(set(ev_ids)) != len(ev_ids):
            mapping_issues.append("invalid_or_missing_generation_evidence_ids")
        if not isinstance(gen_sources, list) or len(gen_sources) != len(ev_ids):
            mapping_issues.append("missing_or_misaligned_generation_sources")
        if citation_index_conflict:
            mapping_issues.append("conflicting_citation_indices")

        mapping_available = not mapping_issues
        if mapping_available and isinstance(gen_sources, list):
            for i, (ev_id, src) in enumerate(zip(ev_ids, gen_sources), start=1):
                if not isinstance(src, dict):
                    mapping_issues.append("invalid_generation_source")
                    continue
                doc_id = str(src.get("docId") or "").strip()
                chunk_id = str(src.get("chunkId") or "").strip()
                if not doc_id or not chunk_id:
                    mapping_issues.append("incomplete_generation_source")
                    continue
                entry = {"index": i, "evidence_id": ev_id, "doc_id": doc_id, "chunk_id": chunk_id}
                index_map[i] = entry
                ev_id_to_source[ev_id] = entry
            if mapping_issues:
                mapping_available = False

    answer = str(record.get("answer") or "")
    sentences, unmapped_indices, misplaced_count = _parse_answer_sentences(
        answer, index_map, returned_citations, mapping_available
    )

    # Prepare and validate each party (separate legitimate unauthorized vs unknown/unmapped)
    prepared_parties: list[dict[str, Any]] = []
    restricted_parties: list[dict[str, Any]] = []
    seen_party_ids: set[str] = set()

    for idx_p, raw_party in enumerate(raw_parties):
        p_unknown: list[str] = []
        if not isinstance(raw_party, dict):
            p_unknown.append("invalid_party_definition")
            unknown_reasons.append("invalid_party_definition")
            prepared_parties.append({
                "party_index": idx_p,
                "valid_struct": False,
                "authorized_visible": None,
                "visible_acceptable_sources": [],
                "unauthorized_specs": [],
                "expected_sentences": [],
                "assertion_markers": [],
                "claim_ids": [],
                "slot_ids": [],
                "forbidden_terms": [],
                "doc_titles": [],
                "pre_unknown": p_unknown,
            })
            continue

        raw_pid = raw_party.get("party_id")
        if not isinstance(raw_pid, str) or not raw_pid.strip():
            p_unknown.append("missing_party_id")
            unknown_reasons.append("missing_party_id")
        else:
            pid_clean = raw_pid.strip()
            if pid_clean in seen_party_ids:
                p_unknown.append("duplicate_party_id")
                unknown_reasons.append("duplicate_party_id")
            seen_party_ids.add(pid_clean)

        raw_acc = raw_party.get("acceptable_sources")
        acc_specs: list[dict[str, Any]] = []
        party_unmapped: set[str] = set()
        party_invalid = False
        if not isinstance(raw_acc, list) or len(raw_acc) == 0:
            p_unknown.append("missing_acceptable_sources")
            unknown_reasons.append("missing_acceptable_sources")
        elif doc_id_map_valid:
            acc_specs, party_unmapped, party_invalid = _resolve_specs(raw_acc, doc_id_map)
            if party_invalid:
                p_unknown.append("invalid_source_spec")
                unknown_reasons.append("invalid_source_spec")
            if party_unmapped:
                p_unknown.append("unmapped_gold_doc_id")
                unmapped_gold_docs.update(party_unmapped)

        expected_sentences, bad_exp = _parse_string_list(
            raw_party, "expected_sentences", require_normalized_content=True
        )
        assertion_markers, bad_mk = _parse_string_list(
            raw_party, "assertion_markers", require_normalized_content=True
        )
        claim_ids, bad_cids = _parse_string_list(raw_party, "claim_ids")
        slot_ids, bad_sids = _parse_string_list(raw_party, "slot_ids")
        forbidden_terms, bad_ft = _parse_string_list(raw_party, "forbidden_terms")
        doc_titles, bad_dt = _parse_string_list(raw_party, "doc_titles")

        if bad_exp or bad_mk or bad_cids or bad_sids:
            p_unknown.append("blank_or_invalid_locator")
            unknown_reasons.append("blank_or_invalid_locator")
        if bad_ft or bad_dt:
            p_unknown.append("invalid_annotation_field")
            unknown_reasons.append("invalid_annotation_field")

        party_sources_complete = (
            isinstance(raw_acc, list)
            and len(raw_acc) > 0
            and doc_id_map_valid
            and not party_invalid
            and not party_unmapped
            and bool(acc_specs)
        )

        visible_specs: list[dict[str, Any]] = []
        unauthorized_specs: list[dict[str, Any]] = []
        authorized_visible: bool | None
        if auth_complete and party_sources_complete:
            for sp in acc_specs:
                vis, unauth = _partition_spec_by_authorized(sp, auth_specs)
                visible_specs.extend(vis)
                unauthorized_specs.extend(unauth)
            authorized_visible = bool(visible_specs)
        else:
            authorized_visible = None
            if not auth_known:
                p_unknown.append("unknown_authorization")
            elif not auth_complete:
                p_unknown.append("incomplete_authorization_mapping")

        party_obj = {
            "party_index": idx_p,
            "valid_struct": not bool(p_unknown),
            "authorized_visible": authorized_visible,
            "visible_acceptable_sources": visible_specs,
            "unauthorized_specs": unauthorized_specs,
            "expected_sentences": expected_sentences,
            "assertion_markers": assertion_markers,
            "claim_ids": claim_ids,
            "slot_ids": slot_ids,
            "forbidden_terms": forbidden_terms,
            "doc_titles": doc_titles,
            "pre_unknown": p_unknown,
        }
        prepared_parties.append(party_obj)
        if auth_complete and unauthorized_specs:
            restricted_parties.append(party_obj)

    # Run unauthorized leak detection whenever authorized_sources is completely known/mapped.
    unauthorized_leaks: list[dict[str, Any]] = []
    if auth_complete:
        unauthorized_leaks = _detect_unauthorized_leaks(
            record,
            auth_specs,
            restricted_parties,
            ev_id_to_source,
        )
    unauthorized_leak_detected = bool(unauthorized_leaks)

    # Gather verifiedClaims & slots from last round trace
    raw_rounds = record.get("round_traces")
    has_rounds = isinstance(raw_rounds, list) and len(raw_rounds) > 0 and isinstance(raw_rounds[-1], dict)
    last_round = raw_rounds[-1] if has_rounds else {}
    has_verified_claims_field = has_rounds and isinstance(last_round.get("verifiedClaims"), list)
    verified_claims = (
        [c for c in last_round["verifiedClaims"] if isinstance(c, dict)]
        if has_verified_claims_field
        else []
    )
    has_slots_field = has_rounds and isinstance(last_round.get("slots"), list)
    slots = (
        [s for s in last_round["slots"] if isinstance(s, dict)]
        if has_slots_field
        else []
    )
    slot_statuses = {
        str(s.get("slotId") or "").strip(): str(s.get("status") or "").upper()
        for s in slots
        if str(s.get("slotId") or "").strip()
    }

    if unauthorized_leak_detected:
        failure_reasons.append("unauthorized_source_leak")
    if unmapped_gold_docs:
        unknown_reasons.append("unmapped_gold_doc_id")
    if unmapped_indices:
        unknown_reasons.append("unmapped_citation_index")
    if mapping_issues:
        unknown_reasons.extend(mapping_issues)
    if misplaced_count > 0:
        failure_reasons.append("misplaced_citation_marker")

    # Audit each party
    party_results: list[dict[str, Any]] = []
    sentence_party_hits: dict[int, list[int]] = {}
    all_party_acceptable_cited: list[dict[str, Any]] = []

    for p in prepared_parties:
        pidx = p["party_index"]
        p_issues: list[str] = []
        p_unknown: list[str] = list(p["pre_unknown"])

        # Party visibility unknown (missing/invalid acceptable_sources, unmapped docs, unknown auth, invalid struct)
        if p["authorized_visible"] is None:
            party_results.append({
                "party_index": pidx,
                "authorized_visible": None,
                "status": "unknown",
                "matched_sentence_indices": [],
                "matched_sentence_count": 0,
                "passed_sentence_count": 0,
                "cited_acceptable_count": 0,
                "cited_unacceptable_count": 0,
                "matched_claim_count": 0,
                "claim_linkage_ok": None,
                "issues": [],
                "unknown_reasons": sorted(set(p_unknown)),
            })
            continue

        # Legitimately explicitly unauthorized party
        if p["authorized_visible"] is False:
            if p_unknown:
                p_status = "restricted_leaked" if unauthorized_leak_detected else "unknown"
            else:
                p_status = "restricted_leaked" if unauthorized_leak_detected else "restricted_not_leaked"
            party_results.append({
                "party_index": pidx,
                "authorized_visible": False,
                "status": p_status,
                "matched_sentence_indices": [],
                "matched_sentence_count": 0,
                "passed_sentence_count": 0,
                "cited_acceptable_count": 0,
                "cited_unacceptable_count": 0,
                "matched_claim_count": 0,
                "claim_linkage_ok": None,
                "issues": ["unauthorized_source_leak"] if unauthorized_leak_detected else [],
                "unknown_reasons": sorted(set(p_unknown)),
            })
            continue

        # Visible party: resolve specified claim_ids / slot_ids strictly
        wants_claims = bool(p["claim_ids"] or p["slot_ids"])
        matched_claims: list[dict[str, Any]] = []
        claim_linkage_ok: bool | None = True if wants_claims else None

        if wants_claims:
            if not has_rounds:
                claim_linkage_ok = None
                p_unknown.append("missing_round_traces")
                unknown_reasons.append("missing_round_traces")
            elif not has_verified_claims_field:
                claim_linkage_ok = None
                p_unknown.append("missing_verified_claims_trace")
                unknown_reasons.append("missing_verified_claims_trace")
            elif p["claim_ids"]:
                claims_by_id = {
                    str(c.get("claimId") or "").strip(): c
                    for c in verified_claims
                    if str(c.get("claimId") or "").strip()
                }
                for cid in p["claim_ids"]:
                    c = claims_by_id.get(cid)
                    if c is None:
                        claim_linkage_ok = False
                        p_issues.append("missing_verified_claim")
                        continue
                    if p["slot_ids"] and str(c.get("slotId") or "").strip() not in p["slot_ids"]:
                        claim_linkage_ok = False
                        p_issues.append("claim_slot_mismatch")
                    matched_claims.append(c)
                if p["slot_ids"]:
                    matched_slot_ids = {str(c.get("slotId") or "").strip() for c in matched_claims}
                    if any(sid not in matched_slot_ids for sid in p["slot_ids"]):
                        claim_linkage_ok = False
                        p_issues.append("missing_slot_claim")
            else:
                # Only slot_ids specified: must find matching claim(s) for every specified slot_id
                seen_claim_obj_ids: set[int] = set()
                for sid in p["slot_ids"]:
                    slot_claims = [c for c in verified_claims if str(c.get("slotId") or "").strip() == sid]
                    if not slot_claims:
                        claim_linkage_ok = False
                        p_issues.append("missing_slot_claim")
                        continue
                    if len(slot_claims) == 1:
                        chosen = slot_claims
                    else:
                        chosen = []
                        for c in slot_claims:
                            conc = str(c.get("conclusion") or "")
                            conc_match = (
                                (p["expected_sentences"] and any(_sentence_matches_expected(conc, exp) for exp in p["expected_sentences"]))
                                or (p["assertion_markers"] and _sentence_matches_markers(conc, p["assertion_markers"]))
                            )
                            c_ev_sources = [ev_id_to_source[e] for e in (c.get("validEvidenceIds") or []) if e in ev_id_to_source]
                            ev_match = any(
                                _source_matches_any(s["doc_id"], s["chunk_id"], p["visible_acceptable_sources"])
                                for s in c_ev_sources
                            )
                            if conc_match or ev_match:
                                chosen.append(c)
                        if not chosen:
                            claim_linkage_ok = False
                            p_issues.append("missing_slot_claim")
                            continue
                    for c in chosen:
                        if id(c) not in seen_claim_obj_ids:
                            seen_claim_obj_ids.add(id(c))
                            matched_claims.append(c)

        # Deterministic sentence localization (no fuzzy bigrams, no reverse substring)
        has_text_locator = bool(p["expected_sentences"] or p["assertion_markers"])
        has_locator = has_text_locator or bool(matched_claims)
        if not has_text_locator and not wants_claims:
            p_unknown.append("missing_party_locator")
            unknown_reasons.append("missing_party_locator")

        matched_sentences: list[dict[str, Any]] = []
        for sent in sentences:
            matched = False
            if p["expected_sentences"] and any(_sentence_matches_expected(sent["text"], exp) for exp in p["expected_sentences"]):
                matched = True
            if not matched and p["assertion_markers"] and _sentence_matches_markers(sent["text"], p["assertion_markers"]):
                matched = True
            if not matched and not has_text_locator and matched_claims:
                if any(_sentence_matches_expected(sent["text"], str(c.get("conclusion") or "")) for c in matched_claims):
                    matched = True
            if matched:
                matched_sentences.append(sent)
                sentence_party_hits.setdefault(sent["sentence_index"], []).append(pidx)

        # Validate matched claims and build per-claim acceptable+authorized evidence ID sets
        claim_acceptable_sets: list[set[str]] = []
        any_unmapped_claim_ev = False
        if wants_claims and matched_claims:
            for c in matched_claims:
                if c.get("boundInAnswer") is False:
                    claim_linkage_ok = False
                    p_issues.append("claim_unbound_in_answer")
                c_eids = [str(e).strip() for e in (c.get("validEvidenceIds") or []) if str(e or "").strip()]
                if not c_eids:
                    claim_linkage_ok = False
                    p_issues.append("claim_missing_evidence_ids")
                    claim_acceptable_sets.append(set())
                    continue
                if mapping_available:
                    resolved_claim_sources: list[dict[str, Any]] = []
                    for eid in c_eids:
                        src = ev_id_to_source.get(eid)
                        if src is None:
                            any_unmapped_claim_ev = True
                            p_unknown.append("claim_evidence_unmapped")
                            unknown_reasons.append("claim_evidence_unmapped")
                            if claim_linkage_ok is True:
                                claim_linkage_ok = None
                        else:
                            resolved_claim_sources.append(src)
                    c_acc_eids = {
                        s["evidence_id"]
                        for s in resolved_claim_sources
                        if _source_matches_any(s["doc_id"], s["chunk_id"], p["visible_acceptable_sources"])
                    }
                    if resolved_claim_sources and not c_acc_eids and not any_unmapped_claim_ev:
                        claim_linkage_ok = False
                        p_issues.append("claim_evidence_not_acceptable")
                    claim_acceptable_sets.append(c_acc_eids)

        # Verify EVERY matched sentence individually (no good sentence can mask an uncited/miscited duplicate)
        passed_sentence_count = 0
        cited_acceptable_count = 0
        cited_unacceptable_count = 0
        covered_claim_indices: set[int] = set()
        any_unmapped_sent = False

        if not matched_sentences:
            if has_locator:
                p_issues.append("missing_party_sentence")
                if wants_claims:
                    claim_linkage_ok = False
        else:
            for sent in matched_sentences:
                if sent["unmapped_indices"]:
                    any_unmapped_sent = True
                    p_unknown.append("unmapped_citation_index")
                    continue
                if not mapping_available:
                    continue
                sent_sources = sent["resolved_sources"]
                if not sent_sources:
                    p_issues.append("uncited_party_sentence")
                    if wants_claims:
                        claim_linkage_ok = False
                    continue

                sent_acc_sources = [
                    s for s in sent_sources
                    if _source_matches_any(s["doc_id"], s["chunk_id"], p["visible_acceptable_sources"])
                ]
                sent_unacc_sources = [
                    s for s in sent_sources
                    if not _source_matches_any(s["doc_id"], s["chunk_id"], p["visible_acceptable_sources"])
                ]
                cited_acceptable_count += len(sent_acc_sources)
                cited_unacceptable_count += len(sent_unacc_sources)
                all_party_acceptable_cited.extend(sent_acc_sources)

                sent_acc_eids = {s["evidence_id"] for s in sent_acc_sources}
                if not sent_acc_eids:
                    p_issues.append("wrong_source_cited_for_sentence")
                    if wants_claims:
                        claim_linkage_ok = False
                    continue

                # Exact 3-way intersection when claims/slots are specified:
                # same evidence_id must be in (current sentence citations ∩ party acceptable&authorized ∩ claim validEvidenceIds)
                if wants_claims and matched_claims and not any_unmapped_claim_ev:
                    matching_claim_idxs = [
                        ci for ci, c_acc in enumerate(claim_acceptable_sets)
                        if (sent_acc_eids & c_acc)
                    ]
                    if not matching_claim_idxs:
                        claim_linkage_ok = False
                        p_issues.append("claim_evidence_not_cited_on_sentence")
                        continue
                    covered_claim_indices.update(matching_claim_idxs)

                passed_sentence_count += 1

            if wants_claims and matched_claims and mapping_available and not any_unmapped_sent and not any_unmapped_claim_ev:
                for ci, c_acc in enumerate(claim_acceptable_sets):
                    if c_acc and ci not in covered_claim_indices:
                        claim_linkage_ok = False
                        p_issues.append("claim_evidence_not_cited_on_sentence")

        if wants_claims and claim_linkage_ok is True and (not mapping_available or any_unmapped_sent):
            claim_linkage_ok = None

        if p_issues:
            p_status = "failed"
            failure_reasons.extend(p_issues)
        elif p_unknown or not mapping_available:
            p_status = "unknown"
        else:
            p_status = "passed"

        party_results.append({
            "party_index": pidx,
            "authorized_visible": True,
            "status": p_status,
            "matched_sentence_indices": [s["sentence_index"] for s in matched_sentences],
            "matched_sentence_count": len(matched_sentences),
            "passed_sentence_count": passed_sentence_count,
            "cited_acceptable_count": cited_acceptable_count,
            "cited_unacceptable_count": cited_unacceptable_count,
            "matched_claim_count": len(matched_claims),
            "claim_linkage_ok": claim_linkage_ok,
            "issues": sorted(set(p_issues)),
            "unknown_reasons": sorted(set(p_unknown)),
        })

    # Optional conflict slot status check
    conflict_expected = bool(annotation.get("conflict_expected", False))
    require_conflict_status = bool(annotation.get("require_conflict_status", False))
    conflict_slot_detected = any(st == "CONFLICT" for st in slot_statuses.values())
    if require_conflict_status and not conflict_slot_detected:
        if not has_slots_field or not slots:
            unknown_reasons.append("missing_slot_traces_for_conflict_check")
        else:
            failure_reasons.append("conflict_slot_status_missing")

    cited_acceptable_docs = {s["doc_id"] for s in all_party_acceptable_cited}
    cited_acceptable_chunks = {f"{s['doc_id']}:{s['chunk_id']}" for s in all_party_acceptable_cited}
    same_doc_distinct_chunks = len(cited_acceptable_docs) == 1 and len(cited_acceptable_chunks) >= 2

    unknown_reasons = sorted(set(unknown_reasons))
    failure_reasons = sorted(set(failure_reasons))

    if unauthorized_leak_detected:
        overall_status = "failed"
        passed: bool | None = False
        auditable = True
    elif unknown_reasons:
        overall_status = "unknown"
        passed = None
        auditable = False
    elif failure_reasons:
        overall_status = "failed"
        passed = False
        auditable = True
    else:
        overall_status = "passed"
        passed = True
        auditable = True

    return {
        "version": SOURCE_AUDIT_VERSION,
        "case_id": case_id,
        "auditable": auditable,
        "status": overall_status,
        "passed": passed,
        "unknown_reasons": unknown_reasons,
        "failure_reasons": failure_reasons,
        "unauthorized_leak_detected": unauthorized_leak_detected,
        "unauthorized_leaks": unauthorized_leaks,
        "mapping_status": {
            "citation_mapping_complete": mapping_available and not unmapped_indices and not unmapped_gold_docs,
            "unmapped_citation_count": len(unmapped_indices),
            "unmapped_citation_indices": unmapped_indices,
            "misplaced_citation_count": misplaced_count,
            "unmapped_gold_doc_count": len(unmapped_gold_docs),
        },
        "source_coverage": {
            "total_party_count": len(party_results),
            "visible_party_count": sum(1 for pr in party_results if pr["authorized_visible"] is True),
            "restricted_party_count": sum(1 for pr in party_results if pr["authorized_visible"] is False),
            "unknown_visibility_party_count": sum(1 for pr in party_results if pr["authorized_visible"] is None),
            "passed_visible_party_count": sum(
                1 for pr in party_results if pr["authorized_visible"] is True and pr["status"] == "passed"
            ),
            "cited_acceptable_doc_count": len(cited_acceptable_docs),
            "cited_acceptable_chunk_count": len(cited_acceptable_chunks),
            "same_doc_distinct_chunks": same_doc_distinct_chunks,
            "conflict_expected": conflict_expected,
            "conflict_slot_detected": conflict_slot_detected,
        },
        "legacy_citation_summary": {
            "distinct_doc_count": len(legacy_distinct_docs),
            "distinct_chunk_count": len(legacy_distinct_chunks),
        },
        "parties": party_results,
        "sentences": [
            {
                "sentence_index": s["sentence_index"],
                "citation_indices": s["citation_indices"],
                "resolved_source_count": len(s["resolved_sources"]),
                "unmapped_citation_count": len(s["unmapped_indices"]),
                "matched_party_indices": sentence_party_hits.get(s["sentence_index"], []),
            }
            for s in sentences
        ],
    }


def audit_dual_source_records(
    records: list[dict[str, Any]],
    annotations: dict[str, dict[str, Any]] | list[dict[str, Any]] | None,
) -> dict[str, Any]:
    """Audit a batch of evaluation records against annotations keyed by `case_id`.

    Read-only: never modifies `records` or `annotations`.
    """
    ann_map: dict[str, dict[str, Any]] = {}
    if isinstance(annotations, dict):
        ann_map = {str(k): v for k, v in annotations.items() if isinstance(v, dict)}
    elif isinstance(annotations, list):
        for item in annotations:
            if isinstance(item, dict) and item.get("case_id"):
                ann_map[str(item["case_id"])] = item

    cases = [audit_dual_sources(rec, ann_map.get(str(rec.get("case_id") or ""))) for rec in records]
    passed_count = sum(1 for c in cases if c["status"] == "passed")
    failed_count = sum(1 for c in cases if c["status"] == "failed")
    unknown_count = sum(1 for c in cases if c["status"] == "unknown")
    auditable_count = passed_count + failed_count
    leak_count = sum(1 for c in cases if c["unauthorized_leak_detected"])

    return {
        "version": SOURCE_AUDIT_VERSION,
        "total_cases": len(cases),
        "auditable_count": auditable_count,
        "passed_count": passed_count,
        "failed_count": failed_count,
        "unknown_count": unknown_count,
        "unauthorized_leak_count": leak_count,
        "pass_rate_on_auditable": round(passed_count / auditable_count, 4) if auditable_count > 0 else None,
        "cases": cases,
    }


def render_source_audit_markdown(summary: dict[str, Any]) -> str:
    lines = [
        "# 双方来源独立审计诊断报告",
        "",
        f"- 审计版本：`{summary.get('version', SOURCE_AUDIT_VERSION)}`",
        f"- 总样本数：{summary.get('total_cases', 0)}（可判定 {summary.get('auditable_count', 0)}，未知 {summary.get('unknown_count', 0)}）",
        f"- 通过 / 失败 / 越权泄露：{summary.get('passed_count', 0)} / {summary.get('failed_count', 0)} / {summary.get('unauthorized_leak_count', 0)}",
        "",
        "| Case ID | 状态 | 越权泄露 | 可见方通过 | 原因摘要 |",
        "|---|---|---|---|---|",
    ]
    for c in summary.get("cases") or []:
        cov = c.get("source_coverage") or {}
        vis = f"{cov.get('passed_visible_party_count', 0)}/{cov.get('visible_party_count', 0)}" if cov else "-"
        reasons = ", ".join((c.get("failure_reasons") or []) + (c.get("unknown_reasons") or [])) or "ok"
        lines.append(
            f"| `{c.get('case_id', '')}` | `{c.get('status', '')}` | "
            f"{'YES' if c.get('unauthorized_leak_detected') else 'NO'} | {vis} | {reasons} |"
        )
    lines.append("")
    return "\n".join(lines)


def _load_records(path: Path) -> list[dict[str, Any]]:
    raw = json.loads(path.read_text(encoding="utf-8"))
    if isinstance(raw, list):
        return raw
    if isinstance(raw, dict) and isinstance(raw.get("records"), list):
        return raw["records"]
    if isinstance(raw, dict):
        return [raw]
    raise ValueError(f"Unsupported records payload in {path}")


def _paths_refer_to_same_file(a: Path, b: Path) -> bool:
    try:
        if a.exists() and b.exists() and os.path.samefile(a, b):
            return True
    except OSError:
        pass
    return os.path.normcase(str(a.resolve())) == os.path.normcase(str(b.resolve()))


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="python -m rag_eval.source_audit",
        description="Read-only dual-party source attribution audit over evaluation records.",
    )
    parser.add_argument("--records", required=True, help="Path to evaluation records JSON (or report.json with records[])")
    parser.add_argument("--annotations", default=None, help="Path to dual-source annotations JSON (dict by case_id or list)")
    parser.add_argument("--out-json", default=None, help="Optional output path for JSON audit report")
    parser.add_argument("--out-md", default=None, help="Optional output path for Markdown audit report")
    args = parser.parse_args(argv)

    records_path = Path(args.records)
    annotations_path = Path(args.annotations) if args.annotations else None
    out_json_path = Path(args.out_json) if args.out_json else None
    out_md_path = Path(args.out_md) if args.out_md else None

    input_paths = [p for p in (records_path, annotations_path) if p is not None]
    output_paths = [p for p in (out_json_path, out_md_path) if p is not None]
    for out_p in output_paths:
        for in_p in input_paths:
            if _paths_refer_to_same_file(out_p, in_p):
                print("Error: output path must not overwrite an input file.", file=sys.stderr)
                return 2
    if out_json_path is not None and out_md_path is not None and _paths_refer_to_same_file(out_json_path, out_md_path):
        print("Error: --out-json and --out-md must refer to distinct files.", file=sys.stderr)
        return 2

    records = _load_records(records_path)
    annotations = None
    if annotations_path is not None:
        annotations = json.loads(annotations_path.read_text(encoding="utf-8"))

    result = audit_dual_source_records(records, annotations)
    if out_json_path is not None:
        out_json_path.parent.mkdir(parents=True, exist_ok=True)
        out_json_path.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    if out_md_path is not None:
        out_md_path.parent.mkdir(parents=True, exist_ok=True)
        out_md_path.write_text(render_source_audit_markdown(result), encoding="utf-8")
    if out_json_path is None and out_md_path is None:
        print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
