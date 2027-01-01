"""Prepare frozen files or release a verified one-shot isolated A/B/C campaign."""
import argparse
import copy
import hashlib
import json
from pathlib import Path

from consumer_generation_audit import audit, candidate, DIRECTORY, load, wire
from consumer_paired_results import release_checked
from consumer_generation_results import summarize, scored
from summarize_consumer_paid import identify_evidence


def freeze_remaining(folder):
    index = load(folder/"index.json")
    restored = folder.parent.name in ("consumer-generation-final", "consumer-generation-closeout")
    source = folder.parent.parent/"consumer-generation-remaining"/folder.name if restored else folder
    snapshot = load(source/"snapshot.json")
    if snapshot["generation"] != index["generation"] or snapshot["restoredMembers"] != 45:
        raise ValueError("Missing restorable active generation")
    for name, expected in snapshot["sha256"].items():
        with (source/"snapshot"/name).open("rb") as stream:
            if hashlib.file_digest(stream, "sha256").hexdigest() != expected:
                raise ValueError("Snapshot checksum changed")
    sources = (("consumer-generation-holdout","cases"), ("consumer-natural-protocol","cases"),
               ("consumer-quality-holdout","liveCases"))
    questions = {c["id"]:c["question"] for source, field in sources
                 for c in load(DIRECTORY/(source+".json"))[field]}
    members = {(m["bodySha256"],m["start"]):m for m in index["members"]}
    manifest = {}
    captures = load(folder/"preflight.json")
    if [r["item"] for r in captures] != ["G03","G04","G05","G06","N04","C1"]:
        raise ValueError("Unexpected remaining question set")
    for r in captures:
        item = r["item"]
        request = load(folder/f"wire-{r['case']}.json")
        message = request["messages"][1]["content"]
        payload = json.loads(message)
        refs, _ = identify_evidence(payload,members,[])
        if (payload["question"] != questions[item] or payload["selections"] or
                [v["chunk"] for v in refs] != r["offeredChunks"] or not 1 <= len(refs) <= 5):
            raise ValueError("Frozen user or ordered evidence differs")
        variants = {}
        for arm in "ABC":
            w = copy.deepcopy(request)
            if arm == "B":
                variant = candidate()
                w["messages"][0]["content"] = variant["prompts"]["initial"]
                w["response_format"] = variant["schemas"]["initial"]
            if arm == "C":
                w["model"] = "gpt-5.4-2026-03-05"
            raw = wire(w)
            if json.loads(raw)["messages"][1]["content"] != message:
                raise ValueError("Candidate altered user content")
            variants[arm] = {"sha256":hashlib.sha256(raw).hexdigest(), "inputReservation":len(raw)+128}
        manifest[item] = {"generation":index["generation"], "userSha256":hashlib.sha256(message.encode()).hexdigest(),
                          "orderedReferences":refs, "candidates":variants}
    path = folder/"ordered-inputs.json"
    if not path.exists():
        with path.open("xb") as stream:
            stream.write(wire(manifest))
    if load(path) != manifest:
        raise ValueError("Previously frozen segment changed")
    if restored:
        archived = load(source/"ordered-inputs.json")
        for item, r in manifest.items():
            if any(r[key] != archived[item][key] for key in ("generation","orderedReferences","userSha256")):
                raise ValueError("Restored ordered evidence differs from the freeze")


def prepare(folder, fixture, previous, release):
    if folder.name != "consumer-generation-v1" or (folder / "dispatch-started").exists():
        raise ValueError("Unexpected or already dispatched campaign")
    frozen = load(DIRECTORY / "consumer-generation-freeze.json")
    if audit(previous) != frozen:
        raise ValueError("Candidate, holdout or prior receipts differ from freeze")
    expected = {"candidate.json": candidate()}
    closeout = folder.parent.name == "consumer-generation-closeout"
    restored = folder.parent.name == "consumer-generation-final" or closeout
    remaining = restored or folder.parent.name == "consumer-generation-remaining"
    if remaining or folder.parent.name == "consumer-generation-resume":
        prior = folder.parent.parent / "consumer-generation-v1"
        archived = load(DIRECTORY / "consumer-generation-results.json")
        replay = scored(summarize(prior), prior, load(prior / "grades.json"))
        if archived != replay or len(archived["calls"]) != 9:
            raise ValueError("Previous cumulative ledger or scoring changed")
        expected["carry.json"] = {"calls": archived["calls"], "summary": archived["summary"]}
        resume = folder.parent.parent/"consumer-generation-resume"/folder.name
        if remaining:
            recomputed = scored(summarize(resume),resume,load(resume/"grades.json"))
            if (recomputed != load(DIRECTORY/"consumer-generation-continuation-results.json")["resumed"]
                    or recomputed["calls"] or recomputed["summary"]["stop"] != "PAIRED_INPUT_DRIFT"):
                raise ValueError("Previous continuation ledger differs")
        if restored:
            prior_segment = folder.parent.parent/"consumer-generation-remaining"/folder.name
            report = scored(summarize(prior_segment),prior_segment,load(prior_segment/"grades.json"))
            saved = load(DIRECTORY/"consumer-generation-remaining-results.json")
            if report != saved["resumed"] or len(report["calls"]) != 15 or report["summary"]["stop"] != "FINISH_length":
                raise ValueError("Prior settled length failure or ledger changed")
            expected["carry.json"] = {"calls":archived["calls"]+report["calls"],"summary":report["summary"]}
            if closeout:
                last = folder.parent.parent/"consumer-generation-final"/folder.name
                closed = scored(summarize(last),last,load(last/"grades.json"))
                if closed != load(DIRECTORY/"consumer-generation-final-results.json")["resumed"] or (
                        closed["summary"]["stop"],len(closed["calls"])) != ("DELIVERED_RESULT_REVIEW",12):
                    raise ValueError("Safety stop or prior ledger changed")
                expected["carry.json"]["calls"].extend(closed["calls"])
                expected["carry.json"]["summary"] = closed["summary"]
                for label, capture, report_part, number in (
                        ("actualError",last,closed,36), ("actualNormal",prior_segment,report,11)):
                    receipt = next(r for r in report_part["calls"] if r["attempt"] == number)
                    raw = (capture/f"request-{number}.json").read_bytes()
                    if receipt["role"] != "verification" or hashlib.sha256(raw).hexdigest() != receipt["requestSha256"]:
                        raise ValueError("Unverified historical review input")
                    expected[f"control-{label}.json"] = json.loads(json.loads(raw)["messages"][1]["content"])
        timeout_tests = resume if remaining else folder
        if release and not (timeout_tests/"timeout-tests/passed").is_file():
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
        if remaining:
            freeze_remaining(folder)
        release_checked(folder)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("folder", "fixture", "previous"):
        parser.add_argument(name, type=Path)
    parser.add_argument("--release", action="store_true")
    args = parser.parse_args()
    prepare(args.folder, args.fixture, args.previous, args.release)
