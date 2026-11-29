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
import trace_diagnostics as diagnostics
import baseline_spec
from baseline_spec import fingerprint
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
PASS_REASONS = {"PURPOSE_MATCH", "GENERAL_PROCEDURE", "KEYWORD_CONFIRMED"}
DROP_REASONS = {"MISSING_INPUT", "NO_KNOWN_PURPOSE", "QUESTION_NUMBER_MISMATCH", "NO_ANCHOR",
                "RESTRICTION_TITLE_MISMATCH", "CONTEXT_ANCHOR_MISMATCH", "MULTI_SUBJECT_UNRESOLVED",
                "AMOUNT_EXPRESSION_MISSING", "AMOUNT_DIGIT_MISSING", "METHOD_EVIDENCE_MISSING",
                "PURPOSE_EVIDENCE_MISSING", "FORM_EVIDENCE_MISSING", "KEYWORD_NOT_CONFIRMED", "NOT_IN_ELIGIBLE_SET"}
EVENTS = {"AMBIGUOUS_SCOPE", "READY_RECHECK_DROPPED", "FINAL_READY_RECHECK_FAILED", "ACTIVE_GENERATION_CHANGED"}


def pilot(holdout):
    existing = {row["id"]: row for row in metrics.BASE_QUESTIONS}
    new = read_input(holdout)[0]
    require([r["id"] for r in new] == list(HOLDOUT) and all(r["split"] == "holdout" for r in new),
            "supply the three independently authored holdout rows in order")
    rows = [dict(existing[q], split="development") for q in DEV] + new
    dataset = metrics.questions(rows)
    require([dataset[q][1] for q in HOLDOUT] == [True, True, False], "holdout scope differs from pilot plan")
    return rows, dataset


def eligible(corpus, contract=None):
    mapping = metrics.corpus_map(corpus["eligible"])
    if contract is None:
        require(len(mapping) == 41 and corpus["generation"] == str(GENERATION) and corpus["revision"] == 3,
                "expected archived-v3 corpus")
    else:
        baseline_spec.check_corpus(contract, corpus, mapping)
        if "regression_sha256" in contract:
            documents = corpus["documents_by_claim"]
            require(documents.keys() == set(mapping.values()) and len(set(documents.values())) == contract["documents"]
                    and all(str(UUID(doc)) == doc for doc in documents.values())
                    and fingerprint(documents) == contract["documents_by_claim_sha256"], "invalid Claim/document mapping")
    return mapping


def review_sheet(mapping, ids=IDS, documents=None):
    for row in metrics.template(ids, set(mapping.values())):
        extra = {} if documents is None else dict(dataset_split=ids[row["question_id"]][0], source_document_id=documents[row["claim_id"]])
        yield dict(row, reason_code="", review_status="PENDING", **extra)


def freeze(corpus, holdout, sheet, contract=None, split_inputs=None, spec_sha256=None):
    mapping = eligible(corpus, contract)
    rows, dataset = pilot(holdout) if contract is None else split_inputs
    require(all(not rep or rep in mapping.values() for _, _, rep in dataset.values()), "representative outside corpus")
    three_way = contract is not None and "regression_sha256" in contract
    if three_way:
        reviews, hashes = [], {}
        for split in ("development", "regression", "holdout"):
            part, hashes[split] = read_input(sheet / (split + ".csv"))
            require(part and all(r["dataset_split"] == split for r in part), "mixed review splits")
            reviews.extend(part)
        review_hash = fingerprint(hashes)
    else:
        reviews, review_hash = read_input(sheet)
    for row in reviews:
        require(set(row) == set(FIELDS) | ({"dataset_split", "source_document_id"} if three_way else set()), "unexpected review sheet columns")
        if three_way:
            require(row["question_id"] in dataset and row["dataset_split"] == dataset[row["question_id"]][0]
                    and row["source_document_id"] == corpus["documents_by_claim"].get(row["claim_id"]), "misassigned review row")
        if row["judgment"] == "UNJUDGED":
            require(row["review_status"] in {"PENDING", "DEFERRED"} and not row["reason_code"], "invalid open review")
        else:
            require(row["review_status"] == "REVIEWED" and row["reason_code"] in REASONS.get(row["judgment"], ()),
                    "missing or inconsistent review reason or status")
    labels = metrics.judgments(reviews, dataset, set(mapping.values()))
    if three_way:
        require(all("UNJUDGED" not in group.values() for group in labels.values()), "complete human review before lock or capture")
    spec = dict(protocol=PROTOCOL, environment_sha256=fingerprint(corpus), questions_sha256=fingerprint(rows),
                judgments_sha256=review_hash, scorer_sha256=digest(Path(metrics.__file__)),
                runner_sha256=digest(Path(__file__)),
                retrieval_files={name: digest(REPO / "src" / tree / "java/com/financialhelper/retrieval" / name)
                                 for tree, name in (("test", "DocumentSearchTrace.java"), ("test", "IsolatedRetrievalBaselineTest.java"),
                                                    ("main", "ReciprocalRankFusion.java"))})
    if contract is not None:
        spec.update(profile="new-baseline", approved_spec_sha256=spec_sha256,
                    evaluation_commit=contract["evaluation_commit"], protocol=dict(PROTOCOL, order=list(dataset)))
    return rows, dataset, labels, spec


def exchange(message):
    # stdout is a pipe to the parent Gradle worker, never a public result or log.
    print(json.dumps(message), flush=True)
    return json.loads(sys.stdin.buffer.readline())


def check_trace(trace, generation, mapping):
    require(set(trace) == {"generation", "eligible", "keyword", "semantic", "rrf", "accepted", "excluded",
                           "decisions", "events", "productStatus", "evidence"}, "unexpected trace fields")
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
    accepted = {item["chunk"] for item in trace["accepted"] or []}
    decisions = trace["decisions"]
    require(isinstance(decisions, list) and all(isinstance(d, dict) and set(d) == {"chunk", "reason"}
            for d in decisions), "unexpected decision fields")
    require([d["chunk"] for d in decisions] == [item["chunk"] for item in trace["rrf"] or []],
            "decisions must follow the observed RRF order")
    for d in decisions:
        allowed = PASS_REASONS if d["chunk"] in accepted else DROP_REASONS
        require(d["reason"] in allowed, "unknown or inconsistent relevance reason")
    events = trace["events"]
    require(isinstance(events, list), "invalid trace events")
    for event in events:
        require(isinstance(event, dict) and set(event) == {"code", "chunk"} and event["code"] in EVENTS,
                "unexpected checkpoint fields or code")
        if event["code"] in {"READY_RECHECK_DROPPED", "FINAL_READY_RECHECK_FAILED"}:
            require(event["chunk"] in mapping, "unknown rechecked chunk")
        else:
            require(event["chunk"] is None, "unexpected chunk for request event")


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
    contract = getattr(args, "contract", None)
    documents, claims = (contract["documents"], contract["claims"]) if contract else (5, 41)
    require(len(mapping) == claims and set(identity["chunks"]) == mapping.keys() and identity["documents"] == documents,
            "document or eligible v3 Claim set differs from baseline")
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
    corpus = dict(generation=services.generation, revision=args.generation_revision, model=MODEL,
                model_revision=REVISION, tokenizer_revision=REVISION, index_manifest_sha256=fingerprint(manifest),
                index_files_sha256=artifact, runtime_sha256=fingerprint(runtime),
                postgres_config_sha256=fingerprint([image_id, settings]),
                worker_config_sha256=fingerprint(identity["worker"]),
                eligible=[dict(chunk=c, claim=mapping[c]) for c in sorted(mapping)])
    if contract is not None:
        for source in (runtime, manifest):
            require((source["modelIdentifier"], source["modelRevision"], source["tokenizerIdentifier"], source["tokenizerRevision"])
                    == (contract["model"], contract["model_revision"], contract["tokenizer"], contract["tokenizer_revision"]),
                    "runtime or index representation differs from spec")
        corpus.update(documents=identity["documents"], tokenizer=runtime["tokenizerIdentifier"])
        if "regression_sha256" in contract:
            pairs = services.sql("SELECT candidate_id,source_document_id FROM source_document_claim WHERE candidate_id IN ("
                                 + ",".join("'" + metrics.claim_id(cid) + "'" for cid in mapping.values()) + ")").splitlines()
            corpus["documents_by_claim"] = dict(pair.split("|") for pair in pairs)
            require(len(pairs) == len(mapping), "ambiguous Claim/document identity")
    return corpus


def collect(services, args, folder, talk=exchange):
    # Validate output, inputs and explicit opt-in before any Docker/HTTP operation.
    destination = output_path(folder)
    require(args.mode in {"inspect", "capture"}, "unknown operation")
    contract = getattr(args, "contract", None)
    three_way = contract is not None and "regression_sha256" in contract
    split_inputs = None
    provenance = {}
    if args.mode == "capture":
        require(args.approved, "capture requires separate approval")
        split = getattr(args, "capture_split", "development")
        require(split in ({"development", "regression", "holdout"} if three_way else {"development", "holdout"}), "select one capture split")
        if three_way and split == "holdout":
            require(getattr(args, "final_holdout", False), "holdout requires separate final release")
        provenance["capture_split"] = split
    if contract is not None:
        split_inputs = baseline_spec.split_questions(contract, args.development, args.holdout, getattr(args, "regression", None))
        provenance.update(profile="new-baseline", spec_sha256=args.spec_sha256, dataset_id=contract["dataset_id"],
                          dataset_version=contract["dataset_version"], evaluation_commit=contract["evaluation_commit"],
                          product_commit=baseline_spec.verify_code(contract["evaluation_commit"]),
                          relevance_sha256=digest(REPO / "src/main/java/com/financialhelper/retrieval/DocumentClaimRelevance.java"))
    if args.mode == "capture":
        expected = json.loads(args.corpus.read_bytes())
        rows, dataset, labels, spec = freeze(expected, args.holdout, args.sheet, contract, split_inputs, provenance.get("spec_sha256"))
        require(json.loads(args.lock.read_bytes()) == spec, "evaluation lock mismatch")
        if three_way:
            provenance["product_reference"] = baseline_spec.verify_product_reference(getattr(args, "product_reference", None))
        dataset = {qid: entry for qid, entry in dataset.items() if entry[0] == split}
        rows = [row for row in rows if row["id"] in dataset]
        require(rows, "selected split has no questions")
    actual = observe_environment(services, args, talk)
    mapping = eligible(actual, contract)
    if args.mode == "inspect":
        with output_run(destination, "baseline-inspection", {}, provenance):
            write_json(destination / "corpus.json", actual)
        return
    require(actual == expected, "runtime differs from frozen environment")
    if three_way:
        provenance.update(corpus_sha256=fingerprint(actual), split_questions_sha256=contract[split + "_sha256"],
                          judgments_sha256=spec["judgments_sha256"], model_revision=actual["model_revision"],
                          generation_revision=actual["revision"], output_path_sha256=fingerprint(str(destination)))
    records = {}
    resources = {}
    with output_run(destination, "baseline-capture", {"lock": fingerprint(spec)}, dict(provenance, generation=actual["generation"])) as failures:
        with (destination / "traces.jsonl").open("x", encoding="utf-8") as raw:
            for row in rows:
                services.guard()
                if three_way:
                    before = diagnostics.resource_sample(services)
                reply = talk(dict(op="search", question=row["question"], generation=actual["generation"], mapping=mapping))
                if three_way:
                    resources[row["id"]] = diagnostics.resource_usage(before, diagnostics.resource_sample(services))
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
        if contract is not None:
            require(baseline_spec.verify_code(contract["evaluation_commit"]) == provenance["product_commit"],
                    "product HEAD changed during capture")
        results = metrics.evaluate(dataset, labels, records, actual["generation"], mapping)
        for row in results:
            row["judgment_status"] = "NOT_YET_JUDGED" if "UNJUDGED" in labels[row["question_id"]].values() else "REVIEWED"
        metrics.write_csv(destination / "metrics.csv", results[0].keys(), results)
        write_json(destination / "summary.json", metrics.summarize(results))
        if three_way:
            reports = [dict(diagnostics.question_report(q, labels[q], records[q], actual["generation"], mapping),
                            resources=resources[q]) for q in dataset]
            diagnostics.write_reports(destination, reports, digest(destination / "traces.jsonl"))
        # run.json already records the digest of the full external lock. Its order
        # contains IDs from both splits, so do not copy it into split-specific results.
    require(not failures, "baseline capture contains failed requests or branches")


def diagnose(args, corpus, mapping, contract, inputs):
    """Replay saved observations without constructing Services or sending a search."""
    require(contract and "regression_sha256" in contract, "diagnosis requires a three-way baseline")
    require(args.split != "holdout" or args.release_holdout, "holdout requires separate final release")
    _, dataset, labels, lock = freeze(corpus, None, args.judgments, contract, inputs, args.spec_sha256)
    run = json.loads((args.capture_dir / "run.json").read_bytes())
    require(run["scope"] == "baseline-capture" and run["capture_split"] == args.split
            and run["input_sha256"]["lock"] == fingerprint(lock) and run["spec_sha256"] == args.spec_sha256
            and run["product_reference"] in baseline_spec.PRODUCT_PAIR, "capture identity or split mismatch")
    path = args.capture_dir / "traces.jsonl"
    raw_hash = digest(path)
    require(raw_hash == json.loads((args.capture_dir / "diagnostic_summary.json").read_bytes())["traces_sha256"],
            "saved traces changed")
    selected = [q for q in dataset if dataset[q][0] == args.split]
    reports = []
    with path.open(encoding="utf-8") as handle:
        for line in handle:
            row = json.loads(line)
            require(len(reports) < len(selected) and row.get("question_id") == selected[len(reports)]
                    and type(row.get("elapsed_ns")) is int and row["elapsed_ns"] >= 0, "unexpected observation ID/order or timing")
            if "trace" in row:
                require(set(row) == {"question_id", "elapsed_ns", "trace"}, "unexpected observation fields")
                check_trace(row["trace"], corpus["generation"], mapping)
            else:
                require(set(row) == {"question_id", "elapsed_ns", "failure"} and row["failure"] in {"ERROR", "TIMEOUT"},
                        "invalid failed observation")
            q = row["question_id"]
            reports.append(diagnostics.question_report(q, labels[q], row, corpus["generation"], mapping))
    require(len(reports) == len(selected), "incomplete saved capture")
    with output_run(args.output_dir, "offline-diagnosis", dict(lock=fingerprint(lock), traces=raw_hash),
                    dict(capture_split=args.split, product_reference=run["product_reference"])):
        diagnostics.write_reports(args.output_dir, reports, raw_hash)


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
    args.spec_sha256 = env.get("FH_BASELINE_SPEC_SHA256")
    args.contract = baseline_spec.load(env.get("FH_BASELINE_PROFILE", "archived-v3"), env.get("FH_BASELINE_SPEC"), args.spec_sha256)
    if args.contract is None:
        require(args.generation == GENERATION and args.generation_revision == 3, "unexpected archived v3 baseline")
    else:
        require(str(args.generation) == args.contract["generation"] and args.generation_revision == args.contract["revision"],
                "requested generation differs from spec")
        args.development, args.holdout = Path(env["FH_BASELINE_DEVELOPMENT"]), Path(env["FH_BASELINE_HOLDOUT"])
        args.regression = env.get("FH_BASELINE_REGRESSION")
        args.product_reference = env.get("FH_BASELINE_PRODUCT_REFERENCE")
        args.final_holdout = env.get("FH_APPROVE_FINAL_HOLDOUT") == "true"
    if args.mode == "capture":
        args.capture_split = env.get("FH_BASELINE_SPLIT", "development")
        args.holdout, args.sheet, args.corpus, args.lock = [Path(env["FH_BASELINE_" + key])
                                                           for key in ("HOLDOUT", "SHEET", "CORPUS", "LOCK")]
    collect(Services(args), args, env["FH_BASELINE_OUTPUT"])


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    for name in ("sheet", "lock", "diagnose"):
        p = commands.add_parser(name)
        p.add_argument("--corpus", type=Path, required=True)
        p.add_argument("--output-dir", required=True, type=output_path)
        p.add_argument("--profile", choices=["archived-v3", "new-baseline"], default="archived-v3")
        p.add_argument("--spec", type=Path)
        p.add_argument("--spec-sha256", help="SHA-256 of the separately approved spec bytes")
        p.add_argument("--development", type=Path)
        p.add_argument("--regression", type=Path)
        p.add_argument("--holdout", type=Path, required=name != "sheet")
        if name != "sheet":
            p.add_argument("--judgments", type=Path, required=True)
        if name == "diagnose":
            p.add_argument("--capture-dir", type=Path, required=True)
            p.add_argument("--split", choices=("development", "regression", "holdout"), required=True)
            p.add_argument("--release-holdout", action="store_true")
    commands.add_parser("worker").add_argument("port", type=int)
    args = parser.parse_args(argv)
    if args.command == "worker":
        worker(args.port)
        return
    corpus = json.loads(args.corpus.read_bytes())
    contract = baseline_spec.load(args.profile, args.spec, args.spec_sha256)
    mapping = eligible(corpus, contract)
    inputs = None
    if contract is not None:
        baseline_spec.verify_code(contract["evaluation_commit"])
        inputs = baseline_spec.split_questions(contract, args.development, args.holdout, args.regression)
    else:
        require(not args.development and not args.regression, "custom split inputs require new-baseline")
    if args.command == "diagnose":
        return diagnose(args, corpus, mapping, contract, inputs)
    spec = freeze(corpus, args.holdout, args.judgments, contract, inputs, args.spec_sha256)[-1] if args.command == "lock" else None
    with output_run(args.output_dir, args.command, {"corpus": digest(args.corpus)}, {}):
        if spec is None:
            docs = corpus.get("documents_by_claim") if contract and "regression_sha256" in contract else None
            fields = (*FIELDS, "dataset_split", "source_document_id") if docs else FIELDS
            if docs:
                for split in ("development", "regression", "holdout"):
                    group = {q: row for q, row in inputs[1].items() if row[0] == split}
                    metrics.write_csv(args.output_dir / (split + ".csv"), fields, review_sheet(mapping, group, docs))
            else:
                metrics.write_csv(args.output_dir / "judgments.csv", fields, review_sheet(mapping, inputs[1] if inputs else IDS))
        else:
            write_json(args.output_dir / "lock.json", spec)


if __name__ == "__main__":
    main()
