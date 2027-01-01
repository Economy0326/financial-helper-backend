"""Reconcile the closed comparison without network access or exported consultation text."""
from collections import Counter
import json
from pathlib import Path

from consumer_natural_search import cases, read, save, sha
from consumer_paired_results import covered, identify_evidence, load, rows, timing

DATA = Path(__file__).resolve().parent
RUN = DATA.parents[1] / "build/reports/consumer-final-retrieval/consumer-generation-v1"


def summarize():
    idx = load(RUN / "index.json")
    summary = load(RUN / "campaign-summary.json")
    assert idx["generation"] == summary["generation"]
    members = {m["chunk"]: m for m in idx["members"]}
    by_body = {(m["bodySha256"], m["start"]): m for m in members.values()}
    assert len(members) == len(by_body) == 45
    freeze = read("consumer-natural-freeze")
    questions = {c["id"]: c for c in cases()}
    receipts = {r["attempt"]: r for r in rows(RUN, "responses")}
    reservations = rows(RUN, "reservations")
    turns = rows(RUN, "turns")
    calls, results = [], []
    drafts = {}
    confirmed = held = 0
    for n, a in enumerate(reservations, 1):
        assert a["attempt"] == n and a["priorConfirmedNanoUsd"] == confirmed and held == 0
        raw = (RUN / f"request-{n}.json").read_bytes()
        wire = json.loads(raw)
        data = json.loads(wire["messages"][1]["content"])
        review = "draft" in data
        q = questions[a["item"]]
        assert data["question"] == q["question"]
        stage = "review" if review else "follow" if data["selections"] else "initial"
        schema = "review-" + data["draft"]["status"] if review else stage
        assert wire["messages"][0]["content"] == freeze["prompts"][stage]
        assert wire["response_format"] == freeze["schemas"][schema]
        model = "gpt-5.4-mini-2026-03-17" if review else "gpt-5.4-2026-03-05"
        cap = 1200 if stage == "initial" else 800
        assert wire["model"] == model and wire["max_completion_tokens"] == cap
        assert wire.get("reasoning_effort") == ("low" if review else None)
        bound = len(raw) + 128
        rate, cached, output = (750, 75, 4500) if review else (2500, 250, 15000)
        held = bound * rate + cap * output
        assert bound == a["inputReservation"] <= 18000 and held == a["reservedNanoUsd"]
        assert confirmed + held <= 320_000_000
        evidence, coverage = identify_evidence(data, by_body, q["required"])
        call = dict(attempt=n, case=a["case"], item=a["item"], arm=a["arm"], stage=stage,
                    phase=a["phase"], requestSha256=sha(raw), offered=evidence, coverage=coverage,
                    bound=bound, reservedNanoUsd=held)
        completion = RUN / f"completion-{n}.json"
        if completion.exists():
            try:
                draft = load(completion)["result"]
            except (ValueError, KeyError):
                draft = {}
            call["status"] = draft.get("verdict" if review else "status")
            if review:
                assert data["draft"] == drafts[a["case"], a["phase"]]
                call["checkedBlocks"] = draft.get("checkedPoints", [])
                call["expectedBlocks"] = len(data["draft"].get("blocks", []))
            elif draft:
                drafts[a["case"], a["phase"]] = draft
                call["draftQuestions"] = len(draft.get("questions", []))
                call["quoteLocations"] = []
                for block in draft.get("blocks", []):
                    for ref in block["citations"]:
                        offsets = set()
                        for source in data["passages"]:
                            if source["id"] != ref["id"]:
                                continue
                            for span in [source["body"], *source["tableContext"]]:
                                pos = span["text"].find(ref["quote"])
                                while pos >= 0 and ref["quote"]:
                                    offsets.add(span["start"] + len(span["text"][:pos].encode("utf-16le")) // 2)
                                    pos = span["text"].find(ref["quote"], pos+1)
                        call["quoteLocations"].append(len(offsets))
        receipt = receipts.get(n, {})
        if "costNanoUsd" in receipt:
            u = receipt["usage"]
            p, k, o = u["prompt_tokens"], u["prompt_tokens_details"]["cached_tokens"], u["completion_tokens"]
            cost = (p-k)*rate + k*cached + o*output
            assert cost == receipt["costNanoUsd"] <= held
            confirmed += cost
            held = 0
            call.update(costNanoUsd=cost, input=p, cached=k, output=o,
                        reasoning=receipt["reasoningTokens"], latencyMs=receipt["latencyMs"], finish=receipt["finish"])
        calls.append(call)
    assert (confirmed, held) == (summary["confirmedNanoUsd"], summary["reservedUnknownNanoUsd"])
    public = rows(RUN, "public-api")
    searches = rows(RUN, "searches")
    for row in public:
        assert row["before"] == row["after"]
        number = row["case"]
        q = questions[row["id"]]
        search, = [s for s in searches if s["case"] == number and s["phase"] == "initial"]
        turn, = [t for t in turns if t["case"] == number and t["phase"] == "initial"]
        def ranks(ids):
            return [next((i for i, k in enumerate(ids, 1) if covered(members[k], span)), 0) for span in q["required"]]
        visible = []
        for hit in row["hits"]:
            for excerpt in hit["excerpts"]:
                key, = [k for k, m in members.items() if m["url"] == hit["document"]["url"]
                        and m["bodySha256"] == sha(excerpt.encode())]
                visible.append(key)
        generation, = [c for c in calls if c["case"] == number and c["stage"] == "initial"]
        assert set(visible) == set(search["ranked"])
        assert [bool(r) for r in ranks(visible)] == generation["coverage"]
        results.append(dict(case=number, item=row["id"], arm=row["arm"], ranks=ranks(search["ranked"]),
                            visibleRanks=ranks(visible),
                            semanticRanks=ranks(search["semantic"]), ftsRanks=ranks(search["fts"]),
                            top=search["ranked"], apiMs=row["apiMs"], searchMs=search["elapsedMs"],
                            initialMs=turn["elapsedMs"], state=turn["view"]["state"],
                            status=(turn["view"].get("guide") or {}).get("status"),
                            questions=len(turn["view"].get("questions") or []),
                            publicDocuments=len(row["hits"])))
    phases = {}
    for stage in ("initial", "review", "follow"):
        group = [c for c in calls if c["stage"] == stage and "costNanoUsd" in c]
        phases[stage] = dict(timingMs=timing([c["latencyMs"] for c in group]),
                             totals={k:sum(c[k] for c in group) for k in ("input","cached","output","reasoning","costNanoUsd")})
    assert len(calls) <= 18
    assert all(v<= (1 if phase=="followup" else 8) for (phase,_), v in Counter((c["phase"],c["stage"]) for c in calls).items())
    old = read("consumer-minimal-results")["combined"]
    return dict(summary=summary,cases=results,calls=calls,stages=phases,
                combined=dict(calls=old["calls"]+len(calls), confirmedNanoUsd=old["confirmedNanoUsd"]+confirmed,
                              unknownNanoUsd=old["heldNanoUsd"]+held, conservativeNanoUsd=old["conservativeNanoUsd"]+confirmed+held))


if __name__ == "__main__":
    save(DATA / "consumer-final-retrieval-results.json", summarize())
