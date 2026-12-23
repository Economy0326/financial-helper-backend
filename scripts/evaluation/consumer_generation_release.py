"""Prepare frozen files or release a verified one-shot isolated A/B/C campaign."""
import argparse
import json
from pathlib import Path

from consumer_generation_audit import audit, candidate, DIRECTORY, load, wire
from consumer_paired_results import release_checked
from consumer_generation_results import summarize, scored


def prepare(folder, fixture, previous, release):
    if folder.name != "consumer-generation-v1" or (folder / "dispatch-started").exists():
        raise ValueError("Unexpected or already dispatched campaign")
    frozen = load(DIRECTORY / "consumer-generation-freeze.json")
    if audit(previous) != frozen:
        raise ValueError("Candidate, holdout or prior receipts differ from freeze")
    expected = {"candidate.json": candidate()}
    if folder.parent.name == "consumer-generation-resume":
        prior = folder.parent.parent / "consumer-generation-v1"
        archived = load(DIRECTORY / "consumer-generation-results.json")
        replay = scored(summarize(prior), prior, load(prior / "grades.json"))
        if archived != replay or len(archived["calls"]) != 9:
            raise ValueError("Previous cumulative ledger or scoring changed")
        expected["carry.json"] = {"calls": archived["calls"], "summary": archived["summary"]}
        if release and not (folder/"timeout-tests/passed").is_file():
            raise ValueError("No free delayed-response regression receipt")
    prior_results = load(DIRECTORY / "consumer-paired-results.json")
    for call in prior_results["calls"]:
        if call["phase"] in ("supportedDraft", "mutatedDraft"):
            request = load(previous / f"request-{call['attempt']}.json")
            expected[f"control-{call['phase']}.json"] = json.loads(request["messages"][1]["content"])
    if not {"control-supportedDraft.json","control-mutatedDraft.json"}.issubset(expected):
        raise ValueError("Missing control reference")
    for filename, value in expected.items():
        path = folder / filename
        if not release and not path.exists():
            with path.open("xb") as stream:
                stream.write(wire(value))
        if load(path) != value:
            raise ValueError(f"Changed {filename}")
    data = fixture / "scripts/evaluation"
    for name in ("consumer-generation-holdout", "consumer-natural-freeze", "consumer-natural-protocol", "consumer-quality-holdout",
                 "consumer-initial-editions", "consumer-initial-search-results"):
        if load(data / (name + ".json")) != load(DIRECTORY / (name + ".json")):
            raise ValueError(f"Changed fixture {name}")
    if release:
        if not (folder / "meter-tests/passed").is_file():
            raise ValueError("Missing tested model rates and guard")
        release_checked(folder)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("folder", "fixture", "previous"):
        parser.add_argument(name, type=Path)
    parser.add_argument("--release", action="store_true")
    args = parser.parse_args()
    prepare(args.folder, args.fixture, args.previous, args.release)
