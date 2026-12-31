"""Aggregate stage 3 receipts separately from the historical 13-edition run."""
from independent_results import summarize
from stage3_trial import RAW, SRC, READ, meter
from stage3_budget import CAP
import json


def results():
    rows=READ(SRC/"stage2-20-rubric.json")
    for row in rows:
        row["required"]=[[c["doc"],c["startUtf16"],c["endUtf16"]] for c in row["claims"]]
    result=summarize(RAW,rows)
    previous=1_187_159_000
    before=READ(SRC/"independent-24-results.json")
    assert before["finalCumulativeNanoUsd"]==previous
    result.update(previousNanoUsd=previous,newLimitNanoUsd=CAP,freeze="stage2-20-freeze.json",
                  finalCumulativeNanoUsd=previous+result["confirmedNanoUsd"]+result["unknownNanoUsd"])
    ledger=meter()
    assert result["confirmedNanoUsd"]==ledger["spent"] and result["unknownNanoUsd"]==ledger["unknown"]
    assert result["count"]==ledger["counts"] and result["paid"]==ledger["creates"] and ledger["pending"]==0
    assert result["finalCumulativeNanoUsd"]<=3_000_000_000
    return result


if __name__=="__main__":
    report=results()
    with (SRC/"stage3-20-results.json").open("x",encoding="utf8") as f:
        json.dump(report,f,ensure_ascii=False,indent=2)
        f.write("\n")
