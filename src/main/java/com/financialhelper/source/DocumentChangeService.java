package com.financialhelper.source;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Observations never overwrite the stored document or its review history. */
@Service
public class DocumentChangeService {
    private final JdbcTemplate jdbc;
    private final SourceReviewerService authority;
    private final OfficialSourceVerificationService verifier;
    private final TransactionTemplate transaction;

    public DocumentChangeService(JdbcTemplate jdbc, SourceReviewerService authority,
            OfficialSourceVerificationService verifier, PlatformTransactionManager manager) {
        this.jdbc = jdbc; this.authority = authority; this.verifier = verifier;
        this.transaction = new TransactionTemplate(manager);
    }

    public Observation check(UUID documentId) {
        UUID reviewer = authority.requireReviewer();
        return observe(documentId, reviewer);
    }

    public Observation status(UUID documentId) {
        authority.requireReviewer();
        return readStatus(documentId);
    }

    private Observation readStatus(UUID id) {
        var rows = jdbc.query("""
                SELECT checked_at,last_result,change_detected,last_success_at,reason_code
                FROM document_change_observation WHERE source_document_id=?
                """, (rs, n) -> new Observation(rs.getObject(1, OffsetDateTime.class), rs.getString(2),
                rs.getBoolean(3), rs.getObject(4, OffsetDateTime.class), rs.getString(5)), id);
        return rows.isEmpty() ? new Observation(null, "NOT_CHECKED", false, null, null) : rows.getFirst();
    }

    // Recheck the due time when claiming a lease: two schedulers may see the same due row.
    private static final String DUE = """
            (o.checked_at IS NULL OR o.checked_at <= CURRENT_TIMESTAMP -
              CASE WHEN o.last_result='FAILED' THEN INTERVAL '1 hour' ELSE INTERVAL '24 hours' END)
            """;

    @Scheduled(initialDelayString = "${app.source-change.initial-delay-ms:60000}", fixedDelayString = "${app.source-change.interval-ms:300000}")
    public void checkRegisteredDocuments() {
        List<UUID> ids = jdbc.query("""
                SELECT d.id FROM source_document d JOIN source_registry r ON r.id=d.source_registry_id AND r.enabled
                JOIN official_source_domain domain ON domain.domain=r.official_domain AND domain.organization_name=r.organization_name AND domain.enabled
                LEFT JOIN document_change_observation o ON o.source_document_id=d.id
                WHERE d.status='ACTIVE' AND NOT EXISTS (SELECT FROM managed_official_document m WHERE m.registry_id=r.id)
                  AND EXISTS (SELECT 1 FROM source_document_claim c WHERE c.source_document_id=d.id)
                  AND (o.lease_until IS NULL OR o.lease_until<=CURRENT_TIMESTAMP) AND
                """ + DUE, (rs, n) -> rs.getObject(1, UUID.class));
        for (UUID id : ids) {
            try { observe(id, null); } catch (RuntimeException failure) {
                org.slf4j.LoggerFactory.getLogger(DocumentChangeService.class).warn("Official source check failed: {}", failure.getClass().getSimpleName());
            }
        }
    }

    private Observation observe(UUID id, UUID reviewer) {
        requireUnmanaged(id);
        var sources = jdbc.query("SELECT r.source_key,d.document_version,d.content_sha256,d.raw_sha256,r.canonical_url,r.official_domain FROM source_document d JOIN source_registry r ON r.id=d.source_registry_id WHERE d.id=? AND d.status='ACTIVE' AND r.enabled AND EXISTS (SELECT 1 FROM source_document_claim c WHERE c.source_document_id=d.id)",
                (rs, n) -> new Source(rs.getString(1), rs.getInt(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6)), id);
        if (sources.size() != 1) throw new IllegalStateException("Registered document unavailable");
        Source source = sources.getFirst();
        UUID attempt = UUID.randomUUID();
        int acquired = jdbc.update("""
                INSERT INTO document_change_observation AS o
                  (source_document_id,document_version,content_sha256,last_result,attempt_id,lease_until)
                VALUES (?,?,?,'NOT_CHECKED',?,CURRENT_TIMESTAMP + INTERVAL '10 minutes')
                ON CONFLICT (source_document_id) DO UPDATE
                SET attempt_id=EXCLUDED.attempt_id,lease_until=EXCLUDED.lease_until
                WHERE o.document_version=EXCLUDED.document_version AND o.content_sha256=EXCLUDED.content_sha256
                  AND (o.lease_until IS NULL OR o.lease_until<=CURRENT_TIMESTAMP) AND (? OR
                """ + DUE + ")", id, source.version(), source.content(), attempt, reviewer != null);
        if (acquired == 0) {
            if (reviewer != null) throw new SourceReviewException(
                    org.springframework.http.HttpStatus.CONFLICT, "SOURCE_CHANGE_CHECK_BUSY");
            return readStatus(id);
        }
        try {
            return checkLeased(id, reviewer, source, attempt);
        } finally {
            jdbc.update("UPDATE document_change_observation SET attempt_id=NULL,lease_until=NULL WHERE source_document_id=? AND attempt_id=?", id, attempt);
        }
    }

    private Observation checkLeased(UUID id, UUID reviewer, Source source, UUID attempt) {
        boolean registeredText = Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM source_text_registration WHERE source_document_id=?)", Boolean.class, id));
        Outcome outcome;
        try { outcome = classify(source.content(), verifier.verifyRegistered(source.key(), id, registeredText)); }
        catch (SourceIngestionException failure) { outcome = unsuccessful(failure.getCode()); }
        catch (RuntimeException failure) { outcome = new Outcome("FAILED", "CHECK_FAILED"); }
        Outcome checked = outcome;
        return transaction.execute(tx -> {
            if (reviewer != null && !reviewer.equals(authority.requireReviewer())) throw new IllegalStateException("Reviewer changed during check");
            // Serialize the handoff with enrollment and recheck after the external fetch.
            jdbc.queryForObject("SELECT r.id FROM source_registry r JOIN source_document d ON d.source_registry_id=r.id " +
                    "WHERE d.id=? FOR UPDATE OF r", UUID.class, id);
            requireUnmanaged(id);
            var locked = jdbc.query("""
                SELECT d.id FROM source_document d JOIN source_registry r ON r.id=d.source_registry_id
                JOIN official_source_domain o ON o.domain=r.official_domain AND o.organization_name=r.organization_name
                WHERE d.id=? AND d.status='ACTIVE' AND d.document_version=? AND d.content_sha256=? AND d.raw_sha256=?
                  AND r.enabled AND o.enabled AND r.source_key=? AND r.canonical_url=? AND r.official_domain=?
                FOR UPDATE OF d,r,o
                """, (rs, n) -> rs.getObject(1, UUID.class), id, source.version(), source.content(), source.raw(), source.key(), source.url(), source.domain());
            if (locked.size() != 1) throw new IllegalStateException("Document changed during check");
            int count = jdbc.update("""
                    UPDATE document_change_observation SET checked_at=CURRENT_TIMESTAMP,last_result=?,reason_code=?,
                      last_success_at=CASE WHEN ? IN ('CHANGED','UNCHANGED') THEN CURRENT_TIMESTAMP ELSE last_success_at END,
                      change_detected=change_detected OR ?, attempt_id=NULL,lease_until=NULL
                    WHERE source_document_id=? AND attempt_id=? AND document_version=? AND content_sha256=?
                    """, checked.status(), checked.reason(), checked.status(), "CHANGED".equals(checked.status()),
                    id, attempt, source.version(), source.content());
            if (count != 1) throw new IllegalStateException("Document check superseded");
            var observation = readStatus(id);
            if (!"FAILED".equals(checked.status())) {
                boolean hold = observation.changeDetected() || "INCOMPARABLE".equals(checked.status());
                jdbc.update("UPDATE source_document SET search_change_hold=? WHERE id=? AND search_change_hold<>?",
                        hold, id, hold);
            }
            return observation;
        });
    }

    private void requireUnmanaged(UUID document) {
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT FROM managed_official_document m JOIN source_document d
                    ON d.source_registry_id=m.registry_id WHERE d.id=?)
                """, Boolean.class, document))) {
            throw new SourceReviewException(org.springframework.http.HttpStatus.CONFLICT, "DOCUMENT_MANAGED_REFRESH_REQUIRED");
        }
    }

    record Outcome(String status, String reason) {}

    static Outcome classify(String content, OfficialSourceVerificationService.Result result) {
        if (result == null) return new Outcome("FAILED", "CHECK_FAILED");
        boolean equal = content.equals(result.observedContentSha256());
        return switch (result.result()) {
            case "RAW_BYTES_MATCH", "HTML_NORMALIZED_MATCH_RAW_CHANGED_REVIEW_REQUIRED" ->
                    equal ? new Outcome("UNCHANGED", null) : new Outcome("INCOMPARABLE", "INTEGRITY");
            case "CONTENT_CHANGED_REVIEW_REQUIRED" -> result.observedContentSha256() == null || equal
                    ? new Outcome("INCOMPARABLE", "EXTRACTION") : new Outcome("CHANGED", null);
            case "FINAL_URL_CHANGED_REVIEW_REQUIRED" -> new Outcome("INCOMPARABLE", "FINAL_URL");
            default -> unsuccessful(result.result());
        };
    }

    private static Outcome unsuccessful(String code) {
        return switch (code) {
            case "SOURCE_HTTP_ERROR", "SOURCE_HTTP_STATUS_UNVERIFIED", "SOURCE_ERROR_PAGE",
                 "SOURCE_EMPTY_RESPONSE", "SOURCE_REQUEST_FAILED", "SOURCE_REQUEST_TIMEOUT" -> new Outcome("FAILED", "FETCH");
            case "STORED_SOURCE_INTEGRITY_MISMATCH", "SOURCE_REGISTRY_CHANGED", "SOURCE_DOCUMENT_CHANGED" ->
                    new Outcome("INCOMPARABLE", "INTEGRITY");
            case "SOURCE_CONTENT_TYPE_UNSUPPORTED", "SOURCE_TYPE_UNSUPPORTED" -> new Outcome("INCOMPARABLE", "FORMAT");
            default -> new Outcome("INCOMPARABLE", "EXTRACTION");
        };
    }

    private record Source(String key, int version, String content, String raw, String url, String domain) {}
    public record Observation(OffsetDateTime checkedAt, String result, boolean changeDetected,
                              OffsetDateTime lastSuccessAt, String reasonCode) {}
}
