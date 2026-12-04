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
            if not folder.exists():
                continue
            if folder.resolve() != folder or not re.fullmatch("[a-f0-9]{64}", digest):
                raise ValueError("invalid retired document index")
            manifest = json.loads((folder / "manifest.json").read_text(encoding="utf-8"))
            if (manifest.get("generationId") != identifier or manifest.get("chunkConfigVersion") != "document-html-v1"
                    or manifest.get("corpusSnapshotSha256") != digest):
                raise ValueError("retirement receipt does not match the artifact")
            shutil.rmtree(folder)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--index-root", required=True, type=Path)
    args = parser.parse_args()
    query = ("SELECT id,corpus_sha256 FROM retired_document_search_index r WHERE NOT EXISTS "
             "(SELECT FROM document_search_pointer p WHERE p.active_id=r.id)")
    result = subprocess.run(["psql","-X","-w","-v","ON_ERROR_STOP=1","-At","-c",query],
                            capture_output=True, text=True, check=True)
    collect(args.index_root,[line.split("|") for line in result.stdout.splitlines()])
