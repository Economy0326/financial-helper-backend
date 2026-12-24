"""Run the offline ledger and recovery regression in two JVMs against one disposable PostgreSQL."""
from pathlib import Path
import os
import secrets
import socket
import subprocess
import tempfile

root = Path(__file__).resolve().parents[2]
env = {k:v for k,v in os.environ.items() if k.upper() in {
    "PATH","SYSTEMROOT","COMSPEC","TEMP","TMP","WINDIR","USERPROFILE","HOME","LOCALAPPDATA","APPDATA","PATHEXT",
    "PROGRAMFILES","PROGRAMDATA","JAVA_HOME","SYSTEMDRIVE","USERNAME","HOMEDRIVE","HOMEPATH","NUMBER_OF_PROCESSORS",
    "PROCESSOR_ARCHITECTURE","GRADLE_USER_HOME"}}
def run(*args, **kwargs):
    subprocess.run([str(v) for v in args], env=env, check=True, cwd=root, **kwargs)
with tempfile.TemporaryDirectory(prefix="responses-pg-") as directory:
    folder=Path(directory)
    data=folder/"data"
    login="count_fixture"
    name="fh_doc_"+secrets.token_hex(8)
    with socket.socket() as s:
        s.bind(("127.0.0.1",0))
        port=str(s.getsockname()[1])
    password=secrets.token_urlsafe(32)
    pw=folder/"pw"
    pw.write_text(password, encoding="ascii")
    run("initdb","-D",data,"--username",login,"--pwfile",pw,"-A","scram-sha-256","--encoding=UTF8","--no-locale",stdout=subprocess.DEVNULL)
    pw.unlink()
    run("pg_ctl","-D",data,"-l",folder/"pg.log","-o","-h 127.0.0.1 -p "+port,"-w","start",stdout=subprocess.DEVNULL)
    try:
        env["PGPASSWORD"]=password
        run("createdb","-h","127.0.0.1","-p",port,"-U",login,name)
        env.update(VERIFY_DB=name, VERIFY_DATA=str(data.resolve()), SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:"+port+"/"+name,
                   SPRING_DATASOURCE_USERNAME=login, SPRING_DATASOURCE_PASSWORD=password)
        suites=["CountedResponseCandidateTest","GuidanceDeadlineTest","GuidancePricingTest",
                "GuidanceMixedTransportTest","FinancialGuidanceTest","DocumentQualityTest"]
        run(root/"gradlew.bat","--offline","-I","scripts/evaluation/guidance-count.init.gradle",
            "countedLedgerWrite","countedLedgerRecover","test",*[a for suite in suites for a in ("--tests","*"+suite)])
    finally:
        run("pg_ctl","-D",data,"-m","fast","-w","stop",stdout=subprocess.DEVNULL)
