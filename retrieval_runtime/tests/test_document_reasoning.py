import json
import unittest
from collections import Counter
from itertools import permutations
from pathlib import Path

from report_document_reasoning import summarize


class ReasoningStudyTest(unittest.TestCase):
    def test_frozen_design(self):
        root = Path(__file__).resolve().parents[2] / "src/test/resources"
        protocol = json.loads((root/"document-quality-5f/cases.json").read_text("utf8"))
        generation, reviews = protocol["generation"], protocol["verification"]
        self.assertEqual({r["expected"] for r in generation}, {"FULL","PARTIAL","INSUFFICIENT","CLARIFICATION"})
        self.assertTrue(all("draft" not in r["input"] for r in generation))
        self.assertEqual(len({r["id"] for r in generation+reviews}), 16)
        self.assertEqual(Counter(tuple(r["order"]) for r in reviews),
                         Counter({p:2 for p in permutations(["none","low","medium"])}))
        self.assertEqual(Counter(r["cohort"] for r in reviews),
                         {"known-error":4, "known-valid":4, "independent":4})
        self.assertEqual(sum(r["expected"]=="REJECT" for r in reviews if r["cohort"]=="independent"), 2)
        for r in reviews:
            self.assertEqual(set(r["input"]), {"question","previousUserQuestion","draft","passages"})
            passages = {p["id"]:p for p in r["input"]["passages"]}
            for point in r["input"]["draft"].get("points", []):
                for citation in point["citations"]:
                    p = passages[citation["id"]]
                    self.assertTrue(any(citation["quote"] in s["text"] for s in [p["body"],*p["tableContext"]]))

    def test_contract_fault_is_not_semantic_detection(self):
        base = {"attempted":True, "expected":"REJECT", "transport":{"ms":10}}
        result = summarize([base|{"outcome":o} for o in ("SEMANTIC_REJECT","CONTRACT_ERROR","STATUS_MISMATCH")], True)
        self.assertEqual(result["semanticErrorDetection"]["rate"], 1/3)
        self.assertIsNone(result["semanticOverblocking"]["rate"])
        self.assertIsNone(result["usageNanoUsd"])
        self.assertIsNone(summarize([],False)["latencyMs"]["p95"])
