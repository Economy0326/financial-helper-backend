"""Build and exercise the sibling Frontend against the restored local Backend only."""
import os
from pathlib import Path
import shutil
import subprocess
import time
import urllib.request
from urllib.parse import urlsplit
import zipfile


def check_frontend(base, frontend):
    api = (base / "backend-url").read_text().rstrip("/")
    origin = (base / "frontend-origin").read_text()
    for url in (origin, api):
        parts = urlsplit(url)
        if parts.scheme != "http" or parts.hostname != "127.0.0.1" or parts.port in (None, 8080, 3000):
            raise RuntimeError("Expected a disposable loopback origin")
    work = base / "frontend"
    work.mkdir()
    for name in ("src", "public", "tests"):
        shutil.copytree(frontend / name, work / name)
    for name in ("package.json", "package-lock.json", "tsconfig.json", "eslint.config.mjs", "next.config.ts", "postcss.config.mjs"):
        shutil.copyfile(frontend / name, work / name)
    env = {key: value for key, value in os.environ.items() if key.upper() in {
        "PATH", "TEMP", "TMP", "WINDIR", "SYSTEMROOT", "SYSTEMDRIVE", "COMSPEC", "USERPROFILE",
        "APPDATA", "LOCALAPPDATA", "PROGRAMFILES", "HOMEDRIVE", "HOMEPATH", "PATHEXT", "NUMBER_OF_PROCESSORS"}}
    env.update(NEXT_PUBLIC_API_BASE_URL=api, NEXT_TELEMETRY_DISABLED="1")
    modules = work / "node_modules"
    def run(args):
        subprocess.run(args, cwd=work, env=env, timeout=300, check=True)
    run(["node", "-e", "require('fs').symlinkSync(process.argv[1], 'node_modules', 'junction')", str(frontend/"node_modules")])
    try:
        npm = shutil.which("npm.cmd")
        run([npm, "test"])
        run([npm, "run", "lint"])
        run([npm, "run", "build", "--", "--webpack"])
        with zipfile.ZipFile(next((Path.home()/".gradle/caches/modules-2/files-2.1/com.microsoft.playwright/driver/1.64.0").glob("*/*.jar"))) as jar:
            for name in jar.namelist():
                if name.startswith("driver/package/"):
                    jar.extract(name, base)
        with subprocess.Popen(["node", str(modules/"next/dist/bin/next"), "start", "-H", "127.0.0.1", "-p", str(urlsplit(origin).port)],
                              cwd=work, env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) as server:
            try:
                for _ in range(90):
                    if server.poll() is not None:
                        raise RuntimeError("Restored frontend exited")
                    try:
                        with urllib.request.urlopen(origin, timeout=2) as response:
                            if response.status == 200:
                                break
                    except OSError:
                        time.sleep(.3)
                else:
                    raise TimeoutError("Restored frontend startup")
                run(["node", str(Path(__file__).with_name("published_frontend.cjs")), str(base/"driver/package"), origin, api])
            finally:
                server.terminate()
    finally:
        # Remove the disposable Windows junction itself. Never traverse the dependency store.
        if modules.is_junction():
            modules.rmdir()
