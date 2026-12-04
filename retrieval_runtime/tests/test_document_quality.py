import json
import unittest
from collections import Counter
from unittest.mock import patch
from document_quality import RUBRIC, blank_grade, configure, distribution, metrics, rate, spans_for, stage


class DocumentQualityContracts(unittest.TestCase):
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
