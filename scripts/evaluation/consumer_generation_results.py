"""Reconcile local reservations, actual provider usage, input coverage and frozen human grades."""
import argparse
from collections import Counter
import hashlib
import json
import secrets
from pathlib import Path
from statistics import mean, median

from consumer_generation_audit import DIRECTORY, load
from consumer_generation_candidate import candidate, FREEZE
from consumer_natural_search import cases
from consumer_paired_results import rows
from summarize_consumer_paid import identify_evidence


def blind(folder):
    """Keep private exam papers outside Git, without verdicts, provider names or session identifiers."""
    completed = {r["attempt"] for r in rows(folder, "responses")
                 if r.get("finish") == "stop" and not r.get("stopReason")}
    records = [r for r in rows(folder, "reservations") if r["role"] == "generation"
               and r["attempt"] in completed and (folder / f"completion-{r['attempt']}.json").is_file()]
    secrets.SystemRandom().shuffle(records)
    mapping = {}
    target = folder / "blind"
    target.mkdir(exist_ok=False)
    for i, row in enumerate(records, 1):
        n = row["attempt"]
        tag = f"P{i:02}"
        request = load(folder / f"request-{n}.json")
        payload = json.loads(request["messages"][1]["content"])
        try:
            result = load(folder / f"completion-{n}.json")["result"]
        except (ValueError, KeyError):
            continue
        record = dict(item=row["item"], prompt=payload["question"], selections=payload["selections"],
                      passages=payload["passages"], draft=result)
        (target / f"{tag}.json").write_text(json.dumps(record,ensure_ascii=False),encoding="utf-8")
        mapping[tag] = n
    (folder / "grade-map.json").write_text(json.dumps(mapping),encoding="utf-8")


def latency(values):
    if not values:
        return None
    return {"n": len(values), "meanMs": round(mean(values), 1), "medianMs": round(median(values), 1)}


def scored(report, folder, grades):
    mapping = load(folder / "grade-map.json")
    if set(mapping) != set(grades):
        raise ValueError("Incomplete blinded scoring")
    calls = report["calls"]
    by_attempt = {c["attempt"]: c for c in calls}
    for tag, n in mapping.items():
        by_attempt[n]["grade"] = grades[tag]
    outcomes = []
    for view in report["views"]:
        if view["phase"] not in ("initial","followup"):
            continue
        turn = [c for c in calls if c["case"] == view["case"] and c["phase"] == view["phase"]]
        gen = next((c for c in turn if c["role"] == "generation"), {})
        review = next((c for c in turn if c["role"] == "verification"), {})
        grade = gen.get("grade")
        approved = review.get("verdict") in ("FULL","PARTIAL","INSUFFICIENT")
        retained_prior = view["phase"] == "followup" and view["state"] == "FALLBACK"
        delivered = view["hasGuide"] and not retained_prior
        if review.get("verdict"):
            assert approved == delivered
        outcomes.append(dict(item=view["id"], arm=view["arm"], phase=view["phase"], elapsedMs=view["elapsedMs"],
                             state=view["state"], draftGrade=grade, delivered=delivered,
                             verdict=review.get("verdict"), citations=gen.get("citations"), calls=len(turn),
                             confirmedNanoUsd=sum(c["confirmedNanoUsd"] or 0 for c in turn),
                             heldNanoUsd=sum(c["heldNanoUsd"] for c in turn),
                             peakSingleReservationNanoUsd=max((c["reservedNanoUsd"] for c in turn),default=0)))
    report["outcomes"] = outcomes
    return report


def summarize(folder):
    snapshot = load(folder / "index.json")
    members = {(m["bodySha256"], m["start"]): m for m in snapshot["members"]}
    assert len(members) == 45
    required = {k: [r[:3] for r in v] for k, v in load(DIRECTORY / "consumer-generation-freeze.json")[
        "requiredUtf16RangesAndChunkHashes"].items()}
    required.update({q["id"]: q["required"] for q in cases() if q["id"] in ("N04", "C1")})
    receipts = {r["attempt"]: r for r in rows(folder, "responses")}
    errors = {r["attempt"]: r for r in rows(folder, "transport-errors")}
    costs = Counter()
    counts = Counter()
    role_counts = Counter()
    initial_inputs = {}
    generation_inputs = {}
    original = load(FREEZE)
    simplified = candidate()
    calls = []
    confirmed = held = prior_unknown = 0
    prior_count = 0
    if (folder/"carry.json").exists():
        carry = load(folder/"carry.json")
        for old in carry["calls"]:
            model = old["requestedModel"]
            prior_count += 1
            counts[model] += 1
            role_counts[old["role"]] += 1
            costs[model] += (old["confirmedNanoUsd"] or 0) + old["heldNanoUsd"]
            confirmed += old["confirmedNanoUsd"] or 0
            prior_unknown += old["heldNanoUsd"]
            if old["role"] == "generation" and old["phase"] == "initial":
                assert old["inputSha256"] == initial_inputs.setdefault(old["item"], old["inputSha256"])
        assert (confirmed,prior_unknown)==(carry["summary"]["confirmedNanoUsd"],carry["summary"]["reservedUnknownNanoUsd"])
    for n, r in enumerate(rows(folder, "reservations"), prior_count+1):
        assert r["attempt"] == n and not held
        raw = (folder / f"request-{n}.json").read_bytes()
        w = json.loads(raw)
        message = w["messages"][1]["content"]
        payload = json.loads(message)
        review = r["role"] == "verification"
        contract = simplified if r["arm"] == "B" else original
        stage = "review" if review else ("follow" if payload["selections"] else "initial")
        schema = "review-" + payload["draft"]["status"] if review else stage
        assert w["messages"][0]["content"] == contract["prompts"][stage]
        assert w["response_format"] == contract["schemas"][schema]
        full = r["arm"] == "C" and not review
        model = "gpt-5.4-2026-03-05" if full else "gpt-5.4-mini-2026-03-17"
        assert w["model"] == r["requestedModel"] == model
        assert w["max_completion_tokens"] == 800 and w.get("reasoning_effort") == ("low" if review else None)
        rate, cache, output = (2500, 250, 15000) if full else (750, 75, 4500)
        bound = len(raw) + 128
        reserve = bound * rate + 800 * output
        assert bound == r["inputReservation"] <= 18000 and reserve == r["reservedNanoUsd"]
        assert costs[model] + reserve <= (220000000 if full else 280000000) and confirmed + prior_unknown + reserve <= 500000000
        counts[model] += 1
        role_counts[r["role"]] += 1
        assert role_counts["generation"] <= 27 and role_counts["verification"] <= 29
        assert counts[model] <= (9 if full else 47) and n <= 56
        h = hashlib.sha256(message.encode()).hexdigest()
        if not review and r["phase"] == "initial":
            assert h == initial_inputs.setdefault(r["item"], h)
        key = (r["case"],r["phase"])
        if not review:
            generation_inputs[key] = payload
        elif key in generation_inputs:
            assert generation_inputs[key] == {k:v for k,v in payload.items() if k != "draft"}
        refs, coverage = identify_evidence(payload, members, required.get(r["item"], []))
        reply = receipts.get(n, {})
        usage = reply.get("usage")
        held = reserve
        actual = None
        if usage is not None:
            cached = usage["prompt_tokens_details"]["cached_tokens"]
            actual = (usage["prompt_tokens"] - cached) * rate + cached * cache + usage["completion_tokens"] * output
            assert actual == reply["costNanoUsd"]
            costs[model] += actual
            confirmed += actual
            held = 0
        c = {k: r[k] for k in ("attempt","case","item","arm","phase","role","requestedModel","inputReservation","reservedNanoUsd")}
        c.update(confirmedNanoUsd=actual, heldNanoUsd=held, inputSha256=h, requestSha256=hashlib.sha256(raw).hexdigest(),
                 chunks=[ref["chunk"] for ref in refs], coverage=coverage, usage=usage,
                 ms=reply.get("latencyMs"), http=reply.get("httpStatus"), finish=reply.get("finish"))
        if n in errors:
            c.update(transportError=errors[n]["errorClass"], failedAttemptMs=errors[n]["latencyMs"])
        path = folder / f"completion-{n}.json"
        if path.exists() and reply.get("finish") == "stop" and not reply.get("stopReason"):
            result = load(path).get("result", {})
            if review:
                c["verdict"] = result.get("verdict")
            else:
                c.update(status=result.get("status"), questions=len(result.get("questions", [])),
                         citations=sum(len(b.get("citations", [])) for b in result.get("blocks", [])))
        calls.append(c)
    end = load(folder / "campaign-summary.json")
    assert (confirmed, prior_unknown+held) == (end["confirmedNanoUsd"], end["reservedUnknownNanoUsd"])
    views = [{k: row[k] for k in ("id","arm","case","phase","elapsedMs")} |
             {"state": row["view"]["state"], "hasGuide": isinstance(row["view"].get("guide"), dict)}
             for row in rows(folder, "turns")]
    stages = {}
    for arm in "ABC":
        for role in ("generation","verification"):
            sample = [c for c in calls if c["arm"] == arm and c["role"] == role]
            stages[f"{arm}-{role}"] = {
                "calls": len(sample), "latency": latency([c["ms"] for c in sample if c["ms"] is not None]),
                "confirmedNanoUsd": sum(c["confirmedNanoUsd"] or 0 for c in sample),
                "input": sum(c["usage"]["prompt_tokens"] for c in sample if c["usage"]),
                "cached": sum(c["usage"]["prompt_tokens_details"]["cached_tokens"] for c in sample if c["usage"]),
                "output": sum(c["usage"]["completion_tokens"] for c in sample if c["usage"]),
                "includedReasoning": sum(c["usage"]["completion_tokens_details"]["reasoning_tokens"] for c in sample if c["usage"])}
    public = rows(folder,"public-api")
    assert all(r["before"] == r["after"] for r in public)
    printed = folder / "browser-print.json"
    return dict(summary=end, calls=calls, stages=stages, views=views, blocked=rows(folder,"blocked-reservations"),
                stops=rows(folder,"stops"), controls=rows(folder,"controls"), publicSearchesWithoutDbDelta=len(public),
                savedReports=len(list(folder.glob("saved-*.json"))), browserPrint=load(printed) if printed.exists() else [])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder",type=Path)
    parser.add_argument("output",type=Path,nargs="?")
    parser.add_argument("--blind",action="store_true")
    parser.add_argument("--scores",type=Path)
    args = parser.parse_args()
    if args.blind:
        blind(args.folder)
    elif args.output:
        report=summarize(args.folder)
        if args.scores:
            report=scored(report,args.folder,load(args.scores))
        args.output.write_bytes((json.dumps(report,ensure_ascii=False,indent=2)+"\n").encode("utf-8"))
    else:
        parser.error("Specify output or --blind")
