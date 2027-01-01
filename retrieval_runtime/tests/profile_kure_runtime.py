"""Start a disposable runtime with the usual runtime.py arguments and KURE_PROFILE_FILE set.

Call the metadata endpoint before measuring. Each completed query appends a JSON row.
Durations and process CPU are in nanoseconds, RSS in bytes. Constructor includes reload,
encode includes tokenization, and server time includes engine and response serialization.
Concurrent requests share process CPU and RSS. No query text or hit IDs are recorded.
"""
import functools
import json
import os
from pathlib import Path
import sys
import threading
import time
from unittest.mock import patch

import psutil

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import runtime

clock = time.perf_counter_ns
local = threading.local()


def timed(method, name):
    @functools.wraps(method)
    def measured(*args, **kwargs):
        row = getattr(local, "row", None)
        if row is None:
            return method(*args, **kwargs)
        start = clock()
        try:
            return method(*args, **kwargs)
        finally:
            end = clock()
            row[name] = row.get(name, 0) + end - start
            if name == "retrieve":
                local.retrieved = end
    return measured


class TimedLock:
    def __init__(self, lock, field="lockWait"):
        self.lock = lock
        self.field = field

    def __enter__(self):
        start = clock()
        self.lock.acquire()
        if getattr(local, "row", None) is not None:
            local.row[self.field] = clock() - start

    def __exit__(self, *exc):
        self.lock.release()


def main():
    output = Path(os.environ["KURE_PROFILE_FILE"])
    write_lock = threading.Lock()
    process = psutil.Process()
    launched = clock()

    def emit(row):
        with write_lock, output.open("a", encoding="utf8") as file:
            file.write(json.dumps(row) + "\n")

    class Server(runtime.ThreadingHTTPServer):
        def process_request(self, request, client_address):
            # Carry acceptance time to this socket's worker without retaining socket references.
            super().process_request(request, (client_address, clock()))

        def process_request_thread(self, request, tagged):
            client_address, accepted = tagged
            local.dispatch = clock() - accepted
            return super().process_request_thread(request, client_address)

    class Engine(runtime.RuntimeEngine):
        def __init__(self, *args, **kwargs):
            super().__init__(*args, **kwargs)
            self._encode_lock = TimedLock(self._encode_lock)
            if hasattr(self, "_search_lock"):
                self._search_lock = TimedLock(self._search_lock, "searchLockWait")
            self.profile_installed = False
            self.profile_lock = threading.Lock()

        def metadata(self):
            start = clock()
            meta = super().metadata()
            with self.profile_lock:
                if self.profile_installed or not meta["dependenciesAvailable"]:
                    return meta
                import importlib
                import torch
                from pylate import indexes, retrieve
                native = importlib.import_module("fast_plaid.search.fast_plaid")
                owner = type(self._model)
                for obj, method, label in (
                    (indexes.PLAID, "__init__", "constructor"),
                    (native, "_reload_index", "reload"),
                    (native.FastPlaid, "search", "nativeSearch"),
                    (owner, "tokenize", "tokenize"),
                    (owner, "encode", "encode"),
                    (retrieve.ColBERT, "retrieve", "retrieve"),
                ):
                    setattr(obj, method, timed(getattr(obj, method), label))
                self.profile_installed = True
                emit({"event": "ready", "startup": clock()-launched, "dependencies": clock()-start,
                      "rss": process.memory_info().rss, "torchThreads": torch.get_num_threads(),
                      "interopThreads": torch.get_num_interop_threads(), "cuda": torch.cuda.is_available()})
            return meta

        def query(self, payload):
            start = clock()
            local.retrieved = None
            result = super().query(payload)
            end = clock()
            local.row["engine"] = end-start
            if local.retrieved is not None:
                local.row["convert"] = end-local.retrieved
            return result

    class Handler(runtime.Handler):
        def do_POST(self):
            if not self.path.endswith("/query"):
                return super().do_POST()
            start, cpu = clock(), time.process_time_ns()
            row = local.row = {"event": "query", "dispatch": local.dispatch}
            try:
                super().do_POST()
            finally:
                row.update(server=clock()-start, cpu=time.process_time_ns()-cpu,
                           rss=process.memory_info().rss)
                local.row = None
                emit(row)

        def _send(self, status, payload):
            row = getattr(local, "row", None)
            if row is None:
                return super()._send(status, payload)
            row["status"] = int(status)
            start = clock()
            try:
                return super()._send(status, payload)
            finally:
                row["send"] = clock()-start

    with patch.multiple(runtime, ThreadingHTTPServer=Server, RuntimeEngine=Engine, Handler=Handler):
        runtime.main()


if __name__ == "__main__":
    main()
