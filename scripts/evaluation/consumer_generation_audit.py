"""Replay closed requests, check the proposed schema expansion and locate scoring spans offline."""
import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path

from consumer_generation_candidate import DIRECTORY, FREEZE, candidate
from consumer_paired_results import load, summarize


def wire(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def expanded(node, definitions):
    if isinstance(node, list):
        return [expanded(value, definitions) for value in node]
    if isinstance(node, dict):
        if "$ref" in node:
            assert set(node) == {"$ref"} and node["$ref"].startswith("#/$defs/")
            return expanded(definitions[node["$ref"].split("/")[-1]], definitions)
        return {k: expanded(v, definitions) for k, v in node.items() if k != "$defs"}
    return node


def audit(folder):
    baseline = load(FREEZE)
    variant = candidate()
    report = summarize(folder)
    assert json.loads(wire(report)) == load(DIRECTORY / "consumer-paired-results.json")
    sizes = {}
    for name, schema in variant["schemas"].items():
        definitions = schema["json_schema"]["schema"].get("$defs", {})
        assert expanded(schema, definitions) == baseline["schemas"][name]
        sizes[name] = [len(wire(baseline["schemas"][name])), len(wire(schema))]
    members = {m["chunk"]: m for m in load(folder / "index.json")["members"]}
    bodies = {}
    issues = Counter()
    maxima = {}
    quote_observations = []
    for call in report["calls"]:
        request = load(folder / f"request-{call['attempt']}.json")
        data = json.loads(request["messages"][1]["content"])
        if call["role"] == "generation":
            issues.update(call["draftAssessment"]["issues"])
            stage = schema = "initial"
            draft = load(folder / f"completion-{call['attempt']}.json")["result"]
            passages = {p["id"]: [p["body"], *p["tableContext"]] for p in data["passages"]}
            quotes = [cite for block in draft.get("blocks", []) for cite in block["citations"]]
            missing = sum(not any(cite["quote"] in span["text"] for span in passages.get(cite["id"], []))
                          for cite in quotes)
            quote_observations.append(dict(case=call["id"], arm=call["arm"], status=draft["status"],
                                           questionCount=len(draft["questions"]), citations=len(quotes),
                                           missingContiguous=missing))
            for chunk, passage in zip(call["chunks"], data["passages"], strict=True):
                member = members[chunk]
                body = passage["body"]["text"]
                assert hashlib.sha256(body.encode()).hexdigest() == member["bodySha256"]
                bodies[chunk] = body
        else:
            stage = "review"
            schema = next(k for k, v in baseline["schemas"].items() if v == request["response_format"])
        assert len(wire(request)) + 128 == call["inputReservation"]
        request["response_format"] = variant["schemas"][schema]
        request["messages"][0]["content"] = variant["prompts"][stage]
        current = maxima.setdefault(stage, [0, 0])
        current[0] = max(current[0], call["inputReservation"])
        current[1] = max(current[1], len(wire(request)) + 128)
    gold = load(DIRECTORY / "consumer-generation-holdout.json")
    anchor_ranges = {}
    for case in gold["cases"]:
        ranges = []
        for doc, phrase in case["anchors"]:
            matches = []
            for chunk, body in bodies.items():
                m = members[chunk]
                if m["url"].endswith("=" + doc) and phrase in body:
                    assert body.count(phrase) == 1
                    pos = m["start"] + len(body[:body.index(phrase)].encode("utf-16le")) // 2
                    matches.append([doc, pos, pos + len(phrase.encode("utf-16le")) // 2, m["bodySha256"]])
            assert len(matches) == 1, (case["id"], doc, len(matches))
            ranges.extend(matches)
        anchor_ranges[case["id"]] = ranges
    return dict(schemaBytesAB=sizes, replayReservationMaxAB=maxima, issueLabels=issues,
                literalCitationReplay=quote_observations,
                requiredUtf16RangesAndChunkHashes=anchor_ranges,
                candidateSha256=hashlib.sha256(wire(variant)).hexdigest(),
                holdoutSha256=hashlib.sha256(wire(gold)).hexdigest(),
                editionsSha256=hashlib.sha256(wire(load(DIRECTORY / "consumer-initial-editions.json"))).hexdigest())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("receipt_folder", type=Path)
    args = parser.parse_args()
    print(json.dumps(audit(args.receipt_folder), indent=2, ensure_ascii=False))
