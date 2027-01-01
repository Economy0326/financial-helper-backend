"""Audit a closed paired study from the durable receipts. No network access."""
import argparse
from collections import Counter
import hashlib
import json
import math
import secrets
from pathlib import Path
from statistics import mean, median

from consumer_natural_search import cases, read, save
from summarize_consumer_paid import identify_evidence


def load(path):
    return json.loads(path.read_bytes())


def covered(member, span):
    return member["url"].endswith("="+span[0]) and member["start"]<=span[1]<span[2]<=member["end"]


def rows(folder, name):
    path = folder / (name + ".jsonl")
    return [json.loads(line) for line in path.read_bytes().splitlines()] if path.exists() else []


def timing(values):
    if not values:
        return None
    return dict(n=len(values), mean=round(mean(values), 2), median=round(median(values), 2),
                p95=round(sorted(values)[math.ceil(len(values)*.95)-1], 2))


def release_checked(folder):
    """Run only after project/account and price checks. No paid request originates in Python."""
    if not (folder/"preflight-ready").is_file():
        raise ValueError("Live fixture has not verified the corpus")
    if folder.name == "resumed-preflight":
        if {p.name for p in folder.parent.iterdir()} != {"registered-urls.txt",folder.name}:
            raise ValueError("Previous run has unexpected state")
    if any((folder/n).exists() for n in ("dispatch-started","reservations.jsonl","campaign-summary.json")):
        raise ValueError("Existing dispatch evidence")
    index=load(folder/"index.json")
    catalogue=read("consumer-initial-search-results")["catalog"]
    pre=read("consumer-paid-preflight-results")
    expected={(u,a,b,m["bodySha256"]) for m in pre["members"]
              for u,a,b,eligible,*_ in [catalogue[m["catalogOrdinal"]]] if eligible}
    actual={(m["url"],m["start"],m["end"],m["bodySha256"]) for m in index["members"] if m["usageReview"]}
    editions=read("consumer-initial-editions")["editions"]
    seen=(folder/"registered-urls.txt").read_text(encoding="utf8").splitlines()
    if not (len(registered:=set(seen))==len(seen)==len(editions)==12 and registered=={e["url"] for e in editions}
            and len(actual)==len(index["members"])==45 and actual==expected):
        raise ValueError("Edition membership or body hashes differ")
    freeze=read("consumer-natural-freeze")
    measurements=load(folder/"preflight.json")
    if not measurements:
        raise ValueError("Missing wire checks")
    for r in measurements:
        raw=(folder/f"wire-{r['case']}.json").read_bytes()
        w=json.loads(raw)
        stage="review" if r["controlMinimum"] else "initial"
        schema="review-FULL" if r["controlMinimum"] else "initial"
        if not (r["generation"]==index["generation"] and hashlib.sha256(raw).hexdigest()==r["wireSha256"]
                and w["model"]==freeze["model"] and w["messages"][0]["content"]==freeze["prompts"][stage]
                and w["response_format"]==freeze["schemas"][schema] and w["max_completion_tokens"]==800):
            raise ValueError("Preflight generation, prompt or schema differs")
    (folder/"dispatch-authorized").touch(exist_ok=False)
    print("Released one verified corpus with",len(registered),"editions and",len(actual),"chunks")


def blind_drafts(folder):
    """Keep arm, attempt number, verifier decision and final state out of draft grading."""
    target = folder / "blind-grading"
    target.mkdir(exist_ok=False)
    question = {c["question"]:c for c in cases()}
    index = load(folder/"index.json")
    by_body = {(m["bodySha256"],m["start"]):m for m in index["members"]}
    lookup = {}
    for r in rows(folder,"reservations"):
        if r["role"]!="generation":
            continue
        attempt = r["attempt"]
        completion = folder/f"completion-{attempt}.json"
        if not completion.exists():
            continue
        try:
            draft=load(completion)["result"]
        except (ValueError,KeyError):
            continue
        wire=load(folder/f"request-{attempt}.json")
        data=json.loads(wire["messages"][1]["content"])
        c=question[data["question"]]
        refs,coverage=identify_evidence(data,by_body,c["required"])
        label=secrets.token_hex(6)
        lookup[label]=attempt
        save(target/(label+".json"),dict(question=data["question"],selections=data["selections"],
                expected=c.get("expected"),required=c["required"],coverage=coverage,
                offered=data["passages"],references=refs,draft=draft))
    save(folder/"blind-attempt-map.json",lookup)
    print("Blinded drafts",len(lookup))


def summarize(folder):
    index = load(folder/"index.json")
    by_chunk = {m["chunk"]: m for m in index["members"]}
    by_body = {(m["bodySha256"], m["start"]): m for m in by_chunk.values()}
    assert len(by_body) == len(by_chunk) == 45
    question = {c["id"]: c for c in cases()}
    protocol = read("consumer-natural-protocol")
    editions = read("consumer-initial-editions")
    by_url = {e["url"]:e for e in editions["editions"]}
    freeze = read("consumer-natural-freeze")
    planned = [dict(id=i, arm=a) for i in protocol["paidRepresentative"] + protocol["paidDiagnostic"]
               for a in ("KURE", "RRF")] + [dict(id="A2", arm="review-control")]
    public = rows(folder, "public-api")
    searches = rows(folder, "searches")
    views = rows(folder, "turns")
    attempts = rows(folder, "reservations")
    responses = {r["attempt"]: r for r in rows(folder, "responses")}
    preparation_ms = []
    between_calls_ms = []
    tok = Counter()
    confirmed = held = gen = review = 0
    calls = []
    for n, r in enumerate(attempts, 1):
        assert held == 0 and n == r["attempt"] and confirmed == r["priorConfirmedNanoUsd"]
        raw = (folder / f"request-{n}.json").read_bytes()
        wire = json.loads(raw)
        data = json.loads(wire["messages"][1]["content"])
        case = planned[r["case"]-1]
        c = question[case["id"]]
        assert data["question"] == c["question"] and wire["model"] == freeze["model"]
        stage = "review" if "draft" in data else "follow" if data["selections"] else "initial"
        schema = "review-"+data["draft"]["status"] if stage=="review" else stage
        assert freeze["prompts"][stage] == wire["messages"][0]["content"]
        assert freeze["schemas"][schema] == wire["response_format"]
        assert wire["max_completion_tokens"] == 800
        assert wire.get("reasoning_effort") == ("low" if stage == "review" else None)
        assert len(raw)+128 == r["inputReservation"] <= 18_000
        held = r["inputReservation"]*750 + 800*4500
        assert held == r["reservedNanoUsd"] and confirmed+held <= 200_000_000
        gen += stage!="review"
        review += stage=="review"
        assert gen<=18 and review<=20 and n<=38
        resp = responses.get(n,{})
        usage = resp.get("usage")
        cost = None
        if usage:
            p, o = usage["prompt_tokens"], usage["completion_tokens"]
            k = usage["prompt_tokens_details"]["cached_tokens"]
            t = usage["completion_tokens_details"].get("reasoning_tokens")
            cost = (p-k)*750 + k*75 + o*4500
            assert cost == resp["costNanoUsd"]
            confirmed += cost
            held = 0
            tok.update(input=p,cached=k,output=o)
            if t is not None:
                tok.update(reasoning=t)
        refs, coverage = identify_evidence(data, by_body, c["required"])
        if "meterEnteredNs" in r and stage!="review":
            search=next((s for s in searches if s["case"]==r["case"] and s["phase"]==r["phase"]),None)
            if search and "finishedNs" in search:
                preparation_ms.append((r["meterEnteredNs"]-search["finishedNs"])/1e6)
        if stage=="review" and n>1 and "meterEnteredNs" in r:
            previous=responses.get(n-1,{})
            if (previous.get("role")=="generation" and previous.get("case")==r["case"]
                    and previous.get("phase")==r["phase"] and "providerReturnedNs" in previous):
                between_calls_ms.append((r["meterEnteredNs"]-previous["providerReturnedNs"])/1e6)
        calls.append(dict(attempt=n, **case, phase=r["phase"], role=r["role"], inputReservation=r["inputReservation"],
                          reservedNanoUsd=r["reservedNanoUsd"], confirmedNanoUsd=cost, usage=usage,
                          finish=resp.get("finish"), http=resp.get("httpStatus"), providerMs=resp.get("latencyMs"),
                          requestSha256=hashlib.sha256(raw).hexdigest(), coverage=coverage,
                          chunks=[e["chunk"] for e in refs]))
    s=load(folder/"campaign-summary.json")
    assert s["generation"]==index["generation"]
    assert (s["generations"],s["reviews"],s["confirmedNanoUsd"],s["reservedUnknownNanoUsd"])==(gen,review,confirmed,held)
    summary=[]
    for i,case in enumerate(planned,1):
        c=question[case["id"]]
        exposed=[]
        for p in public:
            if p["case"]!=i:
                continue
            assert p["id"]==case["id"] and p["arm"]==case["arm"] and p["before"]==p["after"]
            visible=[]
            for h in p["hits"]:
                doc=h["document"]
                edition=by_url[doc["url"]]
                assert doc["title"]==edition["title"] and doc["published"]==edition["published"]
                assert doc["organization"]==editions["provider"]
                for e in h["excerpts"]:
                    digest=hashlib.sha256(e.encode()).hexdigest()
                    members=[m for m in by_chunk.values() if m["url"]==h["document"]["url"] and m["bodySha256"]==digest]
                    assert len(members)==1
                    visible.append(members[0])
            exposed.append(dict(apiMs=p["apiMs"],documents=[h["document"]["url"] for h in p["hits"]],
                                visible=[m["chunk"] for m in visible],unchangedDb=p["after"],
                                coverage=[any(covered(m,span) for m in visible) for span in c["required"]]))
        search=[]
        for r in searches:
            if r["case"]!=i:
                continue
            ranks={field:[next((rank for rank,key in enumerate(r[field],1) if covered(by_chunk[key],span)),0)
                          for span in c["required"]] for field in ("ranked","semantic","fts")}
            search.append(dict(phase=r["phase"],elapsedMs=r["elapsedMs"],kureMs=r["kureMs"],ftsMs=r["ftsMs"],
                               fusionMs=r["fusionMs"],ranked=r["ranked"],requiredRanks=ranks))
        turns=[dict(phase=r["phase"],state=r["view"]["state"],status=(r["view"].get("guide") or {}).get("status"),
                    questions=len(r["view"].get("questions") or []),elapsedMs=r["elapsedMs"]) for r in views if r["case"]==i]
        summary.append(dict(**case,group=c["group"],required=c["required"],public=exposed,search=search,turns=turns,
                            saved=(folder/f"saved-{i}.json").exists()))
    times={}
    retrieval={}
    for arm in ("KURE","RRF"):
        subset=[s for s in summary if s["arm"]==arm]
        grounded=[s for s in subset if s["required"] and s["search"]]
        first=[]
        recalls=[]
        ranks=[]
        for item in grounded:
            positions=item["search"][0]["requiredRanks"]["ranked"]
            first.append(min((rank for rank in positions if rank), default=0))
            ranks.append(positions)
            related={m["chunk"] for m in by_chunk.values() if any(covered(m,span) for span in item["required"])}
            recalls.append(len(related.intersection(item["search"][0]["ranked"]))/len(related))
        if grounded:
            retrieval[arm]=dict(grounded=len(grounded),hitAt5=mean(bool(v) for v in first),
                    macroChunkRecallAt5=mean(recalls),mrrAt5=mean(1/v if v else 0 for v in first),
                    complete=sum(all(rr) for rr in ranks),required=sum(map(len,ranks)),
                    recovered=sum(bool(rank) for rr in ranks for rank in rr))
        times[arm]={"publicApiMs":timing([p["apiMs"] for s in subset for p in s["public"]])}
        for phase in ("initial","followup"):
            times[arm][phase+"SearchMs"]=timing([p["elapsedMs"] for s in subset for p in s["search"] if p["phase"]==phase])
            times[arm][phase+"TurnMs"]=timing([p["elapsedMs"] for s in subset for p in s["turns"] if p["phase"]==phase])
    for role in ("generation","verification"):
        times[role]=timing([r["providerMs"] for r in calls if r["role"]==role and r["providerMs"] is not None])
        times["initial/"+role]=timing([r["providerMs"] for r in calls if r["role"]==role
                                       and r["phase"]=="initial" and r["providerMs"] is not None])
    times["searchEndToGenerationReservationMs"]=timing(preparation_ms)
    times["generationResponseToReviewReservationMs"]=timing(between_calls_ms)
    costs=Counter()
    for r in calls:
        if r["confirmedNanoUsd"] is not None:
            group="diagnostic" if r["arm"]=="review-control" else r["phase"]
            costs[group+"/"+r["role"]] += r["confirmedNanoUsd"]
    if (folder/"blind-scores.json").exists():
        decoded=load(folder/"blind-attempt-map.json")
        grades=load(folder/"blind-scores.json")
        assert grades.keys()==decoded.keys()
        for label,(grade,reason,note) in grades.items():
            call=calls[decoded[label]-1]
            assert call["role"]=="generation"
            call["draftAssessment"]=dict(grade=grade,issues=reason.split(";"),note=note)
    for call in calls:
        output=folder/f"completion-{call['attempt']}.json"
        if output.exists() and call["finish"]=="stop":
            result=load(output)["result"]
            call["decision"]=result.get("verdict",result.get("status"))
    printed=load(folder/"browser-print.json") if (folder/"browser-print.json").exists() else []
    return dict(model=freeze["model"],generation=s["generation"],memberCount=len(by_chunk),summary=s,
                tokens=dict(tok),conservativeNanoUsd=confirmed+held,blockedReservations=rows(folder,"blocked-reservations"),
                confirmedNanoUsdByPhaseAndRole=dict(costs),times=times,controls=rows(folder,"controls"),
                retrieval=retrieval,browserPrint=printed,cases=summary,calls=calls)


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("folder",type=Path)
    parser.add_argument("output",type=Path,nargs="?")
    parser.add_argument("--release-checked", action="store_true")
    parser.add_argument("--blind-drafts", action="store_true")
    args=parser.parse_args()
    if args.release_checked:
        release_checked(args.folder)
    elif args.blind_drafts:
        blind_drafts(args.folder)
    elif args.output:
        save(args.output,summarize(args.folder))
    else:
        parser.error("Provide an output file or --release-checked")
