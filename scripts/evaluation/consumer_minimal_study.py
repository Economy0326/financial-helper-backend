"""Prepare the separately approved study and reconcile its receipts without dispatching from Python."""
import argparse
import hashlib
import json
from pathlib import Path

from consumer_applicability_probe import candidate_prompt
from consumer_generation_audit import DIRECTORY, FREEZE, load, wire
from consumer_paired_results import release_checked, rows

ROOT = DIRECTORY.parents[1] / "build/reports"
FOLDER = ROOT / "consumer-minimal/consumer-generation-v1"
CLOSED = "consumer-generation-closeout"
EARLIER = "consumer-generation-remaining"
SOURCES = (("normal", CLOSED, 38), ("applicability", CLOSED, 39),
           ("temporal", CLOSED, 46), ("procedure", "consumer-paired", 31), ("initial", EARLIER, 24))
LIMITS = {"reviews":70_000_000, "initial":77_582_500, "followup":90_000_000}


def digest(raw):
    return hashlib.sha256(raw).hexdigest()


def planned():
    plan = {"review":candidate_prompt(), "pinned":{}, "wire":{}}
    controls = {}
    bounds = {}
    for phase, source, attempt in SOURCES:
        report = load(DIRECTORY/(source+"-results.json"))
        if source == "consumer-paired":
            folder = ROOT/"consumer-paid-natural-v1/resumed-preflight"
        else:
            folder = ROOT/source/FOLDER.name
            report = report["resumed"]
        call = next(c for c in report["calls"] if c["attempt"] == attempt)
        raw = (folder/f"request-{attempt}.json").read_bytes()
        assert digest(raw) == call["requestSha256"]
        request = json.loads(raw)
        payload = json.loads(request["messages"][1]["content"])
        if phase == "initial":
            assert request["model"] == "gpt-5.4-2026-03-05" and request["max_completion_tokens"] == 800
            plan["question"] = payload["question"]
            request["max_completion_tokens"] = 1200
        else:
            assert request["messages"][0]["content"] == load(FREEZE)["prompts"]["review"]
            assert request["max_completion_tokens"] == 800 and request["reasoning_effort"] == "low"
            request["messages"][0]["content"] = plan["review"]
            controls["control-"+phase+".json"] = payload
        bound = len(wire(request))+128
        assert bound <= 18_000
        plan["pinned"][phase] = digest(wire(request))
        plan["wire"][phase] = wire(request).decode("utf8")
        bounds[phase] = bound
    return plan, controls, bounds


def prepare(release):
    plan, controls, bounds = planned()
    assert sum(bounds[k]*750+800*4500 for k,_,_ in SOURCES if k!="initial") <= LIMITS["reviews"]
    assert bounds["initial"]*2500+1200*15000+17_100_000 <= LIMITS["initial"]
    assert 18_000*2500+1200*15000+17_100_000 <= LIMITS["followup"]
    assert sum(LIMITS.values()) == 237_582_500
    for name, value in {**controls,"minimal-plan.json":plan}.items():
        path=FOLDER/name
        if not path.exists():
            with path.open("xb") as stream:
                stream.write(wire(value))
        assert load(path)==value
    print("Input reservations",bounds)
    if release:
        assert (FOLDER/"meter-tests/passed").is_file()
        previous=ROOT/EARLIER/FOLDER.name
        idx=load(FOLDER/"index.json")
        assert idx["generation"]==load(previous/"snapshot.json")["generation"]
        assert sorted(idx["members"],key=lambda m:m["chunk"])==sorted(load(previous/"index.json")["members"],key=lambda m:m["chunk"])
        entry=next(r for r in load(FOLDER/"preflight.json") if r["item"]=="G05")
        w=load(FOLDER/f"wire-{entry['case']}.json")
        w.update(model="gpt-5.4-2026-03-05",max_completion_tokens=1200)
        assert w==json.loads(plan["wire"]["initial"])
        release_checked(FOLDER)


def results():
    plan, _, _ = planned()
    receipts={r["attempt"]:r for r in rows(FOLDER,"responses")}
    calls=[]
    paid={k:0 for k in LIMITS}
    held=0
    slots=set()
    for n,row in enumerate(rows(FOLDER,"reservations"),1):
        phase=row["phase"]
        review=row["role"]=="verification"
        group=phase if phase in ("initial","followup") else "reviews"
        slot=phase,review
        assert slot not in slots and not held and n==row["attempt"]<=8
        slots.add(slot)
        assert review or group != "reviews"
        raw=(FOLDER/f"request-{n}.json").read_bytes()
        req=json.loads(raw)
        if phase in plan["pinned"] and not (phase=="initial" and review):
            assert digest(raw)==plan["pinned"][phase]
        model="gpt-5.4-mini-2026-03-17" if review else "gpt-5.4-2026-03-05"
        cap=800 if review else 1200
        assert req["model"]==model and req["max_completion_tokens"]==cap
        rate,cache,out=(750,75,4500) if review else (2500,250,15000)
        bound=len(raw)+128
        reserved=bound*rate+cap*out
        assert bound==row["inputReservation"]<=18000 and reserved==row["reservedNanoUsd"]
        assert paid[group]+reserved<=LIMITS[group] and sum(paid.values())+reserved<=sum(LIMITS.values())
        r=receipts.get(n,{})
        usage=r.get("usage")
        actual=None
        held=reserved
        if usage:
            cached=usage["prompt_tokens_details"]["cached_tokens"]
            actual=(usage["prompt_tokens"]-cached)*rate+cached*cache+usage["completion_tokens"]*out
            assert actual==r["costNanoUsd"]
            paid[group]+=actual
            held=0
        calls.append(dict(attempt=n,phase=phase,role=row["role"],model=model,sha256=digest(raw),
                          bound=bound,reservedNanoUsd=reserved,actualNanoUsd=actual,usage=usage,
                          finish=r.get("finish"),elapsedMs=r.get("latencyMs")))
    end=load(FOLDER/"campaign-summary.json")
    assert (sum(paid.values()),held)==(end["confirmedNanoUsd"],end["reservedUnknownNanoUsd"])
    historical=load(DIRECTORY/(CLOSED+"-results.json"))["cumulativeSummary"]
    assert (historical["generations"]+historical["reviews"],historical["confirmedNanoUsd"],
            historical["reservedUnknownNanoUsd"])==(46,259520050,47045000)
    comparison=[]
    for c in calls:
        if c["role"]!="generation" or c["finish"]!="stop":
            continue
        n=c["attempt"]
        req=load(FOLDER/f"request-{n}.json")
        evidence={e["id"]:e for e in json.loads(req["messages"][1]["content"])["passages"]}
        draft=load(FOLDER/f"completion-{n}.json")["result"]
        matches=[]
        for b in draft.get("blocks",[]):
            for cite in b["citations"]:
                e=evidence[cite["id"]]
                quote=cite["quote"]
                spans=[e["body"],*e["tableContext"]]
                positions=set()
                for s in spans:
                    text=s["text"]
                    i=text.find(quote)
                    while i>=0:
                        positions.add(s["start"]+len(text[:i].encode("utf-16-le"))//2)
                        i=text.find(quote,i+1)
                matches.append(len(positions))
        comparison.append(dict(attempt=n,status=draft["status"],questions=len(draft.get("questions",[])),
                               matchingPositionsForEachCitation=matches))
    confirmed=historical["confirmedNanoUsd"]+sum(paid.values())
    uncertain=historical["reservedUnknownNanoUsd"]+held
    return dict(summary=end,calls=calls,confirmedByGroupNanoUsd=paid,controls=rows(FOLDER,"controls"),
                draftComparison=comparison,
                combined=dict(calls=46+len(calls),confirmedNanoUsd=confirmed,heldNanoUsd=uncertain,
                              conservativeNanoUsd=confirmed+uncertain),
                turns=[dict(phase=r["phase"],state=r["view"]["state"],elapsedMs=r["elapsedMs"])
                       for r in rows(FOLDER,"turns")],savedReports=len(list(FOLDER.glob("saved-*.json"))))


if __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action",choices=["prepare","release","results"])
    args=parser.parse_args()
    if args.action=="results":
        path=DIRECTORY/"consumer-minimal-results.json"
        path.write_text(json.dumps(results(),indent=2,ensure_ascii=False)+"\n",encoding="utf8")
    else:
        prepare(args.action=="release")
