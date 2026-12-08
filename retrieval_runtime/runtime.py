"""KURE-v2 모델과 세대별 PLAID 인덱스를 제공하는 내부 HTTP 서버."""

from __future__ import annotations

import argparse
import gc
import hashlib
import json
import os
import shutil
import pickle
import threading
import uuid
from contextlib import nullcontext
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

RUNTIME_VERSION = "kure-runtime-foundation-v1"
MODEL_IDENTIFIER = "nlpai-lab/KURE-v2"
MODEL_REVISION = "3431f86d399d666083890dbb882aced6708873bc"
TOKENIZER_IDENTIFIER = MODEL_IDENTIFIER
TOKENIZER_REVISION = MODEL_REVISION
TOKEN_VECTOR_DIMENSION = 128
MAX_DOCUMENT_TOKENS = 8192
QUERY_LENGTH = 64
QUERY_EXPANSION = True
INSTRUCTION_PREFIXES = False
INDEX_BACKEND = "PLAID"
DEFAULT_BATCH_SIZE = 32


class _IdMapReader(pickle.Unpickler):
    def find_class(self, module, name):
        raise ContractError("unexpected type in PLAID ID map")


def _document_id_maps(directory, ids):
    """Check both persisted PyLate ID maps against the requested external UUIDs."""
    index = directory / "index"
    files = [index / f for f in ("documents_ids_to_plaid_ids.pkl", "plaid_ids_to_documents_ids.pkl")]
    with files[0].open("rb") as f:
        forward = _IdMapReader(f).load()
    with files[1].open("rb") as f:
        reverse = _IdMapReader(f).load()
    if (set(forward) != set(ids) or len(ids) != len(reverse)
            or set(reverse) != set(range(len(ids))) or any(reverse.get(i) != k for k, i in forward.items())):
        raise ContractError("PLAID ID maps disagree with the document corpus")
    return [hashlib.sha256(f.read_bytes()).hexdigest() for f in files]


class ContractError(ValueError):
    pass


def _require_equal(payload: dict[str, Any], key: str, expected: Any) -> None:
    if payload.get(key) != expected:
        raise ContractError(f"{key} does not match the pinned KURE-v2 contract")


def _validate_build(payload: dict[str, Any]) -> tuple[uuid.UUID, list[dict[str, str]]]:
    try:
        generation_id = uuid.UUID(str(payload["generationId"]))
    except (KeyError, ValueError, TypeError) as exc:
        raise ContractError("generationId must be a UUID") from exc

    for key, expected in (
        ("modelIdentifier", MODEL_IDENTIFIER),
        ("modelRevision", MODEL_REVISION),
        ("tokenizerIdentifier", TOKENIZER_IDENTIFIER),
        ("tokenizerRevision", TOKENIZER_REVISION),
    ):
        _require_equal(payload, key, expected)
    if not isinstance(payload.get("generationKey"), str) or not payload["generationKey"].strip():
        raise ContractError("generationKey is required")
    if not payload.get("chunkConfigVersion"):
        raise ContractError("chunkConfigVersion is required")
    snapshot = payload.get("corpusSnapshotSha256")
    if not isinstance(snapshot, str) or len(snapshot) != 64:
        raise ContractError("corpusSnapshotSha256 must be a SHA-256 value")
    try:
        int(snapshot, 16)
    except ValueError as exc:
        raise ContractError("corpusSnapshotSha256 must be hexadecimal") from exc
    try:
        encoding = json.loads(payload.get("encodingConfigJson", "{}"))
        index = json.loads(payload.get("indexConfigJson", "{}"))
    except (TypeError, json.JSONDecodeError) as exc:
        raise ContractError("encodingConfigJson and indexConfigJson must be JSON objects") from exc
    if (
        not isinstance(encoding, dict)
        or encoding.get("queryLength") != QUERY_LENGTH
        or encoding.get("documentMaxTokens") != MAX_DOCUMENT_TOKENS
        or encoding.get("doQueryExpansion") is not QUERY_EXPANSION
        or encoding.get("queryPrefix", "x") != ""
        or encoding.get("documentPrefix", "x") != ""
        or not isinstance(index, dict)
        or index.get("backend") != INDEX_BACKEND
        or index.get("nbits") != 4
        or index.get("seed") != 42
        or index.get("useFast") is not True
        or index.get("useTriton") is not False
    ):
        raise ContractError("encoding/index configuration does not match the pinned KURE-v2 contract")

    documents = payload.get("documents")
    if not isinstance(documents, list) or not documents:
        raise ContractError("documents must be a non-empty list")
    seen: set[str] = set()
    normalized: list[dict[str, str]] = []
    for document in documents:
        if not isinstance(document, dict):
            raise ContractError("each document must be an object")
        try:
            document_id = str(uuid.UUID(str(document["id"])))
            text = document["text"]
        except (KeyError, ValueError, TypeError) as exc:
            raise ContractError("each document needs a UUID id and text") from exc
        if document_id in seen or not isinstance(text, str) or not text.strip():
            raise ContractError("document ids must be unique and text nonblank")
        seen.add(document_id)
        normalized.append({"id": document_id, "text": text})
    return generation_id, normalized


class RuntimeEngine:
    def __init__(self, index_root: Path, batch_size: int = DEFAULT_BATCH_SIZE) -> None:
        self.index_root = index_root
        self.batch_size = batch_size
        self._model: Any = None
        self._tokenizer: Any = None
        self._dependency_error: str | None = None
        self._dependency_lock = threading.Lock()
        # PyLate changes the shared transformer's max_seq_length for query vs document.
        self._encode_lock = threading.Lock()
        # Only one immutable document generation is retained. Native searches and
        # replacement share this lock; model encoding keeps its separate lock.
        self._search_lock = threading.Lock()
        self._document_searcher: tuple[Path, dict, Any] | None = None

    def metadata(self) -> dict[str, Any]:
        self._load_dependencies()
        return {
            "runtimeVersion": RUNTIME_VERSION,
            "dependenciesAvailable": self._dependency_error is None,
            "modelIdentifier": MODEL_IDENTIFIER,
            "modelRevision": MODEL_REVISION,
            "tokenizerIdentifier": TOKENIZER_IDENTIFIER,
            "tokenizerRevision": TOKENIZER_REVISION,
            "tokenVectorDimension": TOKEN_VECTOR_DIMENSION,
            "maxDocumentTokens": MAX_DOCUMENT_TOKENS,
            "queryLength": QUERY_LENGTH,
            "queryExpansion": QUERY_EXPANSION,
            "instructionPrefixes": INSTRUCTION_PREFIXES,
            "indexBackend": INDEX_BACKEND,
            "pylateVersion": self._package_version("pylate"),
            "fastPlaidVersion": self._package_version("fast-plaid"),
        }

    def tokenize(self, text: str) -> int:
        self._load_dependencies(require_runtime=True)
        encoded = self._tokenizer(
            text,
            add_special_tokens=True,
            truncation=False,
            return_attention_mask=False,
        )
        tokens = encoded["input_ids"]
        count = len(tokens)
        if count > MAX_DOCUMENT_TOKENS:
            raise ContractError("document exceeds maxDocumentTokens")
        return count

    def build(self, payload: dict[str, Any]) -> dict[str, Any]:
        generation_id, documents = _validate_build(payload)
        self._load_dependencies(require_runtime=True)
        self.index_root.mkdir(parents=True, exist_ok=True)
        final_dir = self.index_root / str(generation_id)
        manifest_path = final_dir / "manifest.json"
        if manifest_path.exists():
            manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
            existing_ids = manifest.get("documentIds", [])
            requested_ids = [doc["id"] for doc in documents]
            # 순서가 달라도 동일한 코퍼스 해시와 문서 집합이면 같은 인덱스다.
            matches_definition = (
                manifest.get("corpusSnapshotSha256")
                == payload["corpusSnapshotSha256"]
                and len(existing_ids) == len(requested_ids)
                and set(existing_ids) == set(requested_ids)
            )
            if matches_definition:
                if self._artifact_is_ready(final_dir, manifest):
                    return {"generationId": str(generation_id), "readyDocumentIds": requested_ids, "indexMetadata": manifest}
                # 중단된 빌드의 불완전한 파일은 준비된 인덱스로 취급하지 않는다.
                with self._search_lock:
                    self._release_document_searcher(final_dir)
                    shutil.rmtree(final_dir)
            else:
                raise ContractError("generation artifact already exists with a different definition")

        texts = [doc["text"] for doc in documents]
        counts = [self.tokenize(text) for text in texts]
        staging = self.index_root / f".{generation_id}.staging"
        if staging.exists():
            shutil.rmtree(staging)
        staging.mkdir(parents=True)
        index = None
        try:
            ownership = staging / "document-build.json"
            if payload["chunkConfigVersion"] in ("document-html-v1", "document-text-v2"):
                # Identify an interrupted staging directory before PLAID writes its first file.
                ownership.write_text(json.dumps({
                    "generationId": str(generation_id), "chunkConfigVersion": payload["chunkConfigVersion"],
                    "corpusSnapshotSha256": payload["corpusSnapshotSha256"],
                }), encoding="utf-8")
            from pylate import indexes

            index = indexes.PLAID(
                index_folder=str(staging),
                index_name="index",
                override=True,
                nbits=4,
                seed=42,
                use_fast=True,
                use_triton=False,
                show_progress=False,
                device=os.getenv("KURE_DEVICE", "cpu"),
            )
            embeddings = []
            for start in range(0, len(texts), self.batch_size):
                batch = texts[start:start + self.batch_size]
                with self._encode_lock:
                    if payload["chunkConfigVersion"] in ("document-html-v1", "document-text-v2"):
                        actual = self._model.tokenize(batch, is_query=False)["attention_mask"].sum(dim=1).tolist()
                        if actual != counts[start:start + len(batch)]:
                            raise ContractError("document encoder token count mismatch")
                    embeddings.extend(self._model.encode(batch, is_query=False,
                            batch_size=self.batch_size, show_progress_bar=False))
            index.add_documents(
                documents_ids=[doc["id"] for doc in documents],
                documents_embeddings=embeddings,
            )
            metadata = {
                "runtimeVersion": RUNTIME_VERSION,
                "generationId": str(generation_id),
                "documentIds": [doc["id"] for doc in documents],
                "documentCount": len(documents),
                "modelIdentifier": MODEL_IDENTIFIER,
                "modelRevision": MODEL_REVISION,
                "tokenizerIdentifier": TOKENIZER_IDENTIFIER,
                "tokenizerRevision": TOKENIZER_REVISION,
                "chunkConfigVersion": payload["chunkConfigVersion"],
                "corpusSnapshotSha256": payload["corpusSnapshotSha256"],
                "indexBackend": INDEX_BACKEND,
                "indexNbits": 4,
                "indexSeed": 42,
                "indexUseFast": True,
                "indexUseTriton": False,
                "tokenVectorDimension": TOKEN_VECTOR_DIMENSION,
                "maxDocumentTokens": MAX_DOCUMENT_TOKENS,
                "queryLength": QUERY_LENGTH,
                "queryExpansion": QUERY_EXPANSION,
                "instructionPrefixes": INSTRUCTION_PREFIXES,
            }
            if payload["chunkConfigVersion"] in ("document-html-v1", "document-text-v2"):
                metadata["idMapHashes"] = _document_id_maps(staging, metadata["documentIds"])
            (staging / "manifest.json").write_text(
                json.dumps(metadata, ensure_ascii=False, sort_keys=True),
                encoding="utf-8",
            )
            if payload["chunkConfigVersion"] in ("document-html-v1", "document-text-v2"):
                ownership.unlink()
            # Windows에서는 메모리 매핑을 닫아야 디렉터리를 교체할 수 있다.
            close = getattr(getattr(index, "_index", None), "close", None)
            if callable(close):
                close()
            del index
            gc.collect()
            with self._search_lock:
                self._release_document_searcher(final_dir)
                staging.replace(final_dir)
            return {
                "generationId": str(generation_id),
                "readyDocumentIds": metadata["documentIds"],
                "indexMetadata": metadata,
            }
        except Exception:
            close = getattr(getattr(index, "_index", None), "close", None)
            if callable(close):
                close()
            del index
            gc.collect()
            if staging.exists():
                shutil.rmtree(staging)
            raise

    @staticmethod
    def _artifact_is_ready(final_dir: Path, manifest: dict[str, Any]) -> bool:
        """디스크 로더에 필요한 인덱스 파일을 확인한다."""
        index_path = final_dir / "index" / "fast_plaid_index"
        required = {
            "metadata.json",
            "centroids.npy",
            "avg_residual.npy",
            "bucket_cutoffs.npy",
            "bucket_weights.npy",
            "merged_codes.npy",
            "merged_residuals.npy",
        }
        if not index_path.is_dir() or any(not (index_path / name).is_file() for name in required):
            return False
        try:
            index_metadata = json.loads((index_path / "metadata.json").read_text(encoding="utf-8"))
            num_chunks = int(index_metadata["num_chunks"])
            document_count = int(index_metadata["num_documents"])
        except (KeyError, TypeError, ValueError, OSError, json.JSONDecodeError):
            return False
        if num_chunks < 1 or document_count != int(manifest.get("documentCount", -1)):
            return False
        if manifest.get("chunkConfigVersion") in ("document-html-v1", "document-text-v2"):
            if _document_id_maps(final_dir, manifest["documentIds"]) != manifest.get("idMapHashes"):
                return False
        return all((index_path / f"doclens.{chunk}.json").is_file() for chunk in range(num_chunks))

    def readiness(self, generation_id: uuid.UUID) -> dict[str, Any]:
        manifest_path = self.index_root / str(generation_id) / "manifest.json"
        if not manifest_path.exists():
            raise FileNotFoundError(str(generation_id))
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        return {
            "generationId": str(generation_id),
            "ready": self._artifact_is_ready(manifest_path.parent, manifest),
            "documentCount": int(manifest.get("documentCount", 0)),
            "indexMetadataJson": json.dumps(manifest, ensure_ascii=False, sort_keys=True),
        }

    def query(
        self,
        payload: dict[str, Any],
    ) -> dict[str, Any]:
        """JVM이 지정한 세대와 허용된 근거 식별자 범위에서 검색한다."""
        try:
            generation_id = uuid.UUID(str(payload["generationId"]))
        except (KeyError, ValueError, TypeError) as exc:
            raise ContractError("generationId must be a UUID") from exc
        query = payload.get("query")
        if not isinstance(query, str) or not query.strip():
            raise ContractError("query must be nonblank")
        try:
            top_k = int(payload.get("topK", 10))
        except (TypeError, ValueError) as exc:
            raise ContractError("topK must be an integer") from exc
        if top_k < 1 or top_k > 100:
            raise ContractError("topK must be between 1 and 100")
        subset = payload.get("subset")
        if subset is not None:
            if not isinstance(subset, list):
                raise ContractError("subset must be a list of UUIDs")
            normalized_subset = []
            for item in subset:
                try:
                    normalized_subset.append(str(uuid.UUID(str(item))))
                except (ValueError, TypeError) as exc:
                    raise ContractError("subset must contain UUIDs") from exc
            subset = normalized_subset
        self._load_dependencies(require_runtime=True)
        index_folder = self.index_root / str(generation_id)
        manifest_path = index_folder / "manifest.json"
        if not manifest_path.exists():
            raise FileNotFoundError(str(generation_id))
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        if manifest.get("generationId") != str(generation_id):
            raise ContractError("generation manifest does not match request")
        if any(
            manifest.get(key) != expected
            for key, expected in (
                ("modelIdentifier", MODEL_IDENTIFIER),
                ("modelRevision", MODEL_REVISION),
                ("tokenizerIdentifier", TOKENIZER_IDENTIFIER),
                ("tokenizerRevision", TOKENIZER_REVISION),
            )
        ):
            raise ContractError("generation representation does not match runtime")
        manifest_ids = {
            str(uuid.UUID(str(item)))
            for item in manifest.get("documentIds", [])
        }
        if subset is not None and not set(subset).issubset(manifest_ids):
            raise ContractError("subset contains a document outside the generation")
        from pylate import indexes, retrieve

        with self._encode_lock:
            query_embeddings = self._model.encode([query.strip()], is_query=True, batch_size=1,
                                                  show_progress_bar=False)
        document_index = manifest.get("chunkConfigVersion") in ("document-html-v1", "document-text-v2")
        with self._search_lock if document_index else nullcontext():
            cached = self._document_searcher if document_index else None
            if document_index:
                if json.loads(manifest_path.read_text(encoding="utf-8")) != manifest:
                    raise ContractError("generation changed during query")
                if not self._artifact_is_ready(index_folder, manifest):
                    raise ContractError("generation artifact is incomplete")
            reuse = cached is not None and cached[0] == index_folder and cached[1] == manifest
            index = cached[2] if reuse else indexes.PLAID(
                index_folder=str(index_folder), index_name="index", use_fast=True,
                nbits=4, seed=42, use_triton=False, show_progress=False,
                device=os.getenv("KURE_DEVICE", "cpu"),
            )
            results = retrieve.ColBERT(index=index).retrieve(
                queries_embeddings=query_embeddings, k=top_k, subset=subset,
                device=os.getenv("KURE_DEVICE", "cpu"),
            )
            if document_index and not reuse:
                # Publish only after the replacement returned successfully.
                self._release_document_searcher()
                self._document_searcher = (index_folder, manifest, index)
            del index, cached
        hits = []
        for rank, result in enumerate(results[0] if results else [], start=1):
            result_id = str(result["id"])
            hits.append({
                "sourceChunkId": result_id,
                "rank": rank,
                "maxSimScore": float(result["score"]),
                "generationId": str(generation_id),
            })
        return {
            "generationId": str(generation_id),
            "queryLength": QUERY_LENGTH,
            "results": hits,
        }

    def _release_document_searcher(self, folder: Path | None = None) -> None:
        cached = self._document_searcher
        if cached is None or (folder is not None and folder != cached[0]):
            return
        # PyLate owns the native FastPlaid object that holds mapped files.
        native = getattr(getattr(cached[2], "_index", None), "fast_plaid", None)
        if native is not None:
            native.close()
        self._document_searcher = None

    @staticmethod
    def _validate_query_payload(payload: dict[str, Any]) -> tuple[uuid.UUID, str]:
        try:
            generation_id = uuid.UUID(str(payload["generationId"]))
        except (KeyError, ValueError, TypeError) as exc:
            raise ContractError("generationId must be a UUID") from exc
        query = payload.get("query")
        if not isinstance(query, str) or not query.strip():
            raise ContractError("query must be nonblank")
        return generation_id, query

    def _load_dependencies(self, require_runtime: bool = False) -> None:
        if self._model is not None and self._tokenizer is not None:
            return
        with self._dependency_lock:
            if self._model is not None and self._tokenizer is not None:
                return
            try:
                from pylate import models
                from transformers import AutoTokenizer

                # 고정된 모델 또는 로컬 디렉터리만 허용하고 임의 URL은 거절한다.
                model_source = os.getenv("KURE_MODEL_PATH") or MODEL_IDENTIFIER
                model_revision = None if os.getenv("KURE_MODEL_PATH") else MODEL_REVISION
                if "://" in model_source:
                    raise ValueError("KURE_MODEL_PATH must be a local model directory")

                self._model = models.ColBERT(
                    model_name_or_path=model_source,
                    revision=model_revision,
                    query_prefix="",
                    document_prefix="",
                    query_length=QUERY_LENGTH,
                    document_length=MAX_DOCUMENT_TOKENS,
                    do_query_expansion=QUERY_EXPANSION,
                    device=os.getenv("KURE_DEVICE", "cpu"),
                )
                self._tokenizer = AutoTokenizer.from_pretrained(
                    model_source,
                    revision=model_revision,
                )
                self._dependency_error = None
            except Exception as exc:  # 런타임 비활성 환경에는 모델이 없을 수 있다.
                self._dependency_error = f"{type(exc).__name__}: {exc}"
                if require_runtime:
                    raise RuntimeError("KURE runtime dependencies are unavailable") from exc

    @staticmethod
    def _package_version(module_name: str) -> str | None:
        try:
            from importlib.metadata import version
            return version(module_name)
        except Exception:
            return None


class Handler(BaseHTTPRequestHandler):
    engine: RuntimeEngine
    protocol_version = "HTTP/1.1"

    def _send(self, status: HTTPStatus, payload: dict[str, Any]) -> None:
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        try:
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            # 서버가 닫은 연결을 JVM 클라이언트가 재사용하지 않도록 한다.
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(data)
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            # 응답 중 클라이언트가 끊어진 경우 두 번째 응답을 보내지 않는다.
            pass
        finally:
            self.close_connection = True

    def _json(self) -> dict[str, Any]:
        length = int(self.headers.get("Content-Length", "0"))
        return json.loads(self.rfile.read(length).decode("utf-8"))

    def do_GET(self) -> None:  # noqa: N802
        try:
            if self.path == "/v1/health" or self.path == "/v1/runtime":
                self._send(HTTPStatus.OK, self.engine.metadata())
                return
            prefix = "/v1/generations/"
            suffix = "/readiness"
            if self.path.startswith(prefix) and self.path.endswith(suffix):
                generation_id = uuid.UUID(self.path[len(prefix):-len(suffix)])
                self._send(HTTPStatus.OK, self.engine.readiness(generation_id))
                return
            self._send(HTTPStatus.NOT_FOUND, {"error": "not found"})
        except FileNotFoundError:
            self._send(HTTPStatus.NOT_FOUND, {"error": "generation artifact not found"})
        except Exception as exc:
            self._send(HTTPStatus.SERVICE_UNAVAILABLE, {"error": str(exc)})

    def do_POST(self) -> None:  # noqa: N802
        try:
            payload = self._json()
            if self.path == "/v1/tokenize":
                text = payload.get("text")
                if not isinstance(text, str) or not text.strip():
                    raise ContractError("text must be nonblank")
                self._send(HTTPStatus.OK, {"documentTokenCount": self.engine.tokenize(text)})
                return
            prefix = "/v1/generations/"
            suffix = "/build"
            if self.path.startswith(prefix) and self.path.endswith(suffix):
                path_id = uuid.UUID(self.path[len(prefix):-len(suffix)])
                body_id, _ = _validate_build(payload)
                if path_id != body_id:
                    raise ContractError("generation path and payload do not match")
                self._send(HTTPStatus.OK, self.engine.build(payload))
                return
            query_suffix = "/query"
            if self.path.startswith(prefix) and self.path.endswith(query_suffix):
                path_id = uuid.UUID(self.path[len(prefix):-len(query_suffix)])
                body_id, _ = self.engine._validate_query_payload(payload)
                if path_id != body_id:
                    raise ContractError("generation path and payload do not match")
                self._send(HTTPStatus.OK, self.engine.query(payload))
                return
            self._send(HTTPStatus.NOT_FOUND, {"error": "not found"})
        except ContractError as exc:
            self._send(HTTPStatus.BAD_REQUEST, {"error": str(exc)})
        except Exception as exc:
            self._send(HTTPStatus.SERVICE_UNAVAILABLE, {"error": str(exc)})

    def log_message(self, format: str, *args: Any) -> None:
        return


def main() -> None:
    parser = argparse.ArgumentParser()
    # 명령행 인자는 배포 환경의 포트 설정보다 우선한다.
    parser.add_argument("--host", default=os.getenv("KURE_RUNTIME_HOST", "0.0.0.0"))
    parser.add_argument(
        "--port",
        type=int,
        default=int(os.getenv("PORT", os.getenv("KURE_RUNTIME_PORT", "8091"))),
    )
    parser.add_argument("--index-root", default=os.getenv("KURE_INDEX_ROOT", "var/retrieval-indexes"))
    parser.add_argument("--batch-size", type=int, default=int(os.getenv("KURE_BATCH_SIZE", str(DEFAULT_BATCH_SIZE))))
    args = parser.parse_args()
    if __package__:
        from .collect_document_indexes import own_index_root
    else:
        from collect_document_indexes import own_index_root
    with own_index_root(Path(args.index_root)):
        Handler.engine = RuntimeEngine(Path(args.index_root), args.batch_size)
        try:
            with ThreadingHTTPServer((args.host, args.port), Handler) as server:
                # Finish active searches before releasing ownership of the index root.
                server.daemon_threads = False
                server.serve_forever()
        finally:
            Handler.engine._release_document_searcher()


if __name__ == "__main__":
    main()
