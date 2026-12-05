"""Summarize observed transport and prepare ungraded natural-case cards offline."""
import json
from pathlib import Path
import sys

from run_guidance_study import DATA, manifest


def rows(folder, name):
    path = folder / (name + ".jsonl")
    return [json.loads(line) for line in path.read_text("utf8").splitlines()] if path.exists() else []


def summarize(folder):
    summary = json.loads((folder / "summary.json").read_text("utf8"))
    if summary["manifest"] != manifest():
        raise ValueError("Run and grading protocol differ")
    protocol = json.loads((DATA / "cases.json").read_text("utf8"))
    calls = rows(folder, "calls")
    turns = rows(folder, "turns")
    flows = {row["case"]: row["connection"] for row in rows(folder, "flows")}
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
    controls = rows(folder,"controls")
    result = {"manifest":summary["manifest"],"mode":summary["mode"],"sizes":sizes,
              "providerAttempts":summary["providerAttempts"],"providerUsageNanoUsd":summary["accountedNanoUsd"] if summary["mode"]=="provider" and not summary["stopped"] else None,
              "controlsObserved":len(controls), "controlsNotRun":sorted(set(protocol["controls"])-{r["case"] for r in controls}),
              "naturalGrade":None,"connectedGrade":None}
    for filename, data in (("wire-summary.json",result),("ungraded-cards.json",cards)):
        (folder/filename).write_text(json.dumps(data,ensure_ascii=False,indent=2)+"\n","utf8")
    return result


if __name__ == "__main__":
    print(json.dumps(summarize(Path(sys.argv[1])),ensure_ascii=False,indent=2))
