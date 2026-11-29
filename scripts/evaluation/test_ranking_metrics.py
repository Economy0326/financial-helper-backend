import csv
import json
import math
import tempfile
import unittest
from pathlib import Path

import ranking_metrics as m


GEN = "00000000-0000-4000-8000-000000000010"
ITEMS = [dict(chunk=f"00000000-0000-4000-8000-{i:012}", claim=str(i) * 64) for i in range(1, 5)]
MAPPING = m.corpus_map(ITEMS)
A, B, C, D = MAPPING.values()
DATA = {"X1": ("development", True, A), "X2": ("holdout", False, None)}


def fixture():
    ranks = [dict(rank=i, candidate=item) for i, item in enumerate(ITEMS, 1)]
    return dict(generation=GEN, eligible=ITEMS, keyword=dict(ranks=[], failure="NONE"),
                semantic=dict(ranks=ranks, failure="NONE"), rrf=ITEMS,
                accepted=ITEMS[:2], excluded=ITEMS[2:], productStatus="READY_CANDIDATES", evidence=[A])


class RankingMetricsTest(unittest.TestCase):
    def test_fixed_three_multi_relevant_and_rank_discount(self):
        labels = {A: "RELEVANT", B: "IRRELEVANT", C: "RELEVANT", D: "IRRELEVANT"}
        scores = m.scores([B, C, A, D], labels, True, A)
        self.assertEqual((scores["precision"], scores["recall"], scores["hit"]), (2 / 3, 1, 1))
        self.assertAlmostEqual(scores["ndcg"], (1 / math.log2(3) + .5) / (1 + 1 / math.log2(3)))
        scores = m.scores([C], labels, True, A)
        self.assertEqual((scores["precision"], scores["recall"], scores["representative_hit"]), (1 / 3, .5, 0))
        self.assertEqual(m.scores([], labels, True, A)["ndcg"], 0)

    def test_partial_human_judgment_never_implies_irrelevance(self):
        rows = list(m.template(DATA, set(MAPPING.values())))
        labels = m.judgments(rows, DATA, set(MAPPING.values()))
        scores = m.scores([A], labels["X1"], True, A)
        self.assertEqual(scores.pop("representative_hit"), 1)
        self.assertTrue(all(value is None for value in scores.values()))
        for invalid in (rows[:-1], [*rows, rows[0]], [{**rows[0], "judgment": "RELEVANT"}, *rows[1:]]):
            with self.assertRaises(ValueError):
                m.judgments(invalid, DATA, set(MAPPING.values()))

    def test_legacy_questions_and_known_failures_cannot_be_holdout(self):
        dataset = m.questions(m.BASE_QUESTIONS)
        self.assertEqual((len(dataset), sum(q[1] for q in dataset.values())), (30, 25))
        self.assertEqual({k for k, v in dataset.items() if v[0] == "development"}, m.REGRESSIONS)
        row = dict(m.BASE_QUESTIONS[0], split="holdout", origin="independent")
        for candidate in (row, {**row, "id": "New01"}):
            with self.assertRaises(ValueError):
                m.questions([candidate])
        self.assertEqual(m.questions([{**row, "id": "New01", "question": "합성 미사용 질문"}])["New01"][0], "holdout")

    def test_stage_failure_empty_and_unsupported_answer_are_separate(self):
        trace = fixture()
        trace["semantic"] = dict(ranks=[], failure="TIMEOUT")
        trace["keyword"] = dict(ranks=[dict(rank=1, candidate=ITEMS[0])], failure="NONE")
        trace.update(rrf=ITEMS[:1], accepted=[], excluded=ITEMS[:1], productStatus="NO_MATCH", evidence=[])
        labels = m.judgments(m.template(DATA, set(MAPPING.values())), DATA, set(MAPPING.values()))
        rows = m.evaluate(DATA, labels, {"X1": {"trace": trace}, "X2": {"trace": fixture()}}, GEN, MAPPING)
        summary = {(s["split"], s["stage"]): s for s in m.summarize(rows)}
        self.assertEqual(summary["development", "semantic"]["outcomes"], {"TIMEOUT": 1})
        self.assertEqual(summary["development", "product"]["metrics"]["wrong_no_match"], dict(mean=1, n=1))
        self.assertEqual(summary["holdout", "product"]["metrics"]["unsupported_answer"], dict(mean=1, n=1))
        self.assertEqual(summary["holdout", "product"]["metrics"]["recall"], dict(mean=None, n=0))
        product = next(r for r in rows if r["stage"] == "product" and r["question_id"] == "X1")
        self.assertEqual((product["accepted"], product["excluded"], product["outcome"]), (0, 1, "EMPTY"))

    def test_missing_stale_or_failed_request_is_not_a_measured_miss(self):
        labels = {q: {} for q in DATA}
        for records in ({}, {"X1": {"failure": "ERROR"}}, {"X1": {"trace": dict(fixture(), productStatus="STALE", evidence=[])}}):
            rows = m.evaluate(DATA, {q: {A: "UNJUDGED"} for q in labels}, records, GEN, MAPPING)
            row = next(r for r in rows if r["question_id"] == "X1" and r["stage"] == "product")
            self.assertIsNone(row["representative_hit"])
            self.assertIsNone(row["wrong_no_match"])

    def test_corpus_drift_rank_and_filter_integrity(self):
        for trace in (dict(fixture(), generation=ITEMS[0]["chunk"]), dict(fixture(), eligible=ITEMS[:-1]),
                      dict(fixture(), excluded=[]), dict(fixture(), evidence=["e" * 64]),
                      dict(fixture(), semantic=dict(failure="NONE", ranks=[dict(rank=2, candidate=ITEMS[0])]))):
            with self.assertRaises(ValueError):
                m.decode(trace, GEN, MAPPING)

    def test_offline_template_to_score_uses_new_external_outputs(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            corpus, questions, traces = root / "corpus.json", root / "questions.csv", root / "traces.jsonl"
            corpus.write_text(json.dumps(dict(generation=GEN, eligible=ITEMS)))
            questions.write_text(f"id,question,gold_scope,gold_claim_ids,split\nX1,synthetic,one_known_relevant,{A},development\n")
            args = ["--corpus", str(corpus), "--questions", str(questions)]
            m.main(["template", *args, "--output-dir", str(root / "sheet")])
            sheet = root / "sheet" / "judgments.csv"
            rows = m.read_input(sheet)[0]
            self.assertEqual(len(rows), 4)
            reviewed = root / "reviewed.csv"
            m.write_csv(reviewed, m.FIELDS, [dict(r, source="HUMAN", judgment="RELEVANT" if r["claim_id"] == A
                                                  else "IRRELEVANT") for r in rows])
            traces.write_text(json.dumps(dict(question_id="X1", trace=fixture())))
            m.main(["score", *args, "--output-dir", str(root / "score"), "--judgments", str(reviewed), "--traces", str(traces)])
            with (root / "score/metrics.csv").open() as f:
                final = next(r for r in csv.DictReader(f) if r["stage"] == "product")
            self.assertAlmostEqual(float(final["precision"]), 1 / 3)
            self.assertEqual(float(final["recall"]), 1)
