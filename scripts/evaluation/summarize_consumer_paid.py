"""Audit one closed campaign from its local receipts. No model or network calls."""
import argparse
import hashlib
import json
from pathlib import Path


def read(path):
    return json.loads(path.read_bytes())


def identify_evidence(payload, by_body, required):
    spans, evidence = [], []
    for p in payload["passages"]:
        body = p["body"]
        digest = hashlib.sha256(body["text"].encode()).hexdigest()
        m = by_body[digest, body["start"]]
        evidence.append({"id": p["id"], "chunk": m["chunk"], "url": m["url"], "start": m["start"], "end": m["end"]})
        for s in [body, *p["tableContext"]]:
            length = len(s["text"].encode("utf-16le")) // 2
            spans.append((m["url"].split("=")[-1], s["start"], s["start"] + length))
    coverage = [any(doc == d and lo <= a and hi >= b for doc, lo, hi in spans) for d, a, b in required]
    return evidence, coverage


def summarize(run, data):
    def events(name):
        path = run / (name + ".jsonl")
        return [json.loads(line) for line in path.read_bytes().splitlines()] if path.exists() else []

    summary = read(run / "campaign-summary.json")
    index = read(run / "index.json")
    assert summary["generation"] == index["generation"]
    rubric = read(data / "consumer-paid-rubric.json")["cases"]
    plan = read(data / "consumer-initial-rag-plan.json")["cases"]
    cases = [{"case": i, "question": c["question"], "calls": [], "turns": [], "controls": [],
              "searches": [], "persistence": []} for i, c in enumerate(plan, 1)]
    by_body = {(m["bodySha256"], m["start"]): m for m in index["members"]}
    by_chunk = {m["chunk"]: m for m in index["members"]}
    assert len(by_body) == len(by_chunk) == 45
    for row in read(run / "preflight.json"):
        i = row["case"] - 1
        raw = (run / f"wire-{i+1}.json").read_bytes()
        assert hashlib.sha256(raw).hexdigest() == row["wireSha256"] and row["generation"] == index["generation"]
        payload = json.loads(json.loads(raw)["messages"][1]["content"])
        passages, coverage = identify_evidence(payload, by_body, rubric[i]["required"])
        assert [p["chunk"] for p in passages] == row["offeredChunks"]
        cases[i]["offlinePreflight"] = {"chunks": row["offeredChunks"], "requiredIntervalsCovered": coverage}
    responses = {r["attempt"]: r for r in events("responses")}
    errors = {r["attempt"]: r for r in events("transport-errors")}
    reservations = events("reservations")
    confirmed = held = generation = review = 0
    for n, r in enumerate(reservations, 1):
        assert n == r["attempt"] and held == 0
        raw = (run / f"request-{n}.json").read_bytes()
        payload = json.loads(json.loads(raw)["messages"][1]["content"])
        bound = len(raw) + 128
        held = bound * 750 + 800 * 4500
        assert r["inputReservation"] == bound <= 18000 and held == r["reservedNanoUsd"] <= 17_100_000
        assert r["priorConfirmedNanoUsd"] == confirmed and confirmed + held <= 159_300_000
        generation += r["role"] == "generation"
        review += r["role"] == "verification"
        assert generation <= 7 and review <= 11 and generation + review == n <= 18
        i = r["case"] - 1
        case = cases[i]
        assert case["question"] == payload["question"]
        evidence, coverage = identify_evidence(payload, by_body, rubric[i]["required"])
        response = responses.get(n, {})
        usage = response.get("usage")
        cost = None
        if usage:
            cached = usage["prompt_tokens_details"]["cached_tokens"]
            cost = (usage["prompt_tokens"] - cached)*750 + cached*75 + usage["completion_tokens"]*4500
            assert response["costNanoUsd"] == cost
            confirmed += cost
            held = 0
        record = {"attempt": n, "role": r["role"], "phase": r["phase"], "inputReservation": bound,
                  "reservedNanoUsd": r["reservedNanoUsd"], "costNanoUsd": cost, "model": response.get("model"),
                  "httpStatus": response.get("httpStatus"), "finishReason": response.get("finish"), "usage": usage,
                  "error": response.get("stopReason") or errors.get(n, {}).get("errorClass"),
                  "ms": response.get("latencyMs", errors.get(n, {}).get("latencyMs")),
                  "evidence": evidence, "requiredIntervalsCovered": coverage}
        case["calls"].append(record)
        assert len(case["calls"]) <= plan[i]["callsMax"]
    assert (generation, review, confirmed, held) == (
        summary["generations"], summary["reviews"], summary["confirmedNanoUsd"], summary["reservedUnknownNanoUsd"])
    for row in events("turns"):
        v = row["view"]
        cases[row["case"]-1]["turns"].append({"phase": row["phase"], "state": v["state"],
              "status": (v.get("guide") or {}).get("status"), "questions": len(v["questions"]), "ms": row["elapsedMs"]})
    for stream, field in [("controls","controls"),("flows","persistence"),("searches","searches")]:
        for row in events(stream):
            if field == "searches":
                row = {k: v for k, v in row.items() if k not in ("semantic","fts")}
            cases[row["case"]-1][field].append(row)
    breakdown = {}
    for case in cases:
        for call in case["calls"]:
            group = (call["phase"], call["role"])
            row = breakdown.setdefault(group, {"phase": group[0], "role": group[1], "attempts": 0,
                "unknownUsage": 0, "knownInput": 0, "knownCached": 0, "knownOutput": 0,
                "knownReasoning": 0, "unknownReasoning": 0, "confirmedNanoUsd": 0, "heldNanoUsd": 0})
            row["attempts"] += 1
            u = call["usage"]
            if u is None:
                row["unknownUsage"] += 1
                row["heldNanoUsd"] += call["reservedNanoUsd"]
            else:
                row["knownInput"] += u["prompt_tokens"]
                row["knownCached"] += u["prompt_tokens_details"]["cached_tokens"]
                row["knownOutput"] += u["completion_tokens"]
                reasoning = u.get("completion_tokens_details", {}).get("reasoning_tokens")
                row["unknownReasoning"] += reasoning is None
                row["knownReasoning"] += reasoning or 0
                row["confirmedNanoUsd"] += call["costNanoUsd"]
    return {"model": "gpt-5.4-mini-2026-03-17", "editions": 12, "chunks": 45, "summary": summary,
            "totalConservativeNanoUsd": confirmed+held, "breakdown": list(breakdown.values()), "cases": cases}


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("run", type=Path)
    parser.add_argument("result", type=Path)
    args = parser.parse_args()
    report = summarize(args.run, Path(__file__).resolve().parent)
    with args.result.open("x", encoding="utf8", newline="\n") as stream:
        json.dump(report, stream, ensure_ascii=False, indent=2)
        stream.write("\n")
