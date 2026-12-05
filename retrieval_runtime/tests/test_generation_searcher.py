import json
import sys
import tempfile
import threading
import unittest
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

from retrieval_runtime import runtime


class GenerationSearcherTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.engine = runtime.RuntimeEngine(self.root)
        self.engine._tokenizer = object()
        self.engine._model = Mock()
        self.open_index = Mock(side_effect=lambda **kw: kw["index_folder"])
        self.search = Mock(side_effect=lambda **kw: [[{"id": kw["subset"][0], "score": 1}]])
        pylate = SimpleNamespace(indexes=SimpleNamespace(PLAID=self.open_index),
                                 retrieve=SimpleNamespace(ColBERT=lambda index: SimpleNamespace(retrieve=self.search)))
        self.enterContext(patch.dict(sys.modules, pylate=pylate))
        self.ready = self.enterContext(patch.object(self.engine, "_artifact_is_ready", return_value=True))

    def generation(self):
        generation = str(uuid.uuid4())
        ids = [str(uuid.uuid4()), str(uuid.uuid4())]
        folder = self.root / generation
        folder.mkdir()
        manifest = dict(generationId=generation, documentIds=ids, chunkConfigVersion="document-html-v1",
                        modelIdentifier=runtime.MODEL_IDENTIFIER, modelRevision=runtime.MODEL_REVISION,
                        tokenizerIdentifier=runtime.TOKENIZER_IDENTIFIER, tokenizerRevision=runtime.TOKENIZER_REVISION)
        (folder / "manifest.json").write_text(json.dumps(manifest), encoding="utf-8")
        return [dict(generationId=generation, subset=[identifier], query="질의") for identifier in ids]

    def test_concurrent_first_searches_share_only_index_and_honor_each_subset(self):
        queries = self.generation()
        barrier = threading.Barrier(2)

        def query(payload):
            barrier.wait(timeout=5)
            return self.engine.query(payload)["results"][0]["sourceChunkId"]

        with ThreadPoolExecutor(2) as pool:
            hits = list(pool.map(query, queries))
        self.assertEqual([q["subset"][0] for q in queries], hits)
        self.assertEqual(1, self.open_index.call_count)
        self.assertEqual(2, self.engine._model.encode.call_count)

    def test_failed_replacement_keeps_working_generation_and_rechecks_readiness(self):
        old, new = self.generation()[0], self.generation()[0]
        old_results = self.engine.query(old)
        search = self.search.side_effect
        self.search.side_effect = OSError("index load failed")
        with self.assertRaises(OSError):
            self.engine.query(new)
        self.search.side_effect = search
        self.assertEqual(old_results, self.engine.query(old))
        self.assertEqual(2, self.open_index.call_count)
        self.ready.return_value = False
        with self.assertRaises(runtime.ContractError):
            self.engine.query(old)
        self.ready.return_value = True
        self.assertEqual(new["generationId"], self.engine.query(new)["generationId"])
        self.engine.query(old)
        self.assertEqual(4, self.open_index.call_count)

    def test_manifest_change_for_same_generation_invalidates_searcher(self):
        query = self.generation()[0]
        self.engine.query(query)
        file = self.root / query["generationId"] / "manifest.json"
        manifest = json.loads(file.read_text(encoding="utf-8"))
        manifest["corpusSnapshotSha256"] = "a" * 64
        file.write_text(json.dumps(manifest), encoding="utf-8")
        self.engine.query(query)
        self.assertEqual(2, self.open_index.call_count)

    def test_mapped_index_is_closed_only_after_successful_switch(self):
        first_native, second_native = Mock(), Mock()
        self.open_index.side_effect = [
            SimpleNamespace(_index=SimpleNamespace(fast_plaid=first_native)),
            SimpleNamespace(_index=SimpleNamespace(fast_plaid=second_native)),
        ]
        old, new = self.generation()[0], self.generation()[0]
        self.engine.query(old)
        self.engine._release_document_searcher(self.root / new["generationId"])
        first_native.close.assert_not_called()
        self.engine.query(new)
        first_native.close.assert_called_once_with()
        self.engine._release_document_searcher(self.root / new["generationId"])
        second_native.close.assert_called_once_with()
