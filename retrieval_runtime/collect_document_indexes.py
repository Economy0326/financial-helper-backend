"""Offline collection of retired document indexes. The runtime holds the same root lock.

Select the intended PostgreSQL database through normal psql connection settings.
Only receipts issued by that database for retired immutable UUIDs are eligible.
"""
from contextlib import contextmanager
import argparse
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import uuid


@contextmanager
def own_index_root(root):
    root.mkdir(parents=True, exist_ok=True)
    with (root / ".runtime-owner").open("a+b") as lock:
        lock.seek(0)
        if os.name == "nt":
            import msvcrt
            msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield


def collect(root, receipts):
    root = root.resolve(strict=True)
    with own_index_root(root):
        for identifier, digest in receipts:
            folder = root / str(uuid.UUID(identifier))
            if folder.resolve() != folder or not re.fullmatch("[a-f0-9]{64}", digest):
                raise ValueError("invalid retired document index")
            _remove_artifact(folder, identifier, digest, "manifest.json")
            staging = root / f".{folder.name}.staging"
            proof = "document-build.json" if (staging / "document-build.json").exists() else "manifest.json"
            # Older partial staging folders may have no durable identity at all.
            if not staging.exists() or (staging / proof).is_file():
                _remove_artifact(staging, identifier, digest, proof)


def _remove_artifact(folder, identifier, digest, proof):
    deleting = folder.parent / f".retired-{folder.name}-{digest}"
    if folder.resolve() != folder or deleting.resolve() != deleting or (folder.exists() and deleting.exists()):
        raise ValueError("ambiguous retired document index")
    if folder.exists():
        evidence = folder / proof
        if evidence.resolve() != evidence:
            raise ValueError("invalid retirement proof path")
        identity = json.loads(evidence.read_text(encoding="utf-8"))
        if (identity.get("generationId") != identifier or identity.get("chunkConfigVersion") not in ("document-html-v1", "document-text-v2")
                or identity.get("corpusSnapshotSha256") != digest):
            raise ValueError("retirement receipt does not match the artifact")
        # Persist validation before recursive deletion can remove the proof.
        folder.rename(deleting)
    if deleting.exists():
        shutil.rmtree(deleting)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--index-root", required=True, type=Path)
    args = parser.parse_args()
    query = ("SELECT id,corpus_sha256 FROM retired_document_search_index r WHERE NOT EXISTS "
             "(SELECT FROM document_search_pointer p WHERE p.active_id=r.id)")
    result = subprocess.run(["psql","-X","-w","-v","ON_ERROR_STOP=1","-At","-c",query],
                            capture_output=True, text=True, check=True)
    collect(args.index_root,[line.split("|") for line in result.stdout.splitlines()])
