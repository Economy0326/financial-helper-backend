"""Offline grading view for a synthetic case, using only the published edition and captured request."""
import json
from pathlib import Path
import re
import sys
from stage3_trial import RAW, SRC, READ


def review(case):
    folder=RAW/case
    criterion=next(x for x in READ(SRC/"stage2-20-rubric.json") if x["id"]==case)
    print(case,criterion["group"],criterion["scope"],criterion["limit"],criterion["situation"])
    print("Gold:",[(x["fact"],x["quote"]) for x in criterion["claims"]])
    for slot,stage in [(1,"initial"),(3,"follow")]:
        turn=folder/(stage+".json")
        if not turn.exists(): continue
        body=READ(turn)["result"]["body"]
        print(stage, body.get("state"),"choices",body.get("questions",[]))
        reply=folder/f"{slot}-create-reply.json"
        if not reply.exists(): continue
        response=READ(reply)["result"]
        print("envelope",response["status"])
        if response["status"]!="completed": continue
        request=json.loads(READ(folder/f"{slot}-count-request.json")["input"])
        source={p["id"]:p for p in request["passages"]}
        for m in response["output"]:
            for part in m.get("content",[]):
                if part.get("type")!="output_text": continue
                try: draft=json.loads(part["text"])["result"]
                except (ValueError,KeyError): continue
                print("scope",draft.get("status"),"questions",draft.get("questions"))
                for block in draft.get("blocks",[]):
                    print({k:v for k,v in block.items() if k!="citations"})
                    for c in block.get("citations",[]):
                        p=source.get(c.get("id"),{})
                        exact=any(c.get("quote") and c["quote"] in s["text"] for s in [p.get("body",{"text":""}),*p.get("tableContext",[])])
                        print("citation",c.get("id"),p.get("published"),exact,c.get("quote"))
    if (folder/"product.log").exists():
        print("diagnostics",re.findall(r"guidance_failure (stage=[A-Z_]+ code=[A-Z_]+ blocks=\d+ checked=\d+)",(folder/"product.log").read_text(encoding="utf8",errors="replace")))


if __name__=="__main__":
    review(sys.argv[1])
