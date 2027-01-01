"""Summarize a completed 5-F run without another model call."""
import argparse
from collections import Counter
from pathlib import Path
import json

from document_quality import distribution, rate, read_json, save


def summarize(rows, provider):
    attempts = [r for r in rows if r["attempted"]]
    decisions = [r for r in attempts if r["outcome"] in {"SEMANTIC_REJECT", "APPROVED"}]
    errors = [r for r in attempts if r["expected"] == "REJECT"]
    valid = [r for r in attempts if r["expected"] != "REJECT"]
    def rejected(group):
        return rate(sum(r["outcome"] == "SEMANTIC_REJECT" for r in group), len(group))
    def total(field):
        values = [r.get(field) for r in attempts]
        return sum(values) if provider and values and None not in values else None
    return {
        "attempts": len(attempts), "semanticDecisions": len(decisions),
        "outcomes": dict(Counter(r["outcome"] for r in rows)),
        "failures": dict(Counter(r["transport"]["failure"] for r in rows if "failure" in r["transport"])),
        "semanticErrorDetection": rejected(errors) if provider else None,
        "semanticOverblocking": rejected(valid) if provider else None,
        "incorrectApprovals": sum(r["outcome"] == "APPROVED" for r in errors) if provider else None,
        "retainedByStatus": {s: rate(sum(r["outcome"] == "APPROVED" and r["expected"] == s for r in attempts),
                                     sum(r["expected"] == s for r in attempts))
                             for s in ("FULL","PARTIAL","INSUFFICIENT","CLARIFICATION")} if provider else None,
        "latencyMs": distribution([r["transport"]["ms"] for r in attempts] if provider else []),
        **{f: total(f) for f in ("inputTokens","outputTokens","cachedTokens","reasoningTokens","usageNanoUsd")}
    }


def report(directory):
    run = read_json(directory / "run.json")
    rows = [json.loads(s) for s in (directory / "attempts.jsonl").read_text("utf8").splitlines()]
    if len({(r["id"],r["effort"]) for r in rows}) != len(rows):
        raise ValueError("Duplicate paired observation")
    provider = run["mode"] == "provider"
    result = {"run": run, "generation": [r for r in rows if r["effort"] is None], "levels": {}}
    for effort in ("none","low","medium"):
        selected = [r for r in rows if r["effort"] == effort]
        groups = {"all": selected}
        for cohort in ("known-error","known-valid","independent"):
            groups[cohort] = [r for r in selected if r["cohort"] == cohort]
        result["levels"][effort] = {k: summarize(v, provider) for k,v in groups.items()}
    result["caseResults"] = [{k:r.get(k) for k in ("id","cohort","effort","expected","actual","outcome","correct")}
                             for r in rows if r["effort"] is not None]
    save(directory / "comparison.json", result)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("directory", type=Path)
    report(parser.parse_args().directory)
