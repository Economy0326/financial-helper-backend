package com.financialhelper.source;

import com.financialhelper.account.AccountAuthenticationException;
import com.financialhelper.account.AccountSessionService;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReportClaimChangeService {
    private final JdbcTemplate jdbc;
    private final AccountSessionService accounts;
    private final SourceDocumentRepository documents;
    private final ReviewedClaimChangeService decisions;

    public ReportClaimChangeService(JdbcTemplate jdbc, AccountSessionService accounts, SourceDocumentRepository documents,
                                    ReviewedClaimChangeService decisions) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.documents = documents;
        this.decisions = decisions;
    }

    public record Notice(UUID reportId, String question) {}
    public record Change(UUID decisionId, OffsetDateTime confirmedAt, OffsetDateTime readAt,
                         ReviewedClaimChangeService.Comparison comparison) {}
    private record Link(UUID report, String question, UUID document, ReviewedClaimChangeService.Entry entry, OffsetDateTime readAt) {}

    public record ReportSummary(UUID reportId, String question, OffsetDateTime createdAt, boolean hasEvidenceChange) {}

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public List<ReportSummary> reports() {
        UUID account = accountId();
        var changed = eligibleReports(account, false).keySet();
        return jdbc.query("""
                SELECT r.id,s.question,r.created_at FROM document_claim_report r
                JOIN document_claim_snapshot s ON s.id=r.snapshot_id AND s.account_id=r.account_id
                WHERE r.account_id=? ORDER BY r.created_at DESC,r.id DESC
                """, (rs,n) -> new ReportSummary(rs.getObject(1, UUID.class), rs.getString(2),
                rs.getObject(3, OffsetDateTime.class), changed.contains(rs.getObject(1, UUID.class))), account);
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public List<Notice> unread() {
        return List.copyOf(eligibleReports(accountId(), true).values());
    }

    private Map<UUID, Notice> eligibleReports(UUID account, boolean unreadOnly) {
        Map<UUID, Notice> reports = new LinkedHashMap<>();
        Map<UUID, Boolean> eligible = new HashMap<>();
        for (var link : links(account, null, unreadOnly)) {
            if (!reports.containsKey(link.report()) && eligible.computeIfAbsent(link.entry().id(), key -> resolve(link) != null)) {
                String title = link.question();
                reports.put(link.report(), new Notice(link.report(), title == null || title.startsWith("sha256:") ? "상담 기록" : title));
            }
        }
        return reports;
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public List<Change> detail(UUID report) {
        UUID account = accountId();
        requireOwned(report, account);
        List<Change> changes = new ArrayList<>();
        for (var link : links(account, report, false)) {
            var comparison = resolve(link);
            if (comparison != null) changes.add(new Change(link.entry().id(), link.entry().decidedAt(), link.readAt(), comparison));
        }
        return List.copyOf(changes);
    }

    @Transactional
    public void markRead(UUID report, UUID decision) {
        UUID account = accountId();
        requireOwned(report, account);
        for (var link : links(account, report, false)) {
            if (link.entry().id().equals(decision) && resolve(link) != null) {
                jdbc.update("INSERT INTO report_change_read(report_id,decision_id) VALUES (?,?) ON CONFLICT DO NOTHING", report, decision);
                return;
            }
        }
        throw missing();
    }

    private UUID accountId() {
        return accounts.currentAccountId().orElseThrow(AccountAuthenticationException::required);
    }

    private void requireOwned(UUID report, UUID account) {
        if (jdbc.query("""
                SELECT r.id FROM document_claim_report r JOIN document_claim_snapshot s ON s.id=r.snapshot_id AND s.account_id=r.account_id
                WHERE r.id=? AND r.account_id=? FOR SHARE OF r
                """, (rs,n) -> rs.getObject(1,UUID.class), report, account).isEmpty()) throw missing();
    }

    private SourceReviewException missing() {
        return new SourceReviewException(HttpStatus.NOT_FOUND, "REPORT_CHANGE_NOT_FOUND");
    }

    private ReviewedClaimChangeService.Comparison resolve(Link link) {
        return documents.findWithSourceRegistryById(link.document())
                .map(d -> decisions.publicComparison(d, link.entry())).orElse(null);
    }

    // Only direct links. Bind the saved chunk to the approval in its own historical generation.
    private List<Link> links(UUID account, UUID report, boolean unreadOnly) {
        String sql = """
                SELECT r.id AS report_id,s.question,c.current_document_id,c.id,c.previous_claim_id,c.current_claim_id,
                       c.decided_at,c.previous_approval_id,c.current_approval_id,c.supersedes,receipt.read_at
                FROM document_claim_report r
                JOIN document_claim_snapshot s ON s.id=r.snapshot_id AND s.account_id=r.account_id
                JOIN document_claim_snapshot_item i ON i.snapshot_id=s.id
                JOIN source_document_claim old ON old.candidate_id=i.candidate_id AND old.source_chunk_id=i.source_chunk_id
                    AND old.review_id=i.review_id AND old.source_document_id=i.source_document_id AND old.document_version=i.document_version
                    AND old.raw_sha256=i.raw_sha256 AND old.content_sha256=i.content_sha256
                JOIN retrieval_generation_claim_review g ON g.retrieval_generation_id=s.retrieval_generation_id
                    AND g.source_chunk_id=i.source_chunk_id AND g.review_id=i.review_id
                JOIN reviewed_claim_change c ON c.previous_claim_id=i.candidate_id AND c.previous_document_id=i.source_document_id
                    AND c.previous_version=i.document_version AND c.previous_raw_sha256=i.raw_sha256 AND c.previous_approval_id=g.approval_audit_id
                JOIN source_document d ON d.id=c.current_document_id AND d.status='ACTIVE' AND d.document_version=c.current_version
                    AND d.raw_sha256=c.current_raw_sha256
                LEFT JOIN report_change_read receipt ON receipt.report_id=r.id AND receipt.decision_id=c.id
                WHERE r.account_id=? AND c.decision='NOTIFY'
                    AND NOT EXISTS (SELECT 1 FROM reviewed_claim_change n WHERE n.supersedes=c.id)
                """;
        if (report != null) sql += " AND r.id=?";
        if (unreadOnly) sql += " AND receipt.read_at IS NULL";
        sql += " ORDER BY r.created_at DESC,r.id,i.position";
        return jdbc.query(sql, (rs,n) -> new Link(rs.getObject("report_id", UUID.class), rs.getString("question"),
                rs.getObject("current_document_id", UUID.class),
                new ReviewedClaimChangeService.Entry(rs.getObject("id", UUID.class), rs.getString("previous_claim_id"),
                        rs.getString("current_claim_id"), ReviewedClaimChangeService.Decision.NOTIFY, rs.getObject("decided_at", OffsetDateTime.class),
                        rs.getObject("previous_approval_id", UUID.class), rs.getObject("current_approval_id", UUID.class),
                        rs.getObject("supersedes", UUID.class)), rs.getObject("read_at", OffsetDateTime.class)),
                report == null ? new Object[]{account} : new Object[]{account, report});
    }
}
