"""Score the 68 historical queries and the seven registration checks separately."""
import argparse
import hashlib
import json
from pathlib import Path

from final_published_metrics import HERE, distribution, summarize_rows


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("journal", type=Path)
    parser.add_argument("generation")
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    protocol = json.loads((HERE / "published-20-search-protocol.json").read_bytes())
    source = (HERE / protocol["baseline"]).read_bytes()
    # The frozen file was read on Windows with a CRLF checkout.
    crlf = source.replace(b"\r\n", b"\n").replace(b"\n", b"\r\n")
    assert protocol["baselineSha256"] in {hashlib.sha256(s).hexdigest() for s in (source, crlf)}
    baseline = json.loads(source)
    baseline.update(catalog=protocol["catalog"], generation=args.generation)
    rows = [json.loads(line) for line in args.journal.read_bytes().splitlines()]
    supplemental = {c["id"]: c for c in protocol["supplement"]}
    original = {c["id"] for c in baseline["cases"]}
    pairs = {(r["id"], r["pass"]) for r in rows}
    assert len(original) == 68 and len(supplemental) == 7 and original.isdisjoint(supplemental)
    assert len(rows) == len(pairs) and pairs == {(k, n) for k in original | supplemental.keys() for n in (1, 2)}
    history = summarize_rows(baseline, [r for r in rows if r["id"] in original])
    supplement_rows = []
    for item in supplemental.values():
        first, repeat = sorted((r for r in rows if r["id"] == item["id"]), key=lambda r: r["pass"])
        assert first["status"] == 200
        pub, offered = first["publicConditions"], first["offeredConditions"]
        assert len(pub) == len(offered) == len(item["scopeMarkers"])
        docs = [u.split("=")[-1] for u in first["publicUrls"]]
        target = item["document"]
        supplement_rows.append(dict(id=item["id"], document=target, required=len(pub),
            publicRank=docs.index(target)+1 if target in docs else None,
            publicMatches=sum(pub), offeredMatches=sum(offered), stable=first["top"] == repeat["top"]))
    negative = [r for r in history["perCase"] if not r["needed"]]
    report = dict(legacy68=history, supplement7=supplement_rows,
        negativeCandidates=[dict(id=r["id"], candidates=r["candidates"]) for r in negative],
        allPublicMs=distribution([r["httpMs"] for r in rows if r.get("status")==200]))
    with args.output.open("x",encoding="utf-8") as f:
        json.dump(report, f, ensure_ascii=False, indent=2)
        f.write("\n")


if __name__ == "__main__":
    main()
