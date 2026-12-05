import contextlib
import io
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import run_guidance_study as study


class GuidanceStudyContract(unittest.TestCase):
    def test_schedule_and_frozen_assets(self):
        self.assertEqual(len(study.manifest()), 64)
        protocol = json.loads((study.DATA / "cases.json").read_text("utf8"))
        controls = json.loads((study.DATA / "controls.json").read_text("utf8"))
        self.assertEqual([c["id"] for c in controls], protocol["controls"])
        self.assertEqual(len(set(protocol["controls"])), 8)
        turns = sum(1 + (c["route"] == "submit") for c in protocol["cases"])
        self.assertEqual(2 * turns + len(controls), protocol["maxCalls"])
        self.assertEqual(protocol["maxCalls"] * 800 + protocol["maxInputTokens"], protocol["maxTokens"])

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
