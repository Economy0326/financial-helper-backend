"""Replay local product branch ranks against frozen UTF-16 references; no network or DB access.

Run with a protocol, a captured generation JSON, and one of development/final/regression.
Requires tiktoken for estimating evidence-only input size.
"""
import argparse
import json
import statistics
from collections import defaultdict
from pathlib import Path

import tiktoken


def order(name, options, k, semantic, keyword):
    limit = options.get("output", 5)
    if name == "kure":
        return semantic[:limit]
    if name == "fts":
        return keyword[:limit]
    scores = defaultdict(float)
    for branch, weight in ((semantic, options.get("semantic", 1)), (keyword, options.get("keyword", 1))):
        for rank, key in enumerate(branch[:options.get("perBranch", len(branch))], 1):
            scores[key] += weight / (k + rank)
    ranked = sorted(scores, key=lambda key: (-scores[key], key))
    keep = options.get("retainEach", 0)
    if not keep:
        return ranked[:limit]
    protected = set(semantic[:keep] + keyword[:keep])
    selected = protected | set([key for key in ranked if key not in protected][:limit-len(protected)])
    return [key for key in ranked if key in selected]


def matches(ref, chunk, documents):
    return (chunk["url"] == documents[ref["document"]]["url"]
            and chunk["start"] <= ref["start"] and ref["end"] <= chunk["end"])


def measure(keys, references, catalog, documents):
    ranks = [next((rank for rank, key in enumerate(keys, 1) if matches(ref, catalog[key], documents)), 0)
             for ref in references]
    urls = {documents[ref["document"]]["url"] for ref in references}
    return {"ranks": ranks, "outside": sum(catalog[key]["url"] not in urls for key in keys)}


def model_input(public, catalog, question):
    # GuidanceTurn starts with the published corpus. DocumentRagService.offer keeps
    # whole eligible passages while reserving room for the verification draft.
    offered, passages = [], []
    eligible_count = 0
    for rank, key in enumerate(public, 1):
        if "model" not in catalog[key]:
            continue
        eligible_count += 1
        passage = dict(catalog[key]["model"], id=f"E{eligible_count}", rank=rank)
        payload = {"question": question, "selections": [], "passages": passages + [passage]}
        encoded = json.dumps(payload, ensure_ascii=False, separators=(",", ":"))
        if len(encoded.encode("utf-16-le")) // 2 <= 8500:
            offered.append(key)
            passages.append(passage)
    return offered, passages


def evaluate(protocol, capture, group, encoder):
    catalog = capture["catalog"]
    results = {}
    for name, options in protocol["variants"].items():
        rows = []
        for i, (case, record) in enumerate(zip(protocol["cases"], capture["ranks"], strict=True)):
            if case["group"] != group:
                continue
            keys = order(name, options, protocol["rrfK"], record["k"], record["f"])
            public = order(name, options, protocol["rrfK"], record["pk"], record["pf"])
            mixed_eligible = [key for key in keys if "model" in catalog[key]]
            if name == "rrf" and (keys != record["rr"] or public != record["public"] or mixed_eligible != record["ai"]):
                raise ValueError(f"Replay differs from product for case {i}")
            ai, passages = model_input(public, catalog, case["question"])
            tokens = len(encoder.encode_ordinary(json.dumps(passages, ensure_ascii=False, separators=(",", ":"))))
            row = {"case": i, "kind": case["kind"], "aiTokens": tokens, "aiCount": len(ai), "keys": keys}
            for label, selection in (("mixed", keys), ("ai", ai), ("public", public)):
                row[label] = measure(selection, case["required"], catalog, protocol["documents"])
            rows.append(row)
        metrics = {}
        for label in ("mixed", "ai", "public"):
            with_gold = [r[label]["ranks"] for r in rows if r[label]["ranks"]]
            # Primary comparable metrics use rank 5 even for the top-7 experiment.
            metrics[label] = {}
            for cutoff in sorted({5, options.get("output", 5)}):
                hits = [[rank for rank in ranks if 0 < rank <= cutoff] for ranks in with_gold]
                metrics[label][cutoff] = {
                    "questions": len(hits), "hit": sum(bool(h) for h in hits),
                    "gold": sum(map(len, with_gold)), "found": sum(map(len, hits)),
                    "complete": sum(len(h) == len(r) for h, r in zip(hits, with_gold)),
                    "mrr": statistics.mean(1/min(h) if h else 0 for h in hits),
                }
        results[name] = {"metrics": metrics, "rows": rows}
    return results


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("protocol", type=Path)
    parser.add_argument("capture", type=Path)
    parser.add_argument("group", choices=("development", "final", "regression"))
    args = parser.parse_args()
    protocol = json.loads(args.protocol.read_text("utf-8"))
    capture = json.loads(args.capture.read_text("utf-8"))
    print(json.dumps(evaluate(protocol, capture, args.group,
                              tiktoken.get_encoding("o200k_base")), ensure_ascii=False))
