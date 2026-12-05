"""Summarize observed transport and prepare ungraded natural-case cards offline."""
import hashlib
import json
from pathlib import Path
import sys

from run_guidance_study import DATA, manifest, normalized


def rows(folder, name):
    path = folder / (name + ".jsonl")
    return [json.loads(line) for line in path.read_text("utf8").splitlines()] if path.exists() else []


def summarize(folder, destination=None):
    summary = json.loads((folder / "summary.json").read_text("utf8"))
    data = DATA
    archived = summary["manifest"] == "87cecfbc3783d5cb6d9243638c624e3fd0d049a8e4b31116c8087b8fb7f1622d"
    if archived:
        if destination is None or destination.resolve() == folder.resolve():
            raise ValueError("Choose a separate output directory for an archived evaluation")
        data = DATA.with_name("guidance-study")
        freeze = normalized(data / "freeze.sha256")
        if hashlib.sha256(freeze).hexdigest() != summary["manifest"]:
            raise ValueError("Archived guidance manifest changed")
        for line in freeze.decode().splitlines():
            digest, name = line.split("  ", 1)
            if Path(name).parent.name == data.name and hashlib.sha256(normalized(data / Path(name).name)).hexdigest() != digest:
                raise ValueError("Archived grading data changed")
    elif summary["manifest"] != manifest():
        raise ValueError("Run and grading protocol differ")
    protocol = json.loads((data / "cases.json").read_text("utf8"))
    calls = rows(folder, "calls")
    turns = rows(folder, "turns")
    flows = {row["case"]: row["connection"] for row in rows(folder, "flows")}
    calls = [r for r in calls if r.get("reservedInput") is not None]
    groups = {}
    for call in calls:
        key = (call["phase"], call["role"])
        groups.setdefault(key, []).append(call)
    def bounds(group, field):
        values = [row[field] for row in group if row.get(field) is not None]
        return [min(values), max(values)] if values else None
    sizes = [{"phase": phase, "role": role, "count": len(group),
              "requestBytes": bounds(group,"requestBytes"), "completionTextBytes": bounds(group,"contentBytes"),
              "responseEnvelopeBytes": bounds(group,"responseBytes")} for (phase,role),group in groups.items()]
    cards = []
    for case in protocol["cases"]:
        case_id = case["id"]
        phases = ["initial","followup"] if case["route"] == "submit" else ["initial"]
        for phase in phases:
            turn = next((t for t in turns if t["case"] == case_id and t["phase"] == phase), None)
            relevant = [r for r in calls if r["case"] == case_id and r["phase"] == phase]
            gen = next((r for r in relevant if r["role"] == "generation"), {})
            review = next((r for r in relevant if r["role"] == "verification"), {})
            cards.append({"id":case_id, "phase":phase, "cohort":case["cohort"], "question":case["question"],
                          "criteria":case["grading"], "requiredSourceKeys":case["anchors"],
                          "connection":flows.get(case_id), "observed":turn is not None,
                          "modelInput":gen.get("input"), "rawGenerated":gen.get("result"),
                          "A":turn["A"] if turn else None, "B":turn["B"] if turn else None,
                          "schemaValid":gen.get("schemaValid"), "precheck":turn["precheck"] if turn else None,
                          "reviewVerdict":review.get("result"), "reviewSchemaValid":review.get("schemaValid"),
                          "generationTransport":gen.get("transport"), "reviewTransport":review.get("transport"),
                          "gradeA":None,"gradeB":None,"connectedSemanticSuccess":None})
    planned_controls = set(protocol["controls"]) if archived else {
        f"{key}/{arm}" for key in protocol["controls"] for arm in ("baseline", "candidate")}
    observed_controls = {call["case"] for call in calls if call["phase"] == "control"}
    known_costs = [r["usageNanoUsd"] for r in calls if r.get("usageNanoUsd") is not None]
    result = {"manifest":summary["manifest"],"mode":summary["mode"],"sizes":sizes,
              "providerAttempts":summary["providerAttempts"],"providerUsageNanoUsd":sum(known_costs) if summary["mode"]=="provider" and len(known_costs)==len(calls) else None,
              "controlsObserved":len(observed_controls), "controlsNotRun":sorted(planned_controls-observed_controls),
              "lengthNotRun":[phase for phase in ("length-concise","length-original") if not archived and not any(
                  r["phase"] == phase and r.get("reservedInput") for r in calls)],
              "naturalGrade":None,"connectedGrade":None}
    destination = destination or folder
    destination.mkdir(parents=True, exist_ok=True)
    for filename, data in (("wire-summary.json",result),("ungraded-cards.json",cards)):
        (destination/filename).write_text(json.dumps(data,ensure_ascii=False,indent=2)+"\n","utf8")
    return result


if __name__ == "__main__":
    print(json.dumps(summarize(Path(sys.argv[1]), Path(sys.argv[2]) if len(sys.argv)>2 else None),ensure_ascii=False,indent=2))
