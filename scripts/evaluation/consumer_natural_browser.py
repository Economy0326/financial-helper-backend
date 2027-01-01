"""Run the representative browser replay against an already built frozen Frontend.
No production origin, API key or login cookie is used.
"""
import argparse
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import time
import urllib.request
import zipfile

def run(frontend, frozen, results, queue=None, print_saved=False):
    with socket.socket() as s:
        s.bind(("127.0.0.1",0))
        port=s.getsockname()[1]
    base=f"http://127.0.0.1:{port}"
    env={k:v for k,v in os.environ.items() if k.upper() in {
        "PATH","TEMP","TMP","WINDIR","SYSTEMROOT","USERPROFILE","LOCALAPPDATA","APPDATA",
        "SYSTEMDRIVE","COMSPEC","PROGRAMFILES","HOMEDRIVE","HOMEPATH","PATHEXT"}}
    env["NEXT_TELEMETRY_DISABLED"]="1"
    with tempfile.TemporaryDirectory(prefix="fh-search-ui-") as temp:
        jar=next((Path.home()/".gradle/caches/modules-2/files-2.1/com.microsoft.playwright/driver/1.64.0").glob("*/*.jar"))
        with zipfile.ZipFile(jar) as z:
            for n in z.namelist():
                if n.startswith("driver/package/"):
                    z.extract(n,temp)
        server=subprocess.Popen(["node",str(frontend/"node_modules/next/dist/bin/next"),"start","-H","127.0.0.1","-p",str(port)],
            cwd=frozen,env=env,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        try:
            for _ in range(100):
                if server.poll() is not None: raise RuntimeError("Frozen frontend exited")
                try:
                    with urllib.request.urlopen(base+"/official-search",timeout=2) as r:
                        if r.status==200: break
                except OSError: time.sleep(.3)
            script = "consumer-paired-print.cjs" if print_saved else "consumer-natural-browser.cjs"
            args = [str(Path(temp)/"driver/package"), base, str(results)]
            if not print_saved:
                if not queue:
                    raise ValueError("Public search replay needs a question queue")
                args.append(str(queue))
            subprocess.run(["node", str(Path(__file__).with_name(script)), *args],env=env,check=True,timeout=300)
        finally:
            if server.poll() is None:
                server.terminate()
                server.wait(20)

if __name__=="__main__":
    parser=argparse.ArgumentParser()
    for name in ("frontend","frozen","results"):
        parser.add_argument(name,type=lambda v:Path(v).resolve())
    parser.add_argument("queue",nargs="?",type=lambda v:Path(v).resolve())
    parser.add_argument("--print-saved", action="store_true")
    run(**vars(parser.parse_args()))
