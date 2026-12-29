"""Read-only corpus checks on the named local verification stack. No model calls."""
import http.cookiejar
import json
import os
import re
import subprocess
import urllib.request
from pathlib import Path

from db_rehearsal import verified_backup


def main():
    saved = verified_backup(published=True)
    receipt = json.loads((saved / "receipt.json").read_bytes())
    generation = receipt["index"]["generation"]
    inventory = json.loads((saved / "inventory.json").read_bytes())
    counts = {row["name"]: row["n"] for row in inventory["tables"]}
    project = os.environ.get("FH_CHECK_PROJECT", "fh-v83-verify")
    if project not in ("fh-v83-verify", "fh-local-rehearsal"):
        raise ValueError("Use the dedicated verification project")
    evaluation = Path(__file__).resolve().parents[1] / "evaluation"
    expected_urls = set(re.findall(r"^\|\[[^\]]+\]\((https://[^)]+)\)[^\n]*?\|후보\|",
                                   (evaluation/"consumer-registration-readiness.md").read_text(encoding="utf8"), re.M))
    if len(expected_urls) != 8:
        raise ValueError("Unexpected original cohort")
    published = json.loads((evaluation/"local-corpus-publication-results.json").read_bytes())["publication"]
    if generation == published["activeGeneration"]:
        expected_urls.add(published["url"])
    docker = ["docker", "--context", "desktop-linux"]
    for service in ("db", "backend", "kure", "frontend"):
        state = subprocess.check_output(docker + ["inspect", "--format",
            '{{index .Config.Labels "com.docker.compose.project"}} {{.State.Health.Status}}',
            f"{project}-{service}-1"], text=True).strip()
        if state != f"{project} healthy":
            raise RuntimeError(f"{service} has unexpected health or owner")
    def sql(statement):
        return subprocess.check_output(docker + ["exec", f"{project}-db-1",
            "psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-U", "fh_verify", "-d", "fh_verify_published",
            "-c", statement], text=True).strip()
    if sql("""select (select count(*) from flyway_schema_history where success),
             (select count(*) from source_document),(select count(*) from source_chunk),
             (select count(*) from document_search_member where index_id=active_id),active_id
             from document_search_pointer where singleton""") != "|".join(map(str, [
                 len(inventory["history"]), counts["source_document"], counts["source_chunk"],
                 receipt["index"]["members"], generation])):
        raise RuntimeError("Restored corpus or history mismatch")
    files = receipt["index"]["files"]
    folder = "/var/lib/kure/retrieval-indexes/" + generation + "/"

    def verify_index():
        output = subprocess.check_output(docker + ["exec", f"{project}-kure-1",
            "sha256sum", *[folder + filename for filename in files]], text=True)
        for line in output.splitlines():
            digest, path = line.split("  ", 1)
            name = path.removeprefix(folder)
            if digest != files[name]["sha256"]:
                raise RuntimeError(f"Mounted index differs from archive: {name}")

    verify_index()
    browser = urllib.request.build_opener(urllib.request.ProxyHandler({}),
        urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
    with browser.open("http://localhost:18080/health/readiness", timeout=30) as response:
        readiness = json.load(response)
    if (readiness["status"] != "READY" or readiness["dependencies"]["kure"] != "READY"
            or readiness["dependencies"]["openai"] != "DISABLED"):
        raise RuntimeError("Expected a ready search runtime with AI disabled")

    api = "http://localhost:18080/api/v1/"
    def documents(guidance):
        result = {}
        for page in range(10):
            with browser.open(api + f"official-documents?forGuidance={guidance}&page={page}", timeout=15) as response:
                body = json.load(response)
            result.update((row["url"], row["title"]) for row in body["documents"])
            if not body["hasNext"]:
                return result
        raise RuntimeError("Unexpected number of pages")
    public = documents("false")
    if set(public) != expected_urls or public != documents("true"):
        raise RuntimeError("Publication scope mismatch")
    with browser.open(api+"session", timeout=10) as response:
        csrf = response.headers["X-XSRF-TOKEN"]
    if not csrf:
        raise RuntimeError("Session bootstrap did not provide a CSRF token")
    for url, title in public.items():
        request = urllib.request.Request(api+"official-documents/search",
            data=json.dumps({"question":title}).encode(), headers={"Content-Type":"application/json", "X-XSRF-TOKEN":csrf})
        with browser.open(request, timeout=150) as response:
            if not any(row["document"]["url"] == url and row["excerpts"] for row in json.load(response)):
                raise RuntimeError("Title search failed")
    with browser.open("http://localhost:13000/official-documents", timeout=10) as response:
        if response.status != 200:
            raise RuntimeError("Frontend unavailable")
    verify_index()
    print(f"VERIFIED Compose V83, {counts['source_document']} editions, {counts['source_chunk']} chunks, "
          f"{len(public)} title searches, {receipt['index']['members']} index members, "
          f"{len(files)} index files and Frontend")


if __name__ == "__main__":
    main()
