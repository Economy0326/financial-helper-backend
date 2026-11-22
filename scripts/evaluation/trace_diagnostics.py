"""Join validated, ID-only product traces to the selected split's human judgments."""
import json
from math import ceil
from statistics import median

import ranking_metrics as metrics

JAVA = "src/main/java/com/financialhelper/retrieval/"

# These are investigation entry points. A downstream absence alone does not identify a faulty method.
OWNERS = {
    "keyword": ("SourceKeywordSearchService", "searchDocumentClaims"),
    "semantic": ("KureRuntimeHttpClient", "query"),
    "rrf": ("ReciprocalRankFusion", "fuse"),
    "relevance": ("DocumentClaimRelevance", "candidateReason"),
    "selection": ("OfficialSourceRetrievalService", "searchInternal"),
    "snapshot": ("DocumentClaimSnapshotService", "preview"),
    "controller": ("DocumentClaimSnapshotController", "search"),
}

ORDER = (
    ("BRANCHES_INCOMPLETE", "ABSENT_FROM_BOTH_BRANCHES"),
    ("RRF_NOT_REACHED", "ABSENT_AFTER_FUSION"),
    ("RELEVANCE_UNOBSERVED", "RELEVANCE_EXCLUDED"),
    ("CLARIFICATION", "READY_RECHECK"),
    ("STALE", "TEMPORARILY_UNAVAILABLE", "FINAL_SELECTION_OR_SNAPSHOT", "OUTSIDE_FINAL_TOP_K", "UNRELATED_CONFIRMED"),
)


def location(stages):
    return [dict(method=OWNERS[s][0] + "." + OWNERS[s][1], path=JAVA + OWNERS[s][0] + ".java") for s in stages]


def finding(label, ranks, outcomes, status, decision, events):
    if label == "IRRELEVANT" and ranks["product"] is not None:
        return "UNRELATED_CONFIRMED", ("relevance", "selection", "snapshot")
    if label != "RELEVANT":
        return "NO_EXPECTED_HIT", ()
    if ranks["product"] is not None:
        return ("IN_FINAL_TOP_K", ()) if ranks["product"] <= metrics.K else ("OUTSIDE_FINAL_TOP_K", ("selection", "snapshot"))
    # FTS and KURE are peer branches. A successful hit on either can still feed RRF.
    if ranks["keyword"] is None and ranks["semantic"] is None:
        branches = ("keyword", "semantic")
        if any(outcomes[s] not in {"OK", "EMPTY"} for s in branches):
            return "BRANCHES_INCOMPLETE", branches
        return "ABSENT_FROM_BOTH_BRANCHES", branches
    if ranks["rrf"] is None:
        return ("RRF_NOT_REACHED" if outcomes["rrf"] == "NOT_REACHED" else "ABSENT_AFTER_FUSION"), ("rrf",)
    if ranks["accepted"] is None:
        return ("RELEVANCE_EXCLUDED" if decision else "RELEVANCE_UNOBSERVED"), ("relevance",)
    if any(e in {"FINAL_READY_RECHECK_FAILED", "READY_RECHECK_DROPPED", "ACTIVE_GENERATION_CHANGED"} for e in events):
        return "READY_RECHECK", ("selection",)
    if status == "NEEDS_CLARIFICATION" or "AMBIGUOUS_SCOPE" in events:
        return "CLARIFICATION", ("selection", "controller")
    # No per-Claim observation between final selection and the snapshot evidence list.
    return "FINAL_SELECTION_OR_SNAPSHOT", ("selection", "controller", "snapshot")


def question_report(qid, labels, record, generation, mapping):
    """Called only after the capture validator checks enums, fields, IDs and stage partitions."""
    expected = sorted(cid for cid, verdict in labels.items() if verdict == "RELEVANT")
    result = dict(question_id=qid, expected_claims=expected, elapsed_ns=record["elapsed_ns"])
    if "failure" in record:
        return dict(result, product_status=record["failure"], earliest_observations=["REQUEST_FAILED"],
                    unrelated_confirmation=None, candidates=[], investigate=location(("controller",)))
    trace = record["trace"]
    stages, status, _, _ = metrics.decode(trace, generation, mapping)
    ranks = {s: {cid: i for i, cid in enumerate(ids or [], 1)} for s, (_, ids) in stages.items()}
    outcomes = {s: observation for s, (observation, _) in stages.items()}
    decisions = {mapping[d["chunk"]]: d["reason"] for d in trace["decisions"]}
    candidates = sorted(set(expected).union(*(table.keys() for table in ranks.values())))
    chunks = {claim: chunk for chunk, claim in mapping.items()}
    details, observations = [], []
    if any(outcomes[s] in {"ERROR", "TIMEOUT"} for s in ("keyword", "semantic")):
        observations.append("BRANCHES_INCOMPLETE")
    if status in {"STALE", "TEMPORARILY_UNAVAILABLE"}:
        observations.append(status)
    for cid in candidates:
        positions = {s: table.get(cid) for s, table in ranks.items()}
        events = [e["code"] for e in trace["events"] if e["chunk"] in (None, chunks[cid])]
        first, owners = finding(labels[cid], positions, outcomes, status, decisions.get(cid), events)
        if owners and first not in observations:
            observations.append(first)
        details.append(dict(claim_id=cid, chunk_id=chunks[cid], judgment=labels[cid], ranks=positions,
                            decision=decisions.get(cid), events=events, first_observation=first, investigate=location(owners)))
    confirmed = trace["evidence"]
    unrelated = (any(labels[cid] == "IRRELEVANT" for cid in confirmed)
                 if confirmed and all(labels[cid] != "UNJUDGED" for cid in confirmed) else None)
    earliest = next(([code for code in group if code in observations] for group in ORDER
                     if any(code in observations for code in group)), [])
    return dict(result, product_status=status, stage_outcomes=outcomes, earliest_observations=earliest,
                unrelated_confirmation=unrelated,
                events=trace["events"], candidates=details)


def summarize(reports):
    confirmations = [r["unrelated_confirmation"] for r in reports if r["unrelated_confirmation"] is not None]
    timing = {}
    for group in ("completed", "failed"):
        durations = sorted(r["elapsed_ns"] for r in reports if
                           (r["product_status"] in {"ERROR", "TIMEOUT", "TEMPORARILY_UNAVAILABLE", "STALE"}) == (group == "failed"))
        timing[group] = dict(n=len(durations), median_ns=median(durations) if durations else None,
                             p95_nearest_rank_ns=durations[ceil(.95 * len(durations)) - 1] if durations else None)
    return dict(confirmed_with_irrelevant=sum(confirmations), judged_confirmed_responses=len(confirmations),
                unrelated_confirmation_rate=sum(confirmations) / len(confirmations) if confirmations else None,
                controller_latency=timing, investigation_entry_points={s: location((s,))[0] for s in OWNERS})


def write_reports(destination, reports, traces_hash):
    with (destination / "diagnostics.jsonl").open("x", encoding="utf-8") as handle:
        for report in reports:
            handle.write(json.dumps(report) + "\n")
    metrics.write_json(destination / "diagnostic_summary.json", dict(summarize(reports), traces_sha256=traces_hash))


def resource_sample(services):
    import psutil
    sample = {}
    for key, process in (("jvm", services.java), ("kure", services.kure_process)):
        try:
            with process.oneshot():
                cpu = process.cpu_times()
                sample[key] = (cpu.user + cpu.system, process.memory_info().rss)
        except (psutil.Error, OSError):
            sample[key] = None
    return sample


def resource_usage(before, after):
    usage = {}
    for key in before:
        start, end = before[key], after[key]
        usage[key] = (dict(cpu_seconds=end[0] - start[0], rss_before_bytes=start[1], rss_after_bytes=end[1])
                      if start and end and end[0] >= start[0] else None)
    return usage
