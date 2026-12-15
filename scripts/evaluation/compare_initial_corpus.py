"""Score the frozen consumer corpus against two native index generation captures."""

import argparse
from collections import defaultdict
import json
import math
from pathlib import Path
import statistics

import tiktoken

from compare_consumer_fusion import measure, model_input, order


def read(path):
    return json.loads(path.read_text("utf-8"))


def protocol():
    base = Path(__file__).parent
    spec = read(base / "consumer-fusion-protocol.json")
    for filename in ("policy-news-search.json", "consumer-initial-holdout.json"):
        extension = read(base / filename)
        if spec["documents"].keys() & extension["documents"].keys():
            raise ValueError("Duplicate edition in protocol")
        spec["documents"].update(extension["documents"])
        spec["cases"].extend(extension["cases"])
    return spec


def metrics(rows):
    ranks = [row["ranks"] for row in rows if row["ranks"]]
    return {
        "questions": len(ranks),
        "references": sum(map(len, ranks)),
        "hits": sum(any(r) for r in ranks),
        "found": sum(sum(bool(rank) for rank in r) for r in ranks),
        "complete": sum(all(r) for r in ranks),
        "mrr": statistics.mean(1 / min(filter(bool, r)) if any(r) else 0 for r in ranks) if ranks else None,
    }


def signature(catalog):
    return sorted((v["url"], v["start"], v["end"], "model" in v) for v in catalog.values())


def score(spec, capture, encoder):
    catalog = capture["catalog"]
    rows = defaultdict(list)
    case_results = []
    for index, (case, record) in enumerate(zip(spec["cases"], capture["ranks"], strict=True)):
        by_method = {}
        for name in ("kure", "fts", "rrf", "weighted", "protect1"):
            options = spec["variants"][name]
            public = order(name, options, spec["rrfK"], record["pk"], record["pf"])
            offered, passages = model_input(public, catalog, case["question"])
            if name == "rrf" and (public != record["public"] or offered != record["offered"]):
                raise ValueError(f"Product and replay disagree at question {index + 1}")
            payload = json.dumps(passages, ensure_ascii=False, separators=(",", ":"))
            for audience, keys in (("public", public), ("ai", offered)):
                result = measure(keys, case["required"], catalog, spec["documents"])
                by_method.setdefault(name, {})[audience] = {
                    "requiredRanks": result["ranks"],
                    "candidates": len(keys),
                    "outsideRequiredDocuments": result["outside"],
                }
                groups = ["all", case["group"]]
                if case.get("kind") == "condition":
                    groups.append("condition")
                if len({r["document"] for r in case["required"]}) > 1:
                    groups.append("multiple-documents")
                for group in groups:
                    rows[name, audience, group].append(result)
            rows[name, "tokens"].append(len(encoder.encode_ordinary(payload)))
        case_results.append(by_method)
    times = sorted(r["publicNs"] / 1e6 for r in capture["ranks"])
    return {
        "results": {"/".join(k): metrics(v) for k, v in rows.items() if len(k) == 3},
        "meanEvidenceTokens": {k[0]: statistics.mean(v) for k, v in rows.items() if len(k) == 2},
        "publicLookupMs": [statistics.mean(times), statistics.median(times), times[math.ceil(.95 * len(times)) - 1]],
        "perQuestion": case_results,
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("first", type=Path)
    parser.add_argument("rebuilt", type=Path)
    args = parser.parse_args()
    first, rebuilt = read(args.first), read(args.rebuilt)
    if signature(first["catalog"]) != signature(rebuilt["catalog"]):
        raise ValueError("Index membership or eligibility changed")
    spec = protocol()
    encoder = tiktoken.get_encoding("o200k_base")
    print(json.dumps([score(spec, run, encoder) for run in (first, rebuilt)], ensure_ascii=False, indent=2))
