"""Read-only business snapshot and checks shared with the disposable native rehearsal.
Raw dumps and row digests stay in the private local backup directory.
"""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess as sp
import shutil
import sys
from datetime import datetime, timezone
from urllib.parse import urlsplit
import zlib
import uuid

ROOT = Path(__file__).resolve().parents[2]
MIGRATIONS = ROOT / "src/main/resources/db/migration"
HISTORY = MIGRATIONS.with_name("migration-history")
BACKUPS = ROOT / "var/private-db-backups"


def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def write(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf8")


def quoted(value):
    return '"' + value.replace('"', '""') + '"'


def query(env, opts, sql, snapshot=None):
    prefix = "begin isolation level repeatable read read only;"
    if snapshot:
        if not re.fullmatch(r"[A-Fa-f0-9-]+", snapshot):
            raise ValueError("Invalid snapshot identifier")
        prefix += f"set transaction snapshot '{snapshot}';"
    result = sp.run(["psql", "-XwqAt", "-v", "ON_ERROR_STOP=1", *opts], input=prefix+"set local timezone='UTC';\n"+sql+";\ncommit;\n",
                    encoding="utf8", capture_output=True, env=env)
    if result.returncode:
        raise RuntimeError("Read-only catalog query failed (provider output suppressed)")
    return result.stdout.strip()


def inventory(env, opts, snapshot=None):
    def rows(sql):
        return json.loads(query(env, opts, "select coalesce(json_agg(v),'[]') from ("+sql+") v", snapshot))
    catalog = rows("""select c.relname name,c.relkind kind from pg_class c join pg_namespace n on n.oid=c.relnamespace
        where n.nspname='public' and c.relkind in ('r','p','S','v','m','i') order by 1""")
    tables = [v["name"] for v in catalog if v["kind"] in ("r","p")]
    if any(not re.fullmatch(r"\w+",v["name"]) for v in catalog):
        raise ValueError("Unexpected catalog identifier")
    counts = rows(" union all ".join("select '"+t+"' name,count(*) n,md5(coalesce(string_agg(h,'' order by h collate \"C\"),'')) digest "
                 +"from (select md5(to_jsonb(r)::text) h from public."+quoted(t)+" r) data" for t in tables))
    sequences = rows(" union all ".join("select '"+v["name"]+"' name,last_value,is_called from public."+quoted(v["name"])
                     for v in catalog if v["kind"]=="S")) if any(v["kind"]=="S" for v in catalog) else []
    fks = rows("""select conname name,conrelid::regclass::text child,confrelid::regclass::text parent,
        array(select attname from unnest(conkey) with ordinality as k(a,i) join pg_attribute on attrelid=conrelid and attnum=a order by i) child_cols,
        array(select attname from unnest(confkey) with ordinality as k(a,i) join pg_attribute on attrelid=confrelid and attnum=a order by i) parent_cols,
        convalidated valid from pg_constraint where contype='f' and connamespace='public'::regnamespace order by conname""")
    orphan_queries = []
    for fk in fks:
        nonnull = ' and '.join('c.'+quoted(a)+' is not null' for a in fk["child_cols"])
        key = ' and '.join('p.'+quoted(b)+'=c.'+quoted(a) for a,b in zip(fk["child_cols"],fk["parent_cols"]))
        orphan_queries.append("select count(*) n from "+quoted(fk["child"])+" c where "+nonnull+" and not exists(select from "
                              +quoted(fk["parent"])+" p where "+key+")")
    orphans = query(env,opts,"select sum(n) from ("+" union all ".join(orphan_queries)+") a",snapshot)
    return {"catalog":catalog,"tables":counts,"sequences":sequences,"foreignKeys":fks,"orphanReferences":int(orphans),
        "columns":rows("""select table_name,column_name,data_type,is_nullable,ordinal_position from information_schema.columns
            where table_schema='public' order by table_name,ordinal_position"""),
        "constraints":rows("""select conrelid::regclass::text relation,conname,contype,pg_get_constraintdef(oid) definition,convalidated
            from pg_constraint where connamespace='public'::regnamespace order by 1,2"""),
        "indexes":rows("select tablename,indexname,indexdef from pg_indexes where schemaname='public' order by 1,2"),
        "functions":rows("select p.oid::regprocedure::text signature from pg_proc p where pronamespace='public'::regnamespace order by 1"),
        "history":rows("select installed_rank,version,script,checksum,success from flyway_schema_history order by installed_rank")}


def schema(env, opts, path, snapshot=None):
    args = ["pg_dump","-w","--schema-only","--restrict-key=FinancialHelperSchemaAudit","-f",str(path)]
    if snapshot:
        args += ["--snapshot",snapshot]
    sp.run(args+opts,env=env,check=True,stderr=sp.DEVNULL)


def checksums(history):
    files = {}
    for file in (*HISTORY.glob("V*__*.sql"), *MIGRATIONS.glob("V*__*.sql")):
        version = int(file.name.split("__")[0][1:])
        if version in files:
            raise RuntimeError("Duplicate migration version")
        files[version]=file
    if sorted(files)!=list(range(1,max(files)+1)):
        raise RuntimeError("Nonsequential migration files")
    versions = [int(item["version"]) for item in history]
    baseline = None
    if history and re.fullmatch(r"B\d+__\w+\.sql", history[0]["script"]):
        baseline = MIGRATIONS/history[0]["script"]
        if not baseline.is_file() or baseline.name.split("__")[0] != "B"+str(versions[0]):
            raise RuntimeError("Unknown installed baseline")
    start = versions[0] if baseline else 1
    if versions != list(range(start, start + len(versions))):
        raise RuntimeError("Applied migration history is not a consecutive prefix")
    for i,item in enumerate(history):
        f=baseline if i == 0 and baseline else files[int(item["version"])]
        crc=zlib.crc32(b"".join(f.read_text(encoding="utf-8-sig").encode().splitlines()))
        if f.name!=item["script"] or not item["success"] or crc!=item["checksum"]%2**32:
            raise RuntimeError("Migration mismatch: "+f.name)
    return [f.name for n,f in sorted(files.items()) if not versions or n > versions[-1]]


def source_connection():
    source=urlsplit(os.environ["DB_URL"].removeprefix("jdbc:"))
    if (source.scheme!="postgresql" or source.hostname not in ("localhost","127.0.0.1") or
        source.path!="/financial_helper" or source.port not in (5432,None) or source.query or source.username):
        raise RuntimeError("Expected local business database")
    opts=["-h","127.0.0.1","-p","5432","-U",os.environ["DB_USERNAME"],"-d","financial_helper"]
    env = {key:value for key,value in os.environ.items() if key.upper() in {
        "PATH","SYSTEMROOT","WINDIR","SYSTEMDRIVE","COMSPEC","TEMP","TMP","USERPROFILE","APPDATA","LOCALAPPDATA"}}
    env.update(PGPASSWORD=os.environ["DB_PASSWORD"],PGOPTIONS="-c default_transaction_read_only=on -c lock_timeout=5000",
               PGTZ="UTC",PGCLIENTENCODING="UTF8")
    if query(env,opts,"select current_database()||'/'||host(inet_server_addr())||'/'||inet_server_port()||'/'||current_setting('transaction_read_only')")!="financial_helper/127.0.0.1/5432/on":
        raise RuntimeError("Source identity mismatch")
    return env, opts


def artifact_files(directory):
    if not directory.is_dir() or directory.resolve() != directory:
        raise ValueError("Invalid index directory")
    result = {}
    for path in sorted(directory.rglob("*")):
        if path.resolve() != path or not (path.is_dir() or path.is_file()):
            raise ValueError("Unexpected linked or special index file")
        if path.is_file():
            result[path.relative_to(directory).as_posix()] = {"bytes": path.stat().st_size, "sha256": sha(path)}
    return result


def copy_snapshot_index(env, opts, snapshot, folder, generation):
    if not generation:
        return None
    generation = str(uuid.UUID(generation))
    live = ROOT / "var/retrieval-indexes" / generation
    files = artifact_files(live)
    manifest = json.loads(query(env, opts, "select manifest from document_search_pointer where singleton", snapshot))
    members = query(env, opts, "select chunk_id from document_search_member where index_id='" + generation + "' order by chunk_id", snapshot).splitlines()
    if (manifest != json.loads((live / "manifest.json").read_bytes()) or manifest["generationId"] != generation
            or sorted(manifest["documentIds"]) != members or manifest["documentCount"] != len(members)):
        raise ValueError("Snapshot and PLAID generation differ")
    dest = folder / "indexes" / generation
    shutil.copytree(live, dest)
    if artifact_files(dest) != files or artifact_files(live) != files:
        raise RuntimeError("Index files changed during copy")
    return {"generation": generation, "members": len(members), "files": files}


def backup():
    env, opts = source_connection()
    folder=BACKUPS/datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    folder.mkdir(parents=True,exist_ok=False)
    protect(folder)
    with sp.Popen(["psql","-XwqAt","-v","ON_ERROR_STOP=1",*opts],env=env,stdin=sp.PIPE,stdout=sp.PIPE,stderr=sp.DEVNULL,encoding="utf8") as session:
        try:
            session.stdin.write("begin isolation level repeatable read read only;\nselect pg_export_snapshot();\n")
            session.stdin.flush()
            snapshot=session.stdout.readline().strip()
            if not re.fullmatch(r"[A-Fa-f0-9-]+", snapshot):
                raise RuntimeError("Source did not return an exported snapshot")
            inv=inventory(env,opts,snapshot)
            pending=checksums(inv["history"])
            config=json.loads(query(env,opts,"""select row_to_json(t) from (select current_setting('server_version') version,
                datcollate coll,datctype ctype,datlocprovider provider,pg_encoding_to_char(encoding) encoding,
                pg_get_userbyid(datdba) owner,datacl::text acl,
                array(select distinct tableowner from pg_tables where schemaname='public') owners,
                array(select extname||':'||extversion from pg_extension order by 1) extensions,
                (select active_id from document_search_pointer where singleton) active
                from pg_database where datname=current_database()) t""",snapshot))
            archive=folder/"financial_helper.dump"
            sp.run(["pg_dump","-w","-Fc","--lock-wait-timeout=5s","--snapshot",snapshot,"-f",str(archive),*opts],env=env,check=True,stderr=sp.DEVNULL)
            sp.run(["pg_restore","--list",str(archive)],stdout=sp.DEVNULL,check=True)
            schema(env,opts,folder/"schema.sql",snapshot)
            write(folder/"inventory.json",inv)
            index = copy_snapshot_index(env, opts, snapshot, folder, config["active"])
            write(folder/"receipt.json",{"utc":datetime.now(timezone.utc).isoformat(),"target":"127.0.0.1:5432/financial_helper",
                "source":config,"bytes":archive.stat().st_size,"sha256":sha(archive),"schemaSha256":sha(folder/"schema.sql"),
                "inventorySha256":sha(folder/"inventory.json"),"pending":pending,"index":index})
            print("Snapshot backup:",folder,archive.stat().st_size,sha(archive),flush=True)
        finally:
            session.stdin.write("rollback;\n\\q\n")
            session.stdin.flush()


def protect(folder):
    sid=sp.check_output(["powershell","-NoProfile","-Command","[System.Security.Principal.WindowsIdentity]::GetCurrent().User.Value"],text=True).strip()
    sp.run(["icacls",str(folder),"/inheritance:r","/grant:r","*"+sid+":(OI)(CI)F","*S-1-5-18:(OI)(CI)F"],stdout=sp.DEVNULL,check=True)


def verified_backup(published=False):
    path=Path(os.environ["FH_VERIFIED_BACKUP"]).resolve(strict=True)
    if path.parent!=BACKUPS.resolve() or not re.fullmatch(r"\d{8}T\d{6}Z",path.name):
        raise ValueError("Expected a private backup run directory")
    receipt=json.loads((path/"receipt.json").read_bytes())
    for file,key in [("financial_helper.dump","sha256"),("schema.sql","schemaSha256"),("inventory.json","inventorySha256")]:
        if sha(path/file)!=receipt[key]:
            raise ValueError("Backup receipt mismatch")
    if published:
        if not receipt["source"]["active"] or not receipt.get("index"):
            raise ValueError("A published snapshot requires its active index archive")
        generation = str(uuid.UUID(receipt["source"]["active"]))
        index = receipt["index"]
        if index["generation"] != generation or artifact_files(path / "indexes" / generation) != index["files"]:
            raise ValueError("Archived generation differs from receipt")
    elif receipt["source"]["active"] is not None:
        raise ValueError("A published business index needs a verified matching artifact before rehearsal")
    return path


def creation_options(path):
    config=json.loads((path/"receipt.json").read_bytes())["source"]
    if config["provider"]!="c" or config["encoding"]!="UTF8":
        raise ValueError("Review source locale before restore")
    return ["-T","template0","-E",config["encoding"],"--locale-provider=libc","--lc-collate",config["coll"],"--lc-ctype",config["ctype"]]


def normalize_literal_arrays(sql):
    # pg_restore parses a varchar literal array cast to text[] as a text cast on each literal.
    literal = r"'(?:[^']|'')*'"
    array = r"\(ARRAY\[(" + literal + r"::character varying(?:, " + literal + r"::character varying)*)\]\)::text\[\]"
    def element_casts(match):
        return "ARRAY[" + re.sub("("+literal+r")::character varying",r"(\1::character varying)::text",match[1]) + "]"
    return re.sub(array,element_casts,sql)


def normalized_ddl(path):
    return normalize_literal_arrays(path.read_text(encoding="utf8"))


def restore_snapshot(saved,env,opts,name,data,base,run):
    expect=json.loads((saved/"inventory.json").read_bytes())
    receipt=json.loads((saved/"receipt.json").read_bytes())
    config=receipt["source"]
    current=opts+["-d",name]
    identity=query(env,current,"select current_database()||'|'||current_setting('data_directory')||'|'||inet_server_port()").split("|")
    if (not re.fullmatch(r"fh_doc_[0-9a-f]{16}",name) or identity[0]!=name or Path(identity[1]).resolve()!=data.resolve()
            or identity[2]=="5432" or opts[1]!="127.0.0.1"):
        raise RuntimeError("Restore destination failed identity check")
    if config["acl"] is not None:
        raise RuntimeError("Database-level ACL requires an explicit restoration plan")
    # Restore ownership and archive grants without importing login credentials or cluster-wide roles.
    for role in sorted(set(config["owners"]+[config["owner"]])):
        run("psql","-Xq",*opts,"-d",name,"-v","ON_ERROR_STOP=1","-c","CREATE ROLE "+quoted(role)+" NOLOGIN",capture_output=True)
    run("psql","-Xq",*current,"-v","ON_ERROR_STOP=1","-c","ALTER DATABASE "+quoted(name)+" OWNER TO "+quoted(config["owner"]),capture_output=True)
    run("pg_restore",*current,"--single-transaction","--exit-on-error",saved/"financial_helper.dump",capture_output=True)
    restored=inventory(env,current)
    schema(env,current,base/"restore.sql")
    if normalized_ddl(saved/"schema.sql")!=normalized_ddl(base/"restore.sql"):
        raise RuntimeError("Restore definition differs outside literal array casts")
    for key in expect:
        if key=="columns":
            def visible_columns(inv):
                return [{k:v for k,v in col.items() if k!="ordinal_position"} for col in inv["columns"]]
            equal=visible_columns(expect)==visible_columns(restored)
        elif key=="constraints":
            def constraints(inv):
                return [r | {"definition":normalize_literal_arrays(r["definition"])} for r in inv["constraints"]]
            equal=constraints(expect)==constraints(restored)
        else:
            equal=expect[key]==restored[key]
        if not equal:
            raise RuntimeError("Restore mismatch: "+key)
    print("VERIFIED restored schema, owners, ACL, history, sequences and complete row-set digests",flush=True)
    return expect, receipt, config, current, identity


def restore_and_compare(saved,env,opts,name,cp,data,base,output,run):
    expect, receipt, config, current, identity = restore_snapshot(saved,env,opts,name,data,base,run)
    fresh="fh_doc_"+os.urandom(8).hex()
    run("createdb",*opts,*creation_options(saved),"--owner",config["owner"],fresh)
    # A fresh reference must always traverse V1..V83 even when B83 is packaged.
    reference_scripts = base/"versioned"
    reference_scripts.mkdir()
    for migration in (*HISTORY.glob("V*__*.sql"), *MIGRATIONS.glob("V*__*.sql")):
        shutil.copyfile(migration, reference_scripts/migration.name)
    for database in [fresh,name]:
        fixture_env=env | {"VERIFY_DB":database,"VERIFY_DATABASE_OWNER":config["owner"],
                           "SPRING_DATASOURCE_URL":f"jdbc:postgresql://127.0.0.1:{identity[2]}/{database}"}
        args = [str(reference_scripts)] if database == fresh else []
        result=sp.run(["java","-cp",cp,"com.financialhelper.retrieval.RestoreMigrationCheck",*args],env=fixture_env,capture_output=True)
        if result.returncode:
            raise RuntimeError("Isolated Flyway migrate/validate failed for "+("fresh" if database==fresh else "restored")+" database")
    schema(env,current,base/"upgraded.sql")
    schema(env,opts+["-d",fresh],base/"fresh.sql")
    if normalized_ddl(base/"upgraded.sql")!=normalized_ddl(base/"fresh.sql"):
        raise RuntimeError("Fresh/upgrade final schema differs")
    final=inventory(env,current)
    if checksums(final["history"]) or final["orphanReferences"]:
        raise RuntimeError("Upgrade integrity mismatch")
    for table in expect["tables"]:
        t=table["name"]
        if t=="flyway_schema_history":
            continue
        columns=[quoted(c["column_name"]) for c in expect["columns"] if c["table_name"]==t]
        projection="select "+",".join(columns)+" from public."+quoted(t)
        digest=query(env,current,"select md5(coalesce(string_agg(h,'' order by h collate \"C\"),'')) from (select md5(to_jsonb(r)::text) h from ("+projection+") r) q")
        if digest!=table["digest"]:
            raise RuntimeError("Pre-upgrade business data changed: "+t)
    if final["history"][:len(expect["history"])]!=expect["history"]:
        raise RuntimeError("Prior migration history changed")
    # Roll back the isolated DDL probe. Keep both V83 schemas in their Flyway-managed form.
    run("psql","-Xq",*current,"-v","ON_ERROR_STOP=1","-c","BEGIN; DROP INDEX public.idx_source_chunk_keyword_search_vector_approved RESTRICT; ROLLBACK;",capture_output=True)
    urls=re.findall(r"^\|\[[^\]]+\]\((https://[^)]+)\)[^\n]*?\|후보\|", (ROOT/"scripts/evaluation/consumer-registration-readiness.md").read_text(encoding="utf8"),re.M)
    if len(set(urls))!=8 or len(urls)!=8:
        raise ValueError("Candidate decision list changed")
    urlfile=base/"candidate-urls.txt"
    urlfile.write_text("\n".join(urls)+"\n",encoding="utf8")
    env["REHEARSAL_EDITION_LIST"]=str(urlfile)
    result={"source":"127.0.0.1:5432/financial_helper","backup":saved.name,"bytes":receipt["bytes"],"sha256":receipt["sha256"],
            "postgres":config["version"],"extensions":config["extensions"],"locale":config["coll"],
            "sourceCounts":{t["name"]:t["n"] for t in expect["tables"]},"preUpgradeFK":len(expect["foreignKeys"]),
            "preUpgradeOrphans":expect["orphanReferences"],"pendingApplied":receipt["pending"],
            "beforeSchemaIncludingACL":receipt["schemaSha256"],"freshNormalizedSchema":hashlib.sha256(normalized_ddl(base/"fresh.sql").encode()).hexdigest(),"restoredDDL":sha(base/"restore.sql"),"upgradedDDL":sha(base/"upgraded.sql"),"freshDDL":sha(base/"fresh.sql"),
            "fullRestoreEqual":True,"originalColumnsPreservedAfterUpgrade":True,"postUpgradeFK":len(final["foreignKeys"]),
            "postUpgradeOrphans":final["orphanReferences"],"sourceColumns":len(expect["columns"]),
            "sourceObjects":expect["catalog"],"sourceForeignKeys":expect["foreignKeys"],
            "sourceFunctions":expect["functions"],"historicalIndexDropProbe":"isolated transaction rolled back"}
    write(output/"restore-summary.json",result)
    print("VERIFIED empty install and restored upgrade, prior data, equivalent final schema. Report:",output,flush=True)
    return fresh


def legacy_probe(env, opts, name, data, output):
    """Rehearse deletion in one rolled-back transaction on the verified disposable cluster."""
    identity = query(env, opts, "select current_database()||'|'||current_setting('data_directory')||'|'||inet_server_port()").split("|")
    if (identity[0] != name or not re.fullmatch(r"fh_doc_[0-9a-f]{16}",name)
            or Path(identity[1]).resolve() != data.resolve() or identity[2] == "5432" or opts[1] != "127.0.0.1"):
        raise ValueError("Unexpected cleanup rehearsal destination")
    before = inventory(env, opts)
    cohort = {r["name"]:r["n"] for r in before["tables"]}
    guards = ["source_document_usage_review","source_text_registration","public_document_version",
              "managed_official_document","document_search_member","document_guidance_session","saved_guidance_report"]
    if cohort["source_document"] != 13 or cohort["source_chunk"] != 117 or any(cohort[t] for t in guards):
        raise ValueError("Legacy cohort or its references have changed")
    allowed = set(Path(env["REHEARSAL_EDITION_LIST"]).read_text(encoding="utf8").splitlines())
    editions = json.loads((ROOT/"scripts/evaluation/consumer-initial-editions.json").read_bytes())["editions"]
    candidate_hashes = {e["normalizedSha256"] for e in editions if e["url"] in allowed}
    def values(sql):
        return json.loads(query(env, opts, "select coalesce(json_agg(r),'[]') from ("+sql+") r"))
    docs = values("""select canonical_url, content_sha256, normalized_content, document_version,
        encode(sha256(original_content),'hex')=raw_sha256 raw_matches from source_document""")
    texts = {d["canonical_url"]:d["normalized_content"].encode("utf-16-le") for d in docs}
    chunks = values("""select d.canonical_url,c.body,c.source_start_offset s,c.source_end_offset e,c.body_sha256
        from source_chunk c join source_document d on d.id=c.source_document_id""")
    offset_errors = 0
    for c in chunks:
        s, e = c["s"], c["e"]
        body = texts[c["canonical_url"]]
        if s is None or e is None or not (0 <= s < e <= len(body)//2) or body[2*s:2*e] != c["body"].encode("utf-16-le"):
            offset_errors += 1
    registries = values("select canonical_url from source_registry")
    sql = """begin;
        create temp table old_editions on commit drop as select id from source_document where document_version=1;
        with removed as (delete from source_chunk using old_editions where source_document_id=old_editions.id
            and chunk_config_version='structure-first-v2' returning 1) select count(*) from removed;
        with removed as (delete from source_document using old_editions where source_document.id=old_editions.id
            returning 1) select count(*) from removed;
        set constraints all immediate;
        select (select count(*) from source_chunk)+(select count(*) from source_document);
        rollback;"""
    probe = sp.run(["psql","-XwqAt","-v","ON_ERROR_STOP=1",*opts],input=sql,env=env,capture_output=True,text=True)
    if probe.returncode or probe.stdout.split() != ["117","13","0"] or inventory(env,opts) != before:
        raise RuntimeError("Cleanup dry run or full rollback verification failed")
    write(output/"legacy-probe.json",{
        "rawHashMismatches":sum(d["raw_matches"] is not True for d in docs),
        "normalizedHashMismatches":sum(hashlib.sha256(d["normalized_content"].encode()).hexdigest()!=d["content_sha256"] for d in docs),
        "chunkHashMismatches":sum(hashlib.sha256(c["body"].encode()).hexdigest()!=c["body_sha256"] for c in chunks),
        "utf16OffsetMismatches":offset_errors,"chunksChecked":len(chunks),
        "candidateEditionUrlOverlap":len(allowed.intersection(texts)),
        "candidateRegistryUrlOverlap":sum(r["canonical_url"] in allowed for r in registries),
        "candidateBodyHashOverlap":sum(d["content_sha256"] in candidate_hashes for d in docs),
        "legacyChunksDeletedInProbe":117,"legacyEditionsDeletedInProbe":13,"rollbackRestoredInventory":True})


if __name__=="__main__":
    if not sys.argv[1:]:
        backup()
    elif sys.argv[1:] in (["--compare-source"], ["--compare-published-source"]):
        path = verified_backup(published=sys.argv[1] == "--compare-published-source")
        env, opts = source_connection()
        current = inventory(env, opts)
        if current != json.loads((path/"inventory.json").read_bytes()):
            raise SystemExit("Source inventory has changed; review and take a fresh consistent backup")
        checksums(current["history"])
        print("Verified original catalog, migration history and table digests against private backup")
    else:
        raise SystemExit("Use no arguments to back up, or --compare-source / --compare-published-source for read-only comparison")
