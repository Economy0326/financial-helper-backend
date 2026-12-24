"""Summarize the aggregate-only output of run_document_search.py --load."""
import csv
import json
import math
import statistics
import sys
from pathlib import Path


def summarize(folder):
    run = json.loads((folder / "load.json").read_text(encoding="utf-8"))
    print("| 구간 (ms) | n | 평균 | 중앙값 | p95 |")
    print("|---|---:|---:|---:|---:|")
    groups = dict(run["milliseconds"])
    for stage in ("initial", "follow"):
        groups[stage + "-accepted-all"] = [
            ms for key, values in run["milliseconds"].items()
            if key.startswith(stage + "-") and key.endswith("-200") for ms in values
        ]
    for label, values in groups.items():
        p95 = sorted(values)[math.ceil(len(values) * .95) - 1]
        print(f"| {label} | {len(values)} | {statistics.mean(values):.3f} | "
              f"{statistics.median(values):.3f} | {p95:.3f} |")
    print()
    for label, batch in run.items():
        if label.startswith(("public-", "turns-")):
            total = batch["success"] + batch["busy"]
            seconds = batch["wallSeconds"]
            print(f"{label}: {batch['success']}/{total}, {seconds:.3f}s, "
                  f"{batch['success']/seconds:.3f} completed/s")
    with (folder / "resources.csv").open(encoding="ascii") as source:
        rows = [list(map(float, row)) for row in csv.reader(source)]
    for name, column in (("JVM", 1), ("Python", 3)):
        cpu = [(b[column] - a[column]) / (b[0] - a[0]) * 100 for a, b in zip(rows, rows[1:])]
        average = (rows[-1][column] - rows[0][column]) / (rows[-1][0] - rows[0][0]) * 100
        print(f"{name}: CPU mean {average:.1f}% peak {max(cpu):.1f}% (one core = 100%), "
              f"peak RSS {max(row[column+1] for row in rows)/2**20:.1f} MiB, n={len(rows)}")
    for key in ("corpus", "pool", "peaks", "after", "lostResponse", "unknownGenerationReserveNanoUsd"):
        print(key, run[key])
    print("model waits observed / nonzero active connections", len(run["modelWaitActiveConnections"]),
          sum(value > 0 for value in run["modelWaitActiveConnections"]))
    if "idleInTransactionAtModel" in run:
        print("max other idle-in-transaction sessions at model sample", max(run["idleInTransactionAtModel"]))
    # EXPLAIN can include generated fixture IDs; print only the physical operators.
    for line in run["plan"]:
        if any(op in line for op in ("Index Scan", "Seq Scan", "Bitmap", "Execution Time", "Planning Time")):
            print(line.split("  (cost")[0])


if __name__ == "__main__":
    summarize(Path(sys.argv[1]))
