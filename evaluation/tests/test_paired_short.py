import json
import unittest
from pathlib import Path
from evaluation.paired_short import CASES, Meter, fuse

class PairedShortTest(unittest.TestCase):
    def test_guard_and_fusion(self):
        meter = Meter()
        meter.tokens = 150000
        with self.assertRaises(RuntimeError):
            meter.check()
        self.assertEqual(fuse([4,2,3]), [4,2,3])
        self.assertEqual(fuse([4,2,3], [2,3,4])[0],2)

    def test_paired_report(self):
        docs = Path(__file__).resolve().parents[2] / "docs"
        report = json.loads((docs / "paired-short-512.json").read_text())
        prior_file = docs / "paired-short.json"
        if prior_file.is_file():
            self.assertEqual(report["prior_tokens"], json.loads(prior_file.read_text())["reported_tokens"])
        else:
            self.assertEqual(report["prior_tokens"], 692)
        self.assertEqual(report["stage"], "complete")
        for arm, scores in report["means"].items():
            rows = [row for row in report["rows"] if row["arm"] == arm]
            self.assertEqual(sorted(row["case"] for row in rows), list(range(len(CASES))))
            for row in rows:
                self.assertAlmostEqual(row["mrr"], 1 / row["rank"])
                self.assertEqual(row["recall10"], int(row["rank"] <= 10))
            for name, value in scores.items():
                self.assertAlmostEqual(sum(row[name] for row in rows)/len(rows), value)
