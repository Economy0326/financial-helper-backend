"""Measure initial generation wire sizes offline and verify reconstructed inputs against the live product hash."""
from pathlib import Path
import argparse
import json
from consumer_natural_search import cases, read, save, sha

def compact(value):
    return json.dumps(value,ensure_ascii=False,separators=(",",":"))

def measure(folder, catalog):
    documents=json.loads(catalog.read_bytes())["catalog"]
    passages={(c["url"],c["start"],c["end"]):c["model"] for c in documents.values() if "model" in c}
    members={m["chunk"]:m for m in json.loads((folder/"index.json").read_bytes())["members"]}
    lookup={c["id"]:c for c in cases()}
    freeze=read("consumer-natural-freeze")
    protocol=read("consumer-natural-protocol")
    chosen=set(protocol["paidRepresentative"]+protocol["paidDiagnostic"])
    measured=[]
    for line in (folder/"natural-results.jsonl").read_bytes().splitlines():
        row=json.loads(line)
        if row["pass"] or row["id"] not in chosen:
            continue
        data=dict(question=lookup[row["id"]]["question"],selections=[],passages=[])
        for rank,chunk in enumerate(row["top"],1):
            m=members[chunk]
            passage=passages[m["url"],m["start"],m["end"]].copy()
            assert sha(passage["body"]["text"].encode())==m["bodySha256"]
            if chunk in row["offered"]:
                passage.update(id=f"E{rank}",rank=rank)
                data["passages"].append(passage)
        user=compact(data)
        if sha(user.encode())!=row["inputSha256"]:
            raise ValueError("Context differs from the live product for "+row["id"])
        envelope=dict(model=freeze["model"],max_completion_tokens=800,n=1,response_format=freeze["schemas"]["initial"],
                    messages=[dict(role="system",content=freeze["prompts"]["initial"]),dict(role="user",content=user)])
        size=len(compact(envelope).encode())
        measured.append(dict(id=row["id"],arm=row["arm"],inputSha256=row["inputSha256"],
                             wireBytes=size,inputReservation=size+128))
    if len(measured)!=2*len(chosen):
        raise ValueError("Incomplete set of paid preflight inputs")
    return measured

if __name__=="__main__":
    parser=argparse.ArgumentParser()
    for name in ("folder","catalog","out"):
        parser.add_argument(name,type=Path)
    args=parser.parse_args()
    save(args.out,measure(args.folder,args.catalog))
