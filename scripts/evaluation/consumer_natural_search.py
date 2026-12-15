"""Build the model-free query queue and score HTTP responses against frozen UTF-16 intervals."""
import argparse
from collections import Counter
import hashlib
import json
import math
from pathlib import Path
from statistics import mean, median

DATA = Path(__file__).resolve().parent

def read(name):
    return json.loads((DATA / (name + ".json")).read_bytes())

def save(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf8")

def cases():
    result = []
    for name in ("consumer-fusion-protocol", "policy-news-search", "consumer-initial-holdout"):
        for c in read(name)["cases"]:
            gold = [(r["document"], r["start"], r["end"]) for r in c["required"]]
            result.append(dict(id=f"H{len(result)+1:02}", question=c["question"], required=gold, group="historical", tags=[c.get("kind","")]))
    hold = read("consumer-quality-holdout")
    for c in hold["pairedControls"] + hold["liveCases"]:
        result.append(dict(c, group="prior-holdout"))
    result.extend(dict(c, group="natural") for c in read("consumer-natural-protocol")["cases"])
    assert len(result)==61 and len({c["id"] for c in result})==61
    return result

def sha(data):
    return hashlib.sha256(data).hexdigest()

def timing(values):
    ordered=sorted(v / 1e6 for v in values)
    return [round(fn(ordered),2) for fn in (mean,median,lambda x:x[math.ceil(len(x)*.95)-1])]

def score(folder):
    index=json.loads((folder/"index.json").read_bytes())
    members={m["chunk"]:m for m in index["members"]}
    editions={e["url"]:e for e in read("consumer-initial-editions")["editions"]}
    def source_id(m):
        return m["url"].split("newsId=")[-1]
    def covers(key,span):
        m=members[key]
        return source_id(m)==span[0] and m["start"]<=span[1]<span[2]<=m["end"]
    rows=[json.loads(line) for line in (folder/"natural-results.jsonl").read_bytes().splitlines()]
    questions={c["id"]:c for c in cases()}
    if len({(r["id"],r["pass"],r["arm"]) for r in rows})!=4*len(questions) or len(rows)!=4*len(questions):
        raise ValueError("Incomplete paired runs")
    detail=[]
    for row in rows:
        c=questions[row["id"]]
        gold=c["required"]
        relevant={k for k in members if any(covers(k,s) for s in gold)}
        if any(not any(covers(k,s) for k in members) for s in gold):
            raise ValueError(f"Interval outside frozen corpus in {c['id']}")
        top=row["top"]
        visible=[]
        doc_order=[]
        for hit in row["hits"]:
            doc=hit["document"]
            edition=editions[doc["url"]]
            if doc["title"]!=edition["title"] or doc["published"]!=edition["published"] or not doc["organization"]:
                raise ValueError("Public metadata mismatch")
            doc_order.append(doc["url"].split("newsId=")[-1])
            for excerpt in hit["excerpts"]:
                keys=[k for k in top if members[k]["url"]==doc["url"] and members[k]["bodySha256"]==sha(excerpt.encode())]
                if len(keys)!=1: raise ValueError("Excerpt provenance mismatch")
                visible.extend(keys)
        def ranks(ids):
            return [next((i for i,k in enumerate(ids,1) if covers(k,s)),0) for s in gold]
        relevantRanks=[i for i,k in enumerate(top,1) if k in relevant]
        detail.append(dict(id=row["id"],arm=row["arm"],repeat=row["pass"],loggedIn=row["loggedIn"],
            group=c["group"],internalNs=row["internalNs"],apiNs=row["apiNs"],
            goldChunks=len(relevant),hits=len(relevantRanks),first=min(relevantRanks,default=0),
            requiredRanks=ranks(top),semanticRanks=ranks(row["semantic"]),keywordRanks=ranks(row["keyword"]),
            visibleRanks=ranks(visible),aiRanks=ranks(row["offered"]),docs=doc_order,
            ranked=[members[k]["url"].split("newsId=")[-1]+"@"+str(members[k]["start"]) for k in top],
            visibleCount=len(visible),outsideGoldDocs=sum(d not in {s[0] for s in gold} for d in doc_order),
            inputSha256=row["inputSha256"]))
    summary={}
    for group in ("historical","prior-holdout","natural"):
        for arm in ("KURE","RRF"):
            allruns=[r for r in detail if (r["group"],r["arm"])==(group,arm)]
            first=[r for r in allruns if not r["repeat"]]
            answer=[r for r in first if r["requiredRanks"]]
            negative=[r for r in first if not r["requiredRanks"]]
            summary[group+"/"+arm]=dict(queries=len(first),grounded=len(answer),goldIntervals=sum(len(r["requiredRanks"]) for r in answer),
                hitAt5=mean(bool(r["hits"]) for r in answer),macroChunkRecall=mean(r["hits"]/r["goldChunks"] for r in answer),
                mrr=mean(1/r["first"] if r["first"] else 0 for r in answer),
                complete=sum(all(r["requiredRanks"]) for r in answer),
                intervals={k:sum(bool(v) for r in answer for v in r[k]) for k in ("requiredRanks","visibleRanks","aiRanks")},
                negativeDocs=[len(r["docs"]) for r in negative],outsideRequiredDocuments=sum(r["outsideGoldDocs"] for r in answer),
                internalMs=timing(r["internalNs"] for r in allruns),apiMs=timing(r["apiNs"] for r in allruns),
                stable=sum(a["ranked"]==b["ranked"] and a["docs"]==b["docs"] and a["inputSha256"]==b["inputSha256"]
                    for a,b in zip(first,[r for r in allruns if r["repeat"]])))
    return dict(generation=index["generation"],manifest=sha((folder/"index.json").read_bytes()),
        peakProcessRSS=json.loads((folder/"peak-process-rss-bytes.json").read_bytes()),summary=summary,rows=detail)

if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--queue",type=Path)
    parser.add_argument("--results",type=Path)
    parser.add_argument("--out",type=Path)
    args=parser.parse_args()
    if args.queue:
        save(args.queue,[{"id":c["id"],"question":c["question"]} for c in cases()])
    elif args.results and args.out:
        save(args.out,score(args.results))
    else: parser.error("Specify --queue or --results and --out")
