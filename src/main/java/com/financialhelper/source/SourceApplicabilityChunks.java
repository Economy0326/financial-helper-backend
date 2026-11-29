package com.financialhelper.source;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

final class SourceApplicabilityChunks {
    private SourceApplicabilityChunks() {}

    static void insertEvidenceRole(JdbcTemplate jdbc, UUID reviewId, UUID documentId, UUID chunkId, String role) {
        jdbc.update("""
                INSERT INTO source_applicability_chunk
                    (review_id, source_document_id, source_chunk_id, evidence_role) VALUES (?, ?, ?, ?)
                """, reviewId, documentId, chunkId, role);
    }
}
