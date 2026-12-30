"""Score the frozen public corpus and two ordered retrieval passes without network access."""
import json
import math
import statistics
import sys
from collections import Counter
from pathlib import Path

HERE = Path(__file__).resolve().parent


def distribution(values):
    return {"n": len(values), "meanMs": round(statistics.mean(values), 2),
            "p50Ms": round(statistics.median(values), 2),
            "p95Ms": round(sorted(values)[math.ceil(len(values) * .95) - 1], 2)}


def summarize(journal):
    freeze = json.loads((HERE / "final-13-evaluation.json").read_bytes())
    return summarize_rows(freeze, [json.loads(line) for line in journal.read_bytes().splitlines()])


def summarize_rows(freeze, data):
    cases = {c["id"]: c for c in freeze["cases"]}
    rows = {(r["id"], r["pass"]): r for r in data}
    assert len(rows) == len(data) == 2 * len(cases)
    scores = []
    for key, case in cases.items():
        r, repeat = rows[key, 1], rows[key, 2]
        ranks = []
        for url, a, b, digest in r["top"]:
            doc = url.split("=")[-1]
            assert freeze["catalog"][doc]["chunks"][f"{a}-{b}"] == digest
            ranks.append((doc, a, b))
        assert len(ranks) <= 5 and len(ranks) == len(set(ranks))
        gold = case["required"]
        relevant = set()
        for doc, start, end in gold:
            for span in freeze["catalog"][doc]["chunks"]:
                a, b = map(int, span.split("-"))
                if a < end and start < b:
                    relevant.add((doc, a, b))
        matches = [i for i, chunk in enumerate(ranks, 1) if chunk in relevant]
        def covered(eligible):
            return sum(any(d == doc and a <= start and end <= b for d, a, b in eligible)
                       for doc, start, end in gold)
        found = covered(ranks)
        offered = [(u.split("=")[-1], a, b) for u, a, b in r["offered"]]
        scores.append(dict(id=key, origin=case["origin"], scope=case["scope"], multi=case["multiEdition"],
                           hit=bool(matches), matched=len(matches), relevant=len(relevant),
                           reciprocal=1 / matches[0] if matches else 0, spans=found, needed=len(gold),
                           offered=covered(offered), stable=r["top"] == repeat["top"], candidates=len(ranks)))
    def group(items):
        supported = [r for r in items if r["needed"]]
        return dict(n=len(items), supported=len(supported), hits=sum(r["hit"] for r in supported),
                    matchedChunks=sum(r["matched"] for r in supported), requiredChunks=sum(r["relevant"] for r in supported),
                    meanRecall=round(statistics.mean(r["matched"]/r["relevant"] for r in supported), 5) if supported else None,
                    mrr=round(statistics.mean(r["reciprocal"] for r in supported), 5) if supported else None,
                    spans=sum(r["spans"] for r in supported), needed=sum(r["needed"] for r in supported),
                    complete=sum(r["spans"] == r["needed"] for r in supported),
                    offeredComplete=sum(r["offered"] == r["needed"] for r in supported),
                    stable=sum(r["stable"] for r in items))
    return dict(generation=freeze["generation"], overall=group(scores),
                groups={label:group([r for r in scores if criterion(r)]) for label,criterion in {
                    "newAtNine":lambda r:r["origin"]=="new-for-nine-editions",
                    "newAtThirteen":lambda r:r["origin"]=="new-for-final",
                    "reused":lambda r:not r["origin"].startswith("new-for-"),
                    "multipleEditions":lambda r:r["multi"],"partial":lambda r:r["scope"]=="partial",
                    "fullySupported":lambda r:r["scope"]=="supported"}.items()},
                unsupportedWithCandidates=sum(not r["needed"] and r["candidates"]>0 for r in scores),
                publicHttpStatus=dict(Counter(r["status"] for r in data if "status" in r)),
                publicHttp=distribution([r["httpMs"] for r in data if r.get("status")==200]),
                hybrid=distribution([r["hybridMs"] for r in data]), perCase=scores)


if __name__ == "__main__":
    result = summarize(Path(sys.argv[1]))
    Path(sys.argv[2]).write_text(json.dumps(result,indent=2,ensure_ascii=False)+"\n",encoding="utf8")
