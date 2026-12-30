"""One frozen question per disposable Docker process. Grading material stays on the host."""
import hashlib
import json
import os
from pathlib import Path
import subprocess as sp
import sys
import time

if not __debug__:
    raise RuntimeError("Evaluation safeguards require normal Python mode")
root = Path(__file__).resolve().parents[2]
os.chdir(root)
src = Path("scripts/evaluation")
work = Path("build/independent-24").resolve()
raw = Path("var/stack-verify-local/independent-24").resolve()
docker = ["docker", "--context", "desktop-linux"]
budget = 2_384_741_750
read = lambda f: json.loads(f.read_bytes())
sha = lambda f: hashlib.sha256(f.read_bytes()).hexdigest()


def pg(sql):
    return sp.check_output(docker + ["exec", "-i", "fh-cutover-check-db-1", "psql",
        "-XAtq", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "fh_independent_24"],
        input=("begin read only;"+sql+";rollback;").encode(), stderr=sp.PIPE).decode().strip()


def main():
    mode, case = sys.argv[1:]
    assert mode in ("free","live") and raw.is_dir()
    manifest = read(src/"independent-24-freeze.json")
    for path, digest in manifest["files"].items():
        assert sha(Path(path)) == digest, path
    product = read(src/"final-independent-product-freeze.json")
    assert pg("select active_id from document_search_pointer where singleton")==product["corpusAndLabels"]["generation"]
    questions = read(src/"independent-24-questions.json")
    assert len(questions)==24 and all(set(q)=={"id","question"} for q in questions)
    corpus=read(src/"final-13-evaluation.json")
    expected={"generation":corpus["generation"],"catalog":corpus["catalog"],"cases":questions}
    assert read(work/"input"/"independent-run.json")==expected
    index=next(i for i,q in enumerate(questions) if q["id"]==case)
    assert case==f"H{index+1:02}"
    spent,unknown,pending=map(int,pg("select coalesce(sum(cost_nano_usd),0), count(*) filter(where sent_at is not null and cost_nano_usd is null), (select count(*) from guidance_reserved_call) from guidance_call_budget").split("|"))
    assert unknown==pending==0 and spent+154_200_000<=budget
    if mode=="live":
        for q in questions[:index]:
            assert read(raw/q["id"]/"assessment.json")["continue"] is True
        assert not list(raw.glob("*/STOP*")) and not (raw/"STOP.json").exists()
        assert (raw/"free"/questions[0]["id"]/"free-ok").is_file()
        for kind in ("count","create"):
            used=len(list(raw.glob(f"H??/*-{kind}-request.json")))
            assert used+2*(24-index)<=64
        assert spent + (24-index)*80_100_000 + 74_100_000 <=budget
        assert os.environ.get("OPENAI_API_KEY")
    dir_=(raw if mode=="live" else raw/"free")/case
    dir_.mkdir(parents=True,exist_ok=False)
    cfg=dict(line.split("=",1) for line in Path("var/business-local/business.env").read_text().splitlines() if "=" in line)
    env=dict(os.environ,DB_USERNAME=cfg["FH_DB_OWNER"].strip("'"),DB_PASSWORD=cfg["FH_DB_PASSWORD"].strip("'"))
    env["OPENAI_API_KEY"]=env["OPENAI_API_KEY"] if mode=="live" else "inert"
    env["RAG_API_KEY"]=env["OPENAI_API_KEY"]
    name=f"fh-independent-{mode}-{case.lower()}"
    args=docker+["run","--rm","--log-driver","none","--name",name,"--network","fh-cutover-check_default",
        "-p","127.0.0.1:18186:8080","--workdir","/trial",
        "-e","DB_URL=jdbc:postgresql://fh-cutover-check-db-1:5432/fh_independent_24","-e","DB_USERNAME","-e","DB_PASSWORD",
        "-e","KURE_RUNTIME_ENABLED=true","-e","KURE_RUNTIME_ENDPOINT=http://fh-final-ai-kure:10000",
        "-e","RAG_ENABLED=true","-e","RAG_API_KEY","-e","OPENAI_API_KEY",
        "-e","RAG_RESPONSES_ENDPOINT=https://api.openai.com/v1/responses","-e","FH_FINAL_VERSION=independent",
        "-e","FH_FINAL_CASE="+case,"-e","FINAL_TRIAL_DIR=/artifacts/"+case,"-e","FINAL_TRIAL_MODE="+mode]
    for p,target,rw in [(work/"com","/observer/com",False),(root/"build/classes/java/test","/observer-test",False),
            (work/"input","/trial/scripts/evaluation",False),(dir_,"/artifacts/"+case,True)]:
        args+=["--mount",f"type=bind,source={p},target={target}"+("" if rw else ",readonly")]
    args+=["--entrypoint","sh",product["dockerImages"]["backendBase"],"-c",
        "mkfifo -m 600 /tmp/fh-browser-print && exec java -Dloader.path=/observer,/observer-test "+
        "-Dloader.main=com.financialhelper.retrieval.PublishedConsultationTrial -cp /app/app.jar org.springframework.boot.loader.launch.PropertiesLauncher "+
        "--server.port=8080 --server.address=0.0.0.0 --app.rag.public-consultations-enabled=true "+
        "--app.managed-documents.check-cron=- --app.managed-documents.startup-check-enabled=false "+
        "--spring.flyway.enabled=false --spring.jpa.hibernate.ddl-auto=validate"]
    with (dir_/"product.log").open("xb") as log:
        proc=sp.Popen(args,env=env,stdout=log,stderr=sp.STDOUT)
        printed=False
        while proc.poll() is None:
            if (dir_/"print-ready.json").is_file() and not printed:
                printed=True
                packet=json.loads(sp.check_output(docker+["exec",name,"cat","/tmp/fh-browser-print"],timeout=15))
                assert packet["id"]==read(dir_/"print-ready.json")["id"]
                packet.update(frontend=str((root/"build/published-consultation-ui").resolve()),port="18186")
                clean={k:v for k,v in os.environ.items() if k.upper() in {"PATH","SYSTEMROOT","TEMP","TMP","USERPROFILE","LOCALAPPDATA","APPDATA","WINDIR","COMSPEC","PATHEXT"}}
                clean.update(NEXT_TELEMETRY_DISABLED="1",FH_TRIAL_PRINT_STATUS=str(dir_/"print-stages.txt"))
                sp.run(["node",str(src/"guidance-trial-print.cjs")],input=json.dumps(packet).encode(),env=clean,
                       stdout=sp.DEVNULL,stderr=sp.DEVNULL,timeout=90,check=True)
                (dir_/"browser-print-ok").touch(exist_ok=False)
            time.sleep(.5)
    assert proc.returncode==0, f"Isolated observer stopped ({proc.returncode})"
    if mode=="free":
        assert (dir_/"preflight.json").is_file() and not list(dir_.glob("*-request.json"))
        (dir_/"free-ok").touch(exist_ok=False)
    print(case,mode,"completed",flush=True)


if __name__=="__main__":
    main()
