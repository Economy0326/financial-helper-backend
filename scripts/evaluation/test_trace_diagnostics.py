import unittest
from pathlib import Path
from uuid import UUID

import baseline
import trace_diagnostics as diag


class DiagnosticTest(unittest.TestCase):
    def setUp(self):
        self.items = [dict(chunk=str(UUID(int=i)), claim=f"{i:064x}") for i in (1, 2)]
        self.good, self.bad = self.items
        self.mapping = baseline.metrics.corpus_map(self.items)
        self.labels = {self.good["claim"]: "RELEVANT", self.bad["claim"]: "IRRELEVANT"}
        self.generation = str(UUID(int=7))

    @staticmethod
    def branch(items, failure="NONE"):
        return dict(failure=failure, ranks=[dict(rank=i, candidate=x) for i, x in enumerate(items, 1)])

    def report(self, keyword=(), semantic=(), fused=(), accepted=(), evidence=(), status="NO_MATCH",
               events=(), failure="NONE"):
        trace = dict(generation=self.generation, eligible=self.items, keyword=self.branch(keyword, failure),
                     semantic=self.branch(semantic), rrf=list(fused), accepted=list(accepted),
                     excluded=[x for x in fused if x not in accepted],
                     decisions=[dict(chunk=x["chunk"], reason="PURPOSE_MATCH" if x in accepted else "NO_ANCHOR") for x in fused],
                     events=list(events), productStatus=status, evidence=[x["claim"] for x in evidence])
        baseline.check_trace(trace, self.generation, self.mapping)
        return diag.question_report("D01", self.labels, dict(trace=trace, elapsed_ns=23), self.generation, self.mapping)

    def test_branches_are_peers_and_absence_is_not_always_a_filter_failure(self):
        self.assertEqual(self.report()["earliest_observations"], ["ABSENT_FROM_BOTH_BRANCHES"])
        self.assertEqual(self.report(failure="TIMEOUT")["earliest_observations"], ["BRANCHES_INCOMPLETE"])
        one = [self.good]
        self.assertEqual(self.report(semantic=one)["earliest_observations"], ["ABSENT_AFTER_FUSION"])
        filtered = self.report(semantic=one, fused=one)
        row = filtered["candidates"][0]
        self.assertEqual((row["ranks"]["semantic"], row["ranks"]["keyword"], row["decision"]), (1, None, "NO_ANCHOR"))
        self.assertEqual(filtered["earliest_observations"], ["RELEVANCE_EXCLUDED"])
        self.assertEqual(row["investigate"][0]["method"], "DocumentClaimRelevance.candidateReason")
        supported = self.report(semantic=one, fused=one, accepted=one, evidence=one, status="READY_CANDIDATES")
        self.assertEqual(supported["earliest_observations"], [])

    def test_clarification_recheck_and_unobserved_snapshot_boundary(self):
        one = [self.good]
        for status, events, expected in (
                ("NEEDS_CLARIFICATION", [dict(code="AMBIGUOUS_SCOPE", chunk=None)], "CLARIFICATION"),
                ("STALE", [dict(code="READY_RECHECK_DROPPED", chunk=self.good["chunk"])], "READY_RECHECK"),
                ("NO_MATCH", [], "FINAL_SELECTION_OR_SNAPSHOT")):
            with self.subTest(status=status):
                report = self.report(one, [], one, one, status=status, events=events)
                self.assertEqual(report["earliest_observations"], [expected])

    def test_wrong_final_claim_is_counted_only_if_confirmed(self):
        one = [self.bad]
        absent = self.report(one, [], one, [], [])
        wrong = self.report(one, [], one, one, one, status="READY_CANDIDATES")
        self.assertIsNone(absent["unrelated_confirmation"])
        self.assertTrue(wrong["unrelated_confirmation"])
        unexpected = next(row for row in wrong["candidates"] if row["claim_id"] == self.bad["claim"])
        self.assertEqual(unexpected["first_observation"], "UNRELATED_CONFIRMED")
        failed = diag.question_report("D02", self.labels, dict(failure="TIMEOUT", elapsed_ns=90),
                                      self.generation, self.mapping)
        summary = diag.summarize([failed, absent, wrong])
        self.assertEqual((summary["judged_confirmed_responses"], summary["unrelated_confirmation_rate"]), (1, 1))
        self.assertEqual(summary["controller_latency"]["failed"]["median_ns"], 90)
        self.assertEqual(summary["controller_latency"]["completed"]["n"], 2)
        self.assertEqual(diag.resource_usage({"kure": None}, {"kure": (1, 2)}), {"kure": None})

    def test_entry_points_exist_in_both_product_versions(self):
        import subprocess
        for ref in baseline.baseline_spec.PRODUCT_PAIR:
            for stage in diag.OWNERS:
                entry = diag.location((stage,))[0]
                code = subprocess.check_output(["git", "-C", str(baseline.REPO), "show", ref + ":" + entry["path"]])
                self.assertIn((diag.OWNERS[stage][1] + "(").encode(), code)

    def test_draft_templates_do_not_claim_human_judgments(self):
        root = Path(__file__).parent / "dataset"
        self.assertEqual(baseline.read_input(root / "holdout.csv")[0], [])
        self.assertEqual(baseline.read_input(root / "judgments.csv")[0], [])
        rows = []
        for name in ("development", "regression"):
            part, _ = baseline.read_input(root / (name + ".csv"))
            self.assertTrue(all(r["split"] == name and not r["gold_claim_ids"] and not r["gold_scope"] for r in part))
            rows.extend(dict(r, gold_scope="answerable") for r in part)
        self.assertEqual(len(baseline.metrics.questions(rows)), 13)
