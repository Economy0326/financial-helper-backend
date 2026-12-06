package com.financialhelper.source;

import org.springframework.jdbc.core.JdbcTemplate;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThat;

/** Seed already-saved evidence for read, withdrawal and deletion tests. */
record HistoricalClaimReport(UUID snapshot, UUID report) {
    static HistoricalClaimReport seed(JdbcTemplate db, UUID owner, UUID generation, String question, String... claims) {
        var snapshot = UUID.randomUUID();
        var report = UUID.randomUUID();
        db.update("INSERT INTO document_claim_snapshot(id,account_id,retrieval_generation_id,question) VALUES (?,?,?,?)",
                snapshot, owner, generation, question);
        for (int position = 0; position < claims.length; position++) {
            assertThat(db.update("""
                    INSERT INTO document_claim_snapshot_item(snapshot_id,candidate_id,review_id,source_chunk_id,
                            source_document_id,document_version,raw_sha256,content_sha256,position)
                    SELECT ?,c.candidate_id,c.review_id,c.source_chunk_id,c.source_document_id,
                           c.document_version,c.raw_sha256,c.content_sha256,?
                    FROM source_document_claim c JOIN retrieval_generation_claim_review g
                      ON g.review_id=c.review_id AND g.source_chunk_id=c.source_chunk_id
                    WHERE g.retrieval_generation_id=? AND c.candidate_id=?
                    """, snapshot, position, generation, claims[position])).isOne();
        }
        db.update("INSERT INTO document_claim_report(id,account_id,snapshot_id) VALUES (?,?,?)", report, owner, snapshot);
        return new HistoricalClaimReport(snapshot, report);
    }
}
