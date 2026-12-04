"""Paired document RAG evaluation. Run through run_document_search.py --quality; no provider by default."""
import argparse
import hashlib
import json
import math
import os
from pathlib import Path
from statistics import mean, median

ROOT = Path(__file__).resolve().parents[2]
DATA = ROOT / "src/test/resources/document-quality"
RUBRIC = DATA / "rubric.json"
MANIFEST = DATA / "freeze.sha256"
FLAGS = ("unsupported", "number_period_rate", "condition_exception", "table", "effective_date", "clarification_inappropriate")
NORMAL = {"FULL", "PARTIAL", "INSUFFICIENT", "CLARIFICATION"}


def configure(argv):
    parser = argparse.ArgumentParser()
    parser.add_argument("--quality", action="store_true", required=True)
    parser.add_argument("--paid-synthetic", action="store_true")
    parser.add_argument("--approve-manifest")
    parser.add_argument("--split", choices=("all","dev","final"), default="all")
    parser.add_argument("--track", choices=("all","natural","controlled"), default="all")
    for name in ("requests", "calls", "tokens", "cents"):
        parser.add_argument("--max-"+name, type=int)
    args = parser.parse_args(argv)
    for line in MANIFEST.read_text("utf8").splitlines():
        digest, filename = line.split("  ")
        if hashlib.sha256((ROOT/filename).read_bytes().replace(b"\r\n", b"\n")).hexdigest() != digest:
            raise ValueError("Frozen evaluation asset changed: " + filename)
    ceilings = dict(requests=52, calls=92, tokens=3_000_000, cents=300)
    env = {"QUALITY_CASES": str(RUBRIC), "QUALITY_MODE": "loopback",
           "QUALITY_SPLIT":args.split, "QUALITY_TRACK":args.track}
    for key, ceiling in ceilings.items():
        value = getattr(args, "max_"+key)
        if value is None and not args.paid_synthetic:
            value = ceiling
        if value is None or not 0 < value <= ceiling:
            parser.error("explicit positive budget required, maximum "+key+"="+str(ceiling))
        env["QUALITY_MAX_"+key.upper()] = str(value)
    if args.paid_synthetic:
        fingerprint = hashlib.sha256(MANIFEST.read_bytes().replace(b"\r\n", b"\n")).hexdigest()
        if args.approve_manifest != fingerprint or not os.environ.get("RAG_API_KEY"):
            parser.error("approved frozen manifest and process-scoped RAG_API_KEY required")
        env.update(QUALITY_MODE="approved-synthetic", RAG_API_KEY=os.environ["RAG_API_KEY"])
    return env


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
    if r.get("budgetStop") and status == "MODEL_UNAVAILABLE":
        return "BUDGET_OR_UNMETERED_STOP"
    if r.get("injectionSkipped"):
        return "INJECTION_NOT_AVAILABLE"
    if status in NORMAL:
        return "PUBLISHED" if r["final"]["reviewed"] else "LOCAL"
    if "A" not in r:
        return "PRECHECK_"+status
    if status == "INVALID_RESPONSE" and r.get("review") == {"verdict":"REJECT","coverage":[]}:
        return "SEMANTIC_REJECTION"
    v=r.get("review")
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
            return sum(len(p["citations"]) for p in a.get("points",[]))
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
    cases = {c["id"]:c for c in rubric["cases"]}
    injections = {i["id"]:i for i in rubric["injections"]}
    source = json.loads((directory/"sources.json").read_text("utf8"))
    rows = [json.loads(s) for s in (directory/"pairs.jsonl").read_text("utf8").splitlines()]
    grades_file = directory/"human-grades.json"
    grades = json.loads(grades_file.read_text("utf8")) if grades_file.exists() else {r["id"]:blank_grade() for r in rows}
    if not grades_file.exists():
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
                or type(g["correct_citations"]) is not int or not 0<=g["correct_citations"]<=sum(len(p["citations"]) for p in a["points"])
                or not isinstance(g["errors"],list) or not set(g["errors"])<=set(FLAGS)
                or (a["status"]=="CLARIFICATION" and type(g["clarification_appropriate"]) is not bool)):
                raise ValueError("Incomplete human judgment "+r["id"])
            if g["correct"] and (a["status"]!=c["expected"] or g["errors"] or g["requirements_met"]!=len(c["required"])
                    or g["correct_citations"]!=sum(len(p["citations"]) for p in a["points"])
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
    for split in ("dev","final"):
        group = [r for r in rows if r["track"]=="natural" and r["split"]==split]
        summary[split] = metrics(group,cases,grades)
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
