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
    public record Change(UUID decisionId, String pathKey, OffsetDateTime confirmedAt, OffsetDateTime readAt,
                         ReviewedClaimChangeService.Comparison comparison) {}
    record Anchor(UUID document, int version, String raw, String claim, UUID approval) {}
    private record Saved(UUID report, String question, Anchor anchor) {}
    private record Edge(Anchor before, Anchor after, ReviewedClaimChangeService.Entry entry, boolean inherited) {}
    private record Route(String key, List<UUID> notices, OffsetDateTime confirmedAt,
                         ReviewedClaimChangeService.Comparison comparison) {}
    private static final int MAX_LINKS = 8;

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
        Map<Anchor, Optional<Route>> cache = new HashMap<>();
        for (var item : saved(account, null)) {
            if (reports.containsKey(item.report())) continue;
            var route = cache.computeIfAbsent(item.anchor(), anchor -> Optional.ofNullable(trace(anchor))).orElse(null);
            if (route == null || route.comparison() == null || unreadOnly && readAt(item.report(),route.notices()) != null) continue;
            String title = item.question();
            reports.put(item.report(), new Notice(item.report(), title == null || title.startsWith("sha256:") ? "상담 기록" : title));
        }
        return reports;
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public List<Change> detail(UUID report) {
        UUID account = accountId();
        requireOwned(report, account);
        List<Change> changes = new ArrayList<>();
        boolean limited = false;
        for (var item : saved(account, report)) {
            var route = trace(item.anchor());
            if (route == null) continue;
            var read = readAt(report, route.notices());
            if (route.comparison() != null) changes.add(new Change(route.notices().getLast(), route.key(), route.confirmedAt(), read, route.comparison()));
            else if (read != null) limited = true; // disclose only history the owner actually saw while eligible
        }
        if (limited) changes.add(new Change(null, null, null, null, null));
        return List.copyOf(changes);
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public void markRead(UUID report, String displayedKey) {
        UUID account = accountId();
        requireOwned(report, account);
        for (var item : saved(account, report)) {
            var route = trace(item.anchor());
            if (route != null && route.comparison() != null && route.key().equals(displayedKey)) {
                for (UUID id : route.notices()) jdbc.update(
                        "INSERT INTO report_change_read(report_id,decision_id) VALUES (?,?) ON CONFLICT DO NOTHING", report, id);
                return;
            }
        }
        throw missing();
    }

    private OffsetDateTime readAt(UUID report, List<UUID> notices) {
        return jdbc.queryForObject("""
                SELECT CASE WHEN count(*)=? THEN max(read_at) END FROM report_change_read
                WHERE report_id=? AND decision_id=ANY(?)
                """, OffsetDateTime.class, notices.size(), report, notices.toArray(UUID[]::new));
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

    private Route trace(Anchor start) {
        Anchor cursor = start;
        Set<String> visited = new HashSet<>();
        List<UUID> path = new ArrayList<>(), notices = new ArrayList<>();
        OffsetDateTime confirmed = null;
        ReviewedClaimChangeService.Excerpt original = null;
        boolean historyVisible = true;
        for (int depth = 0; depth < MAX_LINKS; depth++) {
            if (!visited.add(cursor.claim())) return null;
            var outgoing = edges(cursor.claim(), true);
            if (outgoing.isEmpty()) {
                if (!notices.isEmpty() && historyVisible && decisions.mayMentionGap(cursor.document(), cursor.claim()))
                    return new Route(null, notices, null, null);
                return null;
            }
            if (outgoing.size() != 1) return null;
            var edge = outgoing.getFirst();
            if (!cursor.equals(edge.before()) || edge.entry().decision() == ReviewedClaimChangeService.Decision.HOLD
                    || edge.after().version() != cursor.version()+1 || edges(edge.after().claim(), false).size() != 1) return null;
            var doc = documents.findWithSourceRegistryById(edge.after().document()).orElse(null);
            if (doc == null || doc.getDocumentVersion() != edge.after().version() || !doc.getRawSha256().equals(edge.after().raw())) return null;
            var step = decisions.verifiedStep(doc, edge.entry(), edge.inherited());
            if (step == null || depth > 0 && step.previous() == null) return null;
            if (depth == 0) original = step.previous();
            path.add(edge.entry().id());
            if (edge.entry().decision() == ReviewedClaimChangeService.Decision.NOTIFY) {
                notices.add(edge.entry().id());
                if (confirmed == null || confirmed.isBefore(edge.entry().decidedAt())) confirmed = edge.entry().decidedAt();
            }
            if (step.current() != null) {
                if (notices.isEmpty()) return null;
                String key = path.size() == 1 ? path.getFirst().toString() : SourceHashing.sha256(path.toString());
                return new Route(key, notices, confirmed, new ReviewedClaimChangeService.Comparison(start.version(),original,step.current()));
            }
            if (!step.historicalEndpointPermitted()) return null;
            historyVisible &= step.previous() != null;
            cursor = edge.after();
        }
        return null;
    }

    // Count alternatives before filtering by audit, rights or status. A second row is enough to reject a fork or merge.
    private List<Edge> edges(String claim, boolean outgoing) {
        String sql = """
                SELECT * FROM (
                    SELECT c.previous_document_id,c.previous_version,c.previous_raw_sha256,c.previous_claim_id,c.previous_approval_id,
                           c.current_document_id,c.current_version,c.current_raw_sha256,c.current_claim_id,c.current_approval_id,
                           c.id,c.decision,c.decided_at,false AS inherited
                    FROM reviewed_claim_change c
                    WHERE NOT EXISTS (SELECT 1 FROM reviewed_claim_change n WHERE n.supersedes=c.id)
                    UNION ALL
                    SELECT a.source_document_id,a.document_version,a.raw_sha256,a.candidate_id,v.previous_audit_id,
                           b.source_document_id,b.document_version,b.raw_sha256,b.candidate_id,v.inherited_audit_id,
                           v.inherited_audit_id,'NO_NOTICE',audit.decided_at,true
                    FROM source_claim_version_comparison v
                    JOIN source_document_claim a ON a.candidate_id=v.previous_candidate_id
                    JOIN source_document_claim b ON b.candidate_id=v.current_candidate_id AND b.source_document_id=v.current_document_id
                    JOIN source_review_decision_audit audit ON audit.id=v.inherited_audit_id AND audit.decision_reason='INHERITED_FROM_PREVIOUS_VERSION'
                    WHERE v.outcome='INHERITED_APPROVED'
                ) e
                """ + (outgoing ? "WHERE previous_claim_id=?" : "WHERE current_claim_id=?") + " LIMIT 2";
        return jdbc.query(sql,(r,n) -> {
            var before = new Anchor(r.getObject(1,UUID.class),r.getInt(2),r.getString(3),r.getString(4),r.getObject(5,UUID.class));
            var after = new Anchor(r.getObject(6,UUID.class),r.getInt(7),r.getString(8),r.getString(9),r.getObject(10,UUID.class));
            var entry = new ReviewedClaimChangeService.Entry(r.getObject(11,UUID.class),before.claim(),after.claim(),
                    ReviewedClaimChangeService.Decision.valueOf(r.getString(12)),r.getObject(13,OffsetDateTime.class),before.approval(),after.approval(),null);
            return new Edge(before,after,entry,r.getBoolean(14));
        },claim);
    }

    private List<Saved> saved(UUID account, UUID report) {
        String sql = """
                SELECT r.id,s.question,i.source_document_id,i.document_version,i.raw_sha256,i.candidate_id,g.approval_audit_id
                FROM document_claim_report r
                JOIN document_claim_snapshot s ON s.id=r.snapshot_id AND s.account_id=r.account_id
                JOIN document_claim_snapshot_item i ON i.snapshot_id=s.id
                JOIN source_document_claim old ON old.candidate_id=i.candidate_id AND old.source_chunk_id=i.source_chunk_id
                    AND old.review_id=i.review_id AND old.source_document_id=i.source_document_id AND old.document_version=i.document_version
                    AND old.raw_sha256=i.raw_sha256 AND old.content_sha256=i.content_sha256
                JOIN retrieval_generation_claim_review g ON g.retrieval_generation_id=s.retrieval_generation_id
                    AND g.source_chunk_id=i.source_chunk_id AND g.review_id=i.review_id
                JOIN source_document d ON d.id=i.source_document_id AND d.document_version=i.document_version
                    AND d.raw_sha256=i.raw_sha256 AND d.content_sha256=i.content_sha256 AND d.status='SUPERSEDED'
                WHERE r.account_id=?
                """;
        if (report != null) sql += " AND r.id=?";
        sql += " ORDER BY r.created_at DESC,r.id,i.position";
        return jdbc.query(sql,(r,n) -> new Saved(r.getObject(1,UUID.class),r.getString(2),
                new Anchor(r.getObject(3,UUID.class),r.getInt(4),r.getString(5),r.getString(6),r.getObject(7,UUID.class))),
                report == null ? new Object[]{account} : new Object[]{account, report});
    }
}
