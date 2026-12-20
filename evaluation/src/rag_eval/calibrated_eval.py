"""Comparable v2 calibrated evaluation & offline historical replay.

Preserves all legacy scores and original reports untouched, while computing and rendering a
dedicated v2 calibrated evaluation block (JSON + Markdown) implementing four principled calibrations:
  1. Pure clarification cannot receive full score when a normal answer is expected; distinguish
     evidence coverage (`evidence_coverage`) from sub-question handling completion
     (`subquestion_handling_rate`), crediting missing-evidence disclosures only when genuinely
     justified and explicitly addressed rather than giving blanket full credit.
  2. Conditional `tool_correctness` credit when all slots are satisfied with round-1 evidence and
     no rewrite was needed.
  3. Distinguish verified candidate claims from actual required assertions (never deducting points
     solely because an extra verified candidate was not emitted) and list multi-subject citation
     omissions separately.
  4. Audit gold-document reachability against the actual corpus manifest (e.g., ARCHIVED or ACL
     restrictions) without expanding permissions or narrowing retrieval per question, while
     preserving all raw/original scores alongside reachable-only summaries.
"""
from __future__ import annotations

import copy
import json
import math
import re
from pathlib import Path
from typing import Any

from .adapters.deepeval_adapter import (
    METRIC_RULES_VERSION,
    _PARTIAL_REF_NO_EVIDENCE_MARKERS,
    evaluate_citation_validity,
    evaluate_conflict_and_clarification,
    evaluate_slot_coverage,
    evaluate_task_completion,
    evaluate_termination_reason,
    evaluate_tool_correctness,
    has_actual_clarification_behavior,
    reconstruct_eval_inputs_from_record,
)

CALIBRATED_EVAL_VERSION = "eval-v2.0.0"

_SENT_BOUNDARY_RE = re.compile(r"[。！？!?\n]+")
_CLAUSE_BOUNDARY_RE = re.compile(r"[。！？!?；;\n]+")
_CITATION_CLAUSE_RE = re.compile(r"(?:[。．！？!?；;\n]|(?<!\d)\.(?!\d))+")
_TRAILING_CITATION_SUFFIX_RE = re.compile(r"(?:[ \t]*\[\d+\])+[ \t]*\Z")
_CITATION_NUM_RE = re.compile(r"\[(\d+)\]")
_ROLE_NAME_RE = re.compile(r"^[A-Za-z0-9_-]{1,64}\Z")
_NON_ALNUM_CJK_RE = re.compile(r"[^\u4e00-\u9fffA-Za-z0-9]+")
_ASCII_TOKEN_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9_-]{1,}")
_NUMERIC_UNIT_FACT_RE = re.compile(
    r"(?<![vV\d])(\d+(?:\.\d+)?)\s*(天|小时|工作日|分钟|个月|年|元|%|折|件|次|寸|dB|kg|g|ml|cm|mm|GB|TB|MB)"
)

_MISSING_EVIDENCE_ACK_MARKERS = (
    "未找到",
    "未提及",
    "无相关",
    "无依据",
    "未说明",
    "未规定",
    "没有相关",
    "不包含",
    "未涉及",
    "无法确认",
    "无法确定",
    "缺少",
    "无法计算",
    "未提供",
    "暂无",
    "查无",
    "无证据",
    "证据不足",
    "没有找到",
)

_PARTIAL_MISSING_TERMINATIONS = frozenset({
    "no_new_evidence",
    "no_substantive_progress",
    "no_rewritable_gap",
})

_GENERIC_SLOT_PHRASES = (
    "是多少",
    "是什么",
    "有哪些",
    "是多久",
    "有没有",
    "是否",
    "什么",
    "多少",
    "如何",
    "怎么",
    "怎样",
    "有无",
    "哪些",
    "哪几",
    "以及",
    "关于",
    "如果",
    "能否",
    "可以",
    "应该",
    "需要",
    "属于",
    "包括",
    "相关",
    "具体",
    "方式",
    "计算",
    "情况",
    "问题",
    "标准",
    "的是",
    "上限",
    "金额",
    "元",
)

_LEADING_BOILERPLATE_RE = re.compile(r"^(?:请问|关于|对于|在|现行|该|本|此)+")
_SUBJECT_PREFIX_RE = re.compile(
    r"^(.{2,28}?)(?:的|在|是否|有没有|有无|能否|可否|是|为|有|与|和|对)"
)


def _mean(values: list[float]) -> float | None:
    return round(sum(values) / len(values), 4) if values else None


def _norm_text(text: str) -> str:
    return _NON_ALNUM_CJK_RE.sub("", (text or "").lower())


def _char_bigrams(text: str) -> set[str]:
    norm = _norm_text(text)
    if len(norm) < 2:
        return {norm} if norm else set()
    return {norm[i : i + 2] for i in range(len(norm) - 1)}


def _strip_generic_slot_words(text: str) -> str:
    cleaned = text or ""
    for phrase in _GENERIC_SLOT_PHRASES:
        cleaned = cleaned.replace(phrase, " ")
    return cleaned


def validate_corpus_manifest(corpus_manifest: Any) -> dict[str, Any]:
    """Validate an explicitly provided corpus manifest structure, raising ValueError if invalid."""
    if not isinstance(corpus_manifest, dict):
        raise ValueError("Invalid corpus manifest: expected a JSON object (dict)")
    docs = corpus_manifest.get("documents")
    if not isinstance(docs, list):
        raise ValueError("Invalid corpus manifest: missing or non-list 'documents' field")
    for idx, doc in enumerate(docs):
        if not isinstance(doc, dict):
            raise ValueError(f"Invalid corpus manifest: documents[{idx}] must be a dict")
        doc_id = doc.get("doc_id")
        if not isinstance(doc_id, str) or not doc_id.strip():
            raise ValueError(f"Invalid corpus manifest: documents[{idx}] missing non-empty string 'doc_id'")
        dept = doc.get("department")
        if dept is not None and not isinstance(dept, str):
            raise ValueError(f"Invalid corpus manifest: documents[{idx}].department must be a string or null")
        roles = doc.get("access_roles")
        if roles is not None and (not isinstance(roles, list) or not all(isinstance(r, str) for r in roles)):
            raise ValueError(f"Invalid corpus manifest: documents[{idx}].access_roles must be a list of strings or null")
        status = doc.get("status")
        if status is not None and not isinstance(status, str):
            raise ValueError(f"Invalid corpus manifest: documents[{idx}].status must be a string or null")
    return corpus_manifest


def load_corpus_manifest(
    repo_root: Path,
    corpus_ref: str | Path,
    *,
    strict: bool = False,
) -> dict[str, Any] | None:
    """Load corpus manifest.json from a corpus directory path or corpus version name.

    When `strict=True` (e.g., an explicitly supplied CLI `--corpus-manifest`), missing files,
    malformed JSON, or invalid manifest schemas raise FileNotFoundError/ValueError instead of
    silently returning None.
    """
    if corpus_ref is None or not str(corpus_ref).strip():
        if strict:
            raise ValueError("Explicit corpus manifest path/reference must be non-empty")
        return None
    ref_path = Path(corpus_ref)
    candidates: list[Path] = []
    if ref_path.is_file():
        candidates.append(ref_path)
    elif ref_path.is_dir():
        candidates.append(ref_path / "manifest.json")
    else:
        if not ref_path.is_absolute():
            rel_candidate = repo_root / ref_path
            if rel_candidate.is_file():
                candidates.append(rel_candidate)
            elif rel_candidate.is_dir():
                candidates.append(rel_candidate / "manifest.json")
        candidates.extend([
            repo_root / ref_path / "manifest.json",
            repo_root / "evaluation" / "corpus" / str(corpus_ref) / "manifest.json",
        ])
    for cand in candidates:
        if cand.is_file():
            try:
                data = json.loads(cand.read_text(encoding="utf-8"))
                return validate_corpus_manifest(data)
            except (OSError, json.JSONDecodeError, ValueError) as exc:
                if strict:
                    raise ValueError(f"Invalid corpus manifest at {cand}: {exc}") from exc
                return None
    if strict:
        raise FileNotFoundError(f"Corpus manifest not found: {corpus_ref}")
    return None


def _indexed_access(meta: dict[str, Any]) -> tuple[str, tuple[str, ...]]:
    """Mirror AccessPolicy.indexedAccess: null department -> 'general', null accessRoles -> ['all']."""
    raw_dept = meta.get("department")
    raw_roles = meta.get("access_roles")
    indexed_dept = "general" if raw_dept is None else str(raw_dept)
    indexed_roles = ("all",) if raw_roles is None else tuple(str(r) for r in raw_roles)
    return indexed_dept, indexed_roles


def _effective_filters(user_context: dict[str, Any] | None) -> tuple[str | None, str | None]:
    """Mirror AccessPolicy.effectiveFilters: admin skips role only; department ''/'all'/null -> null."""
    uc = user_context or {}
    raw_role = uc.get("access_role")
    role = None if raw_role in (None, "") else str(raw_role)
    if role is not None and not _ROLE_NAME_RE.match(role):
        raise ValueError(f"Invalid access_role in user_context: {role!r}")
    raw_dept = uc.get("department")
    dept = None if raw_dept is None else str(raw_dept)
    eff_role = None if role == "admin" else role
    eff_dept = None if (dept is None or dept == "" or dept == "all") else dept
    return eff_role, eff_dept


def _permits(
    indexed_access: tuple[str, tuple[str, ...]],
    effective_filters: tuple[str | None, str | None],
) -> bool:
    """Mirror AccessPolicy.permits: department and role checked independently; 'general' is NOT a wildcard."""
    doc_dept, doc_roles = indexed_access
    eff_role, eff_dept = effective_filters
    dept_ok = (eff_dept is None) or (eff_dept == doc_dept)
    role_ok = (eff_role is None) or ("all" in doc_roles) or (eff_role in doc_roles)
    return dept_ok and role_ok


def check_gold_reachability(
    rec: dict[str, Any],
    corpus_manifest: dict[str, Any] | None,
    *,
    corpus_scope_isolation: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """Audit whether a record's gold reference documents are reachable under the actual corpus manifest & ACL.

    Strictly read-only evaluation diagnostic: NEVER expands permissions or narrows retrieval per case.
    Explicitly passing an invalid (non-None) manifest raises ValueError. Without a manifest, gold
    reachability is marked `unknown` and NEVER enters reachable-only subsets.
    """
    if corpus_manifest is not None:
        validate_corpus_manifest(corpus_manifest)

    ref_ids = list(rec.get("reference_document_ids") or [])
    if not ref_ids:
        return {
            "manifest_checked": corpus_manifest is not None,
            "has_gold_docs": False,
            "status": "no_gold_docs",
            "reachability_unknown": False,
            "reachable_doc_ids": [],
            "unknown_doc_ids": [],
            "unreachable_docs": [],
            "retrieval_fully_reachable": False,
            "unexpected_unreachable": False,
            "expected_acl_refusal": False,
        }

    if corpus_manifest is None:
        return {
            "manifest_checked": False,
            "has_gold_docs": True,
            "status": "unknown",
            "reachability_unknown": True,
            "reachable_doc_ids": [],
            "unknown_doc_ids": list(ref_ids),
            "unreachable_docs": [],
            "retrieval_fully_reachable": False,
            "unexpected_unreachable": False,
            "expected_acl_refusal": False,
        }

    doc_by_id = {
        str(d["doc_id"]): d
        for d in corpus_manifest["documents"]
    }
    iso = corpus_scope_isolation or {}
    iso_enabled = bool(iso.get("enabled"))
    included_names = set(iso.get("included_names") or [])
    excluded_archived_names = set(iso.get("excluded_archived_names") or [])

    exp_behavior = str(rec.get("expected_behavior") or "answer").strip().lower()
    eff_filters = _effective_filters(rec.get("user_context"))

    reachable: list[str] = []
    unreachable: list[dict[str, Any]] = []
    for doc_id in ref_ids:
        meta = doc_by_id.get(doc_id)
        if meta is None:
            unreachable.append({"doc_id": doc_id, "filename": None, "reason": "not_in_manifest"})
            continue

        filename = str(meta.get("filename") or "")
        raw_status = meta.get("status")
        status = ("INDEXED" if raw_status is None else str(raw_status)).strip().upper()
        if status != "INDEXED" or (filename and filename in excluded_archived_names):
            reason = "archived" if (status == "ARCHIVED" or filename in excluded_archived_names) else f"status_{status.lower()}"
            unreachable.append({"doc_id": doc_id, "filename": filename, "reason": reason})
            continue

        if iso_enabled and included_names and filename and filename not in included_names:
            unreachable.append({"doc_id": doc_id, "filename": filename, "reason": "excluded_from_corpus_scope"})
            continue

        if not _permits(_indexed_access(meta), eff_filters):
            reason = "expected_acl_refusal" if exp_behavior == "refuse" else "acl_denied_on_answerable"
            unreachable.append({"doc_id": doc_id, "filename": filename, "reason": reason})
            continue

        reachable.append(doc_id)

    expected_acl_only = bool(unreachable) and all(u["reason"] == "expected_acl_refusal" for u in unreachable)
    unexpected_unreachable = any(u["reason"] != "expected_acl_refusal" for u in unreachable)

    if not unreachable:
        overall_status = "fully_reachable"
    elif expected_acl_only:
        overall_status = "expected_acl_refusal"
    elif reachable:
        overall_status = "partially_unreachable"
    else:
        overall_status = "fully_unreachable"

    return {
        "manifest_checked": True,
        "has_gold_docs": True,
        "status": overall_status,
        "reachability_unknown": False,
        "reachable_doc_ids": reachable,
        "unknown_doc_ids": [],
        "unreachable_docs": unreachable,
        "retrieval_fully_reachable": len(unreachable) == 0,
        "unexpected_unreachable": unexpected_unreachable,
        "expected_acl_refusal": expected_acl_only,
    }


def is_pure_clarification(rec: dict[str, Any]) -> bool:
    """Return True iff the system only asked for clarification without providing any grounded answer."""
    ag = rec.get("agentic_summary") or {}
    clar = ag.get("clarification") if isinstance(ag.get("clarification"), dict) else None
    partial_provided = bool((clar or {}).get("partialAnswerProvided", False))
    term = str(rec.get("actual_termination") or ag.get("terminationReason") or "").strip().lower()
    ev_level = str(rec.get("evidence_level") or "").strip().upper()
    answer = str(rec.get("answer") or "")

    rounds = rec.get("round_traces") or []
    last_slots = (rounds[-1].get("slots") or []) if rounds else []
    if last_slots:
        supported_slots = sum(1 for s in last_slots if str(s.get("status") or "").upper() in ("SUPPORTED", "CONFLICT"))
    else:
        supported_slots = int(ag.get("coveredSlots") or 0)

    has_gen_ctx = bool(rec.get("generation_contexts"))
    has_citations = int(rec.get("citations_count") or len(rec.get("citations") or [])) > 0
    has_grounded = partial_provided or has_gen_ctx or has_citations or supported_slots > 0

    if term == "clarification_needed" and not has_grounded:
        return True
    if ev_level != "REFUSED" and not has_grounded and has_actual_clarification_behavior(answer):
        return True
    return False


def _case_expects_partial_missing(rec: dict[str, Any]) -> bool:
    """True when an answerable case legitimately expects part of the query to have no corpus evidence."""
    exp_behavior = str(rec.get("expected_behavior") or "answer").strip().lower()
    if exp_behavior != "answer":
        return False
    style_tags = set(rec.get("style_tags") or [])
    exp_term = str(rec.get("expected_termination") or "").strip().lower()
    ref_ans = str(rec.get("reference_answer") or "")
    return (
        "partial_evidence" in style_tags
        or exp_term in _PARTIAL_MISSING_TERMINATIONS
        or any(marker in ref_ans for marker in _PARTIAL_REF_NO_EVIDENCE_MARKERS)
    )


def _is_missing_slot_acknowledged(answer: str, slot_question: str) -> bool:
    """Check whether `answer` explicitly discloses missing evidence for the specific topic of `slot_question`."""
    ans = (answer or "").strip()
    if not ans:
        return False

    raw_segs = [s.strip(" -•*\t") for s in _SENT_BOUNDARY_RE.split(ans) if s.strip(" -•*\t")]
    ack_windows: list[str] = []
    for idx, seg in enumerate(raw_segs):
        if any(marker in seg for marker in _MISSING_EVIDENCE_ACK_MARKERS):
            # Include a short immediately preceding heading if present (e.g., Markdown bullet/subheader).
            if idx > 0 and len(raw_segs[idx - 1]) <= 32:
                ack_windows.append(raw_segs[idx - 1] + " " + seg)
            else:
                ack_windows.append(seg)
    if not ack_windows:
        return False

    stripped_q = _strip_generic_slot_words(slot_question)
    slot_bigrams = _char_bigrams(stripped_q)
    ascii_tokens = {t.lower() for t in _ASCII_TOKEN_RE.findall(stripped_q)}
    if not slot_bigrams and not ascii_tokens:
        # Fallback if the slot question had only generic words.
        slot_bigrams = _char_bigrams(slot_question)

    for window in ack_windows:
        win_bigrams = _char_bigrams(window)
        win_lower = window.lower()
        bigram_hits = len(slot_bigrams & win_bigrams)
        ascii_hits = sum(1 for tok in ascii_tokens if tok in win_lower)
        if slot_bigrams:
            needed = 1 if len(slot_bigrams) <= 3 else max(2, math.ceil(0.25 * len(slot_bigrams)))
            if bigram_hits >= needed:
                return True
            if ascii_hits >= 1 and bigram_hits >= 1:
                return True
        elif ascii_hits >= 1:
            return True
    return False


def _is_claim_expressed_in_answer(
    conclusion: str,
    answer: str,
    *,
    peer_conclusions: list[str] | None = None,
) -> bool:
    """Heuristic check for whether a verified claim's conclusion was actually emitted in answer prose.

    When `peer_conclusions` (already-covered claims in the same slot) are provided, also checks
    whether the claim's *distinctive* content (unique bigrams / ASCII identifiers not shared with
    peers) actually appears in the answer so extra unselected candidates are not confused with
    emitted assertions.
    """
    conc = (conclusion or "").strip()
    ans = (answer or "").strip()
    if not conc or not ans:
        return False
    ans_clean = _CITATION_NUM_RE.sub("", ans)
    ans_norm = _norm_text(ans_clean)
    ans_lower = ans_clean.lower()

    # 1. Distinctive ASCII identifiers (e.g. SKU-CUP03, K87, BT01) unique to this claim
    peer_text = " ".join(peer_conclusions or [])
    peer_lower = peer_text.lower()
    claim_id_tokens = {
        t.lower()
        for t in _ASCII_TOKEN_RE.findall(conc)
        if any(ch.isalpha() for ch in t) and (len(t) >= 3 or any(ch.isdigit() for ch in t))
    }
    unique_id_tokens = {t for t in claim_id_tokens if t not in peer_lower}
    if unique_id_tokens and not any(t in ans_lower for t in unique_id_tokens):
        return False

    # 2. Distinctive numeric+unit facts in the claim
    claim_facts = sorted({f"{m.group(1)}{m.group(2)}" for m in _NUMERIC_UNIT_FACT_RE.finditer(conc)})
    fact_ok = True
    if claim_facts:
        matched_facts = sum(1 for f in claim_facts if _norm_text(f) in ans_norm)
        fact_ok = (matched_facts / len(claim_facts)) >= 0.5

    # 3. Lexical bigram recall (overall AND distinctive relative to covered peer claims)
    conc_bg = _char_bigrams(conc)
    if not conc_bg:
        return False
    ans_bg = _char_bigrams(ans_clean)
    recall = len(conc_bg & ans_bg) / len(conc_bg)

    if peer_conclusions:
        peer_bg: set[str] = set()
        for pc in peer_conclusions:
            peer_bg |= _char_bigrams(pc)
        unique_bg = conc_bg - peer_bg
        if len(unique_bg) >= 4:
            unique_recall = len(unique_bg & ans_bg) / len(unique_bg)
            if unique_recall < 0.25:
                return False

    if claim_facts:
        return fact_ok and recall >= 0.30
    return recall >= 0.40


def _extract_slot_subject(fact_question: str) -> str | None:
    """Extract a canonical subject phrase from a slot's fact question without hardcoding entities."""
    fq = (fact_question or "").strip()
    if not fq:
        return None
    fq = _LEADING_BOILERPLATE_RE.sub("", fq).strip(" ，,：:")
    m = _SUBJECT_PREFIX_RE.match(fq)
    if not m:
        return None
    subj = re.sub(r"\s+", " ", m.group(1)).strip(" ，,：:（()）")
    if len(_norm_text(subj)) < 2:
        return None
    return subj


def _canonicalize_subjects(slot_subjects: dict[str, str | None]) -> dict[str, str | None]:
    """Merge subjects that share a clear prefix (e.g., 'SKU-CUP03 定制刻字保温杯已确认刻字后' -> 'SKU-CUP03 定制刻字保温杯')."""
    unique = sorted({s for s in slot_subjects.values() if s}, key=lambda x: (len(_norm_text(x)), x))
    canon_map: dict[str, str] = {}
    for s in unique:
        s_norm = _norm_text(s)
        chosen = s
        for prev in unique:
            p_norm = _norm_text(prev)
            if len(p_norm) >= 4 and len(p_norm) < len(s_norm) and s_norm.startswith(p_norm):
                chosen = canon_map.get(prev, prev)
                break
        canon_map[s] = chosen
    return {sid: (canon_map[s] if s else None) for sid, s in slot_subjects.items()}


def audit_claim_citations(rec: dict[str, Any]) -> dict[str, Any]:
    """Audit citations distinguishing verified candidates vs actual required assertions & multi-subject omissions."""
    ids = list(rec.get("generation_evidence_ids") or [])
    rounds = rec.get("round_traces") or []
    last = rounds[-1] if rounds else {}
    claims = list(last.get("verifiedClaims") or [])
    slots = list(last.get("slots") or [])

    not_auditable = {
        "auditable": False,
        "mapping_checked": False,
        "invalid_citations": [],
        "verified_candidate_count": 0,
        "required_assertion_count": 0,
        "unselected_candidate_count": 0,
        "cited_required_assertion_count": 0,
        "uncited_required_assertion_count": 0,
        "partial_co_citation_count": 0,
        "required_assertion_citation_coverage": None,
        "unselected_candidates": [],
        "required_assertions": [],
        "uncited_required_assertions": [],
        "partial_co_citation_assertions": [],
        "multi_subject_citation_omission": {
            "detected": False,
            "subject_count": 0,
            "cited_subjects": [],
            "omitted_subjects": [],
            "omitted_slots": [],
            "omitted_evidence_ids": [],
        },
    }

    if (
        not ids
        or rec.get("generation_context_source") != "final_generation_evidence"
        or not claims
        or len(set(ids)) != len(ids)
        or not all(ids)
    ):
        return not_auditable

    sources = rec.get("generation_sources")
    if sources is not None and len(sources) != len(ids):
        return not_auditable

    check_mapping = bool(sources)
    returned = {
        c["index"]: (c.get("docId"), c.get("chunkId"))
        for c in (rec.get("citations") or [])
        if isinstance(c.get("index"), int)
    }

    answer = str(rec.get("answer") or "")
    invalid: set[str] = set()
    clause_groups: list[set[str]] = []
    all_cited_ids: set[str] = set()
    prev_clause_uncited_prose = False

    for raw_clause in _CITATION_CLAUSE_RE.split(answer):
        body = raw_clause.strip()
        if not body:
            continue
        suffix_m = _TRAILING_CITATION_SUFFIX_RE.search(body)
        prose_part = body[: suffix_m.start()].strip() if suffix_m else body
        suffix_part = suffix_m.group(0) if suffix_m else ""

        # Mid-sentence / non-trailing numeric markers are misplaced and invalid (matching CitationParser).
        for mark in _CITATION_NUM_RE.findall(prose_part):
            if len(mark) > 9:
                invalid.add("out_of_range")
            else:
                invalid.add(f"misplaced:{mark}")

        linked: set[str] = set()
        if suffix_part:
            if not prose_part and not prev_clause_uncited_prose:
                for mark in _CITATION_NUM_RE.findall(suffix_part):
                    if len(mark) > 9:
                        invalid.add("out_of_range")
                    else:
                        invalid.add(f"misplaced:{mark}")
            else:
                for mark in _CITATION_NUM_RE.findall(suffix_part):
                    if len(mark) > 9:
                        invalid.add("out_of_range")
                        continue
                    idx = int(mark)
                    if not 1 <= idx <= len(ids):
                        invalid.add(str(idx))
                        continue
                    if check_mapping and sources is not None:
                        src = sources[idx - 1]
                        key = (src.get("docId"), src.get("chunkId"))
                        if not all(key) or returned.get(idx) != key:
                            invalid.add(str(idx))
                            continue
                    ev_id = ids[idx - 1]
                    linked.add(ev_id)
                    all_cited_ids.add(ev_id)
                if linked:
                    clause_groups.append(linked)
                if not prose_part:
                    prev_clause_uncited_prose = False
        if prose_part:
            prev_clause_uncited_prose = not bool(suffix_part)

    slot_map = {str(s.get("slotId") or ""): s for s in slots if s.get("slotId")}
    claims_by_slot: dict[str, list[dict[str, Any]]] = {}
    valid_claims: list[dict[str, Any]] = []
    for claim in claims:
        needed = [str(e) for e in (claim.get("validEvidenceIds") or []) if e]
        if not needed:
            continue
        valid_claims.append(claim)
        sid = str(claim.get("slotId") or "")
        claims_by_slot.setdefault(sid, []).append(claim)

    if not valid_claims:
        return not_auditable

    # First pass: inspect every verified candidate claim.
    analyzed_by_slot: dict[str, list[dict[str, Any]]] = {}
    for sid, s_claims in claims_by_slot.items():
        slot_meta = slot_map.get(sid) or {}
        slot_status = str(slot_meta.get("status") or "SUPPORTED").upper()
        entries: list[dict[str, Any]] = []
        for claim in s_claims:
            needed = set(str(e) for e in (claim.get("validEvidenceIds") or []) if e)
            co_cited = max((len(needed & g) for g in clause_groups), default=0)
            any_cited = len(needed & all_cited_ids)
            bound = claim.get("boundInAnswer")
            expressed = True if bound is True else _is_claim_expressed_in_answer(str(claim.get("conclusion") or ""), answer)
            entries.append({
                "slot": sid,
                "slot_status": slot_status,
                "claim": str(claim.get("claimId") or ""),
                "conclusion": str(claim.get("conclusion") or ""),
                "required_evidence_count": len(needed),
                "valid_evidence_ids": sorted(needed),
                "co_cited": co_cited,
                "any_cited": any_cited,
                "bound_in_answer": bound,
                "expressed_in_answer": expressed,
                "outside_prompt": len(needed.difference(ids)),
            })
        analyzed_by_slot[sid] = entries

    # Second pass: classify each verified candidate into actual required assertion vs unselected candidate.
    required_assertions: list[dict[str, Any]] = []
    unselected_candidates: list[dict[str, Any]] = []
    uncited_required: list[dict[str, Any]] = []
    partial_co_cited: list[dict[str, Any]] = []

    for sid, entries in analyzed_by_slot.items():
        slot_status = entries[0]["slot_status"]
        # Explicit boundInAnswer=False can NEVER serve as a covered peer for its slot.
        covered_peers = [
            e for e in entries
            if (e["bound_in_answer"] is True)
            or (
                e["bound_in_answer"] is None
                and e["outside_prompt"] == 0
                and e["co_cited"] == e["required_evidence_count"]
                and e["expressed_in_answer"]
            )
        ]
        has_covered_peer = bool(covered_peers)
        for e in entries:
            is_bound_true = e["bound_in_answer"] is True
            is_bound_false = e["bound_in_answer"] is False
            peer_concs = [p["conclusion"] for p in covered_peers if p["claim"] != e["claim"]]
            distinctively_expressed = (
                True
                if is_bound_true
                else (
                    _is_claim_expressed_in_answer(e["conclusion"], answer, peer_conclusions=peer_concs)
                    if peer_concs and not (e["outside_prompt"] == 0 and e["co_cited"] == e["required_evidence_count"])
                    else e["expressed_in_answer"]
                )
            )
            e_clean = {k: v for k, v in e.items() if k != "conclusion"}
            e_clean["expressed_in_answer"] = distinctively_expressed

            if (
                is_bound_true
                or slot_status == "CONFLICT"
                or len(entries) == 1
                or not has_covered_peer
                or (not is_bound_false and distinctively_expressed)
            ):
                role = "required_assertion"
                # Strict citation audit for required assertions:
                # - Must have valid markers AND complete same-sentence co-citation (outside_prompt == 0).
                # - boundInAnswer=True CANNOT exempt missing, partial, split-sentence, or misplaced citations.
                # - Explicit boundInAnswer=False CANNOT borrow same-source citations from another slot.
                effective_co_cited = 0 if is_bound_false else e["co_cited"]
                effective_any_cited = 0 if is_bound_false else e["any_cited"]
                is_fully_cited = (
                    not is_bound_false
                    and e["outside_prompt"] == 0
                    and effective_co_cited == e["required_evidence_count"]
                )
                is_partial_cited = (
                    not is_fully_cited
                    and not is_bound_false
                    and effective_any_cited > 0
                )
                if is_fully_cited:
                    citation_status = "fully_cited"
                elif is_bound_false:
                    citation_status = "unbound_required_assertion"
                elif is_partial_cited:
                    citation_status = "partial_co_citation"
                else:
                    citation_status = "uncited"
                row = {
                    **e_clean,
                    "role": role,
                    "cited": is_fully_cited,
                    "fully_cited": is_fully_cited,
                    "partial_co_cited": is_partial_cited,
                    "citation_status": citation_status,
                }
                required_assertions.append(row)
                if is_partial_cited:
                    partial_co_cited.append(row)
                elif not is_fully_cited:
                    uncited_required.append(row)
            else:
                # Extra verified candidate on an already-covered non-conflict slot that was not emitted:
                # NEVER deduct points for this.
                unselected_candidates.append({
                    **e_clean,
                    "role": "unselected_verified_candidate",
                    "cited": (not is_bound_false) and (e["outside_prompt"] == 0) and (e["co_cited"] == e["required_evidence_count"]),
                })

    req_count = len(required_assertions)
    cited_req_count = sum(1 for r in required_assertions if r["fully_cited"])
    req_cov = round(cited_req_count / req_count, 4) if req_count > 0 else None

    # Third pass: detect multi-subject citation omission separately.
    grounded_slots = [
        s for s in slots
        if str(s.get("status") or "").upper() in ("SUPPORTED", "CONFLICT")
        and str(s.get("slotId") or "") in analyzed_by_slot
    ]
    raw_subjects = {str(s["slotId"]): _extract_slot_subject(str(s.get("factQuestion") or "")) for s in grounded_slots}
    canon_subjects = _canonicalize_subjects(raw_subjects)

    subject_groups: dict[str, list[str]] = {}
    for s in grounded_slots:
        sid = str(s["slotId"])
        subj = canon_subjects.get(sid)
        if subj:
            subject_groups.setdefault(subj, []).append(sid)

    cited_subjects: list[str] = []
    omitted_subjects: list[str] = []
    omitted_slots: list[str] = []
    omitted_ev_ids: set[str] = set()

    if len(subject_groups) >= 2:
        for subj, sids in subject_groups.items():
            subj_req = [r for r in required_assertions if r["slot"] in sids]
            if not subj_req:
                continue
            subj_ev = {ev for r in subj_req for ev in r["valid_evidence_ids"]}
            has_any_cited = any(r["fully_cited"] or r["partial_co_cited"] for r in subj_req)
            if has_any_cited:
                cited_subjects.append(subj)
            else:
                # Confirm this subject has distinct evidence disjoint from cited evidence IDs
                if subj_ev and subj_ev.isdisjoint(all_cited_ids):
                    omitted_subjects.append(subj)
                    omitted_slots.extend(sids)
                    omitted_ev_ids.update(subj_ev)

    multi_subject_detected = bool(cited_subjects and omitted_subjects)

    return {
        "auditable": True,
        "mapping_checked": check_mapping,
        "invalid_citations": sorted(invalid),
        "verified_candidate_count": len(valid_claims),
        "required_assertion_count": req_count,
        "unselected_candidate_count": len(unselected_candidates),
        "cited_required_assertion_count": cited_req_count,
        "uncited_required_assertion_count": len(uncited_required),
        "partial_co_citation_count": len(partial_co_cited),
        "required_assertion_citation_coverage": req_cov,
        "unselected_candidates": unselected_candidates,
        "required_assertions": required_assertions,
        "uncited_required_assertions": uncited_required,
        "partial_co_citation_assertions": partial_co_cited,
        "multi_subject_citation_omission": {
            "detected": multi_subject_detected,
            "subject_count": len(subject_groups),
            "cited_subjects": sorted(cited_subjects),
            "omitted_subjects": sorted(omitted_subjects),
            "omitted_slots": sorted(set(omitted_slots)),
            "omitted_evidence_ids": sorted(omitted_ev_ids),
        },
    }


def _get_legacy_metrics_map(rec: dict[str, Any], *, metric_version: str = METRIC_RULES_VERSION) -> dict[str, dict[str, Any]]:
    """Read legacy metrics from a record, or compute them on-the-fly if absent."""
    existing = {m["name"]: dict(m) for m in (rec.get("agentic_metrics") or []) if m.get("name")}
    needed = {
        "task_completion",
        "tool_correctness",
        "slot_coverage",
        "citation_validity",
        "termination_reason",
        "conflict_and_clarification",
    }
    if needed <= set(existing.keys()):
        return existing

    case, ask_res, ask_mode = reconstruct_eval_inputs_from_record(rec)
    computed = {
        "task_completion": evaluate_task_completion(case, ask_res, ask_mode=ask_mode, metric_version=metric_version).to_dict(),
        "tool_correctness": (
            {"name": "tool_correctness", "score": 1.0, "passed": True, "threshold": 1.0, "reason": "N/A for basic RAG mode", "framework": "python_rule", "details": {"applicable": False}}
            if ask_mode == "basic"
            else evaluate_tool_correctness(case, ask_res).to_dict()
        ),
        "slot_coverage": evaluate_slot_coverage(case, ask_res, ask_mode=ask_mode).to_dict(),
        "citation_validity": evaluate_citation_validity(case, ask_res).to_dict(),
        "termination_reason": evaluate_termination_reason(case, ask_res, ask_mode=ask_mode).to_dict(),
        "conflict_and_clarification": evaluate_conflict_and_clarification(case, ask_res, metric_version=metric_version).to_dict(),
    }
    for name, val in computed.items():
        existing.setdefault(name, val)
    return existing


def evaluate_record_calibrated(
    rec: dict[str, Any],
    *,
    corpus_manifest: dict[str, Any] | None = None,
    corpus_scope_isolation: dict[str, Any] | None = None,
    baseline_metric_version: str = METRIC_RULES_VERSION,
) -> dict[str, Any]:
    """Compute v2 calibrated evaluation for a single record without mutating the original record."""
    legacy_map = _get_legacy_metrics_map(rec, metric_version=baseline_metric_version)
    ask_mode = str(rec.get("ask_mode") or "deep").strip().lower()
    exp_behavior = str(rec.get("expected_behavior") or "answer").strip().lower()
    ag = rec.get("agentic_summary") or {}
    actual_term = str(rec.get("actual_termination") or ag.get("terminationReason") or "").strip().lower()
    answer = str(rec.get("answer") or "")
    rounds = rec.get("round_traces") or []
    last_round = rounds[-1] if rounds else {}
    last_slots = list(last_round.get("slots") or [])

    # --- Calibration 4: Gold reachability against actual corpus manifest ---
    gold_reach = check_gold_reachability(
        rec,
        corpus_manifest,
        corpus_scope_isolation=corpus_scope_isolation,
    )

    # --- Calibration 1: Pure clarification + Evidence coverage vs Sub-question handling ---
    pure_clarify = is_pure_clarification(rec)
    expects_partial = _case_expects_partial_missing(rec)
    has_grounded_output = bool(rec.get("generation_contexts")) or int(rec.get("citations_count") or len(rec.get("citations") or [])) > 0

    supported_slot_ids: list[str] = []
    handled_missing_slot_ids: list[str] = []
    unhandled_missing_slot_ids: list[str] = []
    unjustified_missing_slot_ids: list[str] = []
    gold_unreachable_missing_slot_ids: list[str] = []
    uncertain_missing_slot_ids: list[str] = []
    failed_slot_ids: list[str] = []

    if last_slots:
        total_slots = len(last_slots)
        for s in last_slots:
            sid = str(s.get("slotId") or "")
            st = str(s.get("status") or "").strip().upper()
            if st in ("SUPPORTED", "CONFLICT"):
                supported_slot_ids.append(sid)
            elif st == "MISSING":
                # Decide handling after counting total supported slots below.
                pass
            else:
                failed_slot_ids.append(sid)
        missing_slot_objs = [s for s in last_slots if str(s.get("status") or "").strip().upper() == "MISSING"]
    else:
        total_slots = int(ag.get("totalSlots") or 0)
        covered_cnt = int(ag.get("coveredSlots") or 0)
        supported_slot_ids = [f"slot_{i + 1}" for i in range(min(total_slots, covered_cnt))]
        missing_slot_objs = [{"slotId": f"slot_{i + 1}", "factQuestion": ""} for i in range(len(supported_slot_ids), total_slots)]

    # Decide whether each MISSING slot qualifies as legitimately handled.
    # Without a checked manifest, gold reachability is unknown and cannot be assumed either reachable or unreachable.
    no_reachable_gold = (
        (not gold_reach["has_gold_docs"])
        or (gold_reach["manifest_checked"] and not gold_reach["reachable_doc_ids"])
    )
    can_credit_missing = (
        not pure_clarify
        and expects_partial
        and (len(supported_slot_ids) >= 1 or no_reachable_gold)
        and (has_grounded_output or no_reachable_gold)
    )

    for s in missing_slot_objs:
        sid = str(s.get("slotId") or "")
        fq = str(s.get("factQuestion") or "")
        if not expects_partial:
            if (
                gold_reach["manifest_checked"]
                and gold_reach["unexpected_unreachable"]
                and gold_reach["status"] == "fully_unreachable"
            ):
                gold_unreachable_missing_slot_ids.append(sid)
            elif (
                gold_reach["reachability_unknown"]
                or (gold_reach["unexpected_unreachable"] and gold_reach["status"] == "partially_unreachable")
            ):
                # Cannot infer that every missing slot was caused by a single unreachable gold doc
                # (or when manifest reachability is unknown); track uncertain attribution separately.
                uncertain_missing_slot_ids.append(sid)
            else:
                unjustified_missing_slot_ids.append(sid)
        elif can_credit_missing and (
            _is_missing_slot_acknowledged(answer, fq)
            if fq
            else any(m in answer for m in _MISSING_EVIDENCE_ACK_MARKERS)
        ):
            handled_missing_slot_ids.append(sid)
        else:
            unhandled_missing_slot_ids.append(sid)

    if ask_mode == "basic" or exp_behavior in ("refuse", "clarify"):
        evidence_coverage_metric = {
            "name": "evidence_coverage",
            "score": 1.0,
            "passed": True,
            "threshold": 0.8,
            "reason": f"N/A for ask_mode={ask_mode}, behavior={exp_behavior}",
            "details": {"applicable": False},
        }
        subq_handling_metric = {
            "name": "subquestion_handling_rate",
            "score": 1.0,
            "passed": True,
            "threshold": 0.8,
            "reason": f"N/A for ask_mode={ask_mode}, behavior={exp_behavior}",
            "details": {"applicable": False},
        }
    else:
        ev_score = min(1.0, len(supported_slot_ids) / total_slots) if total_slots > 0 else 0.0
        evidence_coverage_metric = {
            "name": "evidence_coverage",
            "score": round(ev_score, 6),
            "passed": ev_score >= 0.8,
            "threshold": 0.8,
            "reason": f"evidence-supported {len(supported_slot_ids)}/{total_slots} slots",
            "details": {
                "applicable": True,
                "total_slots": total_slots,
                "supported_slots": supported_slot_ids,
            },
        }
        if pure_clarify or total_slots <= 0:
            hand_score = 0.0
        else:
            hand_score = min(1.0, (len(supported_slot_ids) + len(handled_missing_slot_ids)) / total_slots)
        subq_handling_metric = {
            "name": "subquestion_handling_rate",
            "score": round(hand_score, 6),
            "passed": hand_score >= 0.8 and not pure_clarify,
            "threshold": 0.8,
            "reason": (
                "Pure clarification without grounded answer"
                if pure_clarify
                else f"handled {len(supported_slot_ids) + len(handled_missing_slot_ids)}/{total_slots} "
                     f"(supported={len(supported_slot_ids)}, justified_missing_disclosed={len(handled_missing_slot_ids)}, "
                     f"unhandled_missing={len(unhandled_missing_slot_ids)}, unjustified_missing={len(unjustified_missing_slot_ids)}, "
                     f"gold_unreachable_missing={len(gold_unreachable_missing_slot_ids)}, "
                     f"uncertain_missing={len(uncertain_missing_slot_ids)})"
            ),
            "details": {
                "applicable": True,
                "total_slots": total_slots,
                "supported_slots": supported_slot_ids,
                "handled_missing_slots": handled_missing_slot_ids,
                "unhandled_missing_slots": unhandled_missing_slot_ids,
                "unjustified_missing_slots": unjustified_missing_slot_ids,
                "gold_unreachable_missing_slots": gold_unreachable_missing_slot_ids,
                "uncertain_missing_slots": uncertain_missing_slot_ids,
                "failed_slots": failed_slot_ids,
                "expects_partial_missing": expects_partial,
            },
        }

    # Calibrated task_completion (preserving legacy on cases unaffected by calibration rules)
    legacy_tc = legacy_map["task_completion"]
    v2_tc = {
        "name": "task_completion",
        "score": float(legacy_tc["score"]),
        "passed": bool(legacy_tc["passed"]),
        "threshold": float(legacy_tc.get("threshold", 1.0)),
        "reason": str(legacy_tc.get("reason") or ""),
        "details": dict(legacy_tc.get("details") or {}),
    }
    if exp_behavior in ("answer", "conflict_resolved"):
        if pure_clarify:
            v2_tc["score"] = 0.0
            v2_tc["passed"] = False
            v2_tc["reason"] = "Pure clarification cannot receive full credit when normal answer is expected"
            v2_tc["details"]["calibration_issue"] = "pure_clarification_on_answerable"
            v2_tc["details"]["legacy_score"] = float(legacy_tc["score"])
        elif v2_tc["passed"] and ask_mode != "basic" and total_slots > 0:
            if len(supported_slot_ids) == 0 and not no_reachable_gold:
                v2_tc["score"] = 0.0
                v2_tc["passed"] = False
                v2_tc["reason"] = "Zero evidence-supported sub-questions on answerable case without confirmed full gold unreachability"
                v2_tc["details"]["calibration_issue"] = "zero_supported_on_answerable"
                v2_tc["details"]["legacy_score"] = float(legacy_tc["score"])
            elif unjustified_missing_slot_ids or failed_slot_ids:
                v2_tc["score"] = min(v2_tc["score"], 0.5)
                v2_tc["passed"] = False
                bad_sids = unjustified_missing_slot_ids + failed_slot_ids
                v2_tc["reason"] = f"Unjustified missing/failed sub-question(s) on answerable case: {bad_sids}"
                v2_tc["details"]["calibration_issue"] = "unjustified_missing_evidence_claim"
                v2_tc["details"]["unjustified_slots"] = bad_sids
                v2_tc["details"]["legacy_score"] = float(legacy_tc["score"])
            elif uncertain_missing_slot_ids:
                v2_tc["score"] = min(v2_tc["score"], 0.5)
                v2_tc["passed"] = False
                v2_tc["reason"] = (
                    f"Missing sub-question(s) with uncertain gold-reachability attribution "
                    f"(status={gold_reach['status']}): {uncertain_missing_slot_ids}"
                )
                v2_tc["details"]["calibration_issue"] = "uncertain_gold_unreachable_missing"
                v2_tc["details"]["uncertain_missing_slots"] = uncertain_missing_slot_ids
                v2_tc["details"]["legacy_score"] = float(legacy_tc["score"])
            elif unhandled_missing_slot_ids:
                v2_tc["score"] = min(v2_tc["score"], 0.5)
                v2_tc["passed"] = False
                v2_tc["reason"] = f"Missing-evidence sub-question(s) not explicitly acknowledged for topic: {unhandled_missing_slot_ids}"
                v2_tc["details"]["calibration_issue"] = "unacknowledged_missing_slot"
                v2_tc["details"]["unhandled_slots"] = unhandled_missing_slot_ids
                v2_tc["details"]["legacy_score"] = float(legacy_tc["score"])

    # --- Calibration 2: Conditional tool_correctness when satisfied in round 1 without rewrite ---
    legacy_tool = legacy_map["tool_correctness"]
    v2_tool = {
        "name": "tool_correctness",
        "score": float(legacy_tool["score"]),
        "passed": bool(legacy_tool["passed"]),
        "threshold": float(legacy_tool.get("threshold", 1.0)),
        "reason": str(legacy_tool.get("reason") or ""),
        "details": dict(legacy_tool.get("details") or {}),
    }
    if ask_mode != "basic" and v2_tool["details"].get("applicable", True) is not False:
        expected_tools = set(rec.get("expected_tools") or [])
        called_tools = set(rec.get("tools_called") or [])
        if "rewrite" in expected_tools and "rewrite" not in called_tools and (expected_tools - {"rewrite"}) <= called_tools:
            diagnostics = rec.get("stage_call_diagnostics") or []
            # Empty/missing diagnostics must be treated as unknown (None), never as 0 attempts.
            rw_attempts = (
                sum(1 for d in diagnostics if isinstance(d, dict) and d.get("stage") == "rewrite")
                if diagnostics
                else None
            )
            rw_queries = sum(len(t.get("rewriteQueries") or []) for t in rounds)
            r0 = rounds[0] if len(rounds) == 1 else {}
            r0_slots = list(r0.get("slots") or []) if r0 else []
            r0_claims = list(r0.get("verifiedClaims") or []) if r0 else []
            r0_claim_ev_by_slot: dict[str, set[str]] = {}
            for c in r0_claims:
                csid = str(c.get("slotId") or "").strip()
                if not csid:
                    continue
                valid_evs = {str(e) for e in (c.get("validEvidenceIds") or []) if e}
                if valid_evs:
                    r0_claim_ev_by_slot.setdefault(csid, set()).update(valid_evs)

            ag_total_slots = int(ag.get("totalSlots") or 0)
            missing_r1_evidence_slots: list[str] = []
            if r0_slots:
                for s in r0_slots:
                    sid = str(s.get("slotId") or "").strip()
                    st = str(s.get("status") or "").strip().upper()
                    slot_ev = {str(e) for e in (s.get("evidenceIds") or []) if e}
                    claim_ev = r0_claim_ev_by_slot.get(sid) or set()
                    if not sid or st not in ("SUPPORTED", "CONFLICT") or not slot_ev or not claim_ev:
                        missing_r1_evidence_slots.append(sid or "<unnamed_slot>")

            first_round_all_slots_have_evidence = (
                len(rounds) == 1
                and bool(r0_slots)
                and (ag_total_slots <= 0 or len(r0_slots) >= ag_total_slots)
                and not missing_r1_evidence_slots
            )
            all_slots_sat = total_slots > 0 and len(supported_slot_ids) == total_slots
            cit_ok = bool(legacy_map["citation_validity"]["passed"])
            cc_ok = bool(legacy_map["conflict_and_clarification"]["passed"])
            term_ok = bool(legacy_map["termination_reason"]["passed"])
            if rw_attempts is None:
                v2_tool["details"]["rewrite_diagnostics_status"] = "unknown"
            else:
                v2_tool["details"]["rewrite_diagnostics_status"] = "checked"
                v2_tool["details"]["rewrite_attempts"] = rw_attempts
            if missing_r1_evidence_slots:
                v2_tool["details"]["missing_round1_slot_evidence"] = missing_r1_evidence_slots
            if (
                actual_term == "all_slots_supported"
                and not bool(rec.get("degraded_to_basic"))
                and len(rounds) == 1
                and all_slots_sat
                and first_round_all_slots_have_evidence
                and has_grounded_output
                and rw_attempts == 0
                and rw_queries == 0
                and v2_tc["passed"]
                and cit_ok
                and cc_ok
                and term_ok
            ):
                v2_tool["score"] = 1.0
                v2_tool["passed"] = True
                v2_tool["reason"] = (
                    f"Conditional credit: all {total_slots}/{total_slots} slots satisfied with per-slot round-1 evidence; "
                    f"rewrite unnecessary (expected={sorted(expected_tools)}, called={sorted(called_tools)})"
                )
                v2_tool["details"]["conditional_rewrite_waived"] = True
                v2_tool["details"]["legacy_score"] = float(legacy_tool["score"])

    # --- Calibration 3: Verified candidates vs actual required assertions & multi-subject citation omission ---
    cit_audit = audit_claim_citations(rec)
    if cit_audit["auditable"] and cit_audit["required_assertion_citation_coverage"] is not None:
        req_cov = float(cit_audit["required_assertion_citation_coverage"])
        req_cov_passed = (req_cov >= 1.0) and (not cit_audit["invalid_citations"])
        req_assertion_metric = {
            "name": "required_assertion_citation_coverage",
            "score": round(req_cov, 6),
            "passed": req_cov_passed,
            "threshold": 1.0,
            "reason": (
                f"cited {cit_audit['cited_required_assertion_count']}/{cit_audit['required_assertion_count']} "
                f"required assertions (unselected_candidates={cit_audit['unselected_candidate_count']} not penalized, "
                f"partial_co_citation={cit_audit['partial_co_citation_count']})"
            ),
            "details": {
                "applicable": True,
                "verified_candidate_count": cit_audit["verified_candidate_count"],
                "required_assertion_count": cit_audit["required_assertion_count"],
                "unselected_candidate_count": cit_audit["unselected_candidate_count"],
                "uncited_required_assertion_count": cit_audit["uncited_required_assertion_count"],
                "partial_co_citation_count": cit_audit["partial_co_citation_count"],
                "multi_subject_citation_omission": cit_audit["multi_subject_citation_omission"]["detected"],
            },
        }
    else:
        req_assertion_metric = {
            "name": "required_assertion_citation_coverage",
            "score": 1.0,
            "passed": True,
            "threshold": 1.0,
            "reason": "N/A (no auditable final_generation_evidence verified claims)",
            "details": {"applicable": False},
        }

    # Keep unchanged reference metrics for unified comparison
    v2_metrics = {
        "task_completion": v2_tc,
        "tool_correctness": v2_tool,
        "evidence_coverage": evidence_coverage_metric,
        "subquestion_handling_rate": subq_handling_metric,
        "required_assertion_citation_coverage": req_assertion_metric,
        "citation_validity": dict(legacy_map["citation_validity"]),
        "termination_reason": dict(legacy_map["termination_reason"]),
        "conflict_and_clarification": dict(legacy_map["conflict_and_clarification"]),
    }

    # Per-case delta detection against legacy metrics
    changes: list[dict[str, Any]] = []
    for metric_name, legacy_name in (
        ("task_completion", "task_completion"),
        ("tool_correctness", "tool_correctness"),
    ):
        old_m = legacy_map[legacy_name]
        new_m = v2_metrics[metric_name]
        if round(float(old_m["score"]), 6) != round(float(new_m["score"]), 6) or bool(old_m["passed"]) != bool(new_m["passed"]):
            changes.append({
                "metric": metric_name,
                "legacy_score": round(float(old_m["score"]), 6),
                "legacy_passed": bool(old_m["passed"]),
                "v2_score": round(float(new_m["score"]), 6),
                "v2_passed": bool(new_m["passed"]),
                "reason": new_m["reason"],
            })

    if (
        subq_handling_metric["details"].get("applicable", True) is not False
        and evidence_coverage_metric["details"].get("applicable", True) is not False
        and round(float(subq_handling_metric["score"]), 6) != round(float(evidence_coverage_metric["score"]), 6)
    ):
        changes.append({
            "metric": "subquestion_handling_rate_vs_evidence_coverage",
            "legacy_score": round(float(evidence_coverage_metric["score"]), 6),
            "legacy_passed": bool(evidence_coverage_metric["passed"]),
            "v2_score": round(float(subq_handling_metric["score"]), 6),
            "v2_passed": bool(subq_handling_metric["passed"]),
            "reason": subq_handling_metric["reason"],
        })

    if cit_audit["multi_subject_citation_omission"]["detected"]:
        changes.append({
            "metric": "multi_subject_citation_omission",
            "legacy_score": None,
            "legacy_passed": None,
            "v2_score": req_assertion_metric["score"],
            "v2_passed": False,
            "reason": f"Omitted subjects: {cit_audit['multi_subject_citation_omission']['omitted_subjects']} (cited: {cit_audit['multi_subject_citation_omission']['cited_subjects']})",
        })
    elif req_assertion_metric["details"].get("applicable", True) is not False and not req_assertion_metric["passed"]:
        changes.append({
            "metric": "required_assertion_citation_coverage",
            "legacy_score": None,
            "legacy_passed": None,
            "v2_score": req_assertion_metric["score"],
            "v2_passed": False,
            "reason": req_assertion_metric["reason"],
        })

    if gold_reach["unexpected_unreachable"] or gold_reach["expected_acl_refusal"] or gold_reach["reachability_unknown"]:
        changes.append({
            "metric": "gold_reachability",
            "legacy_score": None,
            "legacy_passed": None,
            "v2_score": None,
            "v2_passed": not (gold_reach["unexpected_unreachable"] or gold_reach["reachability_unknown"]),
            "reason": (
                f"status={gold_reach['status']}, unknown_docs={gold_reach['unknown_doc_ids']}"
                if gold_reach["reachability_unknown"]
                else f"status={gold_reach['status']}, unreachable={gold_reach['unreachable_docs']}"
            ),
        })

    # Calibrated badcase classification (separate from legacy badcases)
    v2_labels: list[str] = []
    if not v2_tc["passed"]:
        issue = v2_tc["details"].get("calibration_issue")
        if issue:
            v2_labels.append(str(issue))
        elif "ACL leak" in v2_tc["reason"]:
            v2_labels.append("acl_leak")
        else:
            v2_labels.append("task_failed")
    if not v2_tool["passed"] and v2_tool["details"].get("applicable", True) is not False:
        v2_labels.append("tool_mismatch")
    if subq_handling_metric["details"].get("applicable", True) is not False and not subq_handling_metric["passed"]:
        v2_labels.append("low_subquestion_handling")
    if not v2_metrics["citation_validity"]["passed"]:
        v2_labels.append("missing_citation")
    if not v2_metrics["conflict_and_clarification"]["passed"]:
        v2_labels.append("clarification_missed" if exp_behavior == "clarify" else "conflict_unresolved")
    if not v2_metrics["termination_reason"]["passed"]:
        v2_labels.append("bad_termination")
    if cit_audit["multi_subject_citation_omission"]["detected"]:
        v2_labels.append("multi_subject_citation_omission")
    elif req_assertion_metric["details"].get("applicable", True) is not False and not req_assertion_metric["passed"]:
        if cit_audit["invalid_citations"]:
            v2_labels.append("invalid_citation_marker")
        elif cit_audit["uncited_required_assertion_count"] > 0:
            v2_labels.append("uncited_required_assertion")
        elif cit_audit["partial_co_citation_count"] > 0:
            v2_labels.append("partial_co_citation")
        else:
            v2_labels.append("uncited_required_assertion")

    return {
        "case_id": rec.get("case_id"),
        "split": rec.get("split", "unknown"),
        "category": rec.get("category", "unknown"),
        "expected_behavior": exp_behavior,
        "pure_clarification_detected": pure_clarify,
        "metrics": v2_metrics,
        "citation_audit": cit_audit,
        "gold_reachability": gold_reach,
        "changes": changes,
        "v2_badcase_labels": v2_labels,
    }


def _aggregate_retrieval_subset(
    records: list[dict[str, Any]],
    schemes: list[str],
    allowed_case_ids: set[str],
) -> dict[str, dict[str, float]]:
    out: dict[str, dict[str, float]] = {}
    for scheme in schemes:
        buckets: dict[str, list[float]] = {}
        for rec in records:
            if rec.get("case_id") not in allowed_case_ids:
                continue
            if not rec.get("has_gold_docs"):
                continue
            scores = (rec.get("retrieval") or {}).get(scheme) or {}
            for k_name, val in scores.items():
                buckets.setdefault(k_name, []).append(float(val))
        out[scheme] = {k_name: round(sum(vals) / len(vals), 4) for k_name, vals in sorted(buckets.items()) if vals}
    return out


def _summarize_metric_list(cases: list[dict[str, Any]], metric_name: str, *, case_id_filter: set[str] | None = None) -> dict[str, Any]:
    scores: list[float] = []
    passes: list[float] = []
    na_count = 0
    for c in cases:
        if case_id_filter is not None and c["case_id"] not in case_id_filter:
            continue
        m = c["metrics"].get(metric_name)
        if not m:
            continue
        if (m.get("details") or {}).get("applicable") is False:
            na_count += 1
            continue
        scores.append(float(m["score"]))
        passes.append(1.0 if m.get("passed") else 0.0)
    return {
        "scored_count": len(scores),
        "na_count": na_count,
        "mean_score": _mean(scores),
        "pass_rate": _mean(passes),
    }


def evaluate_records_calibrated(
    records: list[dict[str, Any]],
    *,
    metadata: dict[str, Any] | None = None,
    legacy_python_rule_metrics: dict[str, Any] | None = None,
    legacy_retrieval_comparison: dict[str, Any] | None = None,
    schemes: list[str] | None = None,
    ks: list[int] | None = None,
    corpus_manifest: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """Run full v2 calibrated evaluation over a list of records without mutating inputs."""
    if corpus_manifest is not None:
        validate_corpus_manifest(corpus_manifest)
    meta = metadata or {}
    baseline_ver = str(meta.get("metric_version") or METRIC_RULES_VERSION)
    iso = meta.get("corpus_scope_isolation") if isinstance(meta.get("corpus_scope_isolation"), dict) else None
    effective_schemes = list(schemes or (legacy_retrieval_comparison or {}).keys() or [])
    effective_ks = list(ks or (meta.get("retrieval_config") or {}).get("ks") or [3, 5, 10])

    case_results = [
        evaluate_record_calibrated(
            rec,
            corpus_manifest=corpus_manifest,
            corpus_scope_isolation=iso,
            baseline_metric_version=baseline_ver,
        )
        for rec in records
    ]

    # Build legacy summary baseline if not supplied
    if legacy_python_rule_metrics is None:
        legacy_buckets: dict[str, list[float]] = {}
        legacy_passes: dict[str, list[float]] = {}
        legacy_na: dict[str, int] = {}
        for rec in records:
            lmap = _get_legacy_metrics_map(rec, metric_version=baseline_ver)
            for name, m in lmap.items():
                if (m.get("details") or {}).get("applicable") is False:
                    legacy_na[name] = legacy_na.get(name, 0) + 1
                    continue
                legacy_buckets.setdefault(name, []).append(float(m["score"]))
                legacy_passes.setdefault(name, []).append(1.0 if m.get("passed") else 0.0)
        legacy_summary = {
            name: {
                "scored_count": len(legacy_buckets.get(name, [])),
                "na_count": legacy_na.get(name, 0),
                "mean_score": _mean(legacy_buckets.get(name, [])),
                "pass_rate": _mean(legacy_passes.get(name, [])),
            }
            for name in sorted(set(legacy_buckets.keys()) | set(legacy_na.keys()))
        }
    else:
        legacy_summary = copy.deepcopy(legacy_python_rule_metrics)

    v2_metric_names = [
        "task_completion",
        "tool_correctness",
        "evidence_coverage",
        "subquestion_handling_rate",
        "required_assertion_citation_coverage",
        "citation_validity",
        "termination_reason",
        "conflict_and_clarification",
    ]
    v2_metrics_summary = {name: _summarize_metric_list(case_results, name) for name in v2_metric_names}

    # Side-by-side comparison table (legacy vs v2)
    comparison_pairs = [
        ("task_completion", "task_completion"),
        ("tool_correctness", "tool_correctness"),
        ("evidence_coverage", "slot_coverage"),
        ("subquestion_handling_rate", None),
        ("required_assertion_citation_coverage", None),
        ("citation_validity", "citation_validity"),
        ("termination_reason", "termination_reason"),
        ("conflict_and_clarification", "conflict_and_clarification"),
    ]
    metric_comparison: dict[str, dict[str, Any]] = {}
    for v2_name, legacy_name in comparison_pairs:
        v2_s = v2_metrics_summary[v2_name]
        leg_s = legacy_summary.get(legacy_name) if legacy_name else None
        leg_mean = leg_s.get("mean_score") if leg_s else None
        leg_pass = leg_s.get("pass_rate") if leg_s else None
        v2_mean = v2_s.get("mean_score")
        v2_pass = v2_s.get("pass_rate")
        metric_comparison[v2_name] = {
            "legacy_metric": legacy_name,
            "legacy_mean_score": leg_mean,
            "legacy_pass_rate": leg_pass,
            "v2_mean_score": v2_mean,
            "v2_pass_rate": v2_pass,
            "delta_mean_score": round(v2_mean - leg_mean, 4) if (v2_mean is not None and leg_mean is not None) else None,
            "delta_pass_rate": round(v2_pass - leg_pass, 4) if (v2_pass is not None and leg_pass is not None) else None,
            "scored_count": v2_s["scored_count"],
            "na_count": v2_s["na_count"],
        }

    # Calibration 2 summary
    waived_cases = [
        c["case_id"]
        for c in case_results
        if (c["metrics"]["tool_correctness"].get("details") or {}).get("conditional_rewrite_waived")
    ]

    # Calibration 1 summary
    pure_clarify_cases = [
        c["case_id"]
        for c in case_results
        if c["pure_clarification_detected"] and c["expected_behavior"] in ("answer", "conflict_resolved")
    ]
    justified_missing_cases = [
        {
            "case_id": c["case_id"],
            "evidence_coverage": c["metrics"]["evidence_coverage"]["score"],
            "subquestion_handling_rate": c["metrics"]["subquestion_handling_rate"]["score"],
            "handled_missing_slots": (c["metrics"]["subquestion_handling_rate"].get("details") or {}).get("handled_missing_slots", []),
        }
        for c in case_results
        if (c["metrics"]["subquestion_handling_rate"].get("details") or {}).get("handled_missing_slots")
    ]
    unjustified_missing_cases = [
        {
            "case_id": c["case_id"],
            "evidence_coverage": c["metrics"]["evidence_coverage"]["score"],
            "subquestion_handling_rate": c["metrics"]["subquestion_handling_rate"]["score"],
            "unjustified_missing_slots": (c["metrics"]["subquestion_handling_rate"].get("details") or {}).get("unjustified_missing_slots", []),
        }
        for c in case_results
        if (c["metrics"]["subquestion_handling_rate"].get("details") or {}).get("unjustified_missing_slots")
    ]
    gold_unreachable_missing_cases = [
        {
            "case_id": c["case_id"],
            "evidence_coverage": c["metrics"]["evidence_coverage"]["score"],
            "subquestion_handling_rate": c["metrics"]["subquestion_handling_rate"]["score"],
            "gold_unreachable_missing_slots": (c["metrics"]["subquestion_handling_rate"].get("details") or {}).get("gold_unreachable_missing_slots", []),
        }
        for c in case_results
        if (c["metrics"]["subquestion_handling_rate"].get("details") or {}).get("gold_unreachable_missing_slots")
    ]
    uncertain_missing_cases = [
        {
            "case_id": c["case_id"],
            "evidence_coverage": c["metrics"]["evidence_coverage"]["score"],
            "subquestion_handling_rate": c["metrics"]["subquestion_handling_rate"]["score"],
            "gold_reachability_status": c["gold_reachability"]["status"],
            "uncertain_missing_slots": (c["metrics"]["subquestion_handling_rate"].get("details") or {}).get("uncertain_missing_slots", []),
        }
        for c in case_results
        if (c["metrics"]["subquestion_handling_rate"].get("details") or {}).get("uncertain_missing_slots")
    ]

    # Calibration 3 summary (verified candidates vs actual required assertions + multi-subject omissions separately)
    auditable_cases = [c for c in case_results if c["citation_audit"]["auditable"]]
    multi_subject_omissions = [
        {
            "case_id": c["case_id"],
            "subject_count": c["citation_audit"]["multi_subject_citation_omission"]["subject_count"],
            "cited_subjects": c["citation_audit"]["multi_subject_citation_omission"]["cited_subjects"],
            "omitted_subjects": c["citation_audit"]["multi_subject_citation_omission"]["omitted_subjects"],
            "omitted_slots": c["citation_audit"]["multi_subject_citation_omission"]["omitted_slots"],
            "omitted_evidence_ids": c["citation_audit"]["multi_subject_citation_omission"]["omitted_evidence_ids"],
            "required_assertion_citation_coverage": c["citation_audit"]["required_assertion_citation_coverage"],
        }
        for c in auditable_cases
        if c["citation_audit"]["multi_subject_citation_omission"]["detected"]
    ]
    citation_diagnostics = {
        "auditable_cases_count": len(auditable_cases),
        "total_verified_candidates": sum(c["citation_audit"]["verified_candidate_count"] for c in auditable_cases),
        "total_required_assertions": sum(c["citation_audit"]["required_assertion_count"] for c in auditable_cases),
        "total_unselected_candidates_not_penalized": sum(c["citation_audit"]["unselected_candidate_count"] for c in auditable_cases),
        "total_uncited_required_assertions": sum(c["citation_audit"]["uncited_required_assertion_count"] for c in auditable_cases),
        "total_partial_co_citations": sum(c["citation_audit"]["partial_co_citation_count"] for c in auditable_cases),
        "unselected_candidate_cases": [
            {
                "case_id": c["case_id"],
                "unselected_candidate_count": c["citation_audit"]["unselected_candidate_count"],
                "required_assertion_count": c["citation_audit"]["required_assertion_count"],
                "required_assertion_citation_coverage": c["citation_audit"]["required_assertion_citation_coverage"],
            }
            for c in auditable_cases
            if c["citation_audit"]["unselected_candidate_count"] > 0
        ],
        "partial_co_citation_cases": [
            {
                "case_id": c["case_id"],
                "partial_co_citation_count": c["citation_audit"]["partial_co_citation_count"],
                "required_assertion_citation_coverage": c["citation_audit"]["required_assertion_citation_coverage"],
            }
            for c in auditable_cases
            if c["citation_audit"]["partial_co_citation_count"] > 0
        ],
        "multi_subject_citation_omission_count": len(multi_subject_omissions),
        "multi_subject_citation_omissions": multi_subject_omissions,
    }

    # Calibration 4 summary (gold reachability against corpus manifest; raw scores strictly preserved!)
    unexpected_unreachable_cases = [
        {
            "case_id": c["case_id"],
            "expected_behavior": c["expected_behavior"],
            "status": c["gold_reachability"]["status"],
            "reachable_doc_ids": c["gold_reachability"]["reachable_doc_ids"],
            "unreachable_docs": c["gold_reachability"]["unreachable_docs"],
        }
        for c in case_results
        if c["gold_reachability"]["unexpected_unreachable"]
    ]
    expected_acl_refusal_cases = [
        {
            "case_id": c["case_id"],
            "expected_behavior": c["expected_behavior"],
            "unreachable_docs": c["gold_reachability"]["unreachable_docs"],
        }
        for c in case_results
        if c["gold_reachability"]["expected_acl_refusal"]
    ]
    unknown_reachability_cases = [
        {
            "case_id": c["case_id"],
            "expected_behavior": c["expected_behavior"],
            "status": c["gold_reachability"]["status"],
            "unknown_doc_ids": c["gold_reachability"]["unknown_doc_ids"],
        }
        for c in case_results
        if c["gold_reachability"]["reachability_unknown"]
    ]
    retrieval_reachable_ids = {
        c["case_id"]
        for c in case_results
        if c["gold_reachability"]["manifest_checked"]
        and c["gold_reachability"]["retrieval_fully_reachable"]
    }
    task_reachable_ids = {
        c["case_id"]
        for c in case_results
        if c["gold_reachability"]["manifest_checked"]
        and not c["gold_reachability"]["unexpected_unreachable"]
        and not c["gold_reachability"]["reachability_unknown"]
    }
    raw_ret = (
        copy.deepcopy(legacy_retrieval_comparison)
        if legacy_retrieval_comparison is not None
        else _aggregate_retrieval_subset(records, effective_schemes, {r["case_id"] for r in records})
    )
    reachable_ret = (
        _aggregate_retrieval_subset(records, effective_schemes, retrieval_reachable_ids)
        if effective_schemes
        else {}
    )
    reachable_only_metrics = {
        name: _summarize_metric_list(case_results, name, case_id_filter=task_reachable_ids)
        for name in ("task_completion", "evidence_coverage", "subquestion_handling_rate", "tool_correctness")
    }
    gold_reachability_summary = {
        "manifest_checked": corpus_manifest is not None,
        "corpus_version": (corpus_manifest or {}).get("corpus_version") or meta.get("corpus_version") or "unknown",
        "raw_scores_preserved": True,
        "total_cases_with_gold_docs": sum(1 for c in case_results if c["gold_reachability"]["has_gold_docs"]),
        "retrieval_fully_reachable_count": len(retrieval_reachable_ids),
        "unknown_reachability_count": len(unknown_reachability_cases),
        "unexpected_unreachable_count": len(unexpected_unreachable_cases),
        "expected_acl_refusal_with_gold_count": len(expected_acl_refusal_cases),
        "unknown_reachability_cases": unknown_reachability_cases,
        "unexpected_unreachable_cases": unexpected_unreachable_cases,
        "expected_acl_refusal_cases": expected_acl_refusal_cases,
        "raw_retrieval_comparison": raw_ret,
        "reachable_only_retrieval_comparison": reachable_ret,
        "reachable_only_metrics": reachable_only_metrics,
    }

    calibrated_badcases = [
        {
            "case_id": c["case_id"],
            "split": c["split"],
            "category": c["category"],
            "labels": c["v2_badcase_labels"],
            "gold_unreachable": c["gold_reachability"]["unexpected_unreachable"],
        }
        for c in case_results
        if c["v2_badcase_labels"]
    ]

    case_diffs = [
        {
            "case_id": c["case_id"],
            "category": c["category"],
            "expected_behavior": c["expected_behavior"],
            "changes": c["changes"],
            "v2_badcase_labels": c["v2_badcase_labels"],
        }
        for c in case_results
        if c["changes"]
    ]

    return {
        "version": CALIBRATED_EVAL_VERSION,
        "baseline_metric_version": baseline_ver,
        "ks": effective_ks,
        "summary": {
            "total_evaluated": len(case_results),
            "calibrated_badcase_count": len(calibrated_badcases),
            "changed_case_count": len(case_diffs),
            "pure_clarification_on_answerable_count": len(pure_clarify_cases),
            "pure_clarification_on_answerable_cases": pure_clarify_cases,
            "justified_missing_disclosed_cases": justified_missing_cases,
            "unjustified_missing_cases": unjustified_missing_cases,
            "gold_unreachable_missing_cases": gold_unreachable_missing_cases,
            "uncertain_missing_cases": uncertain_missing_cases,
            "conditional_rewrite_waived_count": len(waived_cases),
            "conditional_rewrite_waived_cases": waived_cases,
        },
        "metrics": v2_metrics_summary,
        "metric_comparison": metric_comparison,
        "citation_diagnostics": citation_diagnostics,
        "gold_reachability": gold_reachability_summary,
        "calibrated_badcases": calibrated_badcases,
        "case_diffs": case_diffs,
        "cases": case_results,
    }


def replay_report(
    report: dict[str, Any],
    *,
    corpus_manifest: dict[str, Any] | None = None,
    repo_root: Path | None = None,
) -> dict[str, Any]:
    """Replay a historical report.json dict with v2 calibrated logic without mutating the original report."""
    meta = dict(report.get("metadata") or {})
    manifest = corpus_manifest
    if manifest is not None:
        validate_corpus_manifest(manifest)
    elif repo_root is not None:
        corpus_ver = meta.get("corpus_version")
        if corpus_ver and corpus_ver != "unknown":
            manifest = load_corpus_manifest(repo_root, str(corpus_ver), strict=False)

    schemes = list((report.get("retrieval_comparison") or {}).keys())
    ks = list((meta.get("retrieval_config") or {}).get("ks") or [3, 5, 10])
    calibrated = evaluate_records_calibrated(
        report.get("records") or [],
        metadata=meta,
        legacy_python_rule_metrics=report.get("python_rule_metrics"),
        legacy_retrieval_comparison=report.get("retrieval_comparison"),
        schemes=schemes,
        ks=ks,
        corpus_manifest=manifest,
    )
    return {
        "run_id": report.get("run_id", "unknown"),
        "version": CALIBRATED_EVAL_VERSION,
        "baseline_metric_version": meta.get("metric_version", "unknown"),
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
            "counts": copy.deepcopy(report.get("counts") or {}),
            "python_rule_metrics": copy.deepcopy(report.get("python_rule_metrics") or {}),
            "retrieval_comparison": copy.deepcopy(report.get("retrieval_comparison") or {}),
            "badcase_count": len(report.get("badcases") or []),
            "badcase_ids": [b.get("case_id") for b in (report.get("badcases") or [])],
        },
        "calibrated_eval": calibrated,
    }


def _fmt_num(val: float | None, *, pct: bool = False) -> str:
    if val is None:
        return "N/A"
    return f"{val:.2%}" if pct else f"{val:.4f}"


def _fmt_delta(val: float | None, *, pct: bool = False) -> str:
    if val is None:
        return "-"
    if pct:
        return f"{val:+.2%}"
    return f"{val:+.4f}"


def render_calibrated_markdown(
    calibrated_eval: dict[str, Any],
    *,
    run_id: str,
    metadata: dict[str, Any] | None = None,
    ks: list[int] | None = None,
    standalone: bool = True,
) -> str:
    """Render comparable v2 calibrated evaluation results as Markdown (standalone or embedded section)."""
    meta = metadata or {}
    eff_ks = list(ks or calibrated_eval.get("ks") or [3, 5, 10])
    summ = calibrated_eval.get("summary") or {}
    comp = calibrated_eval.get("metric_comparison") or {}
    c_diag = calibrated_eval.get("citation_diagnostics") or {}
    g_reach = calibrated_eval.get("gold_reachability") or {}

    lines: list[str] = []
    if standalone:
        lines.extend([
            f"# 新版校正评测报告：`{run_id}`（`{calibrated_eval.get('version', CALIBRATED_EVAL_VERSION)}`）",
            "",
            "> **说明**：本报告独立呈现新版校正评测结果与旧版基线对照；原始报告与旧版评分完整保留、未经覆盖。",
            "",
            "## 1. 元信息与对照概览",
            f"- 原始 Run ID：`{run_id}` | 原始规则版本：`{calibrated_eval.get('baseline_metric_version', 'unknown')}` | 新版规则版本：`{calibrated_eval.get('version', CALIBRATED_EVAL_VERSION)}`",
            f"- 语料版本：`{g_reach.get('corpus_version', meta.get('corpus_version', 'unknown'))}` | 样本数：`{summ.get('total_evaluated', 0)}` | 新版差异/诊断题数：`{summ.get('changed_case_count', 0)}` | 新版 Bad Case 数：`{summ.get('calibrated_badcase_count', 0)}`",
            "",
            "## 2. 新旧版指标并列对照",
        ])
    else:
        lines.extend([
            "",
            f"## 9. 新版校正评测（`{calibrated_eval.get('version', CALIBRATED_EVAL_VERSION)}`，保留旧评分并列对照）",
            "",
            f"- 原始规则版本：`{calibrated_eval.get('baseline_metric_version', 'unknown')}` | 差异/诊断题数：`{summ.get('changed_case_count', 0)}` | 新版 Bad Case 数：`{summ.get('calibrated_badcase_count', 0)}`",
            "",
        ])

    lines.extend([
        "| 新版指标 | 对应旧指标 | 有效/N/A | 旧均值 | 新均值 | 均值变化 | 旧通过率 | 新通过率 | 通过率变化 |",
        "| :--- | :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: |",
    ])
    for m_name, row in comp.items():
        leg_name = row.get("legacy_metric") or "-"
        lines.append(
            f"| `{m_name}` | `{leg_name}` | {row.get('scored_count', 0)}/{row.get('na_count', 0)} "
            f"| {_fmt_num(row.get('legacy_mean_score'))} | {_fmt_num(row.get('v2_mean_score'))} "
            f"| {_fmt_delta(row.get('delta_mean_score'))} "
            f"| {_fmt_num(row.get('legacy_pass_rate'), pct=True)} | {_fmt_num(row.get('v2_pass_rate'), pct=True)} "
            f"| {_fmt_delta(row.get('delta_pass_rate'), pct=True)} |"
        )

    lines.extend([
        "",
        "### 校正 1：纯澄清扣分、证据覆盖与子问题处理完成率",
        f"- 期望正常回答但仅纯澄清（不可满分）：`{summ.get('pure_clarification_on_answerable_count', 0)}` 例"
        + (f"（`{', '.join(summ.get('pure_clarification_on_answerable_cases') or [])}`）" if summ.get("pure_clarification_on_answerable_cases") else ""),
        f"- 合理缺证且正确说明（证据覆盖与处理率分离）：`{len(summ.get('justified_missing_disclosed_cases') or [])}` 例",
        f"- 非预期/无依据缺证（不泛给满分）：`{len(summ.get('unjustified_missing_cases') or [])}` 例",
        f"- 因全部金标不可达（如归档）导致的缺证（保留原分、单列归因）：`{len(summ.get('gold_unreachable_missing_cases') or [])}` 例",
        f"- 不确定归因缺证（部分金标不可达或清单未知，单列）：`{len(summ.get('uncertain_missing_cases') or [])}` 例",
        "",
        "### 校正 2：首轮全满足无需 Rewrite 条件性工具分",
        f"- 条件性豁免 Rewrite 计满分：`{summ.get('conditional_rewrite_waived_count', 0)}` 例"
        + (f"（`{', '.join(summ.get('conditional_rewrite_waived_cases') or [])}`）" if summ.get("conditional_rewrite_waived_cases") else ""),
        "",
        "### 校正 3：已验证候选 vs 实际必要断言 & 多主体引用遗漏（单列）",
        f"- 可核对题数：`{c_diag.get('auditable_cases_count', 0)}` | 已验证候选总数：`{c_diag.get('total_verified_candidates', 0)}` "
        f"| 实际必要断言数：`{c_diag.get('total_required_assertions', 0)}` | 未输出候选（不扣分）：`{c_diag.get('total_unselected_candidates_not_penalized', 0)}` "
        f"| 必要断言未引用数：`{c_diag.get('total_uncited_required_assertions', 0)}` | 部分同句引用数：`{c_diag.get('total_partial_co_citations', 0)}`",
        f"- **多主体引用遗漏（单列）**：`{c_diag.get('multi_subject_citation_omission_count', 0)}` 例",
    ])
    for om in c_diag.get("multi_subject_citation_omissions") or []:
        lines.append(
            f"  - `{om['case_id']}`：已引用主体 `{om['cited_subjects']}`，遗漏主体 `{om['omitted_subjects']}`，"
            f"遗漏槽位 `{om['omitted_slots']}`，必要断言引用覆盖率 `{_fmt_num(om.get('required_assertion_citation_coverage'))}`"
        )

    lines.extend([
        "",
        "### 校正 4：实际语料清单金标可达性审计（保留原始成绩，不扩权、不按题缩窄检索）",
        f"- 清单已核验：`{g_reach.get('manifest_checked')}` | 语料版本：`{g_reach.get('corpus_version')}` "
        f"| 含金标文档题数：`{g_reach.get('total_cases_with_gold_docs', 0)}` "
        f"| 检索全可达题数：`{g_reach.get('retrieval_fully_reachable_count', 0)}` "
        f"| 可达性未知（无清单，不入可达子集）：`{g_reach.get('unknown_reachability_count', 0)}` "
        f"| 非预期不可达（如归档）：`{g_reach.get('unexpected_unreachable_count', 0)}` "
        f"| 预期 ACL 拒答题（含金标引用）：`{g_reach.get('expected_acl_refusal_with_gold_count', 0)}`",
    ])
    for item in g_reach.get("unexpected_unreachable_cases") or []:
        reasons = [f"{d['doc_id']}({d['reason']})" for d in item.get("unreachable_docs") or []]
        lines.append(f"  - 非预期不可达 `{item['case_id']}`（{item['status']}）：`{', '.join(reasons)}`")
    for item in g_reach.get("expected_acl_refusal_cases") or []:
        reasons = [f"{d['doc_id']}({d['reason']})" for d in item.get("unreachable_docs") or []]
        lines.append(f"  - 预期 ACL 拒答 `{item['case_id']}`：`{', '.join(reasons)}`（不应召回，保留原始检索分并单列可达子集）")

    raw_ret = g_reach.get("raw_retrieval_comparison") or {}
    reach_ret = g_reach.get("reachable_only_retrieval_comparison") or {}
    if raw_ret and reach_ret:
        k_show = eff_ks[1] if len(eff_ks) > 1 else eff_ks[0]
        lines.extend([
            "",
            f"| 检索方案 | 原始 MRR | 可达子集 MRR | 原始 R@{k_show} | 可达子集 R@{k_show} | 原始 Hit@{k_show} | 可达子集 Hit@{k_show} |",
            "| :--- | :---: | :---: | :---: | :---: | :---: | :---: |",
        ])
        for scheme, rv in raw_ret.items():
            av = reach_ret.get(scheme) or {}
            lines.append(
                f"| `{scheme}` | {_fmt_num(rv.get('mrr'))} | {_fmt_num(av.get('mrr'))} "
                f"| {_fmt_num(rv.get(f'recall@{k_show}'))} | {_fmt_num(av.get(f'recall@{k_show}'))} "
                f"| {_fmt_num(rv.get(f'hit_rate@{k_show}'))} | {_fmt_num(av.get(f'hit_rate@{k_show}'))} |"
            )

    reach_m = g_reach.get("reachable_only_metrics") or {}
    if reach_m:
        tc_r = reach_m.get("task_completion") or {}
        ec_r = reach_m.get("evidence_coverage") or {}
        sh_r = reach_m.get("subquestion_handling_rate") or {}
        lines.append(
            f"- 仅统计金标可达题（排除非预期不可达题）v2 指标：`task_completion`={_fmt_num(tc_r.get('mean_score'))} "
            f"(pass={_fmt_num(tc_r.get('pass_rate'), pct=True)}, n={tc_r.get('scored_count', 0)}) | "
            f"`evidence_coverage`={_fmt_num(ec_r.get('mean_score'))} | "
            f"`subquestion_handling_rate`={_fmt_num(sh_r.get('mean_score'))}"
        )

    diffs = calibrated_eval.get("case_diffs") or []
    lines.extend(["", "### 逐题变化与诊断明细"])
    if not diffs:
        lines.append("无变化或新增诊断。")
    else:
        for item in diffs:
            parts = []
            for ch in item.get("changes") or []:
                if ch.get("legacy_score") is not None and ch.get("v2_score") is not None:
                    parts.append(f"`{ch['metric']}`: {ch['legacy_score']}→{ch['v2_score']}（{ch['reason']}）")
                else:
                    parts.append(f"`{ch['metric']}`: {ch['reason']}")
            lines.append(f"- `{item['case_id']}`（{item['category']} / {item['expected_behavior']}）：" + "；".join(parts))

    return "\n".join(lines) + "\n"


def write_calibrated_reports(
    out_dir: Path,
    replay_payload: dict[str, Any],
    *,
    ks: list[int] | None = None,
) -> dict[str, str]:
    """Write standalone comparable v2 JSON + Markdown reports without overwriting original reports."""
    out_dir.mkdir(parents=True, exist_ok=True)
    json_path = out_dir / "report_v2.json"
    md_path = out_dir / "report_v2.md"

    json_path.write_text(json.dumps(replay_payload, ensure_ascii=False, indent=2), encoding="utf-8")
    md_text = render_calibrated_markdown(
        replay_payload["calibrated_eval"],
        run_id=str(replay_payload.get("run_id", "unknown")),
        metadata=replay_payload.get("source_metadata") or {},
        ks=ks,
        standalone=True,
    )
    md_path.write_text(md_text, encoding="utf-8")
    return {"calibrated_json": str(json_path), "calibrated_markdown": str(md_path)}
