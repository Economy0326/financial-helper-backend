"""Offline, binary Claim relevance at fixed K=3. Input traces come from DocumentSearchTrace."""
import argparse
import csv
import json
import math
import re
import sys
import unicodedata
from collections import Counter, defaultdict
from pathlib import Path
from uuid import UUID

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "docs/evaluation-v3-20261120"))
from evaluation_run import BASELINE, claim_id, digest, output_path, output_run, read_input, require, write_json

K = 3
STAGES = ("keyword", "semantic", "rrf", "accepted", "product")
LABELS = {"RELEVANT", "IRRELEVANT", "UNJUDGED"}
BASE_QUESTIONS = read_input(BASELINE / "questions.csv")[0]
LEGACY = {row["id"] for row in BASE_QUESTIONS}
REGRESSIONS = {"Q03", "Q16", "Q25"}
FIELDS = ("question_id", "claim_id", "judgment", "source")


def questions(rows):
    result = {}
    def normalized(text):
        return "".join(c for c in unicodedata.normalize("NFKC", text).casefold() if c.isalnum())
    known_text = {normalized(row["question"]) for row in BASE_QUESTIONS}
    seen_text = set()
    for row in rows:
        qid = row["id"]
        require(re.fullmatch(r"[A-Za-z][A-Za-z0-9_-]{0,31}", qid) and qid not in result, "invalid question ID")
        split = row.get("split") or ("development" if qid in REGRESSIONS else "legacy")
        require(split in {"development", "regression", "holdout", "legacy"}, "invalid split")
        require(qid in LEGACY or split != "legacy", "new questions require a development or holdout split")
        require(qid not in REGRESSIONS or split == "development", "known failure belongs in development")
        question = normalized(row["question"])
        require(question and question not in seen_text, "empty or duplicate question")
        seen_text.add(question)
        require(split != "holdout" or (qid not in LEGACY and question not in known_text and row.get("origin") == "independent"),
                "holdout requires a new independent question")
        scope = row["gold_scope"]
        require(scope in {"one_known_relevant", "answerable", "no_approved_answer"}, "unknown question scope")
        representative = claim_id(row["gold_claim_ids"]) if row["gold_claim_ids"] else None
        supported = scope != "no_approved_answer"
        require((scope != "one_known_relevant" or representative) and (supported or not representative),
                "inconsistent representative or scope")
        result[qid] = (split, supported, representative)
    require(result, "empty question set")
    return result


def corpus_map(items):
    mapping = {}
    for item in items:
        chunk, claim = str(UUID(item["chunk"])), claim_id(item["claim"])
        require(chunk not in mapping and claim not in mapping.values(), "duplicate chunk or Claim in frozen corpus")
        mapping[chunk] = claim
    return mapping


def template(dataset, claims):
    return (dict(zip(FIELDS, (qid, cid, "UNJUDGED", ""))) for qid in dataset for cid in sorted(claims))


def judgments(rows, dataset, claims):
    result = {qid: {} for qid in dataset}
    for row in rows:
        qid, cid, value = (row[field] for field in FIELDS[:3])
        require(qid in result and cid in claims and cid not in result[qid], "unexpected or duplicate judgment")
        require(value in LABELS and row["source"] == ("" if value == "UNJUDGED" else "HUMAN"),
                "decided rows require explicit HUMAN provenance")
        result[qid][cid] = value
    for qid, labels in result.items():
        require(labels.keys() == claims, "incomplete judgment matrix: mark undecided pairs UNJUDGED")
        require(dataset[qid][1] or "RELEVANT" not in labels.values(), "unsupported question has relevant evidence")
        if "UNJUDGED" not in labels.values():
            require(("RELEVANT" in labels.values()) == dataset[qid][1], "answerability and human judgments conflict")
    return result


def scores(ranked, labels, supported, representative):
    top = ranked[:K]
    result = dict(precision=None, recall=None, hit=None, ndcg=None,
                  representative_hit=int(representative in top) if representative else None)
    if not supported or "UNJUDGED" in labels.values():
        return result
    relevant = {cid for cid, label in labels.items() if label == "RELEVANT"}
    matched = [i for i, cid in enumerate(top) if cid in relevant]
    def discount(i):
        return 1 / math.log2(i + 2)
    result.update(precision=len(matched) / K, recall=len(matched) / len(relevant), hit=int(bool(matched)),
                  ndcg=sum(discount(i) for i in matched) / sum(discount(i) for i in range(min(K, len(relevant)))))
    return result


def decode(trace, generation, mapping):
    """Validate the request's identity boundary before attaching any score."""
    def ids(items):
        values = []
        for item in items:
            cid = item["claim"]
            require(mapping.get(str(UUID(item["chunk"]))) == cid and cid is not None, "chunk/Claim mapping mismatch")
            values.append(cid)
        require(len(set(values)) == len(values), "duplicate ranked Claim")
        return values

    if trace["eligible"] is None:
        require(trace["generation"] is None, "unexpected generation without eligible stage")
    else:
        require(str(UUID(trace["generation"])) == generation and corpus_map(trace["eligible"]) == mapping,
                "generation or eligible corpus drift")
    stages = {}
    for name in ("keyword", "semantic"):
        branch = trace[name]
        if branch is None:
            stages[name] = ("NOT_REACHED", None)
            continue
        require(trace["eligible"] is not None, "ranked branch without eligibility")
        failure = branch["failure"]
        ranks = sorted(branch["ranks"], key=lambda r: r["rank"])
        require([r["rank"] for r in ranks] == list(range(1, len(ranks) + 1)), "invalid branch ranks")
        values = ids([r["candidate"] for r in ranks])
        require(failure in {"NONE", "TIMEOUT", "ERROR"} and (failure == "NONE" or not values), "invalid branch outcome")
        stages[name] = (("OK" if values else "EMPTY"), values) if failure == "NONE" else (failure, None)
    for name in ("rrf", "accepted"):
        items = trace[name]
        stages[name] = ("NOT_REACHED", None) if items is None else (("OK" if items else "EMPTY"), ids(items))
    fused, accepted = stages["rrf"][1], stages["accepted"][1]
    if fused is not None:
        require(all(trace[s] is not None for s in ("keyword", "semantic")), "RRF without observed branches")
        branch_claims = set(stages["semantic"][1] or []) | set(stages["keyword"][1] or [])
        require(set(fused) <= branch_claims, "RRF contains a Claim outside both branches")
    rejected = None if trace["excluded"] is None else ids(trace["excluded"])
    if accepted is not None:
        passed = set(accepted)
        require(fused is not None and rejected is not None and
                accepted == [i for i in fused if i in passed] and
                rejected == [i for i in fused if i not in passed], "inconsistent relevance partition")
    else:
        require(rejected is None, "excluded without observed relevance")
    status, evidence = trace["productStatus"], trace["evidence"]
    require(status in {"READY_CANDIDATES", "NO_MATCH", "NEEDS_CLARIFICATION", "STALE", "PARTIAL", "TEMPORARILY_UNAVAILABLE"},
            "unknown product status")
    require(len(set(evidence)) == len(evidence) and set(evidence) <= set(mapping.values()), "invalid final Claim IDs")
    require(not evidence or status in {"READY_CANDIDATES", "PARTIAL"}, "non-answer with evidence")
    require(status != "READY_CANDIDATES" or evidence, "confirmed status without evidence")
    if trace["generation"] is None or status in {"TEMPORARILY_UNAVAILABLE", "STALE"}:
        stages["product"] = ("ERROR", None)
    else:
        stages["product"] = (("OK" if evidence else "EMPTY"), evidence)
    return stages, status, None if accepted is None else len(accepted), None if rejected is None else len(rejected)


def evaluate(dataset, labels, traces, generation, mapping):
    require(traces.keys() <= dataset.keys(), "unknown question in trace file")
    rows = []
    for qid, (split, supported, representative) in dataset.items():
        record = traces.get(qid)
        if record is not None and "trace" in record:
            stages, status, passed, blocked = decode(record["trace"], generation, mapping)
        else:
            status = "NOT_RUN" if record is None else record["failure"]
            require(status in {"NOT_RUN", "ERROR", "TIMEOUT"}, "unknown request failure")
            stages = {s: ("NOT_REACHED", None) for s in STAGES}
            stages["product"] = status, None
            passed = blocked = None
        for stage, (outcome, ranked) in stages.items():
            metrics = scores(ranked or [], labels[qid], supported, representative)
            if ranked is None:
                metrics = dict.fromkeys(metrics)
            observed = ranked is not None and stage == "product"
            rows.append(dict(question_id=qid, split=split, stage=stage, outcome=outcome, product_status=status,
                             accepted=passed, excluded=blocked,
                             wrong_no_match=int(status == "NO_MATCH") if observed and supported else None,
                             unsupported_answer=int(bool(ranked)) if observed and not supported else None,
                             **metrics))
    return rows


def summarize(rows):
    groups = defaultdict(list)
    for row in rows:
        groups[row["split"], row["stage"]].append(row)
    summary = []
    for (split, stage), group in groups.items():
        means = {}
        for name in ("precision", "recall", "hit", "ndcg", "representative_hit", "wrong_no_match", "unsupported_answer"):
            values = [r[name] for r in group if r[name] is not None]
            means[name] = dict(mean=sum(values) / len(values) if values else None, n=len(values))
        result = dict(split=split, stage=stage, outcomes=dict(Counter(r["outcome"] for r in group)), metrics=means)
        if stage == "product":
            result["product_statuses"] = dict(Counter(r["product_status"] for r in group))
        summary.append(result)
    return summary


def write_csv(path, fields, rows):
    with path.open("x", encoding="utf-8", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=fields)
        writer.writeheader()
        writer.writerows(rows)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, epilog="No network or DB access. Template: pass an ID-only "
        "JSON object with generation and eligible from DocumentSearchTrace. Score: supply JSONL rows "
        "{question_id, trace} or {question_id, failure}, plus the manually reviewed judgment CSV.")
    parser.add_argument("action", choices=["template", "score"])
    parser.add_argument("--questions", type=Path, default=BASELINE / "questions.csv")
    parser.add_argument("--corpus", type=Path, required=True)
    parser.add_argument("--output-dir", type=output_path, required=True)
    parser.add_argument("--judgments", type=Path)
    parser.add_argument("--traces", type=Path)
    args = parser.parse_args(argv)
    dataset = questions(read_input(args.questions)[0])
    corpus = json.loads(args.corpus.read_bytes())
    generation, mapping = str(UUID(corpus["generation"])), corpus_map(corpus["eligible"])
    claims = set(mapping.values())
    require(claims and all(rep is None or rep in claims for _, _, rep in dataset.values()), "missing evaluation Claim")
    inputs = dict(questions=digest(args.questions), corpus=digest(args.corpus))
    if args.action == "score":
        require(args.judgments and args.traces, "scoring requires judgments and traces")
        labels = judgments(read_input(args.judgments)[0], dataset, claims)
        records = [json.loads(line) for line in args.traces.read_text(encoding="utf-8").splitlines()]
        traces = {r["question_id"]: r for r in records}
        require(len(records) == len(traces), "duplicate question trace")
        rows = evaluate(dataset, labels, traces, generation, mapping)
        inputs.update(judgments=digest(args.judgments), traces=digest(args.traces))
    provenance = dict(generation=generation, metric_version=1, fixed_k=K, eligible_claims=len(claims),
                      ranking_metrics_sha256=digest(Path(__file__)))
    with output_run(args.output_dir, args.action, inputs, provenance):
        if args.action == "template":
            write_csv(args.output_dir / "judgments.csv", FIELDS, template(dataset, claims))
        else:
            write_csv(args.output_dir / "metrics.csv", rows[0].keys(), rows)
            write_json(args.output_dir / "metrics_summary.json", summarize(rows))


if __name__ == "__main__":
    main()
