import json
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch
from uuid import UUID

import baseline as b
import baseline_spec as spec
import ranking_metrics as m


class ConfigurableBaselineTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.items = [dict(chunk=str(UUID(int=i)), claim=f"{i:064x}") for i in (1, 2, 3)]
        self.mapping = m.corpus_map(self.items)
        self.args = SimpleNamespace(mode="capture", approved=True, corpus=self.root / "corpus.json",
                                    sheet=self.root / "sheet" / "judgments.csv", lock=self.root / "lock" / "lock.json",
                                    development=self.root / "development.csv", holdout=self.root / "holdout.csv")
        for split, qid in (("development", "D01"), ("holdout", "H01")):
            row = dict(id=qid, question="PRIVATE_SYNTHETIC_INPUT_" + qid, gold_scope="answerable"
                       if split == "development" else "no_approved_answer", gold_claim_ids="", split=split, origin="independent")
            m.write_csv(getattr(self.args, split), row, [row])
        self.corpus = dict(generation=str(UUID(int=17)), revision=9, documents=2, model=b.MODEL, tokenizer=b.MODEL,
                           model_revision=b.REVISION, tokenizer_revision=b.REVISION, eligible=self.items,
                           index_manifest_sha256="e"*64, index_files_sha256="f"*64)
        self.args.corpus.write_text(json.dumps(self.corpus))
        contract = dict(self.corpus)
        del contract["eligible"]
        contract.update(dataset_id="synthetic", dataset_version="1", claims=3, eligible_sha256=b.fingerprint(self.mapping),
                        development_sha256=b.digest(self.args.development), holdout_sha256=b.digest(self.args.holdout),
                        evaluation_commit="1"*40, top_k=3, rrf_k=60, tie_break="chunk_uuid_ascending")
        self.file = self.root / "spec.json"
        self.file.write_text(json.dumps(contract))
        self.args.spec_sha256 = b.digest(self.file)
        self.args.contract = spec.load("new-baseline", self.file, self.args.spec_sha256)
        self.code = self.enterContext(patch.object(spec, "verify_code", return_value="2"*40))
        self.services = Mock()
        self.original_observer = b.observe_environment
        self.inspect = self.enterContext(patch.object(b, "observe_environment", return_value=self.corpus))

    def cli(self, operation):
        args = [operation, "--profile", "new-baseline", "--spec", str(self.file), "--spec-sha256", self.args.spec_sha256,
                "--corpus", str(self.args.corpus), "--development", str(self.args.development),
                "--holdout", str(self.args.holdout), "--output-dir", str(self.root / operation)]
        if operation == "lock":
            args += ["--judgments", str(self.args.sheet)]
        b.main(args)

    def prepare(self):
        self.cli("sheet")
        self.cli("lock")

    def trace(self):
        return dict(generation=self.corpus["generation"], eligible=self.items, keyword=dict(ranks=[], failure="NONE"),
                    semantic=dict(ranks=[dict(rank=1, candidate=self.items[0])], failure="NONE"), rrf=self.items[:1],
                    accepted=self.items[:1], excluded=[], decisions=[dict(chunk=self.items[0]["chunk"], reason="PURPOSE_MATCH")],
                    events=[], productStatus="READY_CANDIDATES", evidence=[self.items[0]["claim"]])

    def test_before_and_after_use_one_lock_and_report_distinct_product_commits(self):
        self.prepare()
        self.assertEqual(len(m.read_input(self.args.sheet)[0]), 6)
        for name, sha in (("before", "2"*40), ("after", "3"*40)):
            self.code.return_value = sha
            run = self.root / name
            talk = Mock(return_value=dict(trace=self.trace(), elapsed_ns=123))
            b.collect(self.services, self.args, run, talk)
            self.assertEqual([call.args[0]["question"] for call in talk.call_args_list], ["PRIVATE_SYNTHETIC_INPUT_D01"])
            meta = json.loads((run / "run.json").read_bytes())
            self.assertEqual((meta["evaluation_commit"], meta["product_commit"]), ("1"*40, sha))
            self.assertEqual(meta["input_sha256"]["lock"], b.fingerprint(json.loads(self.args.lock.read_bytes())))
            summaries = json.loads((run / "summary.json").read_bytes())
            self.assertTrue(all(row["metrics"]["recall"]["n"] == 0 for row in summaries))
            self.assertEqual({s["split"] for s in summaries}, {"development"})
            for path in run.iterdir():
                self.assertNotIn("PRIVATE_SYNTHETIC", path.read_text())
                self.assertNotIn("H01", path.read_text())

    def test_explicit_holdout_uses_only_locked_holdout_questions(self):
        self.prepare()
        self.args.capture_split = "holdout"
        out = self.root / "sealed"
        talk = Mock(return_value=dict(trace=self.trace(), elapsed_ns=1))
        b.collect(self.services, self.args, out, talk)
        self.assertEqual([call.args[0]["question"] for call in talk.call_args_list], ["PRIVATE_SYNTHETIC_INPUT_H01"])
        summaries = json.loads((out / "summary.json").read_bytes())
        self.assertEqual({s["split"] for s in summaries}, {"holdout"})
        product = next(row for row in summaries if row["stage"] == "product")
        self.assertEqual(product["metrics"]["unsupported_answer"], {"mean": 1, "n": 1})

    def test_diagnostic_payload_is_allowlisted_and_matches_observed_partition(self):
        self.prepare()
        item = self.trace()["decisions"][0]
        for n, change in enumerate((dict(decisions=[dict(item, reason="PRIVATE_SYNTHETIC")]),
                                    dict(decisions=[dict(item, excerpt="PRIVATE_SYNTHETIC")]),
                                    dict(decisions=[dict(item, reason="NO_ANCHOR")]),
                                    dict(decisions=[]), dict(events=["PRIVATE_SYNTHETIC"]),
                                    dict(events=[dict(code="READY_RECHECK_DROPPED", chunk="PRIVATE_SYNTHETIC")]),
                                    dict(events=[dict(code="AMBIGUOUS_SCOPE", chunk=None, excerpt="PRIVATE_SYNTHETIC")]))):
            out = self.root / str(n)
            with self.assertRaises(ValueError):
                b.collect(self.services, self.args, out, Mock(return_value=dict(trace=self.trace() | change, elapsed_ns=1)))
            self.assertEqual((out / "traces.jsonl").read_bytes(), b"")

    def test_mismatch_in_observed_identity_blocks_before_first_search(self):
        self.prepare()
        swapped = [dict(self.items[0], claim=self.items[1]["claim"]), dict(self.items[1], claim=self.items[0]["claim"]), self.items[2]]
        for change in (dict(eligible=swapped), dict(eligible=self.items[:2]), dict(documents=1), dict(revision=10),
                       dict(generation=str(UUID(int=99))), dict(index_manifest_sha256="a"*64), dict(index_files_sha256="b"*64),
                       dict(tokenizer_revision="0"*40)):
            with self.subTest(fields=list(change)):
                self.inspect.return_value = dict(self.corpus, **change)
                talk = Mock()
                with self.assertRaises(ValueError):
                    b.collect(self.services, self.args, self.root / "failed", talk)
                talk.assert_not_called()
                self.assertFalse((self.root / "failed").exists())

    def test_missing_approval_changed_questions_or_judgments_never_contact_services(self):
        self.prepare()
        self.args.approved = False
        with self.assertRaises(ValueError):
            b.collect(self.services, self.args, self.root / "failed")
        self.args.approved = True
        for path in (self.args.development, self.args.holdout, self.args.sheet):
            old = path.read_bytes()
            path.write_bytes(old + b"\n")
            with self.assertRaises(ValueError):
                b.collect(self.services, self.args, self.root / "failed")
            path.write_bytes(old)
        self.inspect.assert_not_called()

    def test_wrong_split_and_duplicate_ids_fail_even_with_matching_file_hashes(self):
        dev = m.read_input(self.args.development)[0][0]
        for update in (dict(split="development"), dict(id=dev["id"]), dict(question=dev["question"])):
            h = dict(dev, id="H02", question="PRIVATE_SYNTHETIC_H02", split="holdout")
            h.update(update)
            p = self.root / ("bad_" + next(iter(update)) + ".csv")
            m.write_csv(p, h, [h])
            with self.assertRaises(ValueError):
                spec.split_questions(dict(self.args.contract, holdout_sha256=b.digest(p)), self.args.development, p)

    def test_default_archive_and_explicit_opt_in_do_not_accept_cross_profile_inputs(self):
        self.assertIsNone(spec.load("archived-v3", None, None))
        with self.assertRaises(ValueError):
            b.eligible(self.corpus)
        for profile, path, sha in (("archived-v3", self.file, self.args.spec_sha256),
                                   ("new-baseline", None, None), ("new-baseline", self.file, "0"*64)):
            with self.assertRaises(ValueError):
                spec.load(profile, path, sha)
        for change in (dict(top_k=5), dict(rrf_k=61), dict(tokenizer_revision="0"*40), dict(extra="PRIVATE_SYNTHETIC")):
            self.file.write_text(json.dumps(dict(self.args.contract, **change)))
            with self.assertRaises(ValueError):
                spec.load("new-baseline", self.file, b.digest(self.file))

    def test_private_trace_field_never_enters_raw_results(self):
        self.prepare()
        trace = self.trace()
        trace["semantic"]["ranks"][0]["candidate"] = dict(self.items[0], excerpt="PRIVATE_SYNTHETIC_EXCERPT")
        out = self.root / "invalid"
        with self.assertRaises(ValueError):
            b.collect(self.services, self.args, out, Mock(return_value=dict(trace=trace, elapsed_ns=1)))
        self.assertEqual((out / "traces.jsonl").read_bytes(), b"")
        self.assertTrue(all("PRIVATE_SYNTHETIC" not in path.read_text() for path in out.iterdir()))

    def test_inspection_compares_approved_metadata_to_isolated_runtime_before_export(self):
        # Exercise the live inspection implementation with synthetic Docker, runtime and JDBC replies.
        self.inspect.side_effect = self.original_observer
        self.args.mode = "inspect"
        self.args.isolation_id = "0"*32
        self.args.generation_revision = self.corpus["revision"]
        self.services.java.pid = b.os.getppid()
        self.services.generation = self.corpus["generation"]
        self.services.kure = "http://127.0.0.1:49180"
        self.services.claim_map.return_value = self.mapping
        self.services.sql.return_value = "synthetic settings"
        self.services.docker.return_value = "synthetic image ID"
        self.services.kure_process.environ.return_value = dict(TEMP=str(self.root), HF_HUB_OFFLINE="1",
                                                               TRANSFORMERS_OFFLINE="1", KURE_DEVICE="cpu")
        index = self.root / ("fh-isolated-kure-" + self.args.isolation_id) / self.services.generation
        index.mkdir(parents=True)
        runtime = dict(modelIdentifier=b.MODEL, tokenizerIdentifier=b.MODEL, modelRevision=b.REVISION, tokenizerRevision=b.REVISION)
        manifest = dict(runtime, generationId=self.services.generation, corpusSnapshotSha256="1"*64, documentIds=list(self.mapping))
        (index / "manifest.json").write_text(json.dumps(manifest))
        self.args.contract.update(index_files_sha256=b.index_fingerprint(index), index_manifest_sha256=b.fingerprint(manifest))
        ready = dict(indexMetadataJson=json.dumps(manifest), ready=True)
        identify = Mock(return_value=dict(chunks=list(self.mapping), documents=2, rrfK=60, corpusHash="1"*64, worker={"java": "test"}))
        with patch.object(b, "request", side_effect=[ready, runtime]):
            b.collect(self.services, self.args, self.root / "inspect", identify)
        identify.assert_called_once_with(dict(op="identify", generation=self.services.generation))
        (index / "manifest.json").write_text("changed bytes")
        with patch.object(b, "request", side_effect=[ready, runtime]), self.assertRaises(ValueError):
            b.collect(self.services, self.args, self.root / "rejected", identify)
        self.assertFalse((self.root / "rejected").exists())

    def test_worker_routes_approved_profile_and_rejects_wrong_requested_generation(self):
        env = dict(FH_TEST_RUN_ID="0"*32, KURE_RUNTIME_ENDPOINT="http://127.0.0.1:49092",
                   FH_BASELINE_MODE="inspect", FH_BASELINE_PROFILE="new-baseline", FH_BASELINE_SPEC=str(self.file),
                   FH_BASELINE_SPEC_SHA256=self.args.spec_sha256, FH_BASELINE_GENERATION=self.corpus["generation"],
                   FH_BASELINE_REVISION="9", FH_BASELINE_OUTPUT=str(self.root / "worker"),
                   FH_BASELINE_HOLDOUT=str(self.args.holdout), FH_BASELINE_DEVELOPMENT=str(self.args.development))
        with patch.dict(b.os.environ, env, clear=True), patch.object(b, "collect") as collect:
            b.worker(49080)
            _, args, _ = collect.call_args.args
            self.assertEqual(args.contract, self.args.contract)
            self.assertFalse(args.approved)
            b.os.environ["FH_BASELINE_REVISION"] = "3"
            with self.assertRaises(ValueError):
                b.worker(49080)
            collect.assert_called_once()
