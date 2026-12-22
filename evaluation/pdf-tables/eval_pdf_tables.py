#!/usr/bin/env python3
"""Auditable evaluator for real PDF table structure integrity.

Consumes:
  1. Human-verified ground truth manifest (gold_tables.json) with SHA-256 hashes.
  2. Real parser output JSON exported from the project's Java PDF parser
     (PdfBoxParser -> ReadingOrderNormalizer -> TableMerger).

Explicitly distinguishes:
  - UNDETECTED (no TABLE block matched on the gold page; checks plain-text recovery separately)
  - EXACT_MATCH (strict: exact page, shape, header, 100% (r,c) cell-position alignment, AND exact
    rowspan/colspan coverage parsed independently from exported table_html matching gold merged_spans)
  - SPAN_MISMATCH (atomic grid text/shape/header match 100%, but HTML merged spans are missing,
    extra, misaligned, or table_html is missing/malformed)
  - CONTENT_DRIFT_SAME_GRID (exact shape, >=80% cell-position alignment, minor cell text diffs)
  - MISALIGNED (detected as TABLE, but wrong row/col dimensions or <80% cell-position alignment)
  - DOCUMENT_MISSING_OR_ERROR (manifest document missing or failed to parse; counted as 0 credit)
  - SHA256_MISMATCH (document SHA-256 failed verification; predicted tables are invalidated)
  - FALSE_POSITIVE (spurious TABLE blocks on non-table pages or unmatched predicted tables)
"""

from __future__ import annotations

import argparse
import json
import re
import sys
import unicodedata
from dataclasses import dataclass
from html.parser import HTMLParser
from pathlib import Path
from typing import Any

_CJK_RANGE = r"\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff\u3000-\u303f\uff00-\uffef"
_SPACE_AFTER_CJK = re.compile(rf"([{_CJK_RANGE}])\s+")
_SPACE_BEFORE_CJK = re.compile(rf"\s+([{_CJK_RANGE}])")
_SPACE_AFTER_COMMA = re.compile(r"(?<=\d),\s+(?=\d)")
_SPACE_AROUND_DOT = re.compile(r"(?<=\d)\s*\.\s*(?=\d)")
_SPACE_BEFORE_PCT = re.compile(r"(?<=\d)\s+%")
_MULTI_SPACE = re.compile(r"\s+")


def normalize_cell(text: str | None) -> str:
    """Deterministic NFKC + CJK/numeric spacing normalization for auditable cell comparison."""
    if not text:
        return ""
    s = unicodedata.normalize("NFKC", str(text))
    s = s.replace("\u00a0", " ").replace("\u200b", "").replace("\ufeff", "")
    s = _MULTI_SPACE.sub(" ", s).strip()
    # PDF glyph runs in Chinese fonts often emit slight gaps around CJK, commas, decimals, or '%'.
    s = _SPACE_AFTER_CJK.sub(r"\1", s)
    s = _SPACE_BEFORE_CJK.sub(r"\1", s)
    s = _SPACE_AFTER_COMMA.sub(",", s)
    s = _SPACE_AROUND_DOT.sub(".", s)
    s = _SPACE_BEFORE_PCT.sub("%", s)
    return s.strip()


def non_empty_tokens(matrix: list[list[str]]) -> list[str]:
    out: list[str] = []
    for row in matrix:
        for cell in row:
            norm = normalize_cell(cell)
            if norm:
                out.append(norm)
    return out


def multiset_overlap_score(gold_cells: list[list[str]], pred_cells: list[list[str]]) -> float:
    """Content recall overlap used only to pair predicted tables to gold tables on the same page."""
    g_tokens = non_empty_tokens(gold_cells)
    p_tokens = non_empty_tokens(pred_cells)
    if not g_tokens or not p_tokens:
        return 0.0
    p_set = set(p_tokens)
    hits = sum(1 for t in g_tokens if t in p_set or any(t in pt or pt in t for pt in p_set if len(pt) >= 2))
    return hits / len(g_tokens)


def plain_text_recovery_rate(gold_cells: list[list[str]], page_text_blocks: list[str]) -> float:
    """Fraction of non-empty gold cells found as substrings in flattened page TEXT blocks."""
    g_tokens = non_empty_tokens(gold_cells)
    if not g_tokens:
        return 0.0
    joined = normalize_cell("\n".join(page_text_blocks))
    if not joined:
        return 0.0
    hits = sum(1 for t in g_tokens if t in joined)
    return round(hits / len(g_tokens), 4)


@dataclass
class HtmlTableParseResult:
    html_present: bool
    html_valid: bool
    rows: int
    cols: int
    merged_spans: list[list[int]]
    cell_count: int
    errors: list[dict[str, Any]]


class _TableHtmlSpanParser(HTMLParser):
    """Independent HTML table grid/span parser that reconstructs exact [r0, c0, r1, c1] cell coverage."""

    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.table_depth = 0
        self.table_count = 0
        self.in_tr = False
        self.tr_count = 0
        self.row_idx = -1
        self.col_cursor = 0
        self.occupied: set[tuple[int, int]] = set()
        self.max_r = -1
        self.max_c = -1
        self.cell_count = 0
        self.merged_spans: list[list[int]] = []
        self.errors: list[dict[str, Any]] = []

    def _parse_span_attr(self, attrs_map: dict[str, str | None], name: str, r: int, c: int) -> int:
        raw = attrs_map.get(name)
        if raw is None:
            return 1
        val = str(raw).strip()
        if not val:
            self.errors.append({
                "kind": "html_parse_error",
                "row": r,
                "col": c,
                "attr": name,
                "value": raw,
                "message": f"Empty {name} attribute",
            })
            return 1
        try:
            parsed = int(val)
        except ValueError:
            self.errors.append({
                "kind": "html_parse_error",
                "row": r,
                "col": c,
                "attr": name,
                "value": raw,
                "message": f"Non-integer {name} attribute",
            })
            return 1
        if parsed < 1:
            self.errors.append({
                "kind": "html_parse_error",
                "row": r,
                "col": c,
                "attr": name,
                "value": raw,
                "message": f"{name} must be >= 1",
            })
            return 1
        return parsed

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        tag = tag.lower()
        if tag == "table":
            self.table_count += 1
            self.table_depth += 1
            if self.table_count > 1 or self.table_depth > 1:
                self.errors.append({
                    "kind": "html_parse_error",
                    "message": "Multiple or nested <table> elements found in table_html",
                })
            return
        if self.table_depth != 1 or self.table_count != 1:
            return
        if tag == "tr":
            self.in_tr = True
            self.tr_count += 1
            self.row_idx += 1
            self.col_cursor = 0
            return
        if tag in ("td", "th"):
            if not self.in_tr:
                self.errors.append({
                    "kind": "html_parse_error",
                    "message": f"<{tag}> encountered outside <tr>",
                })
                return
            while (self.row_idx, self.col_cursor) in self.occupied:
                self.col_cursor += 1
            r0 = self.row_idx
            c0 = self.col_cursor
            attrs_map = {k.lower(): v for k, v in attrs}
            rowspan = self._parse_span_attr(attrs_map, "rowspan", r0, c0)
            colspan = self._parse_span_attr(attrs_map, "colspan", r0, c0)
            r1 = r0 + rowspan - 1
            c1 = c0 + colspan - 1
            for rr in range(r0, r1 + 1):
                for cc in range(c0, c1 + 1):
                    if (rr, cc) in self.occupied:
                        self.errors.append({
                            "kind": "html_overlap_error",
                            "cell": [r0, c0, r1, c1],
                            "overlap_at": [rr, cc],
                            "message": f"Overlapping span at ({rr}, {cc})",
                        })
                    self.occupied.add((rr, cc))
            self.max_r = max(self.max_r, r1)
            self.max_c = max(self.max_c, c1)
            self.cell_count += 1
            if rowspan > 1 or colspan > 1:
                self.merged_spans.append([r0, c0, r1, c1])
            self.col_cursor = c1 + 1

    def handle_endtag(self, tag: str) -> None:
        tag = tag.lower()
        if tag == "tr" and self.table_depth == 1 and self.table_count == 1:
            self.in_tr = False
        elif tag == "table" and self.table_depth > 0:
            self.table_depth -= 1


def parse_table_html(table_html: str | None) -> HtmlTableParseResult:
    """Parse table_html independently and return grid shape, merged spans [r0,c0,r1,c1], and structural errors."""
    if table_html is None or not str(table_html).strip():
        return HtmlTableParseResult(
            html_present=False,
            html_valid=False,
            rows=0,
            cols=0,
            merged_spans=[],
            cell_count=0,
            errors=[{"kind": "html_missing", "message": "table_html is missing or empty"}],
        )

    parser = _TableHtmlSpanParser()
    try:
        parser.feed(str(table_html))
        parser.close()
    except Exception as exc:
        return HtmlTableParseResult(
            html_present=True,
            html_valid=False,
            rows=0,
            cols=0,
            merged_spans=[],
            cell_count=0,
            errors=[{"kind": "html_parse_error", "message": f"HTML parse exception: {exc}"}],
        )

    errors = list(parser.errors)
    if parser.table_count == 0 or parser.tr_count == 0 or parser.cell_count == 0:
        errors.append({
            "kind": "html_parse_error",
            "message": "No valid <table>/<tr>/<td>|<th> structure found in table_html",
        })
        return HtmlTableParseResult(
            html_present=True,
            html_valid=False,
            rows=0,
            cols=0,
            merged_spans=[],
            cell_count=parser.cell_count,
            errors=errors,
        )

    html_rows = parser.max_r + 1
    html_cols = parser.max_c + 1
    if html_rows != parser.tr_count:
        errors.append({
            "kind": "html_span_out_of_bounds",
            "tr_count": parser.tr_count,
            "spanned_rows": html_rows,
            "message": f"Rowspan extends to {html_rows} rows but table only has {parser.tr_count} <tr> rows",
        })

    expected_cells = html_rows * html_cols
    if len(parser.occupied) != expected_cells:
        uncovered: list[list[int]] = []
        for r in range(html_rows):
            for c in range(html_cols):
                if (r, c) not in parser.occupied:
                    uncovered.append([r, c])
                    if len(uncovered) >= 10:
                        break
            if len(uncovered) >= 10:
                break
        errors.append({
            "kind": "html_coverage_error",
            "covered_cells": len(parser.occupied),
            "expected_grid_cells": expected_cells,
            "uncovered_sample": uncovered,
            "message": f"HTML table covers {len(parser.occupied)}/{expected_cells} atomic grid cells",
        })

    spans = sorted(parser.merged_spans)
    return HtmlTableParseResult(
        html_present=True,
        html_valid=(len(errors) == 0),
        rows=html_rows,
        cols=html_cols,
        merged_spans=spans,
        cell_count=parser.cell_count,
        errors=errors,
    )


def _spans_overlap(a: list[int], b: list[int]) -> bool:
    return max(a[0], b[0]) <= min(a[2], b[2]) and max(a[1], b[1]) <= min(a[3], b[3])


def compare_merged_spans(
    gold_spans_raw: list[list[int]] | None,
    expected_rows: int,
    expected_cols: int,
    table_html: str | None,
) -> dict[str, Any]:
    gold_spans = sorted([int(x) for x in s] for s in (gold_spans_raw or []))
    html_res = parse_table_html(table_html)
    errors: list[dict[str, Any]] = list(html_res.errors)

    html_shape_exact = (
        html_res.html_present
        and html_res.html_valid
        and html_res.rows == expected_rows
        and html_res.cols == expected_cols
    )
    if html_res.html_present and html_res.html_valid and not html_shape_exact:
        errors.append({
            "kind": "html_shape_mismatch",
            "gold_shape": [expected_rows, expected_cols],
            "html_shape": [html_res.rows, html_res.cols],
            "message": f"HTML table shape {html_res.rows}x{html_res.cols} != gold {expected_rows}x{expected_cols}",
        })

    gold_set = {tuple(s) for s in gold_spans}
    pred_set = {tuple(s) for s in html_res.merged_spans}
    matched_spans = sorted(list(s) for s in (gold_set & pred_set))
    missing_spans = sorted(list(s) for s in (gold_set - pred_set))
    extra_spans = sorted(list(s) for s in (pred_set - gold_set))

    # Pair missing and extra spans that share the same anchor or overlap to surface misaligned merges clearly.
    unpaired_missing = list(missing_spans)
    unpaired_extra = list(extra_spans)
    misaligned_spans: list[dict[str, Any]] = []

    # Pass 1: exact same top-left anchor (r0, c0), different span extent.
    for g in list(unpaired_missing):
        match_p = next((p for p in unpaired_extra if p[0] == g[0] and p[1] == g[1]), None)
        if match_p is not None:
            entry = {"gold": g, "pred": match_p, "reason": "same_anchor_wrong_extent"}
            misaligned_spans.append(entry)
            errors.append({"kind": "misaligned_span", **entry})
            unpaired_missing.remove(g)
            unpaired_extra.remove(match_p)

    # Pass 2: overlapping coverage rectangles with shifted anchor.
    for g in list(unpaired_missing):
        match_p = next((p for p in unpaired_extra if _spans_overlap(g, p)), None)
        if match_p is not None:
            entry = {"gold": g, "pred": match_p, "reason": "overlapping_shifted_span"}
            misaligned_spans.append(entry)
            errors.append({"kind": "misaligned_span", **entry})
            unpaired_missing.remove(g)
            unpaired_extra.remove(match_p)

    for g in unpaired_missing:
        errors.append({"kind": "missing_span", "gold": g})
    for p in unpaired_extra:
        errors.append({"kind": "extra_span", "pred": p})

    if not html_res.html_present or not html_res.html_valid:
        span_prec = 0.0
        span_rec = 0.0
        span_f1 = 0.0
    elif not gold_set and not pred_set:
        span_prec = 1.0
        span_rec = 1.0
        span_f1 = 1.0
    elif not gold_set or not pred_set:
        span_prec = 0.0
        span_rec = 0.0
        span_f1 = 0.0
    else:
        span_prec = len(matched_spans) / len(pred_set)
        span_rec = len(matched_spans) / len(gold_set)
        span_f1 = (2 * span_prec * span_rec / (span_prec + span_rec)) if (span_prec + span_rec) > 0 else 0.0

    span_exact = (
        html_res.html_present
        and html_res.html_valid
        and html_shape_exact
        and len(missing_spans) == 0
        and len(extra_spans) == 0
    )

    return {
        "html_present": html_res.html_present,
        "html_valid": html_res.html_valid,
        "html_shape": [html_res.rows, html_res.cols],
        "html_shape_exact_match": html_shape_exact,
        "gold_merged_spans": gold_spans,
        "pred_merged_spans": html_res.merged_spans,
        "gold_span_count": len(gold_spans),
        "pred_span_count": len(html_res.merged_spans),
        "matched_span_count": len(matched_spans),
        "span_precision": round(span_prec, 4),
        "span_recall": round(span_rec, 4),
        "span_f1": round(span_f1, 4),
        "span_exact_match": span_exact,
        "missing_spans": missing_spans,
        "extra_spans": extra_spans,
        "misaligned_spans": misaligned_spans,
        "span_errors": errors,
    }


def compare_header(gold_rows: list[list[str]], pred_rows: list[list[str]], header_rows: int) -> dict[str, Any]:
    h_count = max(1, header_rows)
    g_header = [[normalize_cell(c) for c in row] for row in gold_rows[:h_count]]
    p_header = [[normalize_cell(c) for c in row] for row in pred_rows[:h_count]]
    exact = g_header == p_header

    g_flat = [c for row in g_header for c in row if c]
    p_flat = [c for row in p_header for c in row if c]
    if not g_flat and not p_flat:
        f1 = 1.0
    elif not g_flat or not p_flat:
        f1 = 0.0
    else:
        p_remaining = list(p_flat)
        matched = 0
        for token in g_flat:
            if token in p_remaining:
                matched += 1
                p_remaining.remove(token)
        prec = matched / len(p_flat)
        rec = matched / len(g_flat)
        f1 = (2 * prec * rec / (prec + rec)) if (prec + rec) > 0 else 0.0

    return {
        "header_exact_match": exact,
        "header_cell_f1": round(f1, 4),
        "gold_header_row0": g_header[0] if g_header else [],
        "pred_header_row0": p_header[0] if p_header else [],
    }


@dataclass
class CellComparison:
    total_grid_cells: int
    exact_grid_cells: int
    non_empty_gold_cells: int
    non_empty_matched_at_pos: int
    mismatches: list[dict[str, Any]]


def compare_cells_by_position(gold_rows: list[list[str]], pred_rows: list[list[str]]) -> CellComparison:
    g_r = len(gold_rows)
    g_c = max((len(r) for r in gold_rows), default=0)
    p_r = len(pred_rows)
    p_c = max((len(r) for r in pred_rows), default=0)
    max_r = max(g_r, p_r)
    max_c = max(g_c, p_c)

    exact_cells = 0
    non_empty_gold = 0
    non_empty_matched = 0
    mismatches: list[dict[str, Any]] = []

    for r in range(max_r):
        for c in range(max_c):
            gv = normalize_cell(gold_rows[r][c]) if r < g_r and c < len(gold_rows[r]) else ""
            pv = normalize_cell(pred_rows[r][c]) if r < p_r and c < len(pred_rows[r]) else ""
            if gv:
                non_empty_gold += 1
            if gv == pv:
                exact_cells += 1
                if gv:
                    non_empty_matched += 1
            else:
                if len(mismatches) < 25:
                    mismatches.append({"row": r, "col": c, "gold": gv, "pred": pv})

    return CellComparison(
        total_grid_cells=max_r * max_c,
        exact_grid_cells=exact_cells,
        non_empty_gold_cells=non_empty_gold,
        non_empty_matched_at_pos=non_empty_matched,
        mismatches=mismatches,
    )


def _failed_table_entry(
    doc_id: str,
    gt: dict[str, Any],
    status: str,
    error_kind: str,
    error_detail: dict[str, Any],
    plain_text_recovery: float | None = None,
) -> dict[str, Any]:
    gold_spans = sorted([int(x) for x in s] for s in gt.get("merged_spans", []))
    non_empty_count = len(non_empty_tokens(gt["cells"]))
    entry: dict[str, Any] = {
        "doc_id": doc_id,
        "table_id": gt["table_id"],
        "page": int(gt["page"]),
        "caption": gt.get("caption", ""),
        "layout_type": gt["layout_type"],
        "has_merged_cells": gt["has_merged_cells"],
        "status": status,
        "detected": False,
        "gold_shape": [gt["expected_rows"], gt["expected_cols"]],
        "pred_shape": [0, 0],
        "shape_exact_match": False,
        "header_exact_match": False,
        "header_cell_f1": 0.0,
        "cell_position_accuracy": 0.0,
        "non_empty_cell_position_recall": 0.0,
        "total_grid_cells": gt["expected_rows"] * gt["expected_cols"],
        "exact_grid_cells": 0,
        "non_empty_gold_cells": non_empty_count,
        "non_empty_matched_at_pos": 0,
        "grid_exact_match": False,
        "html_present": False,
        "html_valid": False,
        "html_shape": [0, 0],
        "html_shape_exact_match": False,
        "gold_merged_spans": gold_spans,
        "pred_merged_spans": [],
        "gold_span_count": len(gold_spans),
        "pred_span_count": 0,
        "matched_span_count": 0,
        "span_precision": 0.0,
        "span_recall": 0.0,
        "span_f1": 0.0,
        "span_exact_match": False,
        "strict_exact_match": False,
        "missing_spans": gold_spans,
        "extra_spans": [],
        "misaligned_spans": [],
        "span_errors": [{"kind": error_kind, **error_detail}],
        "pred_block_id": None,
        "pred_needs_review": None,
        "mismatches_sample": [],
    }
    if plain_text_recovery is not None:
        entry["plain_text_cell_recovery_rate"] = plain_text_recovery
    return entry


def evaluate(manifest: dict[str, Any], parsed_payload: dict[str, Any]) -> dict[str, Any]:
    parsed_by_doc = {d["doc_id"]: d for d in parsed_payload.get("documents", [])}

    doc_reports: list[dict[str, Any]] = []
    table_reports: list[dict[str, Any]] = []
    false_positives: list[dict[str, Any]] = []

    total_evaluated_pages = 0
    total_non_table_pages = 0
    fp_non_table_pages = 0
    total_pred_tables = 0
    matched_pred_tables = 0
    sha_mismatch_docs: list[str] = []
    missing_docs: list[str] = []
    integrity_errors: list[str] = []

    manifest_docs = list(manifest.get("documents", []))
    if not manifest_docs:
        integrity_errors.append("Manifest contains zero documents.")

    for gold_doc in manifest_docs:
        doc_id = gold_doc["doc_id"]
        eval_pages = list(gold_doc["evaluated_pages"])
        gold_tables = list(gold_doc.get("gold_tables", []))
        gold_pages_with_tables = {int(t["page"]) for t in gold_tables}
        non_table_pages = [p for p in eval_pages if p not in gold_pages_with_tables]
        total_evaluated_pages += len(eval_pages)
        total_non_table_pages += len(non_table_pages)

        parsed_doc = parsed_by_doc.get(doc_id)
        if parsed_doc is None or parsed_doc.get("status") != "ok":
            missing_docs.append(doc_id)
            err_msg = "Document missing from parsed payload" if parsed_doc is None else str(parsed_doc.get("error") or parsed_doc.get("status"))
            integrity_errors.append(f"{doc_id}: {err_msg}")
            doc_table_statuses: list[str] = []
            for gt in gold_tables:
                table_reports.append(
                    _failed_table_entry(
                        doc_id,
                        gt,
                        status="DOCUMENT_MISSING_OR_ERROR",
                        error_kind="document_missing_or_error",
                        error_detail={"doc_id": doc_id, "message": err_msg},
                    )
                )
                doc_table_statuses.append("DOCUMENT_MISSING_OR_ERROR")
            doc_reports.append({
                "doc_id": doc_id,
                "display_name": gold_doc["display_name"],
                "source_category": gold_doc.get("source_category"),
                "status": "missing_or_error",
                "sha256_expected": gold_doc.get("sha256"),
                "sha256_actual": None if parsed_doc is None else parsed_doc.get("sha256_actual"),
                "sha256_verified": False,
                "evaluated_pages": eval_pages,
                "gold_table_count": len(gold_tables),
                "pred_table_count": 0,
                "table_statuses": doc_table_statuses,
                "false_positive_count": 0,
                "error": err_msg,
            })
            continue

        expected_sha = str(gold_doc.get("sha256") or "").strip().lower()
        actual_sha = str(parsed_doc.get("sha256_actual") or "").strip().lower()
        sha_ok = bool(expected_sha) and actual_sha == expected_sha
        if not sha_ok:
            sha_mismatch_docs.append(doc_id)
            integrity_errors.append(
                f"{doc_id}: SHA-256 mismatch (expected={expected_sha[:16]}..., actual={actual_sha[:16]}...)"
            )
            doc_table_statuses = []
            for gt in gold_tables:
                table_reports.append(
                    _failed_table_entry(
                        doc_id,
                        gt,
                        status="SHA256_MISMATCH",
                        error_kind="sha256_mismatch",
                        error_detail={
                            "doc_id": doc_id,
                            "sha256_expected": expected_sha,
                            "sha256_actual": actual_sha,
                            "message": "Document SHA-256 mismatch; predicted tables invalidated",
                        },
                    )
                )
                doc_table_statuses.append("SHA256_MISMATCH")
            doc_reports.append({
                "doc_id": doc_id,
                "display_name": gold_doc["display_name"],
                "source_category": gold_doc.get("source_category"),
                "status": "sha256_mismatch",
                "sha256_expected": gold_doc["sha256"],
                "sha256_actual": parsed_doc.get("sha256_actual"),
                "sha256_verified": False,
                "parser_route": parsed_doc.get("parser_route"),
                "evaluated_pages": eval_pages,
                "gold_table_count": len(gold_tables),
                "pred_table_count": len(parsed_doc.get("tables", [])),
                "table_statuses": doc_table_statuses,
                "false_positive_count": 0,
                "error": "SHA-256 verification failed; predicted tables invalidated",
            })
            continue

        pred_tables = list(parsed_doc.get("tables", []))
        total_pred_tables += len(pred_tables)
        page_text_map: dict[int, list[str]] = {
            int(k): v for k, v in parsed_doc.get("page_text_lines", {}).items()
        }

        # Group predicted tables by page for strict page-aligned matching.
        pred_by_page: dict[int, list[tuple[int, dict[str, Any]]]] = {}
        for idx, pt in enumerate(pred_tables):
            pred_by_page.setdefault(int(pt["page"]), []).append((idx, pt))

        used_pred_indices: set[int] = set()
        doc_table_statuses = []

        for gt in gold_tables:
            page = int(gt["page"])
            candidates = [
                (idx, pt) for idx, pt in pred_by_page.get(page, []) if idx not in used_pred_indices
            ]
            best_idx = None
            best_pt = None
            best_overlap = 0.0
            for idx, pt in candidates:
                ov = multiset_overlap_score(gt["cells"], pt.get("rows", []))
                if ov > best_overlap:
                    best_overlap = ov
                    best_idx = idx
                    best_pt = pt

            if best_pt is None or best_overlap < 0.20:
                text_recovery = plain_text_recovery_rate(gt["cells"], page_text_map.get(page, []))
                tr = _failed_table_entry(
                    doc_id,
                    gt,
                    status="UNDETECTED",
                    error_kind="table_undetected",
                    error_detail={"message": "No matching TABLE block detected on target page"},
                    plain_text_recovery=text_recovery,
                )
                table_reports.append(tr)
                doc_table_statuses.append("UNDETECTED")
                continue

            used_pred_indices.add(best_idx)
            matched_pred_tables += 1
            pred_rows = best_pt.get("rows", [])
            pred_r = len(pred_rows)
            pred_c = max((len(r) for r in pred_rows), default=0)
            uniform_cols = pred_r > 0 and all(len(r) == pred_c for r in pred_rows)
            shape_exact = (
                uniform_cols
                and pred_r == int(gt["expected_rows"])
                and pred_c == int(gt["expected_cols"])
            )
            header_cmp = compare_header(gt["cells"], pred_rows, int(gt.get("header_rows", 1)))
            cell_cmp = compare_cells_by_position(gt["cells"], pred_rows)
            cell_acc = (
                cell_cmp.exact_grid_cells / cell_cmp.total_grid_cells
                if cell_cmp.total_grid_cells > 0
                else 0.0
            )
            non_empty_rec = (
                cell_cmp.non_empty_matched_at_pos / cell_cmp.non_empty_gold_cells
                if cell_cmp.non_empty_gold_cells > 0
                else 0.0
            )

            span_cmp = compare_merged_spans(
                gt.get("merged_spans", []),
                int(gt["expected_rows"]),
                int(gt["expected_cols"]),
                best_pt.get("table_html"),
            )

            grid_exact = (
                shape_exact
                and header_cmp["header_exact_match"]
                and cell_cmp.exact_grid_cells == cell_cmp.total_grid_cells
            )
            span_exact = span_cmp["span_exact_match"]
            strict_exact = grid_exact and span_exact

            if strict_exact:
                status = "EXACT_MATCH"
            elif grid_exact:
                status = "SPAN_MISMATCH"
            elif shape_exact and cell_acc >= 0.80:
                status = "CONTENT_DRIFT_SAME_GRID"
            else:
                status = "MISALIGNED"

            tr = {
                "doc_id": doc_id,
                "table_id": gt["table_id"],
                "page": page,
                "caption": gt.get("caption", ""),
                "layout_type": gt["layout_type"],
                "has_merged_cells": gt["has_merged_cells"],
                "status": status,
                "detected": True,
                "match_content_overlap": round(best_overlap, 4),
                "gold_shape": [gt["expected_rows"], gt["expected_cols"]],
                "pred_shape": [pred_r, pred_c],
                "uniform_pred_cols": uniform_cols,
                "shape_exact_match": shape_exact,
                "header_exact_match": header_cmp["header_exact_match"],
                "header_cell_f1": header_cmp["header_cell_f1"],
                "cell_position_accuracy": round(cell_acc, 4),
                "non_empty_cell_position_recall": round(non_empty_rec, 4),
                "total_grid_cells": cell_cmp.total_grid_cells,
                "exact_grid_cells": cell_cmp.exact_grid_cells,
                "non_empty_gold_cells": cell_cmp.non_empty_gold_cells,
                "non_empty_matched_at_pos": cell_cmp.non_empty_matched_at_pos,
                "grid_exact_match": grid_exact,
                "strict_exact_match": strict_exact,
                **span_cmp,
                "pred_block_id": best_pt.get("block_id"),
                "pred_bbox": best_pt.get("bbox"),
                "pred_needs_review": best_pt.get("needs_review"),
                "pred_has_html_spans": len(span_cmp["pred_merged_spans"]) > 0,
                "mismatches_sample": cell_cmp.mismatches,
            }
            table_reports.append(tr)
            doc_table_statuses.append(status)

        # Record any unmatched predicted TABLE blocks as FALSE_POSITIVE.
        doc_fp_pages: set[int] = set()
        for idx, pt in enumerate(pred_tables):
            if idx not in used_pred_indices:
                p = int(pt["page"])
                if p in non_table_pages:
                    doc_fp_pages.add(p)
                false_positives.append({
                    "doc_id": doc_id,
                    "page": p,
                    "block_id": pt.get("block_id"),
                    "shape": [pt.get("row_count", 0), pt.get("col_count", 0)],
                    "on_non_table_page": p in non_table_pages,
                    "sample_row0": (pt.get("rows") or [[]])[0][:5],
                })
        fp_non_table_pages += len(doc_fp_pages)

        doc_reports.append({
            "doc_id": doc_id,
            "display_name": gold_doc["display_name"],
            "source_category": gold_doc["source_category"],
            "status": "ok",
            "sha256_expected": gold_doc["sha256"],
            "sha256_actual": parsed_doc.get("sha256_actual"),
            "sha256_verified": sha_ok,
            "parser_route": parsed_doc.get("parser_route"),
            "evaluated_pages": eval_pages,
            "gold_table_count": len(gold_tables),
            "pred_table_count": len(pred_tables),
            "table_statuses": doc_table_statuses,
            "false_positive_count": sum(1 for fp in false_positives if fp["doc_id"] == doc_id),
        })

    def aggregate_subset(subset: list[dict[str, Any]]) -> dict[str, Any]:
        n = len(subset)
        if n == 0:
            return {"count": 0}
        detected = sum(1 for t in subset if t["detected"])
        undetected = sum(1 for t in subset if t["status"] == "UNDETECTED")
        doc_missing = sum(1 for t in subset if t["status"] == "DOCUMENT_MISSING_OR_ERROR")
        sha_bad = sum(1 for t in subset if t["status"] == "SHA256_MISMATCH")
        grid_exact = sum(1 for t in subset if t["grid_exact_match"])
        span_exact = sum(1 for t in subset if t["span_exact_match"])
        strict_exact = sum(1 for t in subset if t["strict_exact_match"])
        span_mismatch = sum(1 for t in subset if t["status"] == "SPAN_MISMATCH")
        drift = sum(1 for t in subset if t["status"] == "CONTENT_DRIFT_SAME_GRID")
        misaligned = sum(1 for t in subset if t["status"] == "MISALIGNED")
        shape_exact = sum(1 for t in subset if t["shape_exact_match"])
        header_exact = sum(1 for t in subset if t["header_exact_match"])
        total_grid = sum(t["total_grid_cells"] for t in subset)
        exact_grid = sum(t["exact_grid_cells"] for t in subset)
        total_ne = sum(t["non_empty_gold_cells"] for t in subset)
        matched_ne = sum(t["non_empty_matched_at_pos"] for t in subset)
        total_gold_spans = sum(t["gold_span_count"] for t in subset)
        total_pred_spans = sum(t["pred_span_count"] for t in subset)
        matched_spans = sum(t["matched_span_count"] for t in subset)

        if total_gold_spans == 0 and total_pred_spans == 0:
            micro_span_prec: float | None = None
            micro_span_rec: float | None = None
            micro_span_f1: float | None = None
        else:
            micro_span_prec = round(matched_spans / total_pred_spans, 4) if total_pred_spans > 0 else 0.0
            micro_span_rec = round(matched_spans / total_gold_spans, 4) if total_gold_spans > 0 else 0.0
            micro_span_f1 = (
                round(2 * micro_span_prec * micro_span_rec / (micro_span_prec + micro_span_rec), 4)
                if (micro_span_prec + micro_span_rec) > 0
                else 0.0
            )

        return {
            "count": n,
            "detected_count": detected,
            "undetected_count": undetected,
            "document_missing_or_error_count": doc_missing,
            "sha256_mismatch_table_count": sha_bad,
            "exact_match_count": strict_exact,
            "strict_exact_match_count": strict_exact,
            "grid_exact_match_count": grid_exact,
            "span_exact_match_count": span_exact,
            "span_mismatch_count": span_mismatch,
            "content_drift_same_grid_count": drift,
            "misaligned_count": misaligned,
            "table_detection_rate": round(detected / n, 4),
            "structure_integrity_rate_exact": round(strict_exact / n, 4),
            "strict_structure_integrity_rate": round(strict_exact / n, 4),
            "grid_only_structure_integrity_rate": round(grid_exact / n, 4),
            "span_exact_match_rate": round(span_exact / n, 4),
            "shape_exact_match_rate": round(shape_exact / n, 4),
            "header_exact_match_rate": round(header_exact / n, 4),
            "macro_header_cell_f1": round(sum(t["header_cell_f1"] for t in subset) / n, 4),
            "macro_cell_position_accuracy": round(sum(t["cell_position_accuracy"] for t in subset) / n, 4),
            "micro_cell_position_accuracy": round(exact_grid / total_grid, 4) if total_grid else 0.0,
            "macro_non_empty_cell_position_recall": round(
                sum(t["non_empty_cell_position_recall"] for t in subset) / n, 4
            ),
            "micro_non_empty_cell_position_recall": round(matched_ne / total_ne, 4) if total_ne else 0.0,
            "total_grid_cells": total_grid,
            "exact_grid_cells": exact_grid,
            "non_empty_gold_cells": total_ne,
            "non_empty_matched_at_pos": matched_ne,
            "total_gold_spans": total_gold_spans,
            "total_pred_spans": total_pred_spans,
            "matched_spans": matched_spans,
            "micro_span_precision": micro_span_prec,
            "micro_span_recall": micro_span_rec,
            "micro_span_f1": micro_span_f1,
        }

    regular_subset = [t for t in table_reports if not t["has_merged_cells"]]
    merged_subset = [t for t in table_reports if t["has_merged_cells"]]
    all_agg = aggregate_subset(table_reports)

    integrity_valid = len(sha_mismatch_docs) == 0 and len(missing_docs) == 0 and len(manifest_docs) > 0
    headline_rate = (
        all_agg.get("strict_structure_integrity_rate")
        if integrity_valid and all_agg.get("count", 0) > 0
        else None
    )

    summary = {
        "benchmark_name": manifest["benchmark_name"],
        "parser_mode": parsed_payload.get("parser_mode", "pdfbox-native"),
        "pipeline_stages": parsed_payload.get("pipeline_stages", []),
        "evaluation_status": "OK" if integrity_valid else "INTEGRITY_FAILED",
        "integrity_valid": integrity_valid,
        "integrity_errors": integrity_errors,
        "headline_strict_structure_integrity_rate": headline_rate,
        "documents_in_manifest": len(manifest_docs),
        "documents_evaluated": len(manifest_docs) - len(missing_docs) - len(sha_mismatch_docs),
        "missing_documents": missing_docs,
        "sha256_mismatch_documents": sha_mismatch_docs,
        "all_sha256_verified": integrity_valid,
        "evaluated_pages": total_evaluated_pages,
        "non_table_pages": total_non_table_pages,
        "total_pred_tables": total_pred_tables,
        "matched_pred_tables": matched_pred_tables,
        "table_precision": round(matched_pred_tables / total_pred_tables, 4) if total_pred_tables > 0 else None,
        "false_positive_table_count": len(false_positives),
        "false_positive_non_table_pages": fp_non_table_pages,
        "false_positive_page_rate": round(fp_non_table_pages / total_non_table_pages, 4)
        if total_non_table_pages > 0
        else 0.0,
        "all_tables": all_agg,
        "regular_grid_tables": aggregate_subset(regular_subset),
        "merged_cell_tables": aggregate_subset(merged_subset),
    }

    return {
        "summary": summary,
        "documents": doc_reports,
        "tables": table_reports,
        "false_positives": false_positives,
    }


def render_markdown(report: dict[str, Any]) -> str:
    s = report["summary"]
    all_t = s["all_tables"]
    reg_t = s["regular_grid_tables"]
    mrg_t = s["merged_cell_tables"]
    prec = "N/A (0 predicted tables)" if s["table_precision"] is None else f"{s['table_precision']*100:.1f}%"

    lines = [
        "# Real PDF Table Structure Integrity Evaluation Report",
        "",
    ]
    if not s["integrity_valid"]:
        lines.extend([
            "> **INTEGRITY FAILURE**: Manifest/document verification failed. "
            "Headline scores are invalidated and CLI exits non-zero.",
            f"> Missing/Error Docs: `{s['missing_documents']}` | SHA-256 Mismatches: `{s['sha256_mismatch_documents']}`",
            "",
        ])

    lines.extend([
        f"- **Benchmark**: `{s['benchmark_name']}`",
        f"- **Evaluation Status**: `{s['evaluation_status']}`",
        f"- **Parser / Pipeline**: `{s['parser_mode']}` ({' -> '.join(s['pipeline_stages'])})",
        f"- **Documents Verified**: {s['documents_evaluated']}/{s['documents_in_manifest']} "
        f"(SHA-256 Verified: `{s['all_sha256_verified']}`)",
        f"- **Pages Evaluated**: {s['evaluated_pages']} total ({s['non_table_pages']} non-table control pages)",
        "",
        "## Aggregate Metrics",
        "",
        "| Slice | Gold Tables | Detected | Grid-Only Exact | HTML Span Exact | Strict Exact (Grid+Span) | Span Mismatch | Same-Grid Drift | Misaligned | Undetected/Invalid | Micro Cell Pos Acc | Micro Span F1 |",
        "| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |",
    ])

    for label, sub in [
        ("All Real Tables", all_t),
        ("Regular Grid (No Spans)", reg_t),
        ("Merged-Cell Tables", mrg_t),
    ]:
        if sub.get("count", 0) == 0:
            continue
        invalid_cnt = (
            sub["undetected_count"]
            + sub["document_missing_or_error_count"]
            + sub["sha256_mismatch_table_count"]
        )
        span_f1_str = (
            "N/A (0 spans)"
            if sub["micro_span_f1"] is None
            else f"{sub['micro_span_f1']*100:.1f}% ({sub['matched_spans']}/{sub['total_gold_spans']} gold, {sub['total_pred_spans']} pred)"
        )
        lines.append(
            f"| {label} | {sub['count']} | {sub['detected_count']} ({sub['table_detection_rate']*100:.1f}%) "
            f"| {sub['grid_exact_match_count']} ({sub['grid_only_structure_integrity_rate']*100:.1f}%) "
            f"| {sub['span_exact_match_count']} ({sub['span_exact_match_rate']*100:.1f}%) "
            f"| {sub['strict_exact_match_count']} ({sub['strict_structure_integrity_rate']*100:.1f}%) "
            f"| {sub['span_mismatch_count']} | {sub['content_drift_same_grid_count']} "
            f"| {sub['misaligned_count']} | {invalid_cnt} "
            f"| {sub['micro_cell_position_accuracy']*100:.1f}% ({sub['exact_grid_cells']}/{sub['total_grid_cells']}) "
            f"| {span_f1_str} |"
        )

    lines.extend([
        "",
        f"- **Table Precision**: {prec} ({s['matched_pred_tables']}/{s['total_pred_tables']})",
        f"- **False Positives**: {s['false_positive_table_count']} spurious table(s), "
        f"{s['false_positive_non_table_pages']}/{s['non_table_pages']} non-table pages "
        f"({s['false_positive_page_rate']*100:.1f}%)",
        "",
        "## Per-Table Results",
        "",
        "| Table ID | Doc | Page | Layout | Status | Gold Shape | Pred Shape | Grid Exact | Span Exact | Spans (Matched/Gold/Pred) | Cell Pos Acc | Notes |",
        "| :--- | :--- | ---: | :--- | :--- | :--- | :--- | :--- | :--- | :--- | ---: | :--- |",
    ])
    for t in report["tables"]:
        notes: list[str] = []
        if t["status"] == "UNDETECTED":
            notes.append(f"plain-text cell recovery={t.get('plain_text_cell_recovery_rate', 0)*100:.1f}%")
        elif t["status"] in ("DOCUMENT_MISSING_OR_ERROR", "SHA256_MISMATCH"):
            notes.append(t["span_errors"][0].get("message", t["status"]) if t.get("span_errors") else t["status"])
        else:
            if t.get("mismatches_sample"):
                m0 = t["mismatches_sample"][0]
                notes.append(f"{len(t['mismatches_sample'])} cell diff(s), e.g. ({m0['row']},{m0['col']})")
            if t.get("span_errors"):
                se0 = t["span_errors"][0]
                notes.append(f"{len(t['span_errors'])} span err(s): {se0['kind']}")
            if t.get("pred_needs_review"):
                notes.append("needsReview=true")
        span_triple = f"{t['matched_span_count']}/{t['gold_span_count']}/{t['pred_span_count']}"
        lines.append(
            f"| `{t['table_id']}` | `{t['doc_id']}` | {t['page']} | `{t['layout_type']}` | **{t['status']}** "
            f"| {t['gold_shape'][0]}x{t['gold_shape'][1]} | {t['pred_shape'][0]}x{t['pred_shape'][1]} "
            f"| {t['grid_exact_match']} | {t['span_exact_match']} | {span_triple} "
            f"| {t['cell_position_accuracy']*100:.1f}% | {'; '.join(notes)} |"
        )

    span_error_tables = [t for t in report["tables"] if t.get("span_errors") and t["status"] != "UNDETECTED"]
    if span_error_tables:
        lines.extend(["", "## Span / Integrity Error Details", ""])
        for t in span_error_tables:
            lines.append(f"- `{t['table_id']}` ({t['status']}):")
            for err in t["span_errors"][:15]:
                lines.append(f"  - `{err['kind']}`: {json.dumps(err, ensure_ascii=False)}")

    lines.extend([
        "",
        "## Document SHA-256 Audit",
        "",
        "| Doc ID | File | Status | SHA-256 (prefix 16) | Verified | Gold Tables | Pred Tables | False Positives |",
        "| :--- | :--- | :--- | :--- | :--- | ---: | ---: | ---: |",
    ])
    for d in report["documents"]:
        sha_short = (d.get("sha256_actual") or "")[:16]
        lines.append(
            f"| `{d['doc_id']}` | {d['display_name']} | `{d.get('status')}` | `{sha_short}` | {d.get('sha256_verified')} "
            f"| {d.get('gold_table_count', 0)} | {d.get('pred_table_count', 0)} | {d.get('false_positive_count', 0)} |"
        )
    return "\n".join(lines) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Evaluate real PDF table structure integrity against human gold.")
    parser.add_argument("--manifest", required=True, type=Path, help="Path to gold_tables.json")
    parser.add_argument("--parsed", required=True, type=Path, help="Path to Java parser export JSON")
    parser.add_argument("--out-json", type=Path, help="Optional output path for JSON metrics report")
    parser.add_argument("--out-md", type=Path, help="Optional output path for Markdown metrics report")
    args = parser.parse_args(argv)

    for label, path in [("manifest", args.manifest), ("parsed", args.parsed)]:
        if not path.is_file():
            print(f"ERROR: Required {label} file does not exist: {path}", file=sys.stderr)
            return 2

    try:
        manifest = json.loads(args.manifest.read_text(encoding="utf-8"))
        parsed_payload = json.loads(args.parsed.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        print(f"ERROR: Failed to read JSON input: {exc}", file=sys.stderr)
        return 2

    report = evaluate(manifest, parsed_payload)

    if args.out_json:
        args.out_json.parent.mkdir(parents=True, exist_ok=True)
        args.out_json.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    md = render_markdown(report)
    if args.out_md:
        args.out_md.parent.mkdir(parents=True, exist_ok=True)
        args.out_md.write_text(md, encoding="utf-8")
    print(md)

    if not report["summary"]["integrity_valid"]:
        print(
            "ERROR: Evaluation integrity check failed "
            f"(missing_documents={report['summary']['missing_documents']}, "
            f"sha256_mismatch_documents={report['summary']['sha256_mismatch_documents']}).",
            file=sys.stderr,
        )
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
