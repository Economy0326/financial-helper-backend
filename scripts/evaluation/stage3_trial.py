"""Isolated 20-edition runner. Keep the historical observer and its archived run unchanged."""
import hashlib
import json
import os
from pathlib import Path
import subprocess as sp
import sys
import time
from stage3_budget import CAP, admits, boundaries

if not __debug__:
    raise RuntimeError("Run with checks enabled")
ROOT = Path(__file__).resolve().parents[2]
os.chdir(ROOT)
SRC = Path("scripts/evaluation")
WORK = Path("build/stage3-20").resolve()
RAW = Path("var/stack-verify-local/stage3-20").resolve()
DB = "fh_stage3_20_eval"
DOCKER = ["docker", "--context", "desktop-linux"]
READ = lambda p: json.loads(p.read_bytes())


def docker(*cmd):
    return sp.check_output(DOCKER + list(cmd), stderr=sp.PIPE).decode("utf8").strip()


def pg(sql):
    return docker("exec", "-e", "PGOPTIONS=-c default_transaction_read_only=on", "fh-final13-db-1",
                  "psql", "-XAtq", "-v", "ON_ERROR_STOP=1", "-U", "fh_verify", "-d", DB, "-c", sql)


def meter():
    spent, pending, unknown, db_paid, follows = map(int, pg("""select coalesce(sum(cost_nano_usd),0),
        (select coalesce(sum(reserved_nano_usd),0) from guidance_reserved_call),
        coalesce(sum(reserved_nano_usd) filter(where sent_at is not null and cost_nano_usd is null),0),
        count(*) filter(where sent_at is not null),count(*) filter(where sent_at is not null and slot=3)
        from guidance_call_budget""").split("|"))
    calls = {name: list(RAW.glob("A??/*-"+name+"-request.json")) for name in ("count", "create")}
    assert all(p.with_name(p.name.replace("-request.", "-reply.")).exists() for paths in calls.values() for p in paths)
    receipt_cost=0
    for p in calls["create"]:
        slot=int(p.name.split("-")[0])
        response=READ(p.with_name(p.name.replace("-request.","-reply.")))["result"]
        usage=response["usage"]
        actual=usage["input_tokens"]
        cached=usage["input_tokens_details"]["cached_tokens"]
        output=usage["output_tokens"]
        assert actual==READ(p.parent/f"{slot}-count-reply.json")["result"]["input_tokens"]
        assert 0<=cached<=actual<=18_000 and 0<=usage["output_tokens_details"]["reasoning_tokens"]<=output<=(1200 if slot==1 else 800)
        request=READ(p)
        assert response["model"]==request["model"] and response["service_tier"]=="default"
        standard,cache,completion=(2500,250,15000) if slot%2 else (750,75,4500)
        receipt_cost+=(actual-cached)*standard+cached*cache+output*completion
    assert len(calls["create"]) == db_paid and spent==receipt_cost
    return dict(spent=spent, pending=pending, unknown=unknown, counts=len(calls["count"]), creates=db_paid, follows=follows)


def freeze():
    manifest = READ(SRC/"stage2-20-freeze.json")
    for name, digest in manifest["files"].items():
        assert hashlib.sha256((SRC/name).read_text(encoding="utf-8-sig").encode()).hexdigest() == digest
    questions = READ(SRC/"stage2-20-questions.json")
    assert [r["id"] for r in questions] == [f"A{i:02}" for i in range(1,25)]
    assert all(set(r) == {"id","question"} for r in questions)
    product = READ(SRC/"stage1-20-product-freeze.json")
    corpus = manifest["corpus"]
    assert corpus == product["corpus"] and pg("select active_id from document_search_pointer where singleton") == corpus["isolatedGeneration"]
    catalog = READ(SRC/corpus["catalogFile"])["catalog"]
    assert hashlib.sha256(json.dumps(catalog,sort_keys=True,separators=(",",":")).encode()).hexdigest() == corpus["catalogCanonicalSha256"]
    assert len(catalog)==20 and sum(len(d["chunks"]) for d in catalog.values())==58
    path="/var/lib/kure/retrieval-indexes/"+corpus["isolatedGeneration"]+"/manifest.json"
    assert docker("exec","fh-source20-kure","sha256sum",path).split()[0]==corpus["manifestSha256"]
    assert docker("inspect","fh-source20-kure","--format","{{.Image}}")==product["images"]["kure"]
    assert docker("exec","fh-business-backend-1","printenv","RAG_ENABLED","APP_RAG_PUBLIC_CONSULTATIONS_ENABLED").splitlines()==["false","false"]
    return product,dict(generation=corpus["isolatedGeneration"],catalog=catalog,cases=questions)


def prepare(protocol):
    boundaries()
    WORK.mkdir(exist_ok=True)
    RAW.mkdir(parents=True,exist_ok=True)
    inp=WORK/"input"
    inp.mkdir(exist_ok=True)
    (inp/"independent-run.json").write_text(json.dumps(protocol,ensure_ascii=False),encoding="utf8")
    (inp/"consumer-initial-editions.json").write_text('{"editions":[]}',encoding="utf8")
    source=(SRC/"PublishedConsultationTrial.java").read_text(encoding="utf8")
    for old,new in [("fh_independent_24",DB),("fh-cutover-check-db-1","fh-final13-db-1"),
                    ("2_384_741_750L","1_812_841_000L"),("members.size()==44","members.size()==58"),
                    ("seen.size()==13","seen.size()==20"),
                    ("if(campaign && !INDEPENDENT &&", "if(INDEPENDENT && (Integer.parseInt(caseId.substring(1))<13 || Integer.parseInt(caseId.substring(1))>20) || campaign && !INDEPENDENT &&")]:
        assert source.count(old)==1
        source=source.replace(old,new)
    (WORK/"PublishedConsultationTrial.java").write_text(source,encoding="utf8")
    observer=WORK/"observer"
    observer.mkdir(exist_ok=True)
    sp.run(["javac","-encoding","UTF-8","@build/offline-review/cp.args","-d",str(observer),str(WORK/"PublishedConsultationTrial.java")],check=True)
    print("Prepared frozen evaluation inputs and observer; no provider traffic.")


def run(mode, case, product, protocol):
    num=int(case[1:])
    assert case==f"A{num:02}" and mode in ("free","live") and 1<=num<=24
    assert READ(WORK/"input/independent-run.json")==protocol
    assert not (RAW/"STOP.json").exists()
    assert admits(num,**meter())
    if mode=="live":
        assert (RAW/"free"/"A01"/"free-ok").exists() and os.environ.get("OPENAI_API_KEY")
        assert all(READ(RAW/f"A{i:02}"/"assessment.json")["continue"] is True for i in range(1,num))
    path=(RAW if mode=="live" else RAW/"free")/case
    path.mkdir(parents=True,exist_ok=False)
    env=dict(os.environ,DB_PASSWORD=docker("exec","fh-source20-backend","printenv","DB_PASSWORD"))
    env["OPENAI_API_KEY"]=env["OPENAI_API_KEY"] if mode=="live" else "inert"
    env["RAG_API_KEY"]=env["OPENAI_API_KEY"]
    name="fh-stage3-"+mode+"-"+case.lower()
    args=DOCKER+["run","--rm","--log-driver","none","--name",name,"--network","fh-final13_default",
        "-p","127.0.0.1:18186:8080","-w","/trial","-e","DB_URL=jdbc:postgresql://fh-final13-db-1:5432/"+DB,
        "-e","DB_USERNAME=fh_verify","-e","DB_PASSWORD","-e","KURE_RUNTIME_ENABLED=true",
        "-e","KURE_RUNTIME_ENDPOINT=http://fh-source20-kure:10000","-e","RAG_ENABLED=true","-e","RAG_API_KEY",
        "-e","OPENAI_API_KEY","-e","RAG_RESPONSES_ENDPOINT=https://api.openai.com/v1/responses","-e","FH_FINAL_VERSION=independent",
        "-e","FH_FINAL_CASE="+case,"-e","FINAL_TRIAL_DIR=/artifacts/"+case,"-e","FINAL_TRIAL_MODE="+mode]
    for src,dest,ro in [(WORK/"observer","/observer",True),(ROOT/"build/classes/java/test","/observer-test",True),
                        (WORK/"input","/trial/scripts/evaluation",True),(path,"/artifacts/"+case,False)]:
        args+=["--mount",f"type=bind,source={src},target={dest}"+(",readonly" if ro else "")]
    args+=["--entrypoint","sh",product["images"]["backend"],"-c",
        "mkfifo -m 600 /tmp/fh-browser-print && exec java -Dloader.path=/observer,/observer-test "
        "-Dloader.main=com.financialhelper.retrieval.PublishedConsultationTrial -cp /app/app.jar org.springframework.boot.loader.launch.PropertiesLauncher "
        "--server.port=8080 --server.address=0.0.0.0 --app.rag.public-consultations-enabled=true "
        "--app.managed-documents.check-cron=- --app.managed-documents.startup-check-enabled=false --spring.flyway.enabled=false --spring.jpa.hibernate.ddl-auto=validate"]
    with (path/"product.log").open("xb") as log:
        proc=sp.Popen(args,env=env,stdout=log,stderr=sp.STDOUT)
        while proc.poll() is None:
            if (path/"print-ready.json").exists() and not (path/"browser-print-ok").exists():
                packet=json.loads(docker("exec",name,"cat","/tmp/fh-browser-print"))
                assert packet["id"]==READ(path/"print-ready.json")["id"]
                clean={k:v for k,v in os.environ.items() if k.upper() in {"PATH","SYSTEMROOT","TEMP","TMP","USERPROFILE","LOCALAPPDATA","APPDATA","WINDIR","COMSPEC","PATHEXT","PROGRAMFILES","PROGRAMFILES(X86)","PROGRAMW6432"}}
                sp.run(["node",str(SRC/"stage3-print.cjs")],input=json.dumps(packet).encode(),env=clean,timeout=75,check=True)
                (path/"browser-print-ok").touch(exist_ok=False)
            time.sleep(.4)
        assert proc.returncode==0,"isolated observer stopped"
    if mode=="free":
        assert READ(path/"preflight.json")["members"]==58 and not list(path.glob("*-request.json"))
        (path/"free-ok").touch(exist_ok=False)
    print(case,mode,meter(),flush=True)


if __name__=="__main__":
    product, protocol=freeze()
    if sys.argv[1:]==["prepare"]:
        prepare(protocol)
    elif sys.argv[1]=="choice":
        case=sys.argv[2]
        assert case in {f"A{n}" for n in range(13,21)} and not (RAW/"STOP.json").exists()
        path=RAW/case
        assert not (path/"ledger.json").exists()
        body=READ(path/"initial.json")["result"]["body"]
        assert body["state"]=="CHOOSING"
        indices=[int(n) for n in sys.argv[3:]]
        if indices:
            assert len(indices)==len(body["questions"])
            assert all(0<=i<len(q["options"]) for i,q in zip(indices,body["questions"]))
            assert admits(int(case[1:]),follow=True,**meter())
        with (path/"reviewed-choices.tmp").open("x",encoding="utf8") as f:
            json.dump(indices,f)
        (path/"reviewed-choices.tmp").rename(path/"reviewed-choices.json")
    else:
        run(*sys.argv[1:],product,protocol)
