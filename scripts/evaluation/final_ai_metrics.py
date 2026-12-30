"""Summarize the restricted final trial receipts. Emit timings, assessments and usage only."""
import argparse
import json
import math
from pathlib import Path
from statistics import mean, median


def read(path):
    return json.loads(path.read_bytes()) if path.is_file() else None


def distribution(values):
    if not values:
        return {"n": 0}
    return {"n": len(values), "meanMs": round(mean(values), 2), "p50Ms": round(median(values), 2),
            "p95Ms": round(sorted(values)[math.ceil(.95 * len(values)) - 1], 2)}


def summarize(root):
    protocol = read(Path(__file__).with_name("final-13-evaluation.json"))
    reference = {}
    for line in Path(__file__).with_name("final-13-search.jsonl").read_text(encoding="utf8").splitlines():
        row = json.loads(line)
        if row["pass"] == 1:
            reference[row["id"]] = row
    cases, times = [], {}
    counts = paid = cost = unknown = 0
    for q in protocol["cases"]:
        folder = root / q["id"]
        if not q["ai"] or not (folder / "initial.json").exists():
            continue
        item = {"id": q["id"], "group": q["ai"], "slots": [], "assessment": read(folder / "review.json")}
        cases.append(item)
        first_search = read(folder / "search-0.json")
        request = read(folder / "1-count-request.json")
        if first_search and request:
            passages = first_search["result"]["passages"]
            top = [[p["url"], p["start"], p["end"], p["bodyHash"]] for p in passages]
            offered = []
            for p in json.loads(request["input"])["passages"]:
                body = p["body"]
                end = body["start"] + len(body["text"].encode("utf-16-le")) // 2
                offered.append([passages[p["rank"]-1]["url"], body["start"], end])
            basis = reference[q["id"]]
            item["retrieval"] = {
                "top5MatchesFrozen": top == basis["top"], "offeredMatchesFrozen": offered == basis["offered"],
                "requiredSpans": len(q["required"]),
                "offeredRequiredSpans": sum(any(url.endswith("="+doc) and a<=start and end<=b
                    for url,a,b in offered) for doc,start,end in q["required"]),
            }
        for number in range(1, 5):
            prefix = str(number)
            if not (folder / (prefix + "-count-request.json")).exists():
                continue
            counts += 1
            counted = read(folder / (prefix + "-count-reply.json"))
            slot = {"slot": number, "officialInput": counted["result"]["input_tokens"] if counted else None}
            item["slots"].append(slot)
            if counted:
                times.setdefault("count", []).append(counted["ms"])
            if not (folder / (prefix + "-create-request.json")).exists():
                continue
            paid += 1
            response = read(folder / (prefix + "-create-reply.json"))
            if response:
                times.setdefault("generation" if number % 2 else "review", []).append(response["ms"])
            envelope = response["result"] if response else {}
            usage = envelope.get("usage", {})
            slot.update(status=envelope.get("status"), usage=usage)
            if not usage or usage.get("input_tokens") != slot["officialInput"] or envelope.get("service_tier") != "default":
                unknown += {1: 63000000, 2: 17100000, 3: 57000000, 4: 17100000}[number]
                continue
            input_count = usage["input_tokens"]
            cached = usage["input_tokens_details"]["cached_tokens"]
            output = usage["output_tokens"]
            rates = (2500, 250, 15000) if number % 2 else (750, 75, 4500)
            slot["nanoUsd"] = (input_count-cached)*rates[0] + cached*rates[1] + output*rates[2]
            cost += slot["nanoUsd"]
        for stage in ("initial", "follow", "search-0", "search-2", "initial-session-tx-ms", "follow-session-tx-ms", "save-ms"):
            observation = read(folder / (stage + ".json"))
            if observation is not None:
                times.setdefault(stage, []).append(observation["ms"] if isinstance(observation, dict) else observation)
                if stage in ("initial", "follow"):
                    body = observation["result"]["body"]
                    item[stage] = {"http": observation["result"]["code"], "state": body.get("state"), "ms": observation["ms"]}
        item["verifiedPrint"] = bool((read(folder / "print.json") or {}).get("verified"))
        item["recovery"] = read(folder / "initial-recovery.json")
    return {"freeze": read(root / "freeze.json"), "initialStarted": len(cases),
            "followSubmitted": sum("follow" in item for item in cases), "countRequests": counts, "paidRequests": paid,
            "confirmedNanoUsdFromEnvelopes": cost, "unconfirmedReserveNanoUsd": unknown,
            "timing": {k: distribution(v) for k,v in times.items()}, "cases": cases}


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("archive", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    with args.output.open("x", encoding="utf8") as out:
        json.dump(summarize(args.archive), out, ensure_ascii=False, indent=2)
        out.write("\n")
