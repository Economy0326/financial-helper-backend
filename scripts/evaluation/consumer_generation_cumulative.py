"""Combine two immutable segments without replaying provider requests or regrading the first segment."""
import argparse
import math
from collections import Counter
from pathlib import Path
import json
from consumer_generation_results import DIRECTORY, load, scored, summarize, latency
from consumer_paired_results import rows


def rank_comparison(previous, resumed, previous_case, resumed_case):
    def read_ranks(folder, case):
        index = load(folder / "index.json")
        members = {m["chunk"]: (m["url"], m["start"], m["end"], m["bodySha256"]) for m in index["members"]}
        searches = [r for r in rows(folder, "searches") if r["case"] == case and r["phase"] == "initial"]
        search = searches[-1]
        return set(members.values()), {k: [members[i] for i in search[k]] for k in ("semantic", "fts", "ranked")}

    old_members, old_ranks = read_ranks(previous, previous_case)
    new_members, new_ranks = read_ranks(resumed, resumed_case)
    if old_members != new_members or len(new_members) != 45:
        raise ValueError("Different corpus during ordered input comparison")
    return {branch: {"previousCount": len(old), "resumedCount": len(new_ranks[branch]),
                     "sameSet": set(old) == set(new_ranks[branch]),
                     "resumedInPreviousOrder": [old.index(v) + 1 if v in old else None for v in new_ranks[branch]]}
            for branch, old in old_ranks.items()}


def combined(folder, grades):
    old = load(DIRECTORY / "consumer-generation-results.json")
    new = scored(summarize(folder), folder, grades)
    closeout = folder.parent.name == "consumer-generation-closeout"
    restored = folder.parent.name == "consumer-generation-final" or closeout
    previous_calls = old["calls"]
    previous_summary = old["summary"]
    remaining_cases = []
    if restored:
        remaining = load(DIRECTORY/"consumer-generation-remaining-results.json")["resumed"]
        previous_calls = previous_calls + remaining["calls"]
        previous_summary = remaining["summary"]
        remaining_cases = remaining["outcomes"]
        if closeout:
            closed = load(DIRECTORY/"consumer-generation-final-results.json")["resumed"]
            previous_calls = previous_calls + closed["calls"]
            previous_summary = closed["summary"]
            remaining_cases = remaining_cases + closed["outcomes"]
    assert load(folder/"carry.json") == {"summary":previous_summary, "calls":previous_calls}
    calls = previous_calls + new["calls"]
    assert [c["attempt"] for c in calls] == list(range(1,len(calls)+1))
    earlier_block = []
    if restored or folder.parent.name == "consumer-generation-remaining":
        prior = load(DIRECTORY/"consumer-generation-continuation-results.json")["resumed"]
        assert prior["calls"] == [] and prior["summary"]["stop"] == "PAIRED_INPUT_DRIFT"
        earlier_block = prior["outcomes"]
    cases = old["outcomes"] + earlier_block + remaining_cases + new["outcomes"]
    assert len({(v["item"],v["arm"],v["phase"]) for v in cases}) == len(cases)
    by_model = {}
    for c in calls:
        total = by_model.setdefault(c["requestedModel"], Counter())
        total["requests"] += 1
        total["known"] += c["confirmedNanoUsd"] is not None
        total["confirmedNanoUsd"] += c["confirmedNanoUsd"] or 0
        total["unknownNanoUsd"] += c["heldNanoUsd"]
        if c["usage"] is not None:
            usage = c["usage"]
            total["inputTokens"] += usage["prompt_tokens"]
            total["cachedInputTokens"] += usage["prompt_tokens_details"]["cached_tokens"]
            total["outputTokens"] += usage["completion_tokens"]
            total["includedReasoningTokens"] += usage["completion_tokens_details"]["reasoning_tokens"]
    total = new["summary"]
    assert sum(m["confirmedNanoUsd"] for m in by_model.values()) == total["confirmedNanoUsd"]
    assert sum(m["unknownNanoUsd"] for m in by_model.values()) == total["reservedUnknownNanoUsd"]
    by_arm = {}
    for arm in "ABC":
        first = [v for v in cases if v["arm"]==arm and v["phase"]=="initial"]
        drafts = [v for v in first if v["draftGrade"] is not None]
        reviews = [v for v in drafts if v["verdict"] is not None]
        exposed = [v for v in first if v["delivered"]]
        score = dict(initialAttempts=len(first),receivedDrafts=len(drafts),reviewedDrafts=len(reviews),
                     goodDrafts=sum(v["draftGrade"]["normal"] for v in drafts),delivered=len(exposed),
                     goodDelivered=sum(v["draftGrade"]["normal"] for v in exposed),
                     deliveredCitations=sum(v["citations"] for v in exposed),
                     supportedDeliveredCitations=sum(v["draftGrade"]["supportedCitations"] for v in exposed),
                     confirmedInitialNanoUsd=sum(v["confirmedNanoUsd"] for v in first),
                     maxSingleReservationNanoUsd=max((v["peakSingleReservationNanoUsd"] for v in first),default=0))
        score["exposedSevereErrors"] = sum(v["draftGrade"]["severe"] for v in exposed)
        score["unsettledInitialNanoUsd"] = sum(v["heldNanoUsd"] for v in first)
        score["initialWithoutReceivedDraft"] = len(first) - len(drafts)
        score["followups"] = [v for v in cases if v["arm"] == arm and v["phase"] == "followup"]
        for metric in ("financialFacts","complete","scopeStatus","clarification","temporal","abstention"):
            eligible = [v["draftGrade"][metric] for v in drafts if v["draftGrade"][metric] is not None]
            score[metric] = [sum(eligible),len(eligible)]
        score["verifier"] = dict(normalApproved=0,normalBlocked=0,errorApproved=0,errorBlocked=0)
        for v in reviews:
            key = ("normal" if v["draftGrade"]["normal"] else "error") + ("Approved" if v["delivered"] else "Blocked")
            score["verifier"][key] += 1
        score["initialLatencyIncludingFailures"]=latency([v["elapsedMs"] for v in first])
        for role in ("generation","verification"):
            stage = [c for c in calls if c["arm"]==arm and c["role"]==role and c["phase"]=="initial"]
            score[role] = dict(sent=len(stage), responses=sum(c["usage"] is not None for c in stage),
                confirmedNanoUsd=sum(c["confirmedNanoUsd"] or 0 for c in stage),
                heldNanoUsd=sum(c["heldNanoUsd"] for c in stage),
                responseLatency=latency([c["ms"] for c in stage if c["ms"] is not None]),
                failedAttemptMs=[c["failedAttemptMs"] for c in stage if "failedAttemptMs" in c])
            if restored:
                times=sorted(c["ms"] if c["ms"] is not None else c["failedAttemptMs"] for c in stage)
                score[role]["attemptLatency"]=latency(times)
                if times:
                    score[role]["attemptLatency"]["p95Ms"]=round(times[math.ceil(.95*len(times))-1],1)
                known=[c["usage"] for c in stage if c["usage"] is not None]
                score[role]["knownTokens"]=dict(input=sum(u["prompt_tokens"] for u in known),
                    cached=sum(u["prompt_tokens_details"]["cached_tokens"] for u in known),
                    output=sum(u["completion_tokens"] for u in known),
                    includedReasoning=sum(u["completion_tokens_details"]["reasoning_tokens"] for u in known))
        by_arm[arm]=score
    drift = []
    for stop in new["stops"]:
        if stop["reason"] == "PAIRED_INPUT_DRIFT":
            current = next(v for v in new["views"] if v["case"] == stop["case"] and v["phase"] == "initial")
            if restored or folder.parent.name == "consumer-generation-remaining":
                capture = next(r for r in load(folder/"preflight.json") if r["item"] == current["id"])
                search = next(r for r in rows(folder,"searches") if r["case"] == current["case"] and r["phase"] == "initial")
                drift.append(dict(item=current["id"], arm=current["arm"], generation=total["generation"],
                                  frozenOffered=capture["offeredChunks"], observedRanked=search["ranked"]))
                continue
            previous = next(c for c in old["calls"] if c["item"] == current["id"] and c["phase"] == "initial")
            drift.append(dict(item=current["id"], arm=current["arm"], previousGeneration=old["summary"]["generation"],
                              resumedGeneration=total["generation"], ranks=rank_comparison(
                                  folder.parent.parent / "consumer-generation-v1", folder, previous["case"], current["case"])))
    result = dict(previous="consumer-generation-results.json", resumed=new, orderDrift=drift, cumulativeByModel=by_model,
                  cumulativeInitialByArm=by_arm, cumulativeSummary=total)
    if restored or folder.parent.name == "consumer-generation-remaining":
        frozen = load(folder/"ordered-inputs.json")
        for call in new["calls"]:
            if call["phase"] == "initial" and call["role"] == "generation":
                item = frozen[call["item"]]
                assert call["inputSha256"] == item["userSha256"]
                assert call["chunks"] == [ref["chunk"] for ref in item["orderedReferences"]]
                assert call["requestSha256"] == item["candidates"][call["arm"]]["sha256"]
        result["previousContinuation"] = "consumer-generation-continuation-results.json"
        result["frozenUserSha256"] = {k:v["userSha256"] for k,v in frozen.items()}
        snapshot = folder.parent.parent/"consumer-generation-remaining"/folder.name if restored else folder
        result["snapshotGeneration"] = load(snapshot/"snapshot.json")["generation"]
        if restored:
            result["previousPaidSegment"] = ("consumer-generation-final-results.json" if closeout
                                             else "consumer-generation-remaining-results.json")
            result["settledCaseFailures"] = rows(folder,"settled-case-failures")
        if closeout:
            previous = folder.parent.parent
            controls = (
                ("actualError",36,previous/"consumer-generation-final"/folder.name,"N04"),
                ("actualNormal",11,previous/"consumer-generation-remaining"/folder.name,"G03"),
                ("supportedDraft",30,previous/"consumer-paid-natural-v1"/"resumed-preflight","A2"),
                ("mutatedDraft",31,previous/"consumer-paid-natural-v1"/"resumed-preflight","A2"),
            )
            result["sameDraftReviews"] = []
            for phase, prior, source, item in controls:
                for call in (v for v in new["calls"] if v["phase"] == phase):
                    old_wire = load(source/f"request-{prior}.json")
                    wire = load(folder/f"request-{call['attempt']}.json")
                    assert old_wire["messages"][1] == wire["messages"][1]
                    assert {k:v for k,v in old_wire.items() if k != "messages"} == {
                        k:v for k,v in wire.items() if k != "messages"}
                    result["sameDraftReviews"].append(dict(sourceItem=item,phase=phase,
                        priorAttempt=prior,attempt=call["attempt"],inputSha256=call["inputSha256"],
                        previousVerdict=load(source/f"completion-{prior}.json")["result"]["verdict"],
                        currentVerdict=call.get("verdict")))
                    # These are verifier-only replays, not retrieval for the scheduling slot.
                    call["coverage"] = None
    return result


if __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    for key in ("folder","scores","output"):
        parser.add_argument(key,type=Path)
    args=parser.parse_args()
    args.output.write_bytes((json.dumps(combined(args.folder,load(args.scores)),ensure_ascii=False,indent=2)+"\n").encode())
