"""Paired document RAG evaluation. Run through run_document_search.py --quality; no provider by default."""
import argparse
import hashlib
import json
import math
import os
import shutil
from pathlib import Path
from statistics import mean, median

ROOT = Path(__file__).resolve().parents[2]
DATA = ROOT / "src/test/resources/document-quality"
REPORTS = ROOT / "build/reports/document-hybrid"
RUBRIC = DATA / "rubric.json"
MANIFEST = DATA / "freeze-6a.sha256"
FLAGS = ("unsupported", "number_period_rate", "condition_exception", "table", "effective_date", "clarification_inappropriate")
NORMAL = {"FULL", "PARTIAL", "INSUFFICIENT", "CLARIFICATION"}
MODEL = "gpt-5.4-mini-2026-03-17"
PAID_LIMITS = dict(requests=52, calls=92, tokens=650000, cents=100)
# The only cross-protocol carry is the metering of the original Q01 attempt.
# The new freeze changes only DocumentRagService.REVIEW's JSON output instruction.
ORIGINAL_FREEZE = "c996373da2bb20f5262678a068f2f1a62ce7168685d029b96cca91d4ee40691b"
JSON_REVIEW_FREEZE = "6ed48ad571d85104698c3172a7f69b2e73cc2132696c06ed749ca5dac7cd7ad0"
STUDY_FREEZE = "c9a8f122e764ed768b13094cf3ae1c614ca53db9fbdddaa15c65c04b2ef8edce"
STUDY_LIMITS = dict(requests=44, calls=76, tokens=400000, cents=50)
Q01_RUN = "513d23c37b1897328625addbdc499cde9658279a9f6ad8939317b6c91050137b"
Q01_PAIRS = "07a8faeb93c95754b7e8de5ca034c7f80db7c20553944722025aba18f70f3bb2"


def read_json(path):
    return json.loads(path.read_text("utf8"))


def fingerprint(path):
    return hashlib.sha256(path.read_bytes().replace(b"\r\n", b"\n")).hexdigest()


def resume_balance(prior, receipt, env, approved_manifest=None):
    """Reconcile a completed runner segment against its immutable raw attempts."""
    config = read_json(prior/"run.json")
    protocol = prior/"protocol"
    if (config != {k:v for k,v in env.items() if k.startswith("QUALITY_") and k!="QUALITY_CASES"}
            or any(fingerprint(protocol/name) != fingerprint(DATA/name)
                   for name in ("grading.md", "rubric.json"))):
        raise ValueError("Prior run configuration or frozen protocol differs")
    pairs = prior/"pairs.jsonl"
    parent_hash = fingerprint(protocol/"freeze.sha256")
    current_hash = fingerprint(MANIFEST)
    if parent_hash != current_hash or fingerprint(pairs) == Q01_PAIRS or prior.name == "fh_doc_2efb8cb6b455ab75":
        if (parent_hash != ORIGINAL_FREEZE or current_hash != JSON_REVIEW_FREEZE
                or approved_manifest != JSON_REVIEW_FREEZE or fingerprint(pairs) != Q01_PAIRS
                or fingerprint(prior/"run.json") != Q01_RUN):
            raise ValueError("Unapproved protocol transition or altered Q01 history")
    rows = [json.loads(line) for line in pairs.read_text("utf8").splitlines()]
    ids = [r["id"] for r in rows]
    rubric = read_json(RUBRIC)
    allowed = [c["id"] for c in rubric["cases"] + rubric["injections"]]
    if not ids or ids != allowed[:len(ids)]:
        raise ValueError("Prior run must be an ordered prefix of the approved cohort")
    summary = read_json(prior/"summary.json")
    count = sum(len(r["calls"]) for r in rows)
    if (summary["mode"] != "provider" or summary["providerCalls"] != count or summary["requests"] != len(rows)
            or any(r["model"] != MODEL or r["mode"] != "provider" for r in rows)):
        raise ValueError("Missing completed prior accounting or unexpected model")
    # This receipt settles only the runner budget. The original failed review has no provider usage.
    carry_reserve = receipt.get("basis") == "approved-full-reservation"
    reserve_key = "Q01/review"
    if carry_reserve and (fingerprint(pairs) != Q01_PAIRS or approved_manifest != JSON_REVIEW_FREEZE
            or receipt.get("finalized") is not False or receipt.get("attempt") != reserve_key
            or receipt.get("adjustments") != {}):
        raise ValueError("Invalid conservative reservation for prior attempt")
    if ((not carry_reserve and receipt.get("finalized") is not True) or receipt.get("pairsSha256") != fingerprint(pairs)
            or not isinstance(receipt.get("adjustments"), dict)):
        raise ValueError("Final usage reconciliation bound to the prior pairs is required")
    adjustments = dict(receipt["adjustments"])
    tokens = nano = 0
    for r in rows:
        roles = [m["role"] for m in r["calls"]]
        allowed_roles = ([],["generate"],["generate","review"]) if r["track"]=="natural" else ([],["review"])
        if roles not in allowed_roles:
            raise ValueError("Invalid prior attempt order")
        for m in r["calls"]:
            if m.get("nanoUsd") is None:
                if carry_reserve and r["id"]+"/"+m["role"] == reserve_key:
                    # Match the original Meter.Budget: UTF-8 input bytes, framing allowance, capped output.
                    input_bound = m["inputBytes"] + 128
                    reserved_tokens = input_bound + 800
                    reserved_nano = input_bound*750 + 800*4500
                    if (reserved_tokens != receipt.get("reservedTokens") or reserved_nano != receipt.get("reservedNanoUsd")
                            or (reserved_tokens, reserved_nano) != (12457, 12342750)):
                        raise ValueError("Conservative deduction must match the full approved reservation")
                    tokens += reserved_tokens
                    nano += reserved_nano
                    continue
                entry = adjustments.pop(r["id"]+"/"+m["role"], None)
                keys = {"inputTokens","outputTokens","cachedInputTokens"}
                if not isinstance(entry,dict) or set(entry)!=keys:
                    raise ValueError("Unresolved prior request usage")
                if any(m.get(k) is not None and m[k]!=v for k,v in entry.items()):
                    raise ValueError("Reconciliation contradicts observed usage")
                m.update(entry)
            i,o,c = (m.get(k) for k in ("inputTokens","outputTokens","cachedInputTokens"))
            if any(type(n) is not int or n<0 for n in (i,o,c)) or c>i:
                raise ValueError("Invalid reconciled token counts")
            cost = (i-c)*750+c*75+o*4500
            if m.get("nanoUsd") not in (None,cost):
                raise ValueError("Prior cost differs from pinned model rates")
            m["nanoUsd"] = cost
            tokens += i+o
            nano += cost
    if adjustments:
        raise ValueError("Unmatched reconciliation entries")
    if (len(ids)>=int(env["QUALITY_MAX_REQUESTS"]) or count>=int(env["QUALITY_MAX_CALLS"])
            or tokens>=int(env["QUALITY_MAX_TOKENS"]) or nano>=int(env["QUALITY_MAX_CENTS"])*10_000_000):
        raise ValueError("Cumulative evaluation budget exhausted")
    return rows, {"QUALITY_PRIOR_IDS":",".join(ids),"QUALITY_PRIOR_CALLS":str(count),
                  "QUALITY_PRIOR_TOKENS":str(tokens),"QUALITY_PRIOR_NANO_USD":str(nano)}


def configure(argv):
    parser = argparse.ArgumentParser()
    parser.add_argument("--quality", action="store_true", required=True)
    parser.add_argument("--study-5d", action="store_true")
    parser.add_argument("--paid-synthetic", action="store_true")
    parser.add_argument("--approve-manifest")
    parser.add_argument("--resume-from", type=Path)
    parser.add_argument("--reconciliation", type=Path)
    parser.add_argument("--split", choices=("all","dev","final"), default="all")
    parser.add_argument("--track", choices=("all","natural","controlled"), default="all")
    for name in ("requests", "calls", "tokens", "cents"):
        parser.add_argument("--max-"+name, type=int)
    args = parser.parse_args(argv)
    manifest = DATA.with_name("document-quality-5d")/"freeze-6a.sha256" if args.study_5d else MANIFEST
    if args.study_5d and args.paid_synthetic and fingerprint(manifest) != STUDY_FREEZE:
        parser.error("No paid approval for this structured response protocol")
    for line in manifest.read_text("utf8").splitlines():
        digest, filename = line.split("  ")
        if hashlib.sha256((ROOT/filename).read_bytes().replace(b"\r\n", b"\n")).hexdigest() != digest:
            raise ValueError("Frozen evaluation asset changed: " + filename)
    ceilings = PAID_LIMITS if args.paid_synthetic else dict(requests=52, calls=92, tokens=3_000_000, cents=300)
    if args.study_5d:
        if args.split!="all" or args.track!="all" or args.resume_from or args.reconciliation:
            parser.error("5-D requires one fresh paired study")
        ceilings = STUDY_LIMITS if args.paid_synthetic else ceilings | dict(requests=44,calls=76)
    env = {"QUALITY_CASES": str(manifest.parent/"rubric.json"), "QUALITY_MODE": "loopback",
           "QUALITY_SPLIT":args.split, "QUALITY_TRACK":args.track}
    if args.study_5d:
        env.update(QUALITY_PROTOCOL="6-A",QUALITY_MANIFEST=fingerprint(manifest))
    for key, ceiling in ceilings.items():
        value = getattr(args, "max_"+key)
        if value is None and not args.paid_synthetic:
            value = ceiling
        if value is None or not 0 < value <= ceiling:
            parser.error("explicit positive budget required, maximum "+key+"="+str(ceiling))
        env["QUALITY_MAX_"+key.upper()] = str(value)
    if args.paid_synthetic:
        if args.study_5d:
            key = os.environ.get("RAG_API_KEY") or os.environ.get("OPENAI_API_KEY")
            if args.approve_manifest != STUDY_FREEZE or not key:
                parser.error("5-D approval digest and process credential required")
            return env | {"QUALITY_MODE":"approved-synthetic","RAG_API_KEY":key}
        if fingerprint(MANIFEST) != JSON_REVIEW_FREEZE:
            parser.error("No paid approval for this regression protocol")
        key = os.environ.get("RAG_API_KEY") or os.environ.get("OPENAI_API_KEY")
        if args.approve_manifest != fingerprint(MANIFEST) or not key:
            parser.error("approved manifest and process credential required")
        if not args.resume_from or not args.reconciliation or args.split!="all" or args.track!="all":
            parser.error("paid continuation requires prior run and approved usage reconciliation")
        prior = args.resume_from.resolve()
        existing = [p.parent.resolve() for p in REPORTS.glob("*/run.json")
                    if read_json(p).get("QUALITY_MODE")=="approved-synthetic"]
        if existing != [prior]:
            parser.error("Expected the sole previous paid run; inspect newer or interrupted attempts")
        env["QUALITY_MODE"] = "approved-synthetic"
        rows, balance = resume_balance(prior, read_json(args.reconciliation), env, args.approve_manifest)
        env.update(balance, RAG_API_KEY=key, QUALITY_PARENT=prior.name,
                   QUALITY_PARENT_MANIFEST=fingerprint(prior/"protocol/freeze.sha256"),
                   QUALITY_MANIFEST=args.approve_manifest,
                   QUALITY_PARENT_SHA256=fingerprint(prior/"pairs.jsonl"))
        # Only reconciled metering is needed in the derived aggregate. Never copy arbitrary receipt fields.
        env["QUALITY_PRIOR_METERING"] = json.dumps([[{k:m.get(k) for k in
                ("inputTokens","outputTokens","cachedInputTokens","nanoUsd")} for m in r["calls"]] for r in rows])
    elif args.resume_from or args.reconciliation:
        parser.error("resume options apply only to paid continuation")
    return env


def claim_continuation(reports, manifest_hash):
    # Atomic and durable across concurrent runners and crashes, including a crash before pairs.jsonl is flushed.
    with (reports/("continuation-"+manifest_hash+".lock")).open("x",encoding="ascii") as f:
        f.write("One continuation started. Reconcile its attempts before authorizing another.\n")


def cumulative_report(directory, prior, env):
    if fingerprint(prior/"pairs.jsonl") != env["QUALITY_PARENT_SHA256"]:
        raise ValueError("Prior attempts changed during continuation")
    if read_json(prior/"sources.json") != read_json(directory/"sources.json"):
        raise ValueError("Synthetic sources or chunk locations changed")
    old = [json.loads(s) for s in (prior/"pairs.jsonl").read_text("utf8").splitlines()]
    new = [json.loads(s) for s in (directory/"pairs.jsonl").read_text("utf8").splitlines()]
    ids = [r["id"] for r in old+new]
    if len(ids)!=len(set(ids)):
        raise ValueError("Repeated scenario across evaluation segments")
    for row, metering in zip(old,json.loads(env["QUALITY_PRIOR_METERING"]),strict=True):
        for call, reconciled in zip(row["calls"],metering,strict=True):
            call.update(reconciled)
    out = directory/"cumulative"
    out.mkdir()
    parent_hash = fingerprint(prior/"protocol/freeze.sha256")
    current_hash = fingerprint(directory/"protocol/freeze.sha256")
    if parent_hash != env.get("QUALITY_PARENT_MANIFEST",parent_hash) or current_hash != env.get("QUALITY_MANIFEST",current_hash):
        raise ValueError("Run protocol changed during continuation")
    if parent_hash != current_hash:
        # Keep the old development failure and the new dev/final metrics in their own reports.
        calls = [call for row in old+new for call in row["calls"]]
        def total(field):
            return sum(c[field] for c in calls) if all(c.get(field) is not None for c in calls) else None
        save(out/"segments.json",{
            "previous":{"run":prior.name,"manifest":parent_hash,"scenarios":len(old)},
            "continuation":{"run":directory.name,"manifest":current_hash,"scenarios":len(new)},
            "attempts":len(calls),"inputTokens":total("inputTokens"),"outputTokens":total("outputTokens"),
            "cachedInputTokens":total("cachedInputTokens"),"nanoUsd":total("nanoUsd"),
            "previousBudgetTokens":int(env["QUALITY_PRIOR_TOKENS"]),
            "previousBudgetNanoUsd":int(env["QUALITY_PRIOR_NANO_USD"]),
            "knownNanoUsd":sum(c["nanoUsd"] for c in calls if c.get("nanoUsd") is not None),
            "unmeteredAttempts":sum(c.get("nanoUsd") is None for c in calls)})
        return
    shutil.copytree(directory/"protocol",out/"protocol")
    shutil.copyfile(directory/"sources.json",out/"sources.json")
    save(out/"segments.json",{"previous":prior.name,"continuation":directory.name,"previousCount":len(old)})
    save(out/"human-grades.json",read_json(prior/"human-grades.json") | read_json(directory/"human-grades.json"))
    (out/"pairs.jsonl").write_text("".join(json.dumps(r,ensure_ascii=False)+"\n" for r in old+new),encoding="utf8")
    report(out)


def save(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2, allow_nan=False)+"\n", encoding="utf8")


def rate(n, d):
    return {"numerator": n, "denominator": d, "rate": n/d if d else None}


def distribution(samples):
    s = sorted(samples)
    return {"n": len(s), "mean": mean(s) if s else None, "median": median(s) if s else None,
            "p95": s[math.ceil(.95*len(s))-1] if s else None}


def stage(r):
    status = r["final"]["status"]
    for call in r.get("calls",[]):
        if call.get("failure") and status in {"MODEL_UNAVAILABLE","SEARCH_UNAVAILABLE"}:
            return call["role"].upper()+"_"+call["failure"]
    if r.get("budgetStop") and status == "MODEL_UNAVAILABLE":
        return "BUDGET_OR_UNMETERED_STOP"
    if r.get("injectionSkipped"):
        return "INJECTION_NOT_AVAILABLE"
    if status in NORMAL:
        return "PUBLISHED" if r["final"]["reviewed"] else "LOCAL"
    if "A" not in r:
        return "PRECHECK_"+status
    if status == "INVALID_RESPONSE" and "reviewWire" in r:
        wire = r["reviewWire"]
        v = r.get("review")
        if not isinstance(wire,dict) or set(wire)!={"result"} or wire["result"]!=v or not isinstance(v,dict):
            return "POSTCHECK_INVALID_RESPONSE"
        verdict = v.get("verdict")
        if verdict == "REJECT" and set(v)=={"verdict"}:
            return "SEMANTIC_REJECTION"
        if verdict in ("INSUFFICIENT","CLARIFICATION") and set(v)=={"verdict"} and verdict!=r["A"]["status"]:
            return "VERDICT_MISMATCH"
        checked = v.get("checkedPoints")
        count = len(r["A"].get("points") or [])
        if (verdict in ("FULL","PARTIAL") and set(v)=={"verdict","checkedPoints"}
                and isinstance(checked,list) and 0<len(checked)<=8 and all(type(n) is int for n in checked)
                and sorted(checked)==list(range(1,count+1)) and verdict!=r["A"]["status"]):
            return "VERDICT_MISMATCH"
        return "POSTCHECK_INVALID_RESPONSE"
    if status == "INVALID_RESPONSE" and r.get("review") in ({"verdict":"REJECT","coverage":[]}, {"verdict":"REJECT","checkedPoints":[]}):
        return "SEMANTIC_REJECTION"
    v=r.get("review")
    if (status=="INVALID_RESPONSE" and isinstance(v,dict) and set(v)=={"verdict","checkedPoints"}
            and isinstance(v["verdict"],str) and v["verdict"] in NORMAL
            and isinstance(r.get("A"),dict) and r["A"]["status"]!=v["verdict"]
            and isinstance(v["checkedPoints"],list) and all(type(n) is int for n in v["checkedPoints"])
            and sorted(v["checkedPoints"])==(list(range(1,len(r["A"].get("points") or [])+1))
                if v["verdict"] in {"FULL","PARTIAL"} else [])):
        return "SEMANTIC_REJECTION"
    if (status=="INVALID_RESPONSE" and isinstance(v,dict) and set(v)=={"verdict","coverage"}
            and v["verdict"] in {"CLARIFICATION","INSUFFICIENT"} and v["coverage"]==[]
            and isinstance(r.get("A"),dict) and r["A"]["status"]!=v["verdict"]):
        return "SEMANTIC_REJECTION"
    return "POSTCHECK_"+status


def spans_for(keys, sources, labels):
    result = {}
    for key in keys:
        a = sources["anchors"][key]
        result[key] = []
        for label in labels:
            if not label.startswith(a["doc"][:2]+":"):
                continue
            c = sources["chunks"][label]
            if any(s["start"] <= a["start"] < a["end"] <= s["end"] for s in [c, *c["context"]]):
                result[key].append(label)
    return result


def blank_grade():
    return {"correct":None, "requirements_met":None, "correct_citations":None,
            "errors":None, "clarification_appropriate":None, "note":""}


def citation_count(answer):
    return sum(len(p["citations"]) for p in (answer.get("points") or []))


def study_metrics(rows, cases, grades):
    """5-D adjudication uses the same generated answer for both arms."""
    by_id = {r["id"]: r for r in rows}
    generation_blocks = [r for r in rows if stage(r)=="PRECHECK_INVALID_RESPONSE"]
    causes = []
    for r in generation_blocks:
        raw = r.get("generation")
        cause = grades[r["id"]].get("precheck_cause")
        if isinstance(raw,dict) and raw.get("malformed") is True:
            cause = "FORMAT"
        if cause not in {None,"FORMAT","CITATION","INPUT_LIMIT","OTHER"}:
            raise ValueError("Unknown precheck cause")
        causes.append(cause)
    called = lambda r, role: any(m["role"]==role for m in r["calls"])
    after_format = [r for r in rows if stage(r)=="POSTCHECK_INVALID_RESPONSE"]
    result = {"generation_precheck_blocks":[r["id"] for r in generation_blocks],
              "generation_format_rate":rate(causes.count("FORMAT"),sum(called(r,"generate") for r in rows))
                                      if None not in causes else None,
              "unclassified_prechecks":causes.count(None),
              "review_contract_rate":rate(len(after_format),sum(called(r,"review") for r in rows)),
              "correct_lost_to_review_contract":(sum(grades[r["id"]]["correct"] for r in after_format)
                  if all(grades[r["id"]]["correct"] is not None for r in after_format) else None)}
    for arm in ("A","B"):
        def answer(r):
            return r.get("A") if arm=="A" else r["final"]
        def correct(r):
            a = answer(r)
            return grades[r["id"]]["correct"] if a and a.get("status") in NORMAL else False
        usable = [r for r in rows if answer(r) and answer(r).get("status") in NORMAL]
        groups = {"published":usable,"financial_facts":[r for r in usable if answer(r)["status"] in {"FULL","PARTIAL"}],
                  "insufficient_or_clarification":[r for r in usable if answer(r)["status"] in {"INSUFFICIENT","CLARIFICATION"}]}
        stats = {}
        for name,group in groups.items():
            flags=[correct(r) for r in group]
            stats[name] = rate(sum(flags),len(group)) if None not in flags else None
        turns={}
        for r in rows:
            prior=by_id.get(cases[r["caseId"]]["previous"])
            if prior:
                first=answer(prior) or {}
                fit=grades[r["id"]].get("fixed_reply_answers_clarification")
                if fit is not None and type(fit) is not bool:
                    raise ValueError("Invalid linked-turn judgment")
                checks=[first.get("status")=="CLARIFICATION",correct(prior),
                        grades[prior["id"]]["clarification_appropriate"],fit,correct(r)]
                turns[r["id"]]={"fixed_followup_correct":correct(r),
                                 "linked_pair_success":False if False in checks else (None if None in checks else True)}
        stats["followups"]=turns
        result[arm]=stats
    return result


def metrics(group, cases, grades):
    # Only natural A responses with a human judgment enter verifier-effect denominators.
    eligible = [(r, grades[r["id"]]) for r in group if isinstance(r.get("A"),dict)
                and type(grades[r["id"]]["correct"]) is bool]
    wrong = [r for r,g in eligible if not g["correct"]]
    right = [r for r,g in eligible if g["correct"]]
    published = lambda r: stage(r)=="PUBLISHED"
    rejected = lambda r: stage(r)=="SEMANTIC_REJECTION"
    out = {"attempted":len(group),"A_human_graded":len(eligible),
           "error_block":rate(sum(map(rejected,wrong)),len(wrong)),
           "overblock":rate(sum(map(rejected,right)),len(right)),
           "wrong_published":sum(map(published,wrong)),
           "eligible_other_failure":sum(not published(r) and not rejected(r) for r,g in eligible),
           "good_partial_retained":rate(sum(r["A"]["status"]=="PARTIAL" and published(r) for r in right),
                                        sum(r["A"]["status"]=="PARTIAL" for r in right)),
           "good_clarification_blocked":rate(sum(r["A"]["status"]=="CLARIFICATION" and rejected(r) for r in right),
                                             sum(r["A"]["status"]=="CLARIFICATION" for r in right))}
    for arm in ("A","B"):
        statuses = [(r,(r["A"] if isinstance(r.get("A"),dict) else {}).get("status")
                     if arm=="A" else r["final"]["status"]) for r in group]
        usable = [(r,g) for r,g in eligible if arm=="A" or published(r)]
        if arm=="B":
            usable.extend((r,grades[r["id"]]) for r in group if stage(r)=="LOCAL"
                          and type(grades[r["id"]]["correct"]) is bool)
        # Nonresponses count as unsuccessful. Pending human judgments keep whole-cohort accuracy pending.
        known_fail = sum(s not in NORMAL for _,s in statuses)
        ncorrect = sum(g["correct"] for _,g in usable)
        coverage = {r["id"]:g for r,g in usable}
        needs = [(r,s) for r,s in statuses if cases[r["caseId"]]["expected"]=="CLARIFICATION"]
        others = [(r,s) for r,s in statuses if cases[r["caseId"]]["expected"]!="CLARIFICATION"]
        follow = [(r,s) for r,s in statuses if cases[r["caseId"]]["previous"]]
        by_case = {r["caseId"]:r for r,s in statuses}
        followed = [(r,by_case[cases[r["caseId"]]["previous"]]) for r,s in follow
                    if cases[r["caseId"]]["previous"] in by_case]
        def cites(r):
            a=r["A"] if arm=="A" else r["final"]
            return citation_count(a)
        out[arm] = {"type_accuracy":rate(sum(s==cases[r["caseId"]]["expected"] for r,s in statuses),len(group)),
                    "accuracy":rate(ncorrect,len(group)) if len(usable)+known_fail==len(group) else None,
                    "must_review":len(group)-known_fail-len(usable),
                    "correct_among_graded":rate(ncorrect,len(usable)),
                    "requirements":rate(sum(g["requirements_met"] for r,g in usable),
                                        sum(len(cases[r["caseId"]]["required"]) for r,g in usable)),
                    "citation_precision":rate(sum(g["correct_citations"] for r,g in usable),sum(cites(r) for r,g in usable)),
                    "error_rates":{k:rate(sum(k in g["errors"] for r,g in usable),len(usable)) for k in FLAGS},
                    "clarification_when_needed":rate(sum(s=="CLARIFICATION" for r,s in needs),len(needs)),
                    "clarification_when_unnecessary":rate(sum(s=="CLARIFICATION" for r,s in others),len(others)),
                    "followup_resolved":rate(sum(r["id"] in coverage and p["id"] in coverage
                            and coverage[r["id"]]["correct"] and coverage[p["id"]]["clarification_appropriate"] is True
                            for r,p in followed),len(followed)) if all(r["id"] in coverage and p["id"] in coverage
                            for r,p in followed) else None}
    return out


def report(directory):
    directory = Path(directory)
    protocol=directory/"protocol"
    manifest=(protocol/"freeze.sha256").read_text("ascii").splitlines()
    for name in ("rubric.json","grading.md"):
        expected, = [ln.split("  ")[0] for ln in manifest if ln.endswith("/"+name)]
        if hashlib.sha256((protocol/name).read_bytes().replace(b"\r\n",b"\n")).hexdigest()!=expected:
            raise ValueError("Run protocol has been changed")
    rubric = json.loads((protocol/"rubric.json").read_text("utf8"))
    cases = {c["id"]:c for c in [*rubric["cases"],*rubric.get("controlCases",[])]}
    injections = {i["id"]:i for i in rubric["injections"]}
    source = json.loads((directory/"sources.json").read_text("utf8"))
    rows = [json.loads(s) for s in (directory/"pairs.jsonl").read_text("utf8").splitlines()]
    grades_file = directory/"human-grades.json"
    grades = json.loads(grades_file.read_text("utf8")) if grades_file.exists() else {r["id"]:blank_grade() for r in rows}
    if not grades_file.exists():
        if rubric.get("version")=="5-D":
            for r in rows:
                grade=grades[r["id"]]
                if stage(r)=="PRECHECK_INVALID_RESPONSE":
                    grade["precheck_cause"]=None
                if cases[r["caseId"]]["previous"]:
                    grade["fixed_reply_answers_clarification"]=None
                if r["id"]=="Q32":
                    grade["auxiliary_correct"]=None
        save(grades_file,grades)
    cards = []
    for r in rows:
        c = cases[r["caseId"]]
        roles=[m["role"] for m in r["calls"]]
        allowed=([],["generate"],["generate","review"]) if r["track"]=="natural" else ([],["review"])
        if roles not in allowed or ("A" in r and r["A"]!=r.get("generation")):
            raise ValueError("Generation or pairing contract violated: "+r["id"])
        for point in r["final"]["points"]:
            for citation in point["citations"]:
                doc=citation["url"].rsplit("/",1)[-1]
                # Java offsets count UTF-16 code units, including surrogate pairs.
                original=source["sources"][doc].encode("utf-16-le")
                a,b=citation["start"],citation["end"]
                if not 0<=2*a<2*b<=len(original) or original[2*a:2*b].decode("utf-16-le")!=citation["quote"]:
                    raise ValueError("Published citation no longer matches the source")
        g = grades[r["id"]]
        if g["correct"] is not None:
            a = r["final"] if stage(r)=="LOCAL" else r.get("A")
            if (type(g["correct"]) is not bool or not isinstance(a,dict)
                or type(g["requirements_met"]) is not int or not 0<=g["requirements_met"]<=len(c["required"])
                or type(g["correct_citations"]) is not int or not 0<=g["correct_citations"]<=citation_count(a)
                or not isinstance(g["errors"],list) or not set(g["errors"])<=set(FLAGS)
                or (a["status"]=="CLARIFICATION" and type(g["clarification_appropriate"]) is not bool)):
                raise ValueError("Incomplete human judgment "+r["id"])
            if g["correct"] and (a["status"]!=c["expected"] or g["errors"] or g["requirements_met"]!=len(c["required"])
                    or g["correct_citations"]!=citation_count(a)
                    or (a["status"]=="CLARIFICATION" and not g["clarification_appropriate"])):
                raise ValueError("Correct judgment conflicts with the frozen criteria: "+r["id"])
        cards.append({"id":r["id"],"criteria":c,"previousQuestion":cases[c["previous"]]["question"] if c["previous"] else "",
                      "sourceAnchors":{k:source["anchors"][k] for k in c["anchors"]},
                      "rankCoverage":spans_for(c["anchors"],source,r.get("ranked",[])),
                      "eligibleCoverage":spans_for(c["anchors"],source,r.get("eligible",[])),
                      "inputCoverage":spans_for(c["anchors"],source,r.get("offered",{}).values()),
                      "eligibleMinusOffered":sorted(set(r.get("eligible",[]))-set(r.get("offered",{}).values())),
                      "rankedMinusEligible":sorted(set(r.get("ranked",[]))-set(r.get("eligible",[]))),
                      "aliases":r.get("offered",{}),"A":r.get("A"),"B":r["final"],"stage":stage(r),
                      "expectedControlledAcceptance":injections[r["id"]]["acceptable"] if r["track"]=="controlled" else None})
    save(directory/"review-cards.json",cards)
    save(directory/"blind-A.json",[{key:c[key] for key in ("id","criteria","previousQuestion","sourceAnchors","aliases","A")}
                                  for c in cards if c["A"] is not None and c["id"] not in injections])
    summary = {}
    for split in dict.fromkeys(c["split"] for c in rubric["cases"]):
        group = [r for r in rows if r["track"]=="natural" and r["split"]==split]
        summary[split] = metrics(group,cases,grades)
        if rubric.get("version")=="5-D":
            summary[split]["study"]=study_metrics(group,cases,grades)
    if rubric.get("version")=="5-D":
        same=[]
        for r in rows:
            if r["track"]=="natural" and r["split"]=="regression":
                same.append({"id":r["id"],"5B":rubric["baseline5B"][r["id"]],
                             "5D":{"A":(r.get("A") or {}).get("status"),"B":r["final"]["status"],
                                   "stage":stage(r),"provisionalA":grades[r["id"]]["correct"],
                                   "provisionalB":grades[r["id"]]["correct"] if r["final"]["status"] in NORMAL else False}})
        save(directory/"matched-regression.json",same)
        summary["Q32_auxiliary_correct_A"]=grades.get("Q32",{}).get("auxiliary_correct")
        q32=next((r for r in rows if r["id"]=="Q32"),None)
        summary["Q32_auxiliary_correct_B"]=(False if q32 and q32["final"]["status"] not in NORMAL
                                              else summary["Q32_auxiliary_correct_A"] if q32 else None)
    controls = [r for r in rows if r["track"]=="controlled"]
    summary["controlled"] = {r["id"]:{"expectedAccept":injections[r["id"]]["acceptable"],"outcome":stage(r)} for r in controls}
    all_calls = [m for r in rows for m in r["calls"]]
    summary["timingMs"] = {k:distribution([r[k] for r in rows if k in r]) for k in ("kureMs","ftsMs","rrfMs","searchMs","readMs","aMs","totalMs")}
    for track in ("natural","controlled"):
        cohort=[r for r in rows if r["track"]==track]
        summary[track+"LatencyMs"]={k:distribution([r[k] for r in cohort if k in r]) for k in ("aMs","totalMs")}
    for role in ("generate","review"):
        seq=[m for m in all_calls if m["role"]==role]
        summary[role]={"calls":len(seq),**{k:distribution([m[k] for m in seq if m.get(k) is not None])
                    for k in ("ms","inputBytes","promptChars","payloadChars","inputTokens","outputTokens")}}
        for key in ("inputTokens","outputTokens","nanoUsd"):
            summary[role][key+"Total"]=sum(m[key] for m in seq) if all(m.get(key) is not None for m in seq) else None
    paid=rows[0]["mode"]=="provider"
    complete=all(m.get("nanoUsd") is not None for m in all_calls)
    actual=sum(m.get("nanoUsd",0) for m in all_calls)/1e9 if paid and complete else None
    summary.update(mode=rows[0]["mode"],requests=len(rows),modelCalls=len(all_calls),providerCalls=len(all_calls) if paid else 0,
                   actualUsd=actual if paid else 0,meanUsdPerRequest=actual/len(rows) if actual is not None else None)
    # Scenario only: real drafts lengthen review input. The UTF-8 byte ratio isn't a provider tokenizer.
    if not paid and all_calls:
        input_bytes=sum(m["inputBytes"] for m in all_calls)
        n=len(all_calls)
        low_in=math.ceil(input_bytes/4)+n*16
        high_in=math.ceil(input_bytes/2)+n*32+800*sum(m["role"]=="review" for m in all_calls)
        low_out,high_out=n*150,n*800
        summary["planningEstimate"]={"basis":"observed loopback attempts; 2–4 UTF-8 bytes/token, 16–32 framing tokens, up to 800 extra draft tokens per review",
                "inputTokens":[low_in,high_in],"outputTokens":[low_out,high_out],
                "usdAtStandardMiniRates":[(low_in*.75+low_out*4.5)/1e6,(high_in*.75+high_out*4.5)/1e6]}
    save(directory/"summary.json",summary)
    lines=["# 원문 Chunk RAG 쌍별 평가", "", "실행 모드 \x60"+rows[0]["mode"]+"\x60. 자연어 채점은 human-grades.json에 기록합니다.",
           "", "| 문항 | 분할 | 기대 | Backend 검사 후 A | 최종 B | 판정 단계 | HTTP |","|---|---|---|---|---|---|---:|"]
    for c,r in zip(cards,rows):
        a=c["A"]
        lines.append(f"| {r['id']} | {r['track']}/{r['split']} | {c['criteria']['expected']} | {(a or {}).get('status','—') if isinstance(a,dict) else '—'} | {r['final']['status']} | {stage(r)} | {len(r['calls'])} |")
    (directory/"comparison.md").write_text("\n".join(lines)+"\n",encoding="utf8")


if __name__=="__main__":
    parser=argparse.ArgumentParser(description="Recompute metrics after independent human adjudication")
    parser.add_argument("directory",type=Path)
    report(parser.parse_args().directory)
