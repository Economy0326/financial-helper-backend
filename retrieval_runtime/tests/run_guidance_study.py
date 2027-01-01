"""Run the frozen guidance study against a disposable cluster and offline KURE."""
import argparse
import hashlib
import os
from pathlib import Path
import sys
import tempfile

from run_document_search import ROOT, verify

DATA = ROOT / "src/test/resources/guidance-study-7b4"


def normalized(path):
    return path.read_bytes().replace(b"\r\n", b"\n")


def manifest():
    freeze = normalized(DATA / "freeze.sha256")
    for line in freeze.decode().splitlines():
        expected, filename = line.split("  ", 1)
        if hashlib.sha256(normalized(ROOT / filename)).hexdigest() != expected:
            raise ValueError(f"Changed frozen file {filename}")
    return hashlib.sha256(freeze).hexdigest()


def configure(args):
    parser = argparse.ArgumentParser()
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--loopback", action="store_true")
    mode.add_argument("--paid-synthetic", action="store_true")
    parser.add_argument("--approve-manifest")
    opts = parser.parse_args(args)
    digest = manifest()
    if (opts.paid_synthetic and opts.approve_manifest != digest) or (opts.loopback and opts.approve_manifest is not None):
        parser.error("Paid execution requires separate approval of the exact guidance manifest")
    base = ROOT / "build/reports/document-guidance-7b4"
    base.mkdir(parents=True, exist_ok=True)
    env = {"GUIDANCE_PROTOCOL": digest, "GUIDANCE_MODE": "loopback"}
    if opts.paid_synthetic:
        key = os.environ.get("RAG_API_KEY") or os.environ.get("OPENAI_API_KEY")
        if not key:
            parser.error("Missing process credential")
        output = base / ("paid-" + digest)
        output.mkdir()  # Exclusive run claim, including after an ambiguous failure.
        env.update(GUIDANCE_MODE="approved-synthetic", RAG_API_KEY=key)
    else:
        output = Path(tempfile.mkdtemp(prefix="loopback-", dir=base))
    env["GUIDANCE_OUTPUT"] = str(output)
    return env


if __name__ == "__main__":
    os.chdir(ROOT)
    sys.path.insert(0, str(ROOT / "retrieval_runtime"))
    config = configure(sys.argv[1:])
    print("Guidance study report", config["GUIDANCE_OUTPUT"], flush=True)
    with tempfile.TemporaryDirectory(prefix="fh-guidance-study-") as tmp:
        verify(Path(tmp).resolve(), guidance=config)
