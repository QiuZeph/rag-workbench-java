import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import eval_pdf_tables as ev


class PdfTableEvaluatorTest(unittest.TestCase):
    def _manifest(self):
        return {
            "benchmark_name": "unit-test",
            "documents": [
                {
                    "doc_id": "d1",
                    "display_name": "sample.pdf",
                    "source_category": "test",
                    "sha256": "abc123",
                    "evaluated_pages": [1, 2],
                    "gold_tables": [
                        {
                            "table_id": "t1",
                            "page": 2,
                            "caption": "Links",
                            "layout_type": "regular_grid",
                            "has_merged_cells": False,
                            "header_rows": 1,
                            "expected_rows": 3,
                            "expected_cols": 2,
                            "merged_spans": [],
                            "cells": [
                                ["站点名称", "远程URL"],
                                ["GitHub", "https://github.com"],
                                ["arXiv", "https://arxiv.org"],
                            ],
                        }
                    ],
                }
            ],
        }

    def _merged_manifest(self):
        return {
            "benchmark_name": "unit-test-merged",
            "documents": [
                {
                    "doc_id": "m1",
                    "display_name": "merged.pdf",
                    "source_category": "test",
                    "sha256": "sha_m1",
                    "evaluated_pages": [1],
                    "gold_tables": [
                        {
                            "table_id": "mt1",
                            "page": 1,
                            "caption": "Merged Table",
                            "layout_type": "complex_nested_header",
                            "has_merged_cells": True,
                            "header_rows": 2,
                            "expected_rows": 3,
                            "expected_cols": 4,
                            "merged_spans": [
                                [0, 0, 0, 1],
                                [0, 2, 0, 3],
                                [1, 0, 2, 0],
                            ],
                            "cells": [
                                ["分类", "", "指标", ""],
                                ["华南", "Q1", "100", "120"],
                                ["", "Q2", "110", "130"],
                            ],
                        }
                    ],
                }
            ],
        }

    def test_distinguishes_undetected_with_plain_text_recovery(self):
        parsed = {
            "parser_mode": "pdfbox-native",
            "pipeline_stages": ["PdfBoxParser"],
            "documents": [
                {
                    "doc_id": "d1",
                    "status": "ok",
                    "sha256_actual": "abc123",
                    "parser_route": "pdfbox-native",
                    "tables": [],
                    "page_text_lines": {
                        "2": ["站点名称 远程URL", "GitHub https://github.com", "arXiv https://arxiv.org"]
                    },
                }
            ],
        }
        report = ev.evaluate(self._manifest(), parsed)
        self.assertTrue(report["summary"]["integrity_valid"])
        self.assertEqual(report["tables"][0]["status"], "UNDETECTED")
        self.assertEqual(report["tables"][0]["plain_text_cell_recovery_rate"], 1.0)
        self.assertFalse(report["tables"][0]["span_exact_match"])
        self.assertFalse(report["tables"][0]["strict_exact_match"])
        self.assertEqual(report["summary"]["all_tables"]["undetected_count"], 1)
        self.assertEqual(report["summary"]["all_tables"]["misaligned_count"], 0)
        self.assertIsNone(report["summary"]["table_precision"])

    def test_exact_match_and_false_positive_on_non_table_page(self):
        parsed = {
            "parser_mode": "pdfbox-native",
            "pipeline_stages": ["PdfBoxParser"],
            "documents": [
                {
                    "doc_id": "d1",
                    "status": "ok",
                    "sha256_actual": "abc123",
                    "parser_route": "pdfbox-native",
                    "tables": [
                        {
                            "block_id": "p1-table0",
                            "page": 1,
                            "row_count": 2,
                            "col_count": 2,
                            "rows": [["A", "B"], ["1", "2"]],
                            "table_html": "<table><tr><th>A</th><th>B</th></tr><tr><td>1</td><td>2</td></tr></table>",
                        },
                        {
                            "block_id": "p2-table0",
                            "page": 2,
                            "row_count": 3,
                            "col_count": 2,
                            "rows": [
                                ["站点 名称", "远程 URL"],
                                ["GitHub", "https://github.com"],
                                ["arXiv", "https://arxiv.org"],
                            ],
                            "table_html": (
                                "<table>"
                                "<tr><th>站点 名称</th><th>远程 URL</th></tr>"
                                "<tr><td>GitHub</td><td>https://github.com</td></tr>"
                                "<tr><td>arXiv</td><td>https://arxiv.org</td></tr>"
                                "</table>"
                            ),
                        },
                    ],
                    "page_text_lines": {},
                }
            ],
        }
        report = ev.evaluate(self._manifest(), parsed)
        self.assertEqual(report["tables"][0]["status"], "EXACT_MATCH")
        self.assertTrue(report["tables"][0]["grid_exact_match"])
        self.assertTrue(report["tables"][0]["span_exact_match"])
        self.assertTrue(report["tables"][0]["strict_exact_match"])
        self.assertEqual(report["tables"][0]["cell_position_accuracy"], 1.0)
        self.assertEqual(report["summary"]["false_positive_table_count"], 1)
        self.assertEqual(report["summary"]["false_positive_non_table_pages"], 1)
        self.assertEqual(report["summary"]["table_precision"], 0.5)

    def test_strict_span_exact_match_for_nested_rowspan_and_colspan(self):
        parsed = {
            "parser_mode": "pdfbox-native",
            "pipeline_stages": ["PdfBoxParser"],
            "documents": [
                {
                    "doc_id": "m1",
                    "status": "ok",
                    "sha256_actual": "sha_m1",
                    "parser_route": "pdfbox-native",
                    "tables": [
                        {
                            "block_id": "p1-table0",
                            "page": 1,
                            "row_count": 3,
                            "col_count": 4,
                            "rows": [
                                ["分类", "", "指标", ""],
                                ["华南", "Q1", "100", "120"],
                                ["", "Q2", "110", "130"],
                            ],
                            "table_html": (
                                "<table>"
                                "<tr><th colspan=\"2\">分类</th><th colspan=\"2\">指标</th></tr>"
                                "<tr><td rowspan=\"2\">华南</td><td>Q1</td><td>100</td><td>120</td></tr>"
                                "<tr><td>Q2</td><td>110</td><td>130</td></tr>"
                                "</table>"
                            ),
                        }
                    ],
                    "page_text_lines": {},
                }
            ],
        }
        report = ev.evaluate(self._merged_manifest(), parsed)
        t = report["tables"][0]
        self.assertEqual(t["status"], "EXACT_MATCH")
        self.assertTrue(t["grid_exact_match"])
        self.assertTrue(t["span_exact_match"])
        self.assertTrue(t["strict_exact_match"])
        self.assertEqual(t["pred_merged_spans"], [[0, 0, 0, 1], [0, 2, 0, 3], [1, 0, 2, 0]])
        self.assertEqual(t["span_f1"], 1.0)
        self.assertEqual(t["span_errors"], [])
        self.assertEqual(report["summary"]["all_tables"]["strict_structure_integrity_rate"], 1.0)
        self.assertEqual(report["summary"]["merged_cell_tables"]["micro_span_f1"], 1.0)

    def test_pure_grid_correct_but_missing_merges_fails_strict_match(self):
        # Atomic grid text matches 100%, but HTML loses colspan/rowspan (renders flat unmerged cells).
        parsed = {
            "parser_mode": "pdfbox-native",
            "pipeline_stages": ["PdfBoxParser"],
            "documents": [
                {
                    "doc_id": "m1",
                    "status": "ok",
                    "sha256_actual": "sha_m1",
                    "parser_route": "pdfbox-native",
                    "tables": [
                        {
                            "block_id": "p1-table0",
                            "page": 1,
                            "row_count": 3,
                            "col_count": 4,
                            "rows": [
                                ["分类", "", "指标", ""],
                                ["华南", "Q1", "100", "120"],
                                ["", "Q2", "110", "130"],
                            ],
                            "table_html": (
                                "<table>"
                                "<tr><th>分类</th><th></th><th>指标</th><th></th></tr>"
                                "<tr><td>华南</td><td>Q1</td><td>100</td><td>120</td></tr>"
                                "<tr><td></td><td>Q2</td><td>110</td><td>130</td></tr>"
                                "</table>"
                            ),
                        }
                    ],
                    "page_text_lines": {},
                }
            ],
        }
        report = ev.evaluate(self._merged_manifest(), parsed)
        t = report["tables"][0]
        self.assertEqual(t["status"], "SPAN_MISMATCH")
        self.assertTrue(t["grid_exact_match"])
        self.assertFalse(t["span_exact_match"])
        self.assertFalse(t["strict_exact_match"])
        self.assertEqual(t["missing_spans"], [[0, 0, 0, 1], [0, 2, 0, 3], [1, 0, 2, 0]])
        self.assertEqual(t["extra_spans"], [])
        self.assertTrue(all(e["kind"] == "missing_span" for e in t["span_errors"]))
        self.assertEqual(report["summary"]["all_tables"]["grid_only_structure_integrity_rate"], 1.0)
        self.assertEqual(report["summary"]["all_tables"]["strict_structure_integrity_rate"], 0.0)
        self.assertEqual(report["summary"]["all_tables"]["span_mismatch_count"], 1)

    def test_pure_grid_correct_but_misaligned_merges_reports_error_details(self):
        # Atomic grid text matches 100%, but row 0 merges cols 0..2 instead of 0..1 and drops [0,2,0,3],
        # and rowspan in col 0 is missing while col 1 gets a shifted wrong span.
        parsed = {
            "parser_mode": "pdfbox-native",
            "pipeline_stages": ["PdfBoxParser"],
            "documents": [
                {
                    "doc_id": "m1",
                    "status": "ok",
                    "sha256_actual": "sha_m1",
                    "parser_route": "pdfbox-native",
                    "tables": [
                        {
                            "block_id": "p1-table0",
                            "page": 1,
                            "row_count": 3,
                            "col_count": 4,
                            "rows": [
                                ["分类", "", "指标", ""],
                                ["华南", "Q1", "100", "120"],
                                ["", "Q2", "110", "130"],
                            ],
                            "table_html": (
                                "<table>"
                                "<tr><th colspan=\"3\">分类</th><th>指标</th></tr>"
                                "<tr><td rowspan=\"2\">华南</td><td>Q1</td><td colspan=\"2\">100</td></tr>"
                                "<tr><td>Q2</td><td>110</td><td>130</td></tr>"
                                "</table>"
                            ),
                        }
                    ],
                    "page_text_lines": {},
                }
            ],
        }
        report = ev.evaluate(self._merged_manifest(), parsed)
        t = report["tables"][0]
        self.assertEqual(t["status"], "SPAN_MISMATCH")
        self.assertTrue(t["grid_exact_match"])
        self.assertFalse(t["span_exact_match"])
        self.assertFalse(t["strict_exact_match"])
        self.assertEqual(t["matched_span_count"], 1)  # only [1, 0, 2, 0] matched
        self.assertIn([0, 0, 0, 1], t["missing_spans"])
        self.assertIn([0, 2, 0, 3], t["missing_spans"])
        self.assertIn([0, 0, 0, 2], t["extra_spans"])
        self.assertIn([1, 2, 1, 3], t["extra_spans"])
        self.assertTrue(
            any(
                m["gold"] == [0, 0, 0, 1] and m["pred"] == [0, 0, 0, 2] and m["reason"] == "same_anchor_wrong_extent"
                for m in t["misaligned_spans"]
            )
        )
        self.assertTrue(any(e["kind"] == "misaligned_span" for e in t["span_errors"]))
        self.assertTrue(any(e["kind"] == "extra_span" and e["pred"] == [1, 2, 1, 3] for e in t["span_errors"]))
        self.assertEqual(report["summary"]["all_tables"]["strict_structure_integrity_rate"], 0.0)

    def test_regular_table_with_spurious_span_or_missing_html_fails_strict_match(self):
        manifest = {
            "benchmark_name": "unit-test-reg-span",
            "documents": [
                {
                    "doc_id": "r1",
                    "display_name": "reg.pdf",
                    "source_category": "test",
                    "sha256": "sha_r1",
                    "evaluated_pages": [1, 2],
                    "gold_tables": [
                        {
                            "table_id": "rt1",
                            "page": 1,
                            "layout_type": "regular_grid",
                            "has_merged_cells": False,
                            "header_rows": 1,
                            "expected_rows": 2,
                            "expected_cols": 3,
                            "merged_spans": [],
                            "cells": [["A", "B", "C"], ["1", "2", ""]],
                        },
                        {
                            "table_id": "rt2",
                            "page": 2,
                            "layout_type": "regular_grid",
                            "has_merged_cells": False,
                            "header_rows": 1,
                            "expected_rows": 2,
                            "expected_cols": 2,
                            "merged_spans": [],
                            "cells": [["X", "Y"], ["3", "4"]],
                        },
                    ],
                }
            ],
        }
        parsed = {
            "parser_mode": "pdfbox-native",
            "pipeline_stages": ["PdfBoxParser"],
            "documents": [
                {
                    "doc_id": "r1",
                    "status": "ok",
                    "sha256_actual": "sha_r1",
                    "parser_route": "pdfbox-native",
                    "tables": [
                        {
                            "block_id": "p1-table0",
                            "page": 1,
                            "row_count": 2,
                            "col_count": 3,
                            "rows": [["A", "B", "C"], ["1", "2", ""]],
                            # Spurious colspan="2" on regular table even though grid text matches!
                            "table_html": "<table><tr><th>A</th><th>B</th><th>C</th></tr><tr><td>1</td><td colspan=\"2\">2</td></tr></table>",
                        },
                        {
                            "block_id": "p2-table0",
                            "page": 2,
                            "row_count": 2,
                            "col_count": 2,
                            "rows": [["X", "Y"], ["3", "4"]],
                            "table_html": None,
                        },
                    ],
                    "page_text_lines": {},
                }
            ],
        }
        report = ev.evaluate(manifest, parsed)
        t1, t2 = report["tables"]
        self.assertEqual(t1["status"], "SPAN_MISMATCH")
        self.assertTrue(t1["grid_exact_match"])
        self.assertFalse(t1["span_exact_match"])
        self.assertEqual(t1["extra_spans"], [[1, 1, 1, 2]])

        self.assertEqual(t2["status"], "SPAN_MISMATCH")
        self.assertTrue(t2["grid_exact_match"])
        self.assertFalse(t2["html_present"])
        self.assertFalse(t2["span_exact_match"])
        self.assertEqual(t2["span_errors"][0]["kind"], "html_missing")
        self.assertEqual(report["summary"]["all_tables"]["grid_only_structure_integrity_rate"], 1.0)
        self.assertEqual(report["summary"]["all_tables"]["strict_structure_integrity_rate"], 0.0)

    def test_distinguishes_misaligned_column_shift(self):
        parsed = {
            "parser_mode": "pdfbox-native",
            "pipeline_stages": ["PdfBoxParser"],
            "documents": [
                {
                    "doc_id": "d1",
                    "status": "ok",
                    "sha256_actual": "abc123",
                    "parser_route": "pdfbox-native",
                    "tables": [
                        {
                            "block_id": "p2-table0",
                            "page": 2,
                            "row_count": 3,
                            "col_count": 3,
                            "rows": [
                                ["站点名称", "", "远程URL"],
                                ["GitHub", "", "https://github.com"],
                                ["arXiv", "", "https://arxiv.org"],
                            ],
                            "table_html": (
                                "<table>"
                                "<tr><th>站点名称</th><th></th><th>远程URL</th></tr>"
                                "<tr><td>GitHub</td><td></td><td>https://github.com</td></tr>"
                                "<tr><td>arXiv</td><td></td><td>https://arxiv.org</td></tr>"
                                "</table>"
                            ),
                        }
                    ],
                    "page_text_lines": {},
                }
            ],
        }
        report = ev.evaluate(self._manifest(), parsed)
        self.assertTrue(report["summary"]["integrity_valid"])
        self.assertEqual(report["tables"][0]["status"], "MISALIGNED")
        self.assertFalse(report["tables"][0]["shape_exact_match"])
        self.assertFalse(report["tables"][0]["span_exact_match"])

    def test_sha_mismatch_invalidates_perfect_table_and_cli_exits_nonzero(self):
        parsed = {
            "parser_mode": "pdfbox-native",
            "pipeline_stages": ["PdfBoxParser"],
            "documents": [
                {
                    "doc_id": "d1",
                    "status": "ok",
                    "sha256_actual": "WRONG_HASH",
                    "parser_route": "pdfbox-native",
                    "tables": [
                        {
                            "block_id": "p2-table0",
                            "page": 2,
                            "row_count": 3,
                            "col_count": 2,
                            "rows": [
                                ["站点名称", "远程URL"],
                                ["GitHub", "https://github.com"],
                                ["arXiv", "https://arxiv.org"],
                            ],
                            "table_html": (
                                "<table>"
                                "<tr><th>站点名称</th><th>远程URL</th></tr>"
                                "<tr><td>GitHub</td><td>https://github.com</td></tr>"
                                "<tr><td>arXiv</td><td>https://arxiv.org</td></tr>"
                                "</table>"
                            ),
                        }
                    ],
                    "page_text_lines": {},
                }
            ],
        }
        manifest = self._manifest()
        report = ev.evaluate(manifest, parsed)
        self.assertFalse(report["summary"]["integrity_valid"])
        self.assertFalse(report["summary"]["all_sha256_verified"])
        self.assertEqual(report["summary"]["evaluation_status"], "INTEGRITY_FAILED")
        self.assertIsNone(report["summary"]["headline_strict_structure_integrity_rate"])
        self.assertEqual(report["summary"]["sha256_mismatch_documents"], ["d1"])
        self.assertEqual(report["tables"][0]["status"], "SHA256_MISMATCH")
        self.assertEqual(report["summary"]["all_tables"]["strict_structure_integrity_rate"], 0.0)
        self.assertEqual(report["summary"]["all_tables"]["grid_only_structure_integrity_rate"], 0.0)

        with tempfile.TemporaryDirectory() as tmp:
            m_path = Path(tmp) / "gold.json"
            p_path = Path(tmp) / "parsed.json"
            m_path.write_text(json.dumps(manifest), encoding="utf-8")
            p_path.write_text(json.dumps(parsed), encoding="utf-8")
            rc = ev.main(["--manifest", str(m_path), "--parsed", str(p_path)])
            self.assertNotEqual(rc, 0)

    def test_missing_document_and_missing_input_file_fail_integrity_and_cli_nonzero(self):
        manifest = {
            "benchmark_name": "two-doc-missing",
            "documents": [
                self._manifest()["documents"][0],
                {
                    "doc_id": "d2_missing",
                    "display_name": "missing.pdf",
                    "source_category": "test",
                    "sha256": "def456",
                    "evaluated_pages": [1],
                    "gold_tables": [
                        {
                            "table_id": "t2",
                            "page": 1,
                            "layout_type": "regular_grid",
                            "has_merged_cells": False,
                            "header_rows": 1,
                            "expected_rows": 2,
                            "expected_cols": 2,
                            "merged_spans": [],
                            "cells": [["K", "V"], ["a", "1"]],
                        }
                    ],
                },
            ],
        }
        parsed = {
            "parser_mode": "pdfbox-native",
            "pipeline_stages": ["PdfBoxParser"],
            "documents": [
                {
                    "doc_id": "d1",
                    "status": "ok",
                    "sha256_actual": "abc123",
                    "parser_route": "pdfbox-native",
                    "tables": [
                        {
                            "block_id": "p2-table0",
                            "page": 2,
                            "row_count": 3,
                            "col_count": 2,
                            "rows": [
                                ["站点名称", "远程URL"],
                                ["GitHub", "https://github.com"],
                                ["arXiv", "https://arxiv.org"],
                            ],
                            "table_html": (
                                "<table>"
                                "<tr><th>站点名称</th><th>远程URL</th></tr>"
                                "<tr><td>GitHub</td><td>https://github.com</td></tr>"
                                "<tr><td>arXiv</td><td>https://arxiv.org</td></tr>"
                                "</table>"
                            ),
                        }
                    ],
                    "page_text_lines": {},
                },
                {
                    "doc_id": "d2_missing",
                    "status": "missing_file",
                    "error": "PDF file not found at configured path",
                },
            ],
        }
        report = ev.evaluate(manifest, parsed)
        self.assertFalse(report["summary"]["integrity_valid"])
        self.assertEqual(report["summary"]["missing_documents"], ["d2_missing"])
        self.assertIsNone(report["summary"]["headline_strict_structure_integrity_rate"])
        # Denominator MUST include missing document's gold table (1/2 = 0.5, never 1/1 = 1.0).
        self.assertEqual(report["summary"]["all_tables"]["count"], 2)
        self.assertEqual(report["summary"]["all_tables"]["strict_structure_integrity_rate"], 0.5)
        self.assertEqual(report["summary"]["all_tables"]["document_missing_or_error_count"], 1)
        self.assertEqual(report["tables"][1]["status"], "DOCUMENT_MISSING_OR_ERROR")

        with tempfile.TemporaryDirectory() as tmp:
            m_path = Path(tmp) / "gold.json"
            p_path = Path(tmp) / "parsed.json"
            m_path.write_text(json.dumps(manifest), encoding="utf-8")
            p_path.write_text(json.dumps(parsed), encoding="utf-8")
            rc = ev.main(["--manifest", str(m_path), "--parsed", str(p_path)])
            self.assertNotEqual(rc, 0)
            rc_missing_file = ev.main(["--manifest", str(m_path), "--parsed", str(Path(tmp) / "does_not_exist.json")])
            self.assertNotEqual(rc_missing_file, 0)

    def test_malformed_html_and_missing_negative_doc_fail_strictly(self):
        # 1) Rowspan extending past <tr> count must mark HTML invalid and fail strict match.
        bad_html = (
            "<table>"
            "<tr><th rowspan=\"4\">分类</th><th>指标</th></tr>"
            "<tr><td>100</td></tr>"
            "</table>"
        )
        parsed_html = ev.parse_table_html(bad_html)
        self.assertTrue(parsed_html.html_present)
        self.assertFalse(parsed_html.html_valid)
        self.assertTrue(any(e["kind"] == "html_span_out_of_bounds" for e in parsed_html.errors))

        # 2) Even if the missing doc has 0 gold tables (negative control), integrity fails and CLI exits non-zero.
        manifest = {
            "benchmark_name": "missing-negative-control",
            "documents": [
                self._manifest()["documents"][0],
                {
                    "doc_id": "neg_missing",
                    "display_name": "neg.pdf",
                    "source_category": "test",
                    "sha256": "neg123",
                    "evaluated_pages": [1],
                    "gold_tables": [],
                },
            ],
        }
        parsed = {
            "parser_mode": "pdfbox-native",
            "pipeline_stages": ["PdfBoxParser"],
            "documents": [
                {
                    "doc_id": "d1",
                    "status": "ok",
                    "sha256_actual": "abc123",
                    "parser_route": "pdfbox-native",
                    "tables": [
                        {
                            "block_id": "p2-table0",
                            "page": 2,
                            "row_count": 3,
                            "col_count": 2,
                            "rows": [
                                ["站点名称", "远程URL"],
                                ["GitHub", "https://github.com"],
                                ["arXiv", "https://arxiv.org"],
                            ],
                            "table_html": (
                                "<table>"
                                "<tr><th>站点名称</th><th>远程URL</th></tr>"
                                "<tr><td>GitHub</td><td>https://github.com</td></tr>"
                                "<tr><td>arXiv</td><td>https://arxiv.org</td></tr>"
                                "</table>"
                            ),
                        }
                    ],
                    "page_text_lines": {},
                }
            ],
        }
        report = ev.evaluate(manifest, parsed)
        self.assertFalse(report["summary"]["integrity_valid"])
        self.assertEqual(report["summary"]["evaluation_status"], "INTEGRITY_FAILED")
        self.assertIsNone(report["summary"]["headline_strict_structure_integrity_rate"])
        with tempfile.TemporaryDirectory() as tmp:
            m_path = Path(tmp) / "gold.json"
            p_path = Path(tmp) / "parsed.json"
            m_path.write_text(json.dumps(manifest), encoding="utf-8")
            p_path.write_text(json.dumps(parsed), encoding="utf-8")
            rc = ev.main(["--manifest", str(m_path), "--parsed", str(p_path)])
            self.assertNotEqual(rc, 0)


if __name__ == "__main__":
    unittest.main()
