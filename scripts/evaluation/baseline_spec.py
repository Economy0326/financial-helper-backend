"""Approved, identifier-only contract for a new isolated evaluation corpus."""
import hashlib
import json
import re
import subprocess
from pathlib import Path
from uuid import UUID

import ranking_metrics as metrics
from evaluation_run import MODEL, REVISION, REPO, read_input, require


DIGESTS = ("eligible_sha256", "index_manifest_sha256", "index_files_sha256",
           "development_sha256", "holdout_sha256")
THREE_SPLIT_DIGESTS = ("regression_sha256", "documents_by_claim_sha256")
IDENTITY = ("generation", "revision", "documents", "claims", "model", "model_revision",
            "tokenizer", "tokenizer_revision", *DIGESTS[:3])
FIELDS = {*IDENTITY, *DIGESTS, "dataset_id", "dataset_version", "evaluation_commit", "rrf_k", "tie_break", "top_k"}
EVALUATOR_FILES = (
    "scripts/evaluation/trace_diagnostics.py",
    "scripts/evaluation/baseline.py", "scripts/evaluation/baseline_spec.py", "scripts/evaluation/ranking_metrics.py",
    "docs/evaluation-v3-20261120/evaluation_run.py", "docs/evaluation-v3-20261120/isolated_services.py",
    "src/test/java/com/financialhelper/retrieval/IsolatedRetrievalBaselineTest.java",
    "src/test/java/com/financialhelper/retrieval/DocumentSearchTrace.java",
    "src/main/java/com/financialhelper/retrieval/DocumentSearchStages.java",
    "src/main/java/com/financialhelper/retrieval/ReciprocalRankFusion.java",
)


def fingerprint(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def load(profile, path, approved_digest):
    if profile == "archived-v3":
        require(path is None and not approved_digest, "unexpected spec in archived-v3 mode")
        return None
    require(profile == "new-baseline" and path and approved_digest, "new-baseline requires an approved spec and SHA-256")
    data = Path(path).read_bytes()
    require(hashlib.sha256(data).hexdigest() == approved_digest, "approved spec SHA-256 mismatch")
    spec = json.loads(data)
    require(isinstance(spec, dict) and spec.keys() in (FIELDS, FIELDS.union(THREE_SPLIT_DIGESTS)), "unknown or missing spec fields")
    for key in ("dataset_id", "dataset_version"):
        require(isinstance(spec[key], str) and re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,47}", spec[key]),
                "invalid dataset identifier/version")
    require(str(UUID(spec["generation"])) == spec["generation"], "invalid generation UUID")
    require(all(type(spec[k]) is int for k in ("documents", "claims", "revision", "top_k", "rrf_k"))
            and 0 < spec["documents"] <= spec["claims"] and spec["revision"] >= 0, "invalid corpus counts or revision")
    digests = DIGESTS + (THREE_SPLIT_DIGESTS if "regression_sha256" in spec else ())
    require(all(re.fullmatch("[0-9a-f]{64}", spec[k]) for k in digests)
            and re.fullmatch("[0-9a-f]{40}", spec["evaluation_commit"]), "invalid digest or evaluation commit")
    require(spec["model"] == spec["tokenizer"] == MODEL and spec["model_revision"] == spec["tokenizer_revision"] == REVISION,
            "unsupported runtime representation")
    require(spec["top_k"] == metrics.K and spec["rrf_k"] == 60 and spec["tie_break"] == "chunk_uuid_ascending",
            "unsupported ranking protocol")
    return spec


def verify_code(commit):
    """Compare evaluator code to its approved commit while allowing a different product HEAD."""
    def git(*args):
        return subprocess.check_output(["git", "--no-optional-locks", "-C", str(REPO), *args], stderr=subprocess.DEVNULL)

    require(git("cat-file", "-t", commit).strip() == b"commit", "evaluation commit is unavailable")
    require(not git("diff", "--name-only", commit, "--", *EVALUATOR_FILES), "evaluation implementation changed")
    require(not git("status", "--porcelain", "--untracked-files=all", "--", "src", "retrieval_runtime", "scripts/evaluation",
                    "build.gradle", "settings.gradle"), "product/evaluation sources differ from the recorded HEAD")
    return git("rev-parse", "HEAD").decode().strip()


def split_questions(spec, development, holdout, regression=None):
    result = []
    require(bool(regression) == ("regression_sha256" in spec), "regression file and approved spec must agree")
    files = [("development", development), ("holdout", holdout)]
    if regression:
        files.insert(1, ("regression", regression))
    for split, path in files:
        require(path, "supply both split files")
        rows, observed = read_input(Path(path))
        require(observed == spec[split + "_sha256"], "question file differs from approved digest")
        require(rows and all(row.get("split") == split and re.fullmatch(r"[A-Z]{1,4}[0-9]{1,6}", row["id"])
                             for row in rows), "unexpected split or non-opaque question ID")
        if regression:
            require(all(row["id"] not in metrics.LEGACY for row in rows), "new corpus requires fresh question IDs")
        result.extend(rows)
    dataset = metrics.questions(result)  # also rejects duplicate IDs/text and previously seen holdout cases
    return result, dataset


PRODUCT_PAIR = ("2474a7894d5f7147ca592a97cf7324f5fd742c3a", "85158b7af745a56ff0b688676fd6b0e40e6f0934")


def verify_product_reference(reference):
    """An evaluator-only replay commit may differ; all other tracked bytes must match the chosen product."""
    require(reference in PRODUCT_PAIR, "select the before or after product commit")
    allowed = [":(exclude)scripts/evaluation/**"]
    require(not subprocess.check_output(["git", "-C", str(REPO), "status", "--porcelain", "--untracked-files=all"]),
            "use a clean product replay checkout")
    result = subprocess.run(["git", "-C", str(REPO), "diff", "--quiet", reference, "HEAD", "--", ".", *allowed])
    require(result.returncode == 0, "replay contains changes outside the approved evaluation tools")
    return reference


def check_corpus(spec, corpus, mapping):
    identity = {**corpus, "claims": len(mapping), "eligible_sha256": fingerprint(mapping)}
    require(all(identity.get(k) == spec[k] for k in IDENTITY), "observed corpus or index differs from approved spec")
