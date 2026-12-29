"""Run DocumentHybridScenario against a disposable native cluster, offline model and disposable PLAID root.

Run Gradle testClasses and bootJar first. Requires PostgreSQL native binaries on PATH.
"""
import json
import hashlib
import os
import re
from pathlib import Path
import secrets
import shutil
import socket
import subprocess as sp
import sys
import tempfile
import time
import urllib.request
import uuid
import zipfile

ROOT = Path(__file__).resolve().parents[2]
REVISION = "3431f86d399d666083890dbb882aced6708873bc"


def port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def review_synthetic_choices(run, dbport, user, name):
    # Admission starts with an empty call ledger in this disposable database.
    sql = ("select s.verified->'draft' from document_guidance_session s join guidance_call_budget b "
           "on b.session_id=s.id and b.slot=2 where s.state='CHOOSING' and b.finished_at is not null")
    view = run("psql","-XAtq","-h","127.0.0.1","-p",dbport,"-U",user,"-d",name,
               "-c",sql,stdout=sp.PIPE).stdout
    draft = json.loads(view)
    rows = [{"field":"status","text":draft["guide"]["status"]}]
    for block in draft["guide"]["blocks"]:
        rows.append({"field":"answer","text":json.dumps(
            {k:v for k,v in block.items() if k not in ("citations","kind")},ensure_ascii=False)})
        rows.extend({"field":"quote","text":c["quote"]} for c in block["citations"])
    rows.extend({"field":"missing","text":s} for s in draft["guide"]["missing"])
    for i,q in enumerate(draft["questions"]):
        rows.append({"field":f"question {i}","text":q["prompt"]})
        rows.extend({"field":f"option {i}.{j}","text":v["label"]} for j,v in enumerate(q["options"]))
    viewer = sp.Popen(["powershell","-NoProfile","-Command",
        "[Console]::InputEncoding=[Text.UTF8Encoding]::new($false); "
        "[Console]::In.ReadToEnd() | ConvertFrom-Json | ForEach-Object { $_ } | "
        "Out-GridView -Title 'G05 synthetic trial review' -Wait"],stdin=sp.PIPE,
        stdout=sp.DEVNULL,stderr=sp.DEVNULL,env={k:v for k,v in os.environ.items() if k.upper() in {"PATH","SYSTEMROOT","TEMP","TMP","USERPROFILE","LOCALAPPDATA","APPDATA","WINDIR"}})
    viewer.stdin.write(json.dumps(rows,ensure_ascii=False).encode("utf-8"))
    viewer.stdin.close()
    return viewer


def verify(base, quality=None, guidance=None, consumer_preflight=False, paid_output=None, natural_search=False):
    data = base / "pg"
    index = base / "indexes"
    user = "fixture_" + secrets.token_hex(8)
    name = "fh_doc_" + secrets.token_hex(8)
    password = secrets.token_urlsafe(32)
    dbport, kport = str(port()), str(port())
    env = {k: v for k, v in os.environ.items() if k.upper() in {
        "PATH", "SYSTEMROOT", "COMSPEC", "TEMP", "TMP", "WINDIR", "USERPROFILE", "HOME", "LOCALAPPDATA",
        "APPDATA", "PATHEXT", "PROGRAMFILES", "PROGRAMDATA", "JAVA_HOME", "SYSTEMDRIVE", "USERNAME",
        "HOMEDRIVE", "HOMEPATH", "NUMBER_OF_PROCESSORS", "PROCESSOR_ARCHITECTURE"}}
    cache = Path.home() / ".cache/huggingface/hub/models--nlpai-lab--KURE-v2/snapshots" / REVISION
    output = ROOT / "build/reports/document-hybrid" / name
    output.mkdir(parents=True)
    env.update(PGPASSWORD=password, HF_HUB_OFFLINE="1", TRANSFORMERS_OFFLINE="1", HF_HUB_DISABLE_TELEMETRY="1",
               PYTHONDONTWRITEBYTECODE="1", KURE_MODEL_PATH=str(cache), OMP_NUM_THREADS="4",
               MKL_NUM_THREADS="4", RAYON_NUM_THREADS="4", OPENBLAS_NUM_THREADS="2",
               VERIFY_DB=name, VERIFY_DATA=str(data), VERIFY_SYNC=str(base), VERIFY_REPORT=str(output/"trace.json"),
               SPRING_DATASOURCE_PASSWORD=password, SPRING_DATASOURCE_USERNAME=user,
               SPRING_DATASOURCE_URL=f"jdbc:postgresql://127.0.0.1:{dbport}/{name}")
    viewer = None
    java_only = {}
    scenario = "com.financialhelper.retrieval.DocumentHybridScenario"
    generation_study = sys.argv[1:] == ["--consumer-generation-study"]
    paired = generation_study or sys.argv[1:] == ["--consumer-paid-pairs"]
    if paired:
        paid_output = Path(os.environ["CONSUMER_CAMPAIGN_OUTPUT"]).resolve()
        if paid_output.name != ("consumer-generation-v1" if generation_study else "consumer-paid-natural-v1"):
            raise ValueError("Unexpected paired campaign directory")
    diagnostic_trial = sys.argv[1:] == ["--responses-diagnostic-trial"]
    responses_trial = diagnostic_trial or sys.argv[1:] in (["--responses-preflight"], ["--responses-followup"])
    audit_only = sys.argv[1:] == ["--restored-audit"]
    baseline_mode = sys.argv[1] if sys.argv[1:] in (["--baseline-export"], ["--baseline-check"]) else None
    published_ui = sys.argv[1:] == ["--restored-stack"]
    final_trial = sys.argv[1:] in (["--published-consultation-check"], ["--published-consultation-live"],
                                    ["--published-consultation-replay"])
    expansion = sys.argv[1:] in (["--expansion-preview"], ["--expansion-register"])
    final_discovery = sys.argv[1:] == ["--final-discovery-review"]
    scoped_review = final_discovery or sys.argv[1:] == ["--scoped-document-review"]
    published_restore = scoped_review or expansion or final_trial or published_ui or sys.argv[1:] == ["--restored-published"]
    rehearsal = published_restore or baseline_mode or audit_only or sys.argv[1:] == ["--restored-registration"]
    if rehearsal:
        sys.path.insert(0,str(ROOT/"scripts/local"))
        import db_rehearsal
        env["PGCLIENTENCODING"] = "UTF8"
        saved = db_rehearsal.verified_backup(published=published_restore)
        db_rehearsal.protect(base)
    if responses_trial:
        live = diagnostic_trial or sys.argv[1:] == ["--responses-followup"]
        if live:
            name_tag = "responses-diagnostic-v2" if diagnostic_trial else "responses-followup-v1"
            output = ROOT/"build/reports"/name_tag
            receipt_name = "guidance-responses-diagnostic-results.json" if diagnostic_trial else "guidance-responses-paid-results.json"
            if (ROOT/"scripts/evaluation"/receipt_name).is_file():
                raise RuntimeError("This paid trial is closed; its receipt is already archived")
            output.mkdir(exist_ok=False)
        env.update(PGCLIENTENCODING="UTF8", RESPONSES_TRIAL_OUTPUT=str(output), RESPONSES_TRIAL_MODE="live" if live else "preflight")
        if diagnostic_trial:
            env["RESPONSES_TRIAL_UI"] = os.environ["RESPONSES_TRIAL_UI"]
        scenario = "com.financialhelper.retrieval.ResponsesFollowupTrial"
        if live:
            java_only = {"OPENAI_API_KEY": os.environ["OPENAI_API_KEY"]}
    elif consumer_preflight or paid_output or natural_search:
        scenario = "com.financialhelper.retrieval.ConsumerRagPreflight"
        if natural_search:
            scenario = "com.financialhelper.retrieval.ConsumerNaturalSearch"
        if paired:
            if paid_output.is_dir() and not generation_study:
                # A terminated registration-only run cannot have reached the preflight callback.
                if {p.name for p in paid_output.iterdir()} != {"registered-urls.txt"}:
                    raise RuntimeError("Previous campaign reached dispatch or has unrecognized state")
                output = paid_output / "resumed-preflight"
            else:
                output = paid_output
            output.mkdir(parents=True, exist_ok=False)
            scenario = "com.financialhelper.retrieval.ConsumerPairEntry"
            if generation_study:
                scenario = "com.financialhelper.retrieval.ConsumerGenerationEntry"
            java_only = {"CONSUMER_PROVIDER_KEY": os.environ["RAG_API_KEY"]}
        elif paid_output:
            # One campaign may use this previously empty directory after local setup was interrupted.
            # Both this entry claim and the Java dispatch claim survive a process or machine restart.
            if paid_output.name != "consumer-paid-18000-run2":
                raise ValueError("Unexpected campaign directory")
            paid_output.mkdir(parents=True, exist_ok=True)
            if any(paid_output.iterdir()) or (paid_output.parent / "consumer-paid-18000-v1.claimed").exists():
                raise RuntimeError("Campaign has existing state")
            for previous in paid_output.parent.glob("consumer-paid-18000*"):
                if previous.is_dir() and (previous / "reservations.jsonl").exists():
                    raise RuntimeError("Existing campaign reservation journal")
            (paid_output / "runner.claimed").touch(exist_ok=False)
            output = paid_output
            scenario = "com.financialhelper.retrieval.ConsumerPaidCampaign"
            java_only = {"CONSUMER_PROVIDER_KEY": os.environ["RAG_API_KEY"]}
        env["CONSUMER_EVALUATION_OUTPUT"] = str(output)
    elif guidance:
        env["VERIFY_DOCUMENT_RAG"] = "1"
        java_only = guidance
        output = Path(guidance["GUIDANCE_OUTPUT"])
        env["VERIFY_REPORT"] = str(output/"trace.json")
    elif quality:
        env["VERIFY_DOCUMENT_RAG"] = "1"
        protocol_dir = Path(quality["QUALITY_CASES"]).parent
        shutil.copytree(protocol_dir,output/"protocol")
        shutil.copyfile(protocol_dir/"freeze-7a.sha256",output/"protocol/freeze.sha256")
        java_only = quality | {"QUALITY_CASES":str(output/"protocol/rubric.json")}
        (output/"run.json").write_text(json.dumps({k:v for k,v in quality.items()
                if k.startswith("QUALITY_") and k!="QUALITY_CASES"},indent=2),encoding="utf8")
    elif sys.argv[1:] in (["--load"], ["--deadlines"]):
        env.update(VERIFY_DOCUMENT_RAG="1", VERIFY_LOAD="1")
        if sys.argv[1:] == ["--deadlines"]:
            env["VERIFY_DEADLINES"] = "1"
    elif rehearsal or sys.argv[1:] == ["--registration-check"]:
        scenario = "com.financialhelper.retrieval.ConsumerRegistrationCheck"
        env["CONSUMER_EVALUATION_OUTPUT"] = str(output)
    elif sys.argv[1:] in (["--managed-check"], ["--registration-race"], ["--scheduled-check"]):
        if sys.argv[1:] == ["--scheduled-check"]:
            env["VERIFY_SCHEDULED_REFRESH"] = "1"
        if sys.argv[1:] == ["--registration-race"]:
            env["VERIFY_REGISTRATION_RACE"] = "1"
        scenario = "com.financialhelper.retrieval.ManagedDocumentScenario"
    elif sys.argv[1:] == ["--responses-session"]:
        env.update(VERIFY_DOCUMENT_RAG="1", VERIFY_RESPONSES_SESSION="1")
    elif sys.argv[1:] == ["--rag"]:
        env["VERIFY_DOCUMENT_RAG"] = "1"
    elif sys.argv[1:]:
        raise ValueError("expected no arguments or --rag")
    pg = Path(shutil.which("psql")).parent
    free_native = sys.argv[1:] in (["--load"], ["--rag"], ["--deadlines"], ["--responses-session"])
    load = bool(env.get("VERIFY_LOAD"))
    if free_native and shutil.disk_usage(base).free < 384 * 2**20:
        raise RuntimeError("Insufficient temporary space for a fresh native test")
    def run(binary, *args, **kwargs):
        return sp.run([str(pg/binary), *map(str,args)], env=env, check=True, **kwargs)
    def launch(log):
        proc = sp.Popen([sys.executable,"-B",str(ROOT/"retrieval_runtime/runtime.py"),"--host","127.0.0.1",
                         "--port",kport,"--index-root",str(index),"--batch-size","2"],env=env,stdout=log,stderr=log)
        try:
            for _ in range(150):
                if proc.poll() is not None:
                    raise RuntimeError("isolated runtime exited")
                try:
                    with urllib.request.urlopen(f"http://127.0.0.1:{kport}/v1/health",timeout=2) as r:
                        if r.status==200: return proc
                except OSError:
                    time.sleep(.5)
            raise TimeoutError("runtime startup")
        except BaseException:
            stop(proc)
            raise
    def stop(proc):
        if proc and proc.poll() is None:
            proc.terminate()
            try: proc.wait(20)
            except sp.TimeoutExpired:
                proc.kill()
                proc.wait()
    java = runtime = None
    started = False
    try:
        pw = base / "password"
        pw.write_text(password, encoding="ascii")
        wal_args = ["--wal-segsize=1"] if free_native else []
        run("initdb","-D",data,"--username",user,"--pwfile",pw,"-A","scram-sha-256","--encoding=UTF8","--no-locale",*wal_args,stdout=sp.DEVNULL)
        pw.unlink()
        wal = " -c max_wal_size=32MB -c min_wal_size=4MB" if free_native else ""
        run("pg_ctl","-D",data,"-l",base/"pg.log","-o",f"-h 127.0.0.1 -p {dbport}"+wal,"-w","start",stdout=sp.DEVNULL)
        started=True
        opts=["-h","127.0.0.1","-p",dbport,"-U",user]
        creation = db_rehearsal.creation_options(saved) if rehearsal else []
        run("createdb",*opts,*creation,name)
        identity=run("psql",*opts,"-d",name,"-Atc","select current_setting('data_directory'),current_user,current_database(),inet_server_port()",
                     capture_output=True,text=True).stdout.strip().split("|")
        if Path(identity[0]).resolve()!=data.resolve() or identity[1:]!=[user,name,dbport]:
            raise RuntimeError("isolation mismatch before Flyway")
        print("Verified fresh PostgreSQL target",flush=True)
        if responses_trial or generation_study and output.parent.name in ("consumer-generation-final", "consumer-generation-closeout", "consumer-minimal", "consumer-final-retrieval"):
            source = (ROOT/"build/reports/consumer-generation-remaining/consumer-generation-v1" if responses_trial
                      else output.parent.parent/"consumer-generation-remaining"/output.name)
            receipt = json.loads((source/"snapshot.json").read_bytes())
            active = str(uuid.UUID(receipt["generation"]))
            saved = source/"snapshot"
            expected = receipt["sha256"]
            if {f.relative_to(saved).as_posix() for f in saved.rglob("*") if f.is_file()} != set(expected):
                raise RuntimeError("Snapshot file set changed")
            for filename, digest in expected.items():
                with (saved/filename).open("rb") as stream:
                    if hashlib.file_digest(stream,"sha256").hexdigest() != digest:
                        raise RuntimeError("Snapshot file changed")
            run("pg_restore", *opts, "--exit-on-error", "--no-owner", "--no-acl", "-d", name, saved/"corpus.dump")
            check = run("psql", *opts, "-d", name, "-Atc", "select active_id from document_search_pointer where singleton",
                        capture_output=True,text=True).stdout.strip()
            if check != active:
                raise RuntimeError("Restored wrong generation")
            shutil.copytree(saved/active,index/active)
            print("Verified restored corpus and active PLAID files",flush=True)
        jar, = [p for p in (ROOT/"build/libs").glob("*.jar") if not p.name.endswith("-plain.jar")]
        if not load and not responses_trial:
            with zipfile.ZipFile(jar) as z:
                for entry in z.namelist():
                    if entry.startswith(("BOOT-INF/classes/","BOOT-INF/lib/")):
                        z.extract(entry,base)
        # Expose only the synthetic documents, never test Spring properties or DB initializers.
        fixtures=base/"fixtures"
        shutil.copytree(ROOT/"src/test/resources/document-chunks",fixtures/"document-chunks")
        cp=os.pathsep.join(map(str,[base/"BOOT-INF/classes",base/"BOOT-INF/lib/*",ROOT/"build/classes/java/test",fixtures]))
        if published_restore:
            db_rehearsal.restore_snapshot(saved, env, opts, name, data, base, run)
            receipt = json.loads((saved/"receipt.json").read_bytes())
            generation = str(uuid.UUID(receipt["index"]["generation"]))
            shutil.copytree(saved/"indexes"/generation, index/generation)
            if db_rehearsal.artifact_files(index/generation) != receipt["index"]["files"]:
                raise RuntimeError("Restored artifact files differ")
            decisions = (ROOT/"scripts/evaluation/consumer-registration-readiness.md").read_text(encoding="utf8")
            urls = re.findall(r"^\|\[[^\]]+\]\((https://[^)]+)\)[^\n]*?\|후보\|", decisions, re.M)
            if len(set(urls)) != 8:
                raise ValueError("Approved cohort mismatch")
            if receipt["index"]["members"] == 34 and not (expansion or final_trial):
                publication = json.loads((ROOT/"scripts/evaluation/local-corpus-publication-results.json").read_bytes())
                urls.append(publication["publication"]["url"])
            elif receipt["index"]["members"] != 32:
                raise ValueError("Unexpected snapshot for the selected rehearsal")
            env["VERIFY_PUBLISHED_MEMBERS"] = str(receipt["index"]["members"])
            (base/"published-urls.txt").write_text("\n".join(urls), encoding="utf8")
            env["FRONTEND_ORIGIN"] = "http://127.0.0.1:" + str(port())
            (base/"frontend-origin").write_text(env["FRONTEND_ORIGIN"], encoding="ascii")
            if published_ui:
                env["VERIFY_STACK_RESTART"] = "1"
            scenario = "com.financialhelper.retrieval.PublishedRestoreScenario"
            if scoped_review:
                env["VERIFY_SCOPED_ADMIN_UI"] = "1"
                if final_discovery:
                    env["VERIFY_FINAL_DISCOVERY"] = "1"
                env["VERIFY_PYTHON"] = sys.executable
            if expansion:
                env["EXPANSION_STAGE"] = sys.argv[1].split("-")[-1]
                scenario = "com.financialhelper.retrieval.ExpansionRegistrationCheck"
            if final_trial:
                live = sys.argv[1].endswith("-live")
                evidence_dir = ROOT/"var/stack-verify-local"/("published-consultation-v1" if live else name)
                evidence_dir.mkdir(exist_ok=False)
                db_rehearsal.protect(evidence_dir)
                env["FINAL_TRIAL_DIR"] = str(evidence_dir)
                env["FINAL_TRIAL_MODE"] = sys.argv[1].rsplit("-",1)[1]
                if live:
                    java_only["OPENAI_API_KEY"] = os.environ["OPENAI_API_KEY"]
                scenario = "com.financialhelper.retrieval.PublishedConsultationTrial"
                sp.run(["javac","-encoding","UTF-8","-cp",cp,"-d",str(fixtures),
                        str(ROOT/"scripts/evaluation/PublishedConsultationTrial.java")], check=True, env=env)
        elif rehearsal:
            fresh = db_rehearsal.restore_and_compare(saved, env, opts, name, cp, data, base, output, run)
            if baseline_mode:
                import baseline_check
                baseline_check.verify(baseline_mode, fresh, name, saved, env, opts, cp, output, run)
                return
            if audit_only:
                db_rehearsal.legacy_probe(env, opts+["-d",name], name, data, output)
                return
        if consumer_preflight or paid_output or natural_search:
            cp=os.pathsep.join(map(str,[base/"BOOT-INF/classes",base/"BOOT-INF/lib/*",fixtures,ROOT/"build/classes/java/test"]))
            sources = ["ConsumerRagPreflight"]
            if paired:
                sources += ["ConsumerPairEntry","ConsumerNaturalSearch","ConsumerPairedCampaign"]
            if generation_study:
                sources += ["ConsumerGenerationEntry","ConsumerGenerationCampaign","ConsumerGenerationMeterCheck"]
            if natural_search:
                sources.append("ConsumerNaturalSearch")
            if paid_output:
                sources += ["ConsumerPaidCampaign","ConsumerCampaignMeter","ConsumerMeterCheck","ConsumerModelBudget","ConsumerResumeTimeout","ConsumerMinimalBudget"]
                sources += [s for s in ("ConsumerFinalRetrieval","ConsumerPairedCampaign","ConsumerNaturalSearch") if s not in sources]
            sp.run(["javac", "-encoding", "UTF-8", "-cp", cp, "-d", str(fixtures),
                    *(str(ROOT/"scripts/evaluation"/(s+".java")) for s in sources)], check=True, env=env)
            if generation_study and output.parent.name in ("consumer-generation-closeout","consumer-minimal"):
                archived = output.parent.parent/"consumer-generation-final"/output.name
                tests = output/"meter-tests"
                tests.mkdir()
                sp.run(["java","-cp",cp,"com.financialhelper.retrieval.ConsumerGenerationMeterCheck",
                        str(tests),str(archived/"wire-1.json"),str(ROOT/"scripts/evaluation/consumer-natural-freeze.json"),
                        str(archived/"candidate.json")],check=True,env=env)
        with (base/"runtime.log").open("wb") as rtlog, (base/"java.log").open("wb") as jlog:
            runtime=launch(rtlog)
            if quality and quality.get("QUALITY_PROTOCOL")=="5-D" and quality["QUALITY_MODE"]=="approved-synthetic":
                from document_quality import claim_continuation
                claim_continuation(output.parent, quality["QUALITY_MANIFEST"])
            if quality and quality.get("QUALITY_PARENT"):
                from document_quality import claim_continuation
                claim_continuation(output.parent,quality["QUALITY_PARENT_MANIFEST"])
            entrypoint = ["-cp",cp,scenario]
            if responses_trial:
                cp = (ROOT/"build/responses-trial-classpath.txt").read_text(encoding="utf-8")
                # Java's argument file also avoids the Windows command line length limit.
                argfile = base/"trial-classpath.args"
                argfile.write_text('-cp\n"' + cp.replace('\\','/') + '"\n' + scenario + '\n', encoding="utf-8")
                entrypoint = ["@"+str(argfile)]
            elif load:
                paths = ",".join(map(str, [ROOT/"build/classes/java/test", fixtures]))
                entrypoint = [f"-Dloader.path={paths}", f"-Dloader.main={scenario}", "-cp", str(jar),
                              "org.springframework.boot.loader.launch.PropertiesLauncher"]
            java=sp.Popen(["java","-Dfile.encoding=UTF-8",*entrypoint,
                "--spring.profiles.active=document-index-verification","--server.address=127.0.0.1","--server.port=0",
                "--spring.jpa.hibernate.ddl-auto=validate","--app.guest-session.cookie.secure=true",
                "--app.source-change.initial-delay-ms=86400000","--app.retrieval.kure.enabled=true",
                f"--app.retrieval.kure.endpoint=http://127.0.0.1:{kport}","--app.law-open-api.enabled=false",
                *(["--app.rag.enabled=true","--app.rag.public-consultations-enabled=true",
                   "--app.rag.responses-endpoint=http://127.0.0.1:1/v1/responses","--app.rag.api-key=inert"]
                  if final_trial else ["--app.rag.enabled=true","--app.rag.public-consultations-enabled="+("true" if paired or responses_trial else "false"),
                   "--app.rag.historical-chat-fixture=true","--app.rag.responses-endpoint=http://127.0.0.1:1/v1/responses",
                   "--app.rag.endpoint=http://127.0.0.1:1","--app.rag.api-key=inert",
                  "--app.rag.model=gpt-5.4-mini-2026-03-17"] if paid_output or responses_trial else ["--app.rag.enabled=false"]),
                *(["--app.managed-documents.check-cron=-"] if rehearsal else []),
                *(["--app.managed-documents.check-cron=*/5 * * * * *"] if env.get("VERIFY_SCHEDULED_REFRESH") else []),
                "--logging.level.root=WARN"],env=env | java_only,stdout=jlog,stderr=jlog)
            deadline=time.monotonic()+(7200 if rehearsal or sys.argv[1:] == ["--registration-check"] or consumer_preflight or paid_output or natural_search else 1200)
            showed_choices = False
            if natural_search:
                import psutil
                peak = {"java": 0, "runtime": 0}
            while java.poll() is None:
                # The reviewer sees only the synthetic case's verified guide and real options in a
                # local display. Never put a conversation, cookie or provider response in the trace.
                if diagnostic_trial and not showed_choices and (output/"initial.json").is_file():
                    initial = json.loads((output/"initial.json").read_bytes())
                    showed_choices = True
                    if initial["state"] == "CHOOSING" and initial["choices"] > 0:
                        viewer = review_synthetic_choices(run, dbport, user, name)
                if free_native and shutil.disk_usage(base).free < 96 * 2**20:
                    raise RuntimeError("Free disk below the native test safety margin")
                if env.get("VERIFY_LOAD") and (output/"sampling").is_file():
                    import psutil
                    with (output/"resources.csv").open("a", encoding="ascii") as samples:
                        row = [time.monotonic()]
                        for pid in (java.pid, runtime.pid):
                            proc = psutil.Process(pid)
                            cpu = proc.cpu_times()
                            row.extend([cpu.user + cpu.system, proc.memory_info().rss])
                        print(*row, sep=",", file=samples)
                if (generation_study and output.parent.name == "consumer-generation-remaining"
                        and (output/"preflight-ready").is_file() and not (output/"snapshot.json").exists()):
                    snapshot = output/"snapshot"
                    snapshot.mkdir()
                    active = str(uuid.UUID(json.loads((output/"index.json").read_bytes())["generation"]))
                    archive = snapshot/"corpus.dump"
                    run("pg_dump", *opts, "-Fc", "--no-owner", "--no-acl", "-f", archive, name)
                    restored = name + "_check"
                    run("createdb", *opts, restored)
                    run("pg_restore", *opts, "--exit-on-error", "--no-owner", "--no-acl", "-d", restored, archive)
                    query = "select active_id::text || '/' || (select count(*) from document_search_member where index_id=active_id)::text from document_search_pointer where singleton"
                    if run("psql", *opts, "-d", restored, "-Atc", query, capture_output=True,text=True).stdout.strip() != active+"/45":
                        raise RuntimeError("Snapshot restore membership mismatch")
                    shutil.copytree(index/active, snapshot/active)
                    hashes = {}
                    for file in sorted(f for f in snapshot.rglob("*") if f.is_file()):
                        with file.open("rb") as stream:
                            hashes[file.relative_to(snapshot).as_posix()] = hashlib.file_digest(stream, "sha256").hexdigest()
                    receipt = output/"snapshot.tmp"
                    receipt.write_text(json.dumps({"generation":active, "restoredMembers":45, "sha256":hashes}),encoding="utf8")
                    receipt.rename(output/"snapshot.json")
                if natural_search:
                    for label, proc in (("java",java),("runtime",runtime)):
                        try:
                            peak[label] = max(peak[label], psutil.Process(proc.pid).memory_info().rss)
                        except psutil.NoSuchProcess:
                            pass
                if time.monotonic()>deadline: raise TimeoutError("native search scenario")
                if published_restore and (base/"simulate-loss").exists() and not (base/"loss-ready").exists():
                    stop(runtime)
                    (index/generation).rename(base/"held-isolated-artifact")
                    runtime=launch(rtlog)
                    (base/"loss-ready").touch()
                if published_restore and (base/"restart-rebuilt").exists() and not (base/"rebuilt-ready").exists():
                    stop(runtime)
                    runtime=launch(rtlog)
                    (base/"rebuilt-ready").touch()
                if (base/"restart").exists() and not (base/"restarted").exists():
                    stop(runtime)
                    receipt=(base/"restart").read_text()
                    retired, digest=receipt.strip().split("\t")
                    from collect_document_indexes import collect
                    collect(index, [(retired,digest)])
                    if (index/retired).exists(): raise RuntimeError("retired artifact still exists")
                    runtime=launch(rtlog)
                    (base/"restarted").touch()
                time.sleep(1)
            if published_ui and java.returncode == 0:
                stop(runtime)
                run("pg_ctl", "-D", data, "-m", "fast", "-w", "stop", stdout=sp.DEVNULL)
                started = False
                run("pg_ctl", "-D", data, "-l", base/"pg.log", "-o", f"-h 127.0.0.1 -p {dbport}", "-w", "start", stdout=sp.DEVNULL)
                started = True
                runtime = launch(rtlog)
                java = sp.Popen(java.args, env=env | {"VERIFY_PUBLISHED_RESTART":"1"}, stdout=jlog, stderr=jlog)
                ready = time.monotonic() + 300
                while not (base/"frontend-ready").exists() and java.poll() is None:
                    if time.monotonic() > ready:
                        raise TimeoutError("Restarted stack did not become ready")
                    time.sleep(.5)
                if (base/"frontend-ready").exists():
                    from published_frontend import check_frontend
                    check_frontend(base, ROOT.parent/"financial-helper-frontend")
                    (base/"frontend-checked").touch()
                elif java.returncode == 0:
                    raise RuntimeError("Isolated backend exited before browser verification")
                java.wait(timeout=90)
        if natural_search:
            (output/"peak-process-rss-bytes.json").write_text(json.dumps(peak))
        for line in (base/"java.log").read_text("utf-8",errors="replace").splitlines():
            if diagnostic_trial or final_trial:
                marker = re.search(r"guidance_failure stage=([A-Z_]+) code=([A-Z_]+) blocks=(\d+) checked=(\d+)$", line)
                if marker:
                    with ((evidence_dir if final_trial else output)/"diagnostic.jsonl").open("a",encoding="ascii") as receipt:
                        receipt.write(json.dumps(dict(zip(("stage","code","blocks","checked"),marker.groups())))+"\n")
            if scoped_review and line.startswith(("UI stage:","UI HTTP ")):
                print(line, flush=True)
            if line.startswith("VERIFIED") or (java.returncode and any(s in line for s in
                  ("Caused by:", "Exception in thread", "DocumentHybrid", "DocumentSearchCorpus","DocumentRag","AssertionError"))):
                print(line.replace(password,"<redacted>")[:350],flush=True)
        if java.returncode:
            for line in (base/"runtime.log").read_text("utf-8",errors="replace").splitlines()[-8:]:
                print(line[:240])
            raise RuntimeError("isolated document search failed")
        if (output/"trace.json").is_file():
            print("Synthetic evaluation trace:",output/"trace.json",flush=True)
        if consumer_preflight or paid_output or natural_search:
            print("Real-document offline preflight:", output/"preflight.json", flush=True)
        if quality:
            from document_quality import report
            report(output)
            if quality.get("QUALITY_PARENT"):
                from document_quality import cumulative_report
                cumulative_report(output,output.parent/quality["QUALITY_PARENT"],quality)
            print("Synthetic quality report:",output/"comparison.md",flush=True)
    finally:
        stop(viewer)
        stop(java)
        stop(runtime)
        if started: run("pg_ctl","-D",data,"-m","fast","-w","stop",stdout=sp.DEVNULL)


if __name__=="__main__":
    sys.path.insert(0,str(ROOT/"retrieval_runtime"))
    quality = None
    if "--quality" in sys.argv[1:]:
        from document_quality import configure
        quality = configure(sys.argv[1:])
    with tempfile.TemporaryDirectory(prefix="fh-native-search-") as tmp:
        paid = Path(os.environ["CONSUMER_CAMPAIGN_OUTPUT"]).resolve() if sys.argv[1:]==["--consumer-paid-18000"] else None
        verify(Path(tmp).resolve(),quality,consumer_preflight=sys.argv[1:]==["--consumer-preflight"],paid_output=paid,
               natural_search=sys.argv[1:]==["--consumer-natural-search"])
