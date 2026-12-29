import contextlib
import io
import json
import os
import subprocess
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import run_guidance_study as study
from summarize_guidance_study import summarize


class GuidanceStudyContract(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        # The study's source and protocol are immutable. Validate the retained
        # protocol against its recorded implementation, including retired files.
        revision = "11762bd9380a38bce9b34584805f1c5556911a79"
        directory = tempfile.TemporaryDirectory()
        cls.addClassCleanup(directory.cleanup)
        root = Path(directory.name)
        git_env = {key: value for key, value in os.environ.items() if not key.startswith("GIT_CONFIG_")}
        for line in (study.DATA / "freeze.sha256").read_text("ascii").splitlines():
            _, name = line.split("  ", 1)
            target = (root / name).resolve()
            if not target.is_relative_to(root):
                raise ValueError("Invalid historical path")
            target.parent.mkdir(parents=True, exist_ok=True)
            if name.startswith("src/test/resources/"):
                target.write_bytes((study.ROOT / name).read_bytes())
            else:
                target.write_bytes(subprocess.check_output(
                    ["git", "-c", "safe.directory=" + study.ROOT.as_posix(), "show", revision + ":" + name],
                    cwd=study.ROOT, env=git_env))
        source = patch.object(study, "ROOT", root)
        source.start()
        cls.addClassCleanup(source.stop)

    def test_schedule_and_frozen_assets(self):
        self.assertEqual(len(study.manifest()), 64)
        protocol = json.loads((study.DATA / "cases.json").read_text("utf8"))
        controls = json.loads((study.DATA / "controls.json").read_text("utf8"))
        self.assertEqual([c["id"] for c in controls], protocol["controls"])
        self.assertEqual(len(set(protocol["controls"])), 6)
        turns = sum(1 + (c["route"] == "submit") for c in protocol["cases"])
        self.assertEqual(2 * turns + 2 * len(controls) + 2, protocol["maxCalls"])
        self.assertEqual(protocol["maxCalls"] * 800 + 400 + protocol["maxInputTokens"], protocol["maxTokens"])

    def test_stopped_report_counts_only_reserved_attempts_and_keeps_known_cost(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            summary = {"manifest":study.manifest(), "mode":"provider", "providerAttempts":1,
                       "accountedNanoUsd":123, "stopped":True}
            (folder/"summary.json").write_text(json.dumps(summary), "utf8")
            calls = [{"case":"Q37/baseline", "phase":"control", "role":"verification", "reservedInput":500,
                      "usageNanoUsd":123, "schemaValid":False},
                     {"case":"Q37/candidate", "phase":"control", "role":"verification"}]
            (folder/"calls.jsonl").write_text("".join(json.dumps(c)+"\n" for c in calls), "utf8")
            result = summarize(folder)
            self.assertEqual(result["providerUsageNanoUsd"], 123)
            self.assertEqual(result["controlsObserved"], 1)
            self.assertEqual(len(result["controlsNotRun"]), 11)
            self.assertIn("Q37/candidate", result["controlsNotRun"])
            self.assertEqual(len(result["lengthNotRun"]), 2)
            calls[0]["usageNanoUsd"] = None
            (folder/"calls.jsonl").write_text(json.dumps(calls[0])+"\n", "utf8")
            self.assertIsNone(summarize(folder)["providerUsageNanoUsd"])

    def test_paid_requires_exact_separate_approval_and_exclusive_run(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(study,"ROOT",Path(tmp)), \
                patch.object(study,"manifest",return_value="new"), patch.dict(os.environ,{"RAG_API_KEY":"fixture"},clear=True), \
                contextlib.redirect_stderr(io.StringIO()):
            for args in (["--paid-synthetic"], ["--paid-synthetic","--approve-manifest","old"],
                         ["--loopback","--approve-manifest","new"]):
                with self.assertRaises(SystemExit):
                    study.configure(args)
            self.assertNotIn("RAG_API_KEY", study.configure(["--loopback"]))
            self.assertEqual(study.configure(["--paid-synthetic","--approve-manifest","new"])["GUIDANCE_MODE"],"approved-synthetic")
            with self.assertRaises(FileExistsError):
                study.configure(["--paid-synthetic","--approve-manifest","new"])
