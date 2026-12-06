package com.financialhelper.retrieval;

import com.financialhelper.account.AccountAuthenticationException;
import com.financialhelper.account.AccountSessionService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.financialhelper.common.error.ApiException;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Stores immutable references, never a copy of evidence text. */
@Service
public class DocumentClaimSnapshotService {
    private final JdbcTemplate jdbc;
    private final AccountSessionService accounts;
    private final RetrievalCorpusSnapshotService corpus;

    public DocumentClaimSnapshotService(JdbcTemplate jdbc, AccountSessionService accounts, RetrievalCorpusSnapshotService corpus) {
        this.jdbc = jdbc; this.accounts = accounts; this.corpus = corpus;
    }

    @Transactional
    public Response get(UUID snapshotId) {
        UUID account = accountId();
        var generations = jdbc.query("SELECT retrieval_generation_id FROM document_claim_snapshot WHERE id=? AND account_id=?",
                (rs,n) -> rs.getObject(1, UUID.class), snapshotId, account);
        if (generations.size() != 1) throw new SnapshotNotFoundException();
        UUID active = lockActiveOrNull();
        if (!generations.getFirst().equals(active)) return stale(snapshotId);
        return read(snapshotId, account, active);
    }

    public record ReportSummary(UUID reportId, String question, OffsetDateTime createdAt) {}

    public List<ReportSummary> reports() {
        return jdbc.query("""
                SELECT r.id,s.question,r.created_at FROM document_claim_report r
                JOIN document_claim_snapshot s ON s.id=r.snapshot_id AND s.account_id=r.account_id
                WHERE r.account_id=? ORDER BY r.created_at DESC,r.id DESC
                """, (rs,n) -> new ReportSummary(rs.getObject(1, UUID.class), rs.getString(2),
                rs.getObject(3, OffsetDateTime.class)), accountId());
    }

    @Transactional
    public Report report(UUID reportId) {
        UUID account = accountId();
        var rows = jdbc.query("SELECT r.snapshot_id,s.question,r.created_at FROM document_claim_report r JOIN document_claim_snapshot s ON s.id=r.snapshot_id WHERE r.id=? AND r.account_id=? AND s.account_id=r.account_id",
                (rs,n) -> new ReportRow(rs.getObject(1,UUID.class), rs.getString(2), rs.getObject(3,OffsetDateTime.class)), reportId, account);
        if (rows.size() != 1) throw new SnapshotNotFoundException();
        var row = rows.getFirst();
        var generations = jdbc.query("SELECT retrieval_generation_id FROM document_claim_snapshot WHERE id=? AND account_id=?",
                (rs,n) -> rs.getObject(1, UUID.class), row.snapshotId(), account);
        UUID active = lockActiveOrNull();
        Response snapshot = generations.size() == 1 && generations.getFirst().equals(active)
                ? read(row.snapshotId(), account, active, true) : stale(row.snapshotId());
        if ("STALE".equals(snapshot.status()))
            return new Report(reportId, row.snapshotId(), "STALE", row.question(), row.createdAt(), null, List.of());
        String excerpts = snapshot.evidence().stream().map(Evidence::excerpt).collect(java.util.stream.Collectors.joining("\n"));
        return new Report(reportId, row.snapshotId(), "PARTIAL".equals(snapshot.status()) ? "PARTIAL" : "READY", row.question(), row.createdAt(),
                "공식 문서에 적힌 내용입니다. 현재 적용 여부는 확인되지 않았습니다.\n" + excerpts, snapshot.evidence());
    }

    private Response read(UUID snapshotId, UUID account, UUID generation) {
        return read(snapshotId, account, generation, false);
    }

    private Response read(UUID snapshotId, UUID account, UUID generation, boolean partial) {
        var items = jdbc.query("""
                SELECT i.candidate_id,i.review_id,i.source_chunk_id,i.source_document_id,i.document_version,i.raw_sha256,i.content_sha256
                FROM document_claim_snapshot_item i JOIN document_claim_snapshot s ON s.id=i.snapshot_id
                WHERE s.id=? AND s.account_id=? ORDER BY i.position
                """, (rs,n) -> new Stored(rs.getString(1),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),
                rs.getObject(4,UUID.class),rs.getInt(5),rs.getString(6),rs.getString(7)), snapshotId, account);
        if (items.isEmpty()) return stale(snapshotId);
        lockDocuments(items.stream().map(Stored::documentId).distinct().sorted().toList());
        var ready = readyById(generation, items.stream().map(Stored::chunkId).collect(java.util.stream.Collectors.toSet()));
        List<Evidence> result = new ArrayList<>();
        for (var item : items) {
            var chunk = ready.get(item.chunkId());
            if (chunk == null || !chunk.documentClaim() || !item.documentId().equals(chunk.sourceDocumentId())
                    || item.version() != chunk.documentVersion()) {
                if (partial) continue;
                return stale(snapshotId);
            }
            Long matches = jdbc.queryForObject("""
                    SELECT count(*) FROM source_document_claim c JOIN source_document d ON d.id=c.source_document_id
                    WHERE c.candidate_id=? AND c.review_id=? AND c.source_chunk_id=? AND c.source_document_id=?
                      AND c.document_version=? AND c.raw_sha256=? AND c.content_sha256=?
                      AND d.document_version=c.document_version AND d.raw_sha256=c.raw_sha256 AND d.content_sha256=c.content_sha256
                    """, Long.class, item.candidateId(),item.reviewId(),item.chunkId(),item.documentId(),item.version(),item.rawHash(),item.contentHash());
            if (matches == null || matches != 1) {
                if (partial) continue;
                return stale(snapshotId);
            }
            String text = jdbc.queryForObject("SELECT normalized_content FROM source_document WHERE id=?", String.class, item.documentId());
            List<Related> related;
            try { related = jdbc.query("""
                    SELECT role,start_offset,end_offset FROM source_document_claim_relation
                    WHERE candidate_id=? AND role IN ('CONDITION','EXCEPTION') ORDER BY start_offset,role
                    """, (rs,n) -> {
                int start=rs.getInt(2), end=rs.getInt(3);
                if (text == null || start < 0 || end <= start || end > text.length()) throw new IllegalStateException("relation unavailable");
                return new Related(rs.getString(1),start,end,text.substring(start,end));
            }, item.candidateId()); } catch (IllegalStateException invalidRelation) {
                if (partial) continue;
                return stale(snapshotId);
            }
            result.add(new Evidence(item.candidateId(), item.documentId(), item.version(), chunk.body(), chunk.organizationName(),
                    chunk.title(), chunk.canonicalUrl(), chunk.locator(), chunk.publishedAt(), "NOT_VERIFIED", related));
        }
        if (result.isEmpty()) return stale(snapshotId);
        String question = jdbc.queryForObject("SELECT question FROM document_claim_snapshot WHERE id=? AND account_id=?", String.class, snapshotId, account);
        if (question != null && question.startsWith("sha256:")) question = null;
        return new Response(snapshotId, result.size() == items.size() ? "READY_CANDIDATES" : "PARTIAL", List.copyOf(result), missingPurposes(question, result));
    }

    private static List<String> missingPurposes(String question, List<Evidence> evidence) {
        var covered = evidence.stream().flatMap(item -> DocumentClaimRelevance.purposesCoveredByEvidence(question, item.excerpt()).stream())
                .collect(java.util.stream.Collectors.toSet());
        return DocumentClaimRelevance.requestedPurposes(question).stream().filter(p -> !covered.contains(p)).toList();
    }

    @Transactional
    public void deleteReport(UUID reportId) {
        if (jdbc.update("DELETE FROM document_claim_report WHERE id=? AND account_id=?", reportId, accountId()) != 1)
            throw new SnapshotNotFoundException();
    }

    private Map<UUID, RetrievalCorpusSnapshotService.EligibleChunk> readyById(UUID generation, java.util.Set<UUID> chunkIds) {
        Map<UUID, RetrievalCorpusSnapshotService.EligibleChunk> result = new HashMap<>();
        corpus.readyChunks(generation, chunkIds).forEach(chunk -> result.put(chunk.sourceChunkId(), chunk));
        return result;
    }
    private void lockDocuments(List<UUID> ids) {
        for (UUID id : ids) jdbc.queryForObject("SELECT id FROM source_document WHERE id=? FOR UPDATE", UUID.class, id);
    }
    private UUID lockActiveOrNull() {
        var ids = jdbc.query("""
                SELECT a.retrieval_generation_id FROM active_retrieval_generation a
                JOIN retrieval_generation g ON g.id=a.retrieval_generation_id
                WHERE a.singleton_key=TRUE AND g.status='READY' FOR SHARE OF a,g
                """,
                (rs,n) -> rs.getObject(1,UUID.class));
        return ids.size() == 1 ? ids.getFirst() : null;
    }
    private UUID accountId() { return accounts.currentAccountId().orElseThrow(AccountAuthenticationException::required); }
    private static Response stale(UUID id) { return new Response(id, "STALE", List.of()); }
    private static final class SnapshotNotFoundException extends ApiException {
        SnapshotNotFoundException() { super(HttpStatus.NOT_FOUND, "EVIDENCE_SNAPSHOT_NOT_FOUND", "근거를 찾을 수 없습니다."); }
    }
    private record Stored(String candidateId, UUID reviewId, UUID chunkId, UUID documentId, int version, String rawHash, String contentHash) {}
    private record ReportRow(UUID snapshotId, String question, OffsetDateTime createdAt) {}
    public record Related(String role, int start, int end, String text) {}
    public record Evidence(String claimId, UUID documentId, int documentVersion, String excerpt, String organizationName, String title, String officialUrl,
                           String locator, LocalDate publishedAt, String currentApplicability, List<Related> related) {}
    public record ClarificationOption(String label, String title, String purpose, String excerpt) {
        public ClarificationOption(String title, String excerpt) { this(title, title, null, excerpt); }
    }
    public record Response(UUID snapshotId, String status, List<Evidence> evidence, List<String> missingPurposes, List<ClarificationOption> options) {
        public Response(UUID snapshotId, String status, List<Evidence> evidence, List<String> missingPurposes) { this(snapshotId, status, evidence, missingPurposes, List.of()); }
        public Response(UUID snapshotId, String status, List<Evidence> evidence) { this(snapshotId, status, evidence, List.of()); }
    }
    public record Report(UUID reportId, UUID snapshotId, String status, String question, OffsetDateTime createdAt,
                         String explanation, List<Evidence> evidence) {}
}
