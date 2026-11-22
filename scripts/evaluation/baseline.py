"""Freeze the pilot and collect ID-only traces from the opt-in Gradle test over private pipes."""
import argparse
import hashlib
import json
import os
import re
import sys
from pathlib import Path
from types import SimpleNamespace
from uuid import UUID

sys.dont_write_bytecode = True
import ranking_metrics as metrics
from evaluation_run import MODEL, REPO, REVISION, check_port, digest, output_path, output_run, read_input, require, write_json
from isolated_services import Services, request

DEV = ("Q01", "Q03", "Q06", "Q14", "Q16", "Q25", "Q29")
HOLDOUT = ("H01", "H02", "H03")
IDS = DEV + HOLDOUT
REASONS = {"RELEVANT": {"DIRECT", "CONDITION", "EXCEPTION"},
           "IRRELEVANT": {"WRONG_PRODUCT", "WRONG_PURPOSE", "WRONG_INSTITUTION", "CONDITION_MISMATCH", "NO_EVIDENCE"}}
FIELDS = (*metrics.FIELDS, "reason_code", "review_status")
PROTOCOL = dict(version=1, fixed_k=3, rrf_k=60, branch_limit=100, fusion_limit=100, product_limit=10,
                tie_break="chunk_uuid_ascending", request="anonymous_initial_question", order=list(IDS))
GENERATION = UUID("ae25453b-0d2c-46a2-9c9d-3234c6d7cd51")


def fingerprint(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def pilot(holdout):
    existing = {row["id"]: row for row in metrics.BASE_QUESTIONS}
    new = read_input(holdout)[0]
    require([r["id"] for r in new] == list(HOLDOUT) and all(r["split"] == "holdout" for r in new),
            "supply the three independently authored holdout rows in order")
    rows = [dict(existing[q], split="development") for q in DEV] + new
    dataset = metrics.questions(rows)
    require([dataset[q][1] for q in HOLDOUT] == [True, True, False], "holdout scope differs from pilot plan")
    return rows, dataset


def eligible(corpus):
    mapping = metrics.corpus_map(corpus["eligible"])
    require(len(mapping) == 41 and str(UUID(corpus["generation"])) == corpus["generation"], "expected frozen v3 corpus")
    return mapping


def review_sheet(mapping):
    for row in metrics.template(IDS, set(mapping.values())):
        yield dict(row, reason_code="", review_status="PENDING")


def freeze(corpus, holdout, sheet):
    mapping = eligible(corpus)
    rows, dataset = pilot(holdout)
    require(all(not rep or rep in mapping.values() for _, _, rep in dataset.values()), "representative outside corpus")
    reviews, review_hash = read_input(sheet)
    for row in reviews:
        require(set(row) == set(FIELDS), "unexpected review sheet columns")
        if row["judgment"] == "UNJUDGED":
            require(row["review_status"] in {"PENDING", "DEFERRED"} and not row["reason_code"], "invalid open review")
        else:
            require(row["review_status"] == "REVIEWED" and row["reason_code"] in REASONS.get(row["judgment"], ()),
                    "missing or inconsistent review reason or status")
    labels = metrics.judgments(reviews, dataset, set(mapping.values()))
    spec = dict(protocol=PROTOCOL, environment_sha256=fingerprint(corpus), questions_sha256=fingerprint(rows),
                judgments_sha256=review_hash, scorer_sha256=digest(Path(metrics.__file__)),
                runner_sha256=digest(Path(__file__)),
                retrieval_files={name: digest(REPO / "src" / tree / "java/com/financialhelper/retrieval" / name)
                                 for tree, name in (("test", "DocumentSearchTrace.java"), ("test", "IsolatedRetrievalBaselineTest.java"),
                                                    ("main", "ReciprocalRankFusion.java"))})
    return rows, dataset, labels, spec


def exchange(message):
    # stdout is a pipe to the parent Gradle worker, never a public result or log.
    print(json.dumps(message), flush=True)
    return json.loads(sys.stdin.buffer.readline())


def check_trace(trace, generation, mapping):
    require(set(trace) == {"generation", "eligible", "keyword", "semantic", "rrf", "accepted", "excluded",
                           "productStatus", "evidence"}, "unexpected trace fields")
    groups = [trace[k] or [] for k in ("eligible", "rrf", "accepted", "excluded")]
    for key in ("keyword", "semantic"):
        branch = trace[key]
        if branch is not None:
            require(set(branch) == {"ranks", "failure"}, "unexpected branch fields")
            for rank in branch["ranks"]:
                require(set(rank) == {"rank", "candidate"} and type(rank["rank"]) is int, "unexpected rank fields")
                groups.append([rank["candidate"]])
    require(all(set(item) == {"chunk", "claim"} for group in groups for item in group), "unexpected candidate fields")
    require(trace["generation"] == generation and trace["eligible"] is not None, "request lost the frozen generation")
    metrics.decode(trace, generation, mapping)


def index_fingerprint(directory):
    require(directory.is_dir() and directory.resolve() == directory, "invalid index location")
    hashes = {}
    for path in directory.rglob("*"):
        require(not path.is_symlink() and path.resolve() == path, "linked index entry")
        if path.is_file():
            with path.open("rb") as handle:
                hashes[path.relative_to(directory).as_posix()] = hashlib.file_digest(handle, "sha256").hexdigest()
    require(hashes, "empty index directory")
    return fingerprint(hashes)


def observe_environment(services, args, talk):
    services.preflight()
    require(services.java.pid == os.getppid(), "preflight must identify the parent Gradle worker")
    services.guard()
    mapping = services.claim_map()
    identity = talk(dict(op="identify", generation=services.generation))
    require(len(mapping) == 41 and set(identity["chunks"]) == mapping.keys() and identity["documents"] == 5,
            "expected five documents and 41 eligible v3 claims")
    require(identity["rrfK"] == PROTOCOL["rrf_k"], "RRF parameter changed")
    readiness = request(services.runtime, services.kure + f"/v1/generations/{services.generation}/readiness")
    manifest = json.loads(readiness["indexMetadataJson"])
    require(readiness["ready"] and manifest["generationId"] == services.generation
            and manifest["corpusSnapshotSha256"] == identity["corpusHash"]
            and mapping.keys() <= set(manifest["documentIds"]), "index and database corpus do not match")
    runtime = request(services.runtime, services.kure + "/v1/runtime")
    runtime_env = services.kure_process.environ()
    require(runtime_env.get("HF_HUB_OFFLINE") == runtime_env.get("TRANSFORMERS_OFFLINE") == "1"
            and runtime_env.get("KURE_DEVICE") == "cpu", "expected offline CPU runtime")
    root = Path(runtime_env.get("TEMP") or runtime_env["TMPDIR"]).resolve() / ("fh-isolated-kure-" + args.isolation_id)
    artifact = index_fingerprint(root / services.generation)
    image_id = services.docker("inspect", "--format", "{{.Image}}", services.container)
    settings = services.sql("SELECT current_setting('server_version'), current_setting('default_text_search_config'), "
                            "datcollate, datctype FROM pg_database WHERE datname=current_database()")
    services.guard()
    return dict(generation=services.generation, revision=args.generation_revision, model=MODEL,
                model_revision=REVISION, tokenizer_revision=REVISION, index_manifest_sha256=fingerprint(manifest),
                index_files_sha256=artifact, runtime_sha256=fingerprint(runtime),
                postgres_config_sha256=fingerprint([image_id, settings]),
                worker_config_sha256=fingerprint(identity["worker"]),
                eligible=[dict(chunk=c, claim=mapping[c]) for c in sorted(mapping)])


def collect(services, args, folder, talk=exchange):
    # Validate output, inputs and explicit opt-in before any Docker/HTTP operation.
    destination = output_path(folder)
    require(args.mode in {"inspect", "capture"}, "unknown operation")
    if args.mode == "capture":
        require(args.approved, "capture requires separate approval")
        expected = json.loads(args.corpus.read_bytes())
        rows, dataset, labels, spec = freeze(expected, args.holdout, args.sheet)
        require(json.loads(args.lock.read_bytes()) == spec, "evaluation lock mismatch")
    actual = observe_environment(services, args, talk)
    if args.mode == "inspect":
        with output_run(destination, "baseline-inspection", {}, {}):
            write_json(destination / "corpus.json", actual)
        return
    require(actual == expected, "runtime differs from frozen environment")
    mapping = eligible(actual)
    records = {}
    with output_run(destination, "baseline-capture", {"lock": fingerprint(spec)}, {"generation": actual["generation"]}) as failures:
        with (destination / "traces.jsonl").open("x", encoding="utf-8") as raw:
            for row in rows:
                services.guard()
                reply = talk(dict(op="search", question=row["question"], generation=actual["generation"], mapping=mapping))
                services.guard()
                require(type(reply.get("elapsed_ns")) is int and reply["elapsed_ns"] >= 0, "invalid observation duration")
                if "failure" in reply:
                    require(set(reply) == {"failure", "elapsed_ns"} and reply["failure"] in {"ERROR", "TIMEOUT"}, "invalid failure")
                    failures.append(row["id"])
                else:
                    require(set(reply) == {"trace", "elapsed_ns"}, "unexpected response fields")
                    trace = reply["trace"]
                    check_trace(trace, actual["generation"], mapping)
                    if (any(trace[s] and trace[s]["failure"] != "NONE" for s in ("keyword", "semantic"))
                            or trace["productStatus"] in {"STALE", "TEMPORARILY_UNAVAILABLE"}):
                        failures.append(row["id"])
                record = dict(question_id=row["id"], **reply)
                raw.write(json.dumps(record) + "\n")
                records[row["id"]] = record
        require(actual == observe_environment(services, args, talk), "environment changed during capture")
        results = metrics.evaluate(dataset, labels, records, actual["generation"], mapping)
        for row in results:
            row["judgment_status"] = "NOT_YET_JUDGED" if "UNJUDGED" in labels[row["question_id"]].values() else "REVIEWED"
        metrics.write_csv(destination / "metrics.csv", results[0].keys(), results)
        write_json(destination / "summary.json", metrics.summarize(results))
        write_json(destination / "lock.json", spec)
    require(not failures, "baseline capture contains failed requests or branches")


def worker(port):
    env = os.environ
    run = env["FH_TEST_RUN_ID"]
    require(re.fullmatch(r"[0-9a-f]{32}", run), "invalid isolated run")
    endpoint = re.fullmatch(r"http://127\.0\.0\.1:(\d+)", env["KURE_RUNTIME_ENDPOINT"])
    require(endpoint, "invalid endpoint")
    kure_port = int(endpoint[1])
    for p in (port, kure_port):
        check_port(p)
    require(port != kure_port, "shared service port")
    args = SimpleNamespace(mode=env["FH_BASELINE_MODE"], isolation_id=run, backend_port=port, kure_port=kure_port,
                           generation=UUID(env["FH_BASELINE_GENERATION"]), generation_revision=int(env["FH_BASELINE_REVISION"]),
                           approved=env.get("FH_APPROVE_BASELINE_CAPTURE") == "true")
    require(args.generation == GENERATION and args.generation_revision == 3, "unexpected archived v3 baseline")
    if args.mode == "capture":
        args.holdout, args.sheet, args.corpus, args.lock = [Path(env["FH_BASELINE_" + key])
                                                           for key in ("HOLDOUT", "SHEET", "CORPUS", "LOCK")]
    collect(Services(args), args, env["FH_BASELINE_OUTPUT"])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    for name in ("sheet", "lock"):
        p = commands.add_parser(name)
        p.add_argument("--corpus", type=Path, required=True)
        p.add_argument("--output-dir", required=True, type=output_path)
        if name == "lock":
            p.add_argument("--holdout", type=Path, required=True)
            p.add_argument("--judgments", type=Path, required=True)
    commands.add_parser("worker").add_argument("port", type=int)
    args = parser.parse_args()
    if args.command == "worker":
        worker(args.port)
        return
    corpus = json.loads(args.corpus.read_bytes())
    mapping = eligible(corpus)
    spec = freeze(corpus, args.holdout, args.judgments)[-1] if args.command == "lock" else None
    with output_run(args.output_dir, args.command, {"corpus": digest(args.corpus)}, {}):
        if spec is None:
            metrics.write_csv(args.output_dir / "judgments.csv", FIELDS, review_sheet(mapping))
        else:
            write_json(args.output_dir / "lock.json", spec)


if __name__ == "__main__":
    main()
