"""Offline-only applicability review experiment. The socket binds to loopback and has no upstream."""
import hashlib
import copy
import http.client
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
from pathlib import Path
from threading import Thread

from consumer_generation_candidate import DIRECTORY, FREEZE


RULE = (
    "각 주장의 인용이 그 내용을 지지하고 질문의 상황에도 적용되는지 확인한다. 대상·발생 조건·예외·적용 시점을 "
    "질문과 선택에서 확인된 사실과 대조한다. 다른 상황의 규정을 빌려 단정하면 거절한다. 적용 여부가 확인되지 "
    "않아도 확인한 범위만 설명하거나 조건부로 구분한 답은 허용한다."
)


def candidate_prompt():
    original = json.loads(FREEZE.read_bytes())["prompts"]["review"]
    anchor = "인용이 주장을 지지하는지 확인한다."
    if original.count(anchor) != 1:
        raise ValueError("Frozen review changed")
    return original.replace(anchor, RULE)


def test_pair(source, expected_hash):
    raw = source.read_bytes()
    assert hashlib.sha256(raw).hexdigest() == expected_hash
    request = json.loads(raw)
    assert request["messages"][0]["content"] == json.loads(FREEZE.read_bytes())["prompts"]["review"]
    assert request["reasoning_effort"] == "low" and request["max_completion_tokens"] == 800
    request["messages"][0]["content"] = candidate_prompt()
    changed = json.dumps(request, ensure_ascii=False, separators=(",", ":")).encode()
    expected = request["messages"][1]
    assert len(changed) + 128 <= 18_000 and expected == json.loads(raw)["messages"][1]
    invalid = []
    for field in ("passages", "draft"):
        altered = copy.deepcopy(request)
        payload = json.loads(expected["content"])
        if field == "passages":
            payload[field] = list(reversed(payload[field]))
        else:
            payload[field]["blocks"] = []
        altered["messages"][1]["content"] = json.dumps(payload, ensure_ascii=False, separators=(",", ":"))
        assert json.loads(expected["content"])[field] != payload[field]
        invalid.append(json.dumps(altered, ensure_ascii=False, separators=(",", ":")).encode())

    class Receiver(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_POST(self):
            received = self.rfile.read(int(self.headers["Content-Length"]))
            self.send_response(204 if received == changed and self.path == "/fixture" else 400)
            self.end_headers()

    with HTTPServer(("127.0.0.1", 0), Receiver) as server:
        worker = Thread(target=server.serve_forever, daemon=True)
        worker.start()
        try:
            for body, status in [(changed, 204), (raw, 400), *((v, 400) for v in invalid)]:
                conn = http.client.HTTPConnection(*server.server_address, timeout=3)
                try:
                    conn.request("POST", "/fixture", body)
                    assert conn.getresponse().status == status
                finally:
                    conn.close()
        finally:
            server.shutdown()
            worker.join()
    return {"baselineBytes":len(raw), "candidateBytes":len(changed),
            "candidateReservation":len(changed)+128, "wireSha256":hashlib.sha256(changed).hexdigest()}


if __name__ == "__main__":
    root = DIRECTORY.parents[1] / "build/reports"
    for segment, attempt in (("remaining", 11), ("closeout", 39), ("closeout", 38), ("closeout", 46)):
        section = f"consumer-generation-{segment}"
        result = json.loads((DIRECTORY / (section+"-results.json")).read_bytes())["resumed"]
        receipt = next(c for c in result["calls"] if c["attempt"] == attempt)
        print(segment, attempt, test_pair(root/section/"consumer-generation-v1"/f"request-{attempt}.json",
                                 receipt["requestSha256"]))
