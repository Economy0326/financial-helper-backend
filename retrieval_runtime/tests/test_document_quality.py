import json
import unittest
import tempfile
import shutil
import subprocess
from pathlib import Path
from collections import Counter
from unittest.mock import patch
from document_quality import RUBRIC, blank_grade, configure, distribution, metrics, rate, spans_for, stage
from document_quality import MODEL, PAID_LIMITS, citation_count, claim_continuation, cumulative_report, fingerprint, read_json, resume_balance, save
from document_quality import MANIFEST, ORIGINAL_FREEZE, JSON_REVIEW_FREEZE, ROOT


class DocumentQualityContracts(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        # Verify the archived Chat protocol against the source revision named by its
        # freeze. The executable runner still checks its actual tree at dispatch.
        revision = "e8e3c27ebafdc5d9ca3df9e535879b2f0e325467"
        directory = tempfile.TemporaryDirectory()
        cls.addClassCleanup(directory.cleanup)
        cls.study_tree = Path(directory.name)
        for manifest in (MANIFEST, MANIFEST.parent.with_name("document-quality-5d") / MANIFEST.name):
            for line in manifest.read_text("ascii").splitlines():
                _, name = line.split("  ")
                if not name.startswith(("src/test/resources/", "src/main/")) or ".." in Path(name).parts:
                    raise ValueError("Unexpected historical asset")
                dest = cls.study_tree / name
                if dest.exists():
                    continue
                dest.parent.mkdir(parents=True, exist_ok=True)
                if name.startswith("src/test/resources/"):
                    shutil.copyfile(ROOT / name, dest)
                else:
                    dest.write_bytes(subprocess.check_output(["git","show",revision+":"+name], cwd=ROOT))
        override = patch("document_quality.ROOT", cls.study_tree)
        override.start()
        cls.addClassCleanup(override.stop)

    def test_paired_study_freeze_cohorts_and_approval(self):
        from document_quality import STUDY_FREEZE, STUDY_LIMITS
        mode=["--quality","--study-5d"]
        env=configure(mode)
        self.assertNotIn("RAG_API_KEY",env)
        self.assertEqual(env["QUALITY_MODE"],"loopback")
        study=read_json(Path(env["QUALITY_CASES"]))
        old=read_json(RUBRIC)
        self.assertEqual(Counter(c["split"] for c in study["cases"]),{"regression":16,"independent":16})
        self.assertEqual(study["injections"],old["injections"])
        original={c["id"]:c for c in old["cases"]}
        for c in study["cases"]:
            if c["id"] in original:
                self.assertEqual(original[c["id"]],c|{"split":original[c["id"]]["split"]})
            else:
                self.assertNotIn(c["question"],[x["question"] for x in old["cases"]])
        limits=[v for key,cap in STUDY_LIMITS.items() for v in ("--max-"+key,str(cap))]
        with patch.dict("os.environ",{"OPENAI_API_KEY":"fixture"},clear=True):
            opts=mode+["--paid-synthetic"]+limits
            with self.assertRaises(SystemExit):
                configure(opts+["--approve-manifest",JSON_REVIEW_FREEZE])
            with self.assertRaises(SystemExit):
                configure(opts+["--approve-manifest",STUDY_FREEZE,"--max-calls","77"])
            for digest in (STUDY_FREEZE, env["QUALITY_MANIFEST"]):
                with self.assertRaises(SystemExit):
                    configure(opts+["--approve-manifest",digest])

    def test_scripted_followup_requires_successful_first_turn(self):
        from document_quality import study_metrics
        cases={"first":{"previous":""},"second":{"previous":"first"}}
        def row(id,status):
            return {"caseId":id,"id":id,"A":{"status":status},"calls":[],
                    "final":{"status":status,"reviewed":True}}
        grades={k:blank_grade()|{"correct":True,"clarification_appropriate":True} for k in cases}
        grades["second"]["fixed_reply_answers_clarification"]=True
        rows=[row("first","CLARIFICATION"),row("second","FULL")]
        rows[0]["final"]={"status":"INVALID_RESPONSE","reviewed":False}
        rows[0]["review"]={"verdict":"REJECT","checkedPoints":[]}
        stats=study_metrics(rows,cases,grades)
        self.assertTrue(stats["A"]["followups"]["second"]["linked_pair_success"])
        self.assertEqual(stats["B"]["followups"]["second"],{"fixed_followup_correct":True,"linked_pair_success":False})

    def test_regression_freeze_preserves_historical_assets_and_requires_fresh_paid_approval(self):
        historical = MANIFEST.with_name("freeze-5b.sha256")
        self.assertEqual(fingerprint(historical), JSON_REVIEW_FREEZE)
        old = historical.read_text("ascii")
        service = self.study_tree/"src/main/java/com/financialhelper/retrieval/DocumentRagService.java"
        self.assertEqual(MANIFEST.with_name("freeze.sha256").read_text("ascii"), old.replace(
            "eef93b21357f853da39b903247eef195e094728d0966a671212b8018e8730655", "df17874ccafa1865a8dbe47a901a6b2195090c58fe4a8f86d0bcb50e80e63a7e"))
        self.assertIn(fingerprint(service), MANIFEST.read_text("ascii"))
        for digest in (JSON_REVIEW_FREEZE, fingerprint(MANIFEST)):
            options = ["--quality","--paid-synthetic","--approve-manifest",digest]
            for key,cap in PAID_LIMITS.items():
                options += ["--max-"+key,str(cap)]
            with self.assertRaises(SystemExit), patch.dict("os.environ",{"RAG_API_KEY":"fixture"}):
                configure(options)

    def test_reconcile_and_continue_without_replaying_or_rewriting_prior_attempts(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            prior = root/"build/reports/document-hybrid/first"
            shutil.copytree(RUBRIC.parent,prior/"protocol")
            shutil.copyfile(MANIFEST, prior/"protocol/freeze.sha256")
            config = {"QUALITY_MODE":"approved-synthetic","QUALITY_SPLIT":"all","QUALITY_TRACK":"all",
                      **{"QUALITY_MAX_"+k.upper():str(v) for k,v in PAID_LIMITS.items()}}
            save(prior/"run.json",config)
            save(prior/"summary.json",{"mode":"provider","providerCalls":2,"requests":1})
            usage = {"inputTokens":2332,"outputTokens":99,"cachedInputTokens":0,"nanoUsd":2194500}
            row = {"id":"Q01","caseId":"Q01","split":"dev","track":"natural","mode":"provider","model":MODEL,
                   "calls":[{"role":"generate",**usage},{"role":"review","inputBytes":11529}],
                   "final":{"status":"MODEL_UNAVAILABLE","points":[],"reviewed":False},"budgetStop":True}
            pairs = prior/"pairs.jsonl"
            pairs.write_text(json.dumps(row)+"\n","utf8")
            digest = fingerprint(pairs)
            receipt = {"pairsSha256":digest,"finalized":True,"adjustments":{"Q01/review":{
                "inputTokens":30,"outputTokens":1,"cachedInputTokens":0}}}
            rows,balance = resume_balance(prior,receipt,config)
            self.assertEqual(balance,{"QUALITY_PRIOR_IDS":"Q01","QUALITY_PRIOR_CALLS":"2",
                             "QUALITY_PRIOR_TOKENS":"2462","QUALITY_PRIOR_NANO_USD":"2221500"})
            receipt_path = root/"receipt.json"
            save(receipt_path,receipt)
            options = ["--quality","--paid-synthetic","--approve-manifest",fingerprint(MANIFEST),
                       "--resume-from",str(prior),"--reconciliation",str(receipt_path)]
            for key,cap in PAID_LIMITS.items():
                options += ["--max-"+key,str(cap)]
            with patch("document_quality.JSON_REVIEW_FREEZE", fingerprint(MANIFEST)), patch("document_quality.REPORTS",prior.parent), patch.dict("os.environ",{"OPENAI_API_KEY":"fixture-fallback"},clear=True):
                self.assertEqual(configure(options)["QUALITY_PRIOR_CALLS"],"2")
                self.assertEqual(configure(options)["RAG_API_KEY"],"fixture-fallback")
                with patch.dict("os.environ",{"RAG_API_KEY":"fixture-preferred"}):
                    self.assertEqual(configure(options)["RAG_API_KEY"],"fixture-preferred")
            for bad in ({"finalized":False},{"pairsSha256":"different"},{"adjustments":{}},
                        {"adjustments":{"Q01/review":{"inputTokens":-1,"outputTokens":0,"cachedInputTokens":0}}}):
                with self.assertRaises(ValueError):
                    resume_balance(prior,receipt|bad,config)
            for key,value in (("CALLS","2"),("TOKENS","2400"),("REQUESTS","1")):
                reduced = config|{"QUALITY_MAX_"+key:value}
                save(prior/"run.json",reduced)
                with self.assertRaisesRegex(ValueError,"exhausted"):
                    resume_balance(prior,receipt,reduced)
            save(prior/"run.json",config)
            expensive = {"inputTokens":300000,"outputTokens":250000,"cachedInputTokens":0}
            with self.assertRaisesRegex(ValueError,"exhausted"):
                resume_balance(prior,receipt|{"adjustments":{"Q01/review":expensive}},config)
            with self.assertRaisesRegex(ValueError,"differs"):
                resume_balance(prior,receipt,config|{"QUALITY_MAX_CENTS":"99"})
            claim_continuation(root,"approved")
            with self.assertRaises(FileExistsError):
                claim_continuation(root,"approved")

            # Use real gold anchors with a deliberately empty result; exercise ordinary report aggregation.
            sources = {"sources":{},"chunks":{},"anchors":{k:{"doc":v[0],"start":0,"end":1,"quote":v[1]}
                       for k,v in read_json(RUBRIC)["anchors"].items()}}
            new = root/"second"
            shutil.copytree(prior/"protocol",new/"protocol")
            for directory,case in ((prior,"Q01"),(new,"Q02")):
                save(directory/"sources.json",sources)
                save(directory/"human-grades.json",{case:blank_grade()})
            (new/"pairs.jsonl").write_text(json.dumps(row|{"id":"Q02","caseId":"Q02","calls":[]})+"\n","utf8")
            cumulative_report(new,prior,balance|{"QUALITY_PARENT_SHA256":digest,
                    "QUALITY_PRIOR_METERING":json.dumps([[usage,rows[0]["calls"][1]]])})
            self.assertEqual(read_json(new/"cumulative/summary.json")["requests"],2)
            self.assertEqual(read_json(new/"cumulative/summary.json")["actualUsd"],0.0022215)
            self.assertEqual(fingerprint(pairs),digest)

            # Exercise the cross-protocol route with a receipt bound to synthetic attempts.
            old_manifest = MANIFEST.with_name("freeze-5b.sha256").read_text("utf8").replace(
                "eef93b21357f853da39b903247eef195e094728d0966a671212b8018e8730655",
                "24470a38a49345f9369a5c1d63b6f3d32c1f340a8dfcb8cd05047fe464d62060")
            (prior/"protocol/freeze.sha256").write_text(old_manifest,"utf8")
            self.assertEqual(fingerprint(prior/"protocol/freeze.sha256"),ORIGINAL_FREEZE)
            with self.assertRaisesRegex(ValueError,"transition"):
                resume_balance(prior,receipt,config,JSON_REVIEW_FREEZE)  # synthetic pairs are not Q01's actual ledger
            with patch("document_quality.MANIFEST",MANIFEST.with_name("freeze-5b.sha256")), patch("document_quality.Q01_PAIRS",digest), patch("document_quality.Q01_RUN",fingerprint(prior/"run.json")):
                for approval in (None,ORIGINAL_FREEZE,"other"):
                    with self.assertRaisesRegex(ValueError,"transition"):
                        resume_balance(prior,receipt,config,approval)
                self.assertEqual(resume_balance(prior,receipt,config,JSON_REVIEW_FREEZE)[1],balance)
                conservative = {"pairsSha256":digest,"finalized":False,"adjustments":{},"attempt":"Q01/review",
                                "basis":"approved-full-reservation","reservedTokens":12457,"reservedNanoUsd":12342750}
                history, carried = resume_balance(prior,conservative,config,JSON_REVIEW_FREEZE)
                self.assertEqual(carried,balance|{"QUALITY_PRIOR_TOKENS":"14888","QUALITY_PRIOR_NANO_USD":"14537250"})
                self.assertIsNone(history[0]["calls"][1].get("nanoUsd"))
                self.assertIsNone(history[0]["calls"][1].get("inputTokens"))
                for bad in ({"finalized":True},{"attempt":"Q01/generate"},{"reservedTokens":12456},
                            {"reservedNanoUsd":0},{"pairsSha256":"other"},{"adjustments":receipt["adjustments"]}):
                    with self.assertRaises(ValueError):
                        resume_balance(prior,conservative|bad,config,JSON_REVIEW_FREEZE)
                with self.assertRaisesRegex(ValueError,"reconciliation"):
                    resume_balance(prior,receipt|{"finalized":False},config,JSON_REVIEW_FREEZE)
                other = root/"cross-protocol"
                shutil.copytree(new,other,ignore=shutil.ignore_patterns("cumulative"))
                shutil.copyfile(MANIFEST.with_name("freeze-5b.sha256"),other/"protocol/freeze.sha256")
                cumulative_report(other,prior,balance|{"QUALITY_PARENT_SHA256":digest,
                        "QUALITY_PARENT_MANIFEST":ORIGINAL_FREEZE,"QUALITY_MANIFEST":JSON_REVIEW_FREEZE,
                        "QUALITY_PRIOR_METERING":json.dumps([[usage,rows[0]["calls"][1]]])})
                ledger = read_json(other/"cumulative/segments.json")
                self.assertEqual(ledger["attempts"],2)
                self.assertEqual(ledger["nanoUsd"],2221500)
                self.assertEqual(ledger["previous"]["manifest"],ORIGINAL_FREEZE)
                self.assertEqual(ledger["continuation"]["manifest"],JSON_REVIEW_FREEZE)
                self.assertFalse((other/"cumulative/summary.json").exists())

    def test_frozen_cohorts_and_followups(self):
        cfg=configure(["--quality"])
        self.assertEqual(cfg["QUALITY_MODE"],"loopback")
        self.assertNotIn("RAG_API_KEY",cfg)
        data=json.loads(RUBRIC.read_text("utf8"))
        cases={r["id"]:r for r in data["cases"]}
        self.assertEqual(Counter(c["split"] for c in cases.values()), {"dev":8,"final":32})
        self.assertEqual(len({r["question"] for r in cases.values()}),40)
        for c in cases.values():
            self.assertTrue(c["required"] and c["forbidden"])
            for a in c["anchors"]:
                self.assertIn(a,data["anchors"])
            if c["previous"]:
                self.assertEqual(cases[c["previous"]]["expected"],"CLARIFICATION")
                self.assertEqual(cases[c["previous"]]["split"],c["split"])
        self.assertEqual(sum(i["acceptable"] for i in data["injections"]),2)
        self.assertEqual(len(data["injections"]),12)

    def test_provider_is_explicit_and_budget_is_required(self):
        with patch.dict("os.environ",{},clear=True):
            for options in (["--paid-synthetic"],["--max-calls","93"],["--max-requests","0"],
                        ["--paid-synthetic","--max-calls","1","--max-requests","1","--max-cents","1","--max-tokens","5000"]):
                with self.assertRaises(SystemExit):
                    configure(["--quality",*options])

    def test_new_response_contract_in_evaluation_reports(self):
        for answer in ({"status":"INSUFFICIENT"}, {"status":"CLARIFICATION","points":None}):
            self.assertEqual(citation_count(answer),0)
        row = {"A":{"status":"PARTIAL"},"final":{"status":"INVALID_RESPONSE"}}
        self.assertEqual(stage(row|{"review":{"verdict":"REJECT","checkedPoints":[]}}),"SEMANTIC_REJECTION")
        self.assertEqual(stage(row|{"review":{"verdict":"PARTIAL","checkedPoints":[99]}}),"POSTCHECK_INVALID_RESPONSE")
        for decision, expected in (({"verdict":"REJECT"},"SEMANTIC_REJECTION"),
                                   ({"verdict":"CLARIFICATION"},"VERDICT_MISMATCH"),
                                   ({"verdict":"REJECT","checkedPoints":[]},"POSTCHECK_INVALID_RESPONSE")):
            self.assertEqual(stage(row|{"reviewWire":{"result":decision},"review":decision}),expected)

    def test_zero_denominator_and_uncertain_grades(self):
        self.assertIsNone(rate(0,0)["rate"])
        self.assertEqual(distribution([1,2,100])["p95"],100)
        c={"Q":{"expected":"FULL","required":["fact"],"previous":""}}
        r={"id":"Q","caseId":"Q","final":{"status":"INVALID_RESPONSE"}}
        m=metrics([r],c,{"Q":blank_grade()})
        self.assertEqual(m["A_human_graded"],0)
        self.assertIsNone(m["error_block"]["rate"])
        self.assertEqual(m["B"]["accuracy"]["rate"],0)

    def test_same_draft_counters_exclude_precheck_and_system_fault(self):
        c={"Q":{"expected":"INSUFFICIENT","required":["absent"],"previous":""}}
        rows=[]; grades={}
        for idx,(correct,end) in enumerate([(False,"REJECT"),(False,"PUBLISH"),(True,"REJECT"),(True,"TIMEOUT")]):
            k=str(idx)
            rows.append({"id":k,"caseId":"Q","A":{"status":"INSUFFICIENT","points":[]},
                         "review":{"verdict":"REJECT","coverage":[]} if end=="REJECT" else None,
                         "final":{"status":{"PUBLISH":"INSUFFICIENT","TIMEOUT":"MODEL_UNAVAILABLE","REJECT":"INVALID_RESPONSE"}[end],
                                  "points":[],"reviewed":end=="PUBLISH"}})
            grades[k]={"correct":correct,"errors":[],"requirements_met":0,"correct_citations":0}
        rows.append({"id":"bad","caseId":"Q","final":{"status":"INVALID_RESPONSE"}})
        grades["bad"]=blank_grade()
        m=metrics(rows,c,grades)
        self.assertEqual(m["error_block"],rate(1,2))
        self.assertEqual(m["overblock"],rate(1,2))
        self.assertEqual(m["wrong_published"],1)
        self.assertEqual(m["eligible_other_failure"],1)
        self.assertEqual(stage(rows[-1]),"PRECHECK_INVALID_RESPONSE")

    def test_expected_anchor_in_table_context_not_just_shared_document(self):
        source={"anchors":{"a":{"doc":"01-demo","start":2,"end":5}},
                "chunks":{"01:2":{"start":10,"end":20,"context":[{"start":1,"end":6}]},
                          "01:3":{"start":20,"end":30,"context":[]}}}
        self.assertEqual(spans_for(["a"],source,["01:2","01:3"]),{"a":["01:2"]})
