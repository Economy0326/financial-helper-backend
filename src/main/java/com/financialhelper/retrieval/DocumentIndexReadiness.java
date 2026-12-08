package com.financialhelper.retrieval;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.util.Objects;
import java.util.UUID;

@Service
public class DocumentIndexReadiness {
    public enum Status { NO_ACTIVE_GENERATION, ARTIFACT_MISMATCH, READY }

    private final JdbcTemplate db;
    private final KureRuntimeClient runtime;
    private final KureRuntimeProperties model;
    private final JsonMapper json;

    public DocumentIndexReadiness(JdbcTemplate db, KureRuntimeClient runtime, KureRuntimeProperties model, JsonMapper json) {
        this.db = db;
        this.runtime = runtime;
        this.model = model;
        this.json = json;
    }

    private record PublishedIndex(UUID id, String hash, String manifest, long members) {}

    @Transactional(propagation = Propagation.NEVER)
    public Status check() {
        var index = db.queryForObject("""
                SELECT p.active_id, p.corpus_sha256, p.manifest::text,
                       (SELECT count(*) FROM document_search_member m WHERE m.index_id = p.active_id)
                FROM document_search_pointer p WHERE p.singleton
                """, (rs, row) -> new PublishedIndex(rs.getObject(1, UUID.class), rs.getString(2),
                        rs.getString(3), rs.getLong(4)));
        if (index.id() == null) return Status.NO_ACTIVE_GENERATION;

        requireCompatible(model, runtime.metadata());
        var artifact = runtime.readiness(index.id());
        var manifest = json.readTree(index.manifest());
        if (!artifact.ready() || !index.id().equals(artifact.generationId())
                || artifact.documentCount() != index.members()
                || !manifest.equals(json.readTree(artifact.indexMetadataJson()))
                || !index.id().toString().equals(manifest.path("generationId").asString())
                || !index.hash().equals(manifest.path("corpusSnapshotSha256").asString())
                || !java.util.Set.of(DocumentSearchCorpus.KIND,DocumentSearchCorpus.MIXED).contains(manifest.path("chunkConfigVersion").asText(""))
                || !model.modelIdentifier().equals(manifest.path("modelIdentifier").asString())
                || !model.modelRevision().equals(manifest.path("modelRevision").asString())
                || !model.tokenizerIdentifier().equals(manifest.path("tokenizerIdentifier").asString())
                || !model.tokenizerRevision().equals(manifest.path("tokenizerRevision").asString())) {
            return Status.ARTIFACT_MISMATCH;
        }
        UUID current = db.queryForObject("SELECT active_id FROM document_search_pointer WHERE singleton", UUID.class);
        return index.id().equals(current) ? Status.READY : Status.ARTIFACT_MISMATCH;
    }

    private static void requireCompatible(KureRuntimeProperties model, KureRuntimeClient.KureRuntimeMetadata runtime) {
        if (!runtime.dependenciesAvailable()) {
            throw new KureRuntimeException("KURE runtime dependencies are unavailable");
        }
        requireEqual("model identifier", model.modelIdentifier(), runtime.modelIdentifier());
        requireEqual("model revision", model.modelRevision(), runtime.modelRevision());
        requireEqual("tokenizer identifier", model.tokenizerIdentifier(), runtime.tokenizerIdentifier());
        requireEqual("tokenizer revision", model.tokenizerRevision(), runtime.tokenizerRevision());
        requireEqual("index backend", "PLAID", runtime.indexBackend());

        if (runtime.tokenVectorDimension() != 128
                || runtime.maxDocumentTokens() != 8192
                || runtime.queryLength() != 64
                || !runtime.queryExpansion()
                || runtime.instructionPrefixes()) {
            throw new KureRuntimeException(
                    "KURE runtime encoding contract does not match the pinned KURE-v2 contract"
            );
        }
    }

    private static void requireEqual(String field, String expected, String actual) {
        if (!Objects.equals(expected, actual)) {
            throw new KureRuntimeException(
                    "KURE runtime " + field + " mismatch"
            );
        }
    }
}
