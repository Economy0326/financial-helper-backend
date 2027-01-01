"""Export only a clean versioned installation; verify the baseline on disposable databases."""
import json
import os
import re
import subprocess
import difflib

from db_rehearsal import MIGRATIONS, checksums, creation_options, inventory, normalize_literal_arrays, query, quoted, write


SEED_TABLES = ("official_source_domain", "source_registry", "document_search_pointer", "guidance_budget_policy")


def application_ddl(env, opts):
    dump = subprocess.check_output([
        "pg_dump", "-w", "--schema-only", "--no-owner", "--no-acl", "--no-comments",
        "--schema=public", "--exclude-table=public.flyway_schema_history", *opts
    ], env=env).replace(b"\r\r\n", b"\r\n").decode("utf8").replace("\r\n","\n")
    # Keep object definitions only. pg_dump session/psql commands do not belong in a Flyway transaction.
    sections = re.split(r"^-- Name: .*?; Type: ([^;]+); Schema: [^\n]*\n--\n", dump, flags=re.M)
    definitions = []
    for kind, content in zip(sections[1::2], sections[2::2]):
        if kind == "SCHEMA":
            continue
        if kind not in {"TABLE", "VIEW", "FUNCTION", "SEQUENCE", "CONSTRAINT", "INDEX",
                        "TRIGGER", "FK CONSTRAINT", "DEFAULT", "SEQUENCE OWNED BY"}:
            raise ValueError("Unreviewed object type: " + kind)
        lines = [line for line in content.splitlines()
                 if not line.startswith(("--", "\\unrestrict ", "SET default_tablespace =", "SET default_table_access_method ="))]
        definitions.append("\n".join(lines).strip().replace("public.", '"${flyway:defaultSchema}".'))
    if not definitions or not any("CREATE TABLE" in d for d in definitions):
        raise RuntimeError("Missing application schema")
    return "\n\n".join(definitions)


def seed_inserts(env, opts):
    inv = inventory(env, opts)
    populated = {t["name"] for t in inv["tables"] if t["n"] and t["name"] != "flyway_schema_history"}
    if populated != set(SEED_TABLES):
        raise RuntimeError("Unexpected clean-install seed tables; inspect before export")
    result = []
    for table in SEED_TABLES:
        cols = [c["column_name"] for c in inv["columns"] if c["table_name"] == table
                and c["column_name"] not in ("created_at", "updated_at")]
        values = " || ',' || ".join("quote_nullable("+quoted(c)+")" for c in cols)
        items = query(env, opts, "select '(' || "+values+" || ')' from "+quoted(table)+" order by 1")
        result.append("INSERT INTO "+quoted(table)+" ("+", ".join(map(quoted,cols))+") VALUES\n"+
                      ",\n".join(items.splitlines())+";")
    return "\n\n".join(result)


def verify(mode, reference, upgraded, saved, env, opts, cp, output, run):
    ref = [*opts, "-d", reference]
    if query(env,ref,"select string_agg(version,',' order by installed_rank) from flyway_schema_history") != ",".join(
            str(i) for i in range(1,84)):
        raise RuntimeError("B83 export requires a pristine complete V1..V83 installation")
    header = '-- Clean V83 install. V1..V83 remain authoritative for existing installations.\nSET LOCAL search_path TO "${flyway:defaultSchema}", pg_catalog;\n\n'
    expected = header + application_ddl(env, ref) + "\n\n" + seed_inserts(env, ref) + "\n"
    if mode == "--baseline-export":
        path = output/"B83__baseline_schema.sql"
        path.write_text(expected, encoding="utf8")
        print("Verified clean reference; generated candidate:", path, flush=True)
        return
    # The packaged SQL can be compared to the reviewed, regenerated clean-install artifact.
    if (MIGRATIONS/"B83__baseline_schema.sql").read_text(encoding="utf8") != expected:
        raise RuntimeError("Checked-in baseline differs from a clean export")
    owner = json.loads((saved/"receipt.json").read_bytes())["source"]["owner"]
    baseline = "fh_doc_"+os.urandom(8).hex()
    run("createdb", *opts, *creation_options(saved), "--owner", owner, baseline)
    def migrate(db, smoke=False):
        result = subprocess.run(["java","-Xmx384m","-XX:ActiveProcessorCount=2","-cp",cp,"com.financialhelper.retrieval.RestoreMigrationCheck",
                                 *(["smoke"] if smoke else [])],
                                env=env | {"VERIFY_DB":db,"VERIFY_DATABASE_OWNER":owner,
                                "SPRING_DATASOURCE_URL":f"jdbc:postgresql://127.0.0.1:{opts[3]}/{db}"},
                                capture_output=True, timeout=100)
        if result.returncode:
            diagnostics = result.stdout+result.stderr
            causes = re.findall(rb"[\w.$]+(?:Exception|Error)\b",diagnostics)
            config_keys = re.findall(rb"placeholder '([\w.-]+)'|Property: ([\w.-]+)",diagnostics)
            print("Test configuration keys:",config_keys,"JVM exit:",result.returncode,"smoke:",smoke,flush=True)
            raise RuntimeError("Flyway or Backend smoke failed for "+db+" ("+
                               ", ".join(c.decode("ascii") for c in dict.fromkeys(causes))+")")
        return re.search(rb"VERIFIED migrations applied (\d+)",result.stdout)[1]
    if migrate(baseline) != b"1":
        raise RuntimeError("Expected one baseline migration")
    dest = [*opts,"-d",baseline]
    if query(env,dest,"select script from flyway_schema_history order by installed_rank") != "B83__baseline_schema.sql":
        raise RuntimeError("Unexpected baseline history")
    actual_ddl = normalize_literal_arrays(application_ddl(env,dest))
    reference_ddl = normalize_literal_arrays(application_ddl(env,ref))
    if actual_ddl != reference_ddl:
        (output/"clean-install.diff").write_text("\n".join(difflib.unified_diff(
            reference_ddl.splitlines(), actual_ddl.splitlines(), fromfile="versioned", tofile="baseline")),encoding="utf8")
        raise RuntimeError("Baseline definitions differ")
    if seed_inserts(env,dest) != seed_inserts(env,ref):
        raise RuntimeError("Baseline seed values differ")
    ext = "select extname||':'||extversion from pg_extension order by extname"
    for db in (reference, upgraded, baseline):
        target = [*opts,"-d",db]
        if query(env,target,ext) != query(env,ref,ext):
            raise RuntimeError("Extension mismatch")
        before = inventory(env,target)
        if checksums(before["history"]):
            raise RuntimeError("Missing migration")
        if migrate(db) != b"0" or before != inventory(env,target):
            raise RuntimeError("Repeated migrate changed catalog, data, sequences or history")
        print("VERIFIED complete inventory unchanged after repeated migration:",db,flush=True)
        if migrate(db, smoke=True) != b"0":
            raise RuntimeError("Unexpected migration on application startup")
    write(output/"baseline-check.json",{"versionedInstall":83,"restoredUpgrade":[79,80,81,82,83],
            "freshBaseline":1,"noopMigrate":[0,0,0],"backendSmokePassed":3,
            "schemaAndSeedsEqual":True,"extensionsEqual":True})
    print("VERIFIED baseline definitions, seeds, no replay on existing history and three Backend startups",flush=True)
