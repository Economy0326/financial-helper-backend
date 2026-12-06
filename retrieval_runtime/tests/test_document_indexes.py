import json
from pathlib import Path
import pickle
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import uuid

from retrieval_runtime.collect_document_indexes import collect, own_index_root
from retrieval_runtime.runtime import _document_id_maps, ContractError, RuntimeEngine


class DocumentIndexesTest(unittest.TestCase):
    def test_offline_collection_requires_matching_receipt_and_idle_root(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            identifier, digest = str(uuid.uuid4()), "b" * 64
            folder = root / identifier
            folder.mkdir()
            (folder / "manifest.json").write_text(json.dumps({
                "generationId": identifier, "chunkConfigVersion": "document-html-v1",
                "corpusSnapshotSha256": digest}), encoding="utf-8")
            unrelated = root / str(uuid.uuid4())
            unrelated.mkdir()
            with self.assertRaises(ValueError):
                collect(root, [(identifier, "a" * 64)])
            with own_index_root(root), self.assertRaises(OSError):
                collect(root, [(identifier, digest)])
            self.assertTrue(folder.exists())
            def interrupt(path):
                (path / "manifest.json").unlink()
                raise OSError("interrupted deletion")
            with patch("retrieval_runtime.collect_document_indexes.shutil.rmtree", side_effect=interrupt), self.assertRaises(OSError):
                collect(root, [(identifier, digest)])
            collect(root, [(identifier, digest)])
            self.assertFalse(folder.exists())
            self.assertFalse(list(root.glob(".retired-*")))
            self.assertTrue(unrelated.is_dir())

    def test_partial_staging_requires_receipt_matching_local_ownership(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            identifier, digest = str(uuid.uuid4()), "d" * 64
            staging = root / f".{identifier}.staging"
            staging.mkdir()
            (staging / "partial-index").write_bytes(b"partial")
            collect(root, [(identifier, digest)])
            self.assertTrue(staging.exists())
            engine = RuntimeEngine(root)
            def interrupted(**kwargs):
                (Path(kwargs["index_folder"]) / "partial-index").write_bytes(b"partial")
                raise SystemExit("simulated runtime stop")
            documents = [{"id": str(uuid.uuid4()), "text": "fixture"}]
            with (patch("retrieval_runtime.runtime._validate_build", return_value=(uuid.UUID(identifier), documents)),
                  patch.object(engine, "_load_dependencies"), patch.object(engine, "tokenize", return_value=1),
                  patch.dict(sys.modules, pylate=SimpleNamespace(indexes=SimpleNamespace(PLAID=interrupted))),
                  self.assertRaises(SystemExit)):
                engine.build({"chunkConfigVersion": "document-html-v1", "corpusSnapshotSha256": digest})
            with self.assertRaises(ValueError):
                collect(root, [(identifier, "f" * 64)])
            with own_index_root(root), self.assertRaises(OSError):
                collect(root, [(identifier, digest)])
            collect(root, [(identifier, digest)])
            self.assertFalse(staging.exists())

    def test_mapping_count_alone_is_insufficient(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "index").mkdir()
            a, b = str(uuid.uuid4()), str(uuid.uuid4())
            forward = root / "index/documents_ids_to_plaid_ids.pkl"
            reverse = root / "index/plaid_ids_to_documents_ids.pkl"
            forward.write_bytes(pickle.dumps({a: 0, b: 1}))
            reverse.write_bytes(pickle.dumps({0: a, 1: b}))
            self.assertEqual(2, len(_document_id_maps(root, [a, b])))
            reverse.write_bytes(pickle.dumps({0: b, 1: a}))
            with self.assertRaises(ContractError):
                _document_id_maps(root, [a, b])
