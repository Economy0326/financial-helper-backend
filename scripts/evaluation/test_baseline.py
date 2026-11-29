import json
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch
from uuid import UUID

import baseline as b
import ranking_metrics as m


class BaselinePreparationTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.corpus = dict(generation=str(b.GENERATION), revision=3,
                           eligible=[dict(chunk=str(UUID(int=i)), claim=f"{i:064x}") for i in range(1, 42)])
        self.mapping = b.eligible(self.corpus)
        self.args = SimpleNamespace(mode="capture", approved=True, corpus=self.root / "corpus.json",
                                    lock=self.root / "lock.json", holdout=self.root / "holdout.csv", sheet=self.root / "reviews.csv")
        self.args.corpus.write_text(json.dumps(self.corpus))
        self.private = "PRIVATE_FIXTURE_ONLY"
        def question(qid, supported, split):
            return dict(id=qid, question=self.private + qid, gold_scope="answerable" if supported else "no_approved_answer",
                        gold_claim_ids="", origin="independent", split=split)
        dev = [question(q, q != "Q29", "development") for q in b.DEV]
        self.enterContext(patch.object(m, "BASE_QUESTIONS", dev))
        holdout = [question(q, q != "H03", "holdout") for q in b.HOLDOUT]
        m.write_csv(self.args.holdout, holdout[0].keys(), holdout)
        self.sheet = list(b.review_sheet(self.mapping))
        self.sheet[0].update(review_status="DEFERRED")
        self.sheet[1].update(judgment="RELEVANT", source="HUMAN", reason_code="DIRECT", review_status="REVIEWED")
        m.write_csv(self.args.sheet, b.FIELDS, self.sheet)
        self.spec = b.freeze(self.corpus, self.args.holdout, self.args.sheet)[-1]
        self.args.lock.write_text(json.dumps(self.spec))
        self.services = Mock()

    def test_sheet_covers_entire_pilot_and_rejects_bad_review(self):
        self.assertEqual(len({(r["question_id"], r["claim_id"]) for r in self.sheet}), 410)
        for update in (dict(question_id="X"), dict(claim_id=self.sheet[0]["claim_id"]), dict(reason_code=self.private),
                       dict(review_status="PENDING"), dict(source="RULE")):
            with self.subTest(fields=tuple(update)):
                path = self.root / ("invalid_" + next(iter(update)) + ".csv")
                rows = self.sheet.copy()
                rows[1] = dict(rows[1], **update)
                m.write_csv(path, b.FIELDS, rows)
                with self.assertRaises(ValueError):
                    b.freeze(self.corpus, self.args.holdout, path)

    def test_holdout_must_be_new_and_in_order(self):
        rows = m.read_input(self.args.holdout)[0]
        rows[0]["question"] = self.private + "Q03"
        path = self.root / "duplicate.csv"
        m.write_csv(path, rows[0].keys(), rows)
        with self.assertRaises(ValueError):
            b.pilot(path)

    def test_denied_preflight_never_searches_or_creates_output(self):
        self.services.preflight.side_effect = ValueError("synthetic")
        talk = Mock()
        out = self.root / "run"
        with self.assertRaises(ValueError):
            b.collect(self.services, self.args, out, talk)
        self.services.preflight.assert_called_once()
        talk.assert_not_called()
        self.assertFalse(out.exists())

    def test_changed_lock_output_or_missing_consent_blocks_before_services(self):
        for key in ("judgments_sha256", "questions_sha256", "environment_sha256", "protocol"):
            self.args.lock.write_text(json.dumps(dict(self.spec, **{key: "different"})))
            with self.assertRaises(ValueError):
                b.collect(self.services, self.args, self.root / "new")
        self.args.lock.write_text(json.dumps(self.spec))
        for output in (m.BASELINE, self.root):
            with self.assertRaises(ValueError):
                b.collect(self.services, self.args, output)
        self.args.approved = False
        with self.assertRaises(ValueError):
            b.collect(self.services, self.args, self.root / "new")
        self.services.preflight.assert_not_called()

    def test_changed_runtime_stops_before_questions(self):
        talk = Mock()
        with patch.object(b, "observe_environment", return_value=dict(self.corpus, revision=4)), self.assertRaises(ValueError):
            b.collect(self.services, self.args, self.root / "new", talk)
        talk.assert_not_called()

    def trace(self):
        items = self.corpus["eligible"]
        return dict(generation=str(b.GENERATION), eligible=items, keyword=dict(ranks=[], failure="NONE"),
                    semantic=dict(ranks=[dict(rank=1, candidate=items[0])], failure="NONE"), rrf=items[:1],
                    accepted=items[:1], excluded=[], decisions=[dict(chunk=items[0]["chunk"], reason="PURPOSE_MATCH")],
                    events=[], productStatus="READY_CANDIDATES", evidence=[items[0]["claim"]])

    def test_trace_output_rejects_extra_data_or_invalid_id(self):
        for item in (dict(self.corpus["eligible"][0], excerpt=self.private), self.corpus["eligible"][1] | dict(claim="a"*64)):
            trace = self.trace()
            trace["semantic"]["ranks"][0]["candidate"] = item
            with self.assertRaises(ValueError):
                b.check_trace(trace, str(b.GENERATION), self.mapping)

    def test_inspect_then_synthetic_capture_keeps_text_out_of_files(self):
        talk = Mock(return_value=dict(trace=self.trace(), elapsed_ns=123))
        with patch.object(b, "observe_environment", return_value=self.corpus):
            self.args.mode = "inspect"
            b.collect(self.services, self.args, self.root / "inspect", talk)
            talk.assert_not_called()
            self.args.mode = "capture"
            out = self.root / "capture"
            b.collect(self.services, self.args, out, talk)
        self.assertEqual(talk.call_count, len(b.DEV))
        self.assertEqual([json.loads(line)["question_id"] for line in (out / "traces.jsonl").read_text().splitlines()], list(b.DEV))
        self.assertIn("NOT_YET_JUDGED", (out / "metrics.csv").read_text())
        for path in out.iterdir():
            self.assertNotIn(self.private, path.read_text())
        groups = json.loads((out / "summary.json").read_text())
        self.assertTrue(all(g["metrics"]["precision"] == {"mean": None, "n": 0} for g in groups))

    def test_changed_index_bytes_change_fingerprint(self):
        artifact = self.root / "index"
        artifact.mkdir()
        part = artifact / "part"
        part.write_bytes(b"a")
        before = b.index_fingerprint(artifact)
        part.write_bytes(b"b")
        self.assertNotEqual(before, b.index_fingerprint(artifact))

    def test_identification_checks_parent_eligibility_and_index_before_search(self):
        self.services.java.pid = b.os.getppid()
        self.services.generation = str(b.GENERATION)
        self.services.claim_map.return_value = self.mapping
        self.services.sql.return_value = "synthetic database settings"
        self.services.docker.return_value = "synthetic image"
        self.services.kure = "http://127.0.0.1:40402"
        self.services.kure_process.environ.return_value = dict(TEMP=str(self.root), HF_HUB_OFFLINE="1",
                                                               TRANSFORMERS_OFFLINE="1", KURE_DEVICE="cpu")
        args = SimpleNamespace(generation_revision=3, isolation_id="0" * 32)
        index = self.root / ("fh-isolated-kure-" + args.isolation_id) / str(b.GENERATION)
        index.mkdir(parents=True)
        (index / "part").write_bytes(b"synthetic")
        manifest = dict(generationId=str(b.GENERATION), corpusSnapshotSha256="a"*64, documentIds=list(self.mapping))
        readiness = dict(ready=True, indexMetadataJson=json.dumps(manifest))
        identity = dict(chunks=list(self.mapping), documents=5, rrfK=60, corpusHash="a"*64, worker={"java": "test"})
        talk = Mock(return_value=identity)
        with patch.object(b, "request", side_effect=[readiness, {"runtimeVersion": "test"}]):
            observed = b.observe_environment(self.services, args, talk)
        self.assertEqual(b.eligible(observed), self.mapping)
        talk.assert_called_once_with(dict(op="identify", generation=str(b.GENERATION)))
        talk.reset_mock()
        self.services.java.pid = -1
        with self.assertRaises(ValueError):
            b.observe_environment(self.services, args, talk)
        talk.assert_not_called()

    def test_partial_capture_reports_failed_question_ids_without_private_errors(self):
        replies = [dict(failure="TIMEOUT", elapsed_ns=456)] + [dict(trace=self.trace(), elapsed_ns=123)] * 9
        out = self.root / "partial"
        with patch.object(b, "observe_environment", return_value=self.corpus), self.assertRaises(ValueError):
            b.collect(self.services, self.args, out, Mock(side_effect=replies))
        self.assertEqual(json.loads((out / "result.json").read_text()), dict(status="FAILED", failed_items=["Q01"]))
