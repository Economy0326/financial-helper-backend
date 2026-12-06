package com.financialhelper.source;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.UUID;
import java.net.URI;
import java.util.Set;
import java.util.TreeSet;

@Service
public class DocumentUsageReviewService {
    private final SourceDocumentRepository documents;
    private final JdbcTemplate jdbc;
    private static final Set<String> USAGE_SCOPES = Set.of("STORE", "EXTRACT", "REVIEW", "SEARCH", "EXCERPT", "EXTERNAL_AI");

    public DocumentUsageReviewService(SourceDocumentRepository documents, JdbcTemplate jdbc) {
        this.documents = documents;
        this.jdbc = jdbc;
    }

    /** Append a human rights decision; document lock serializes it with claim decisions. */
    @Transactional
    public UsageReview decideUsage(UUID documentId, String expectedRaw, int expectedVersion, String basisUrl,
            List<String> scopes, boolean privacyReviewed, boolean thirdPartyReviewed, String decision, String reason,
            UUID expectedPreviousReviewId) {
        return recordDecision(SourceReviewerService.requireReviewer(jdbc), documentId, expectedRaw, expectedVersion,
                basisUrl, scopes, privacyReviewed, thirdPartyReviewed, decision, reason, expectedPreviousReviewId);
    }

    UsageReview recordDecision(UUID reviewer, UUID documentId, String expectedRaw, int expectedVersion, String basisUrl,
            List<String> scopes, boolean privacyReviewed, boolean thirdPartyReviewed, String decision, String reason,
            UUID expectedPreviousReviewId) {
        SourceDocument doc = locked(documentId, expectedRaw);
        if (doc.getDocumentVersion() != expectedVersion || decision == null
                || !Set.of("HOLD", "ALLOWED", "REJECTED").contains(decision)
                || (reason != null && reason.length() > 1000) || scopes == null
                || scopes.stream().anyMatch(scope -> scope == null || !USAGE_SCOPES.contains(scope)))
            throw failure("SOURCE_USAGE_DECISION_INVALID");
        validateBasis(basisUrl);
        var normalizedScopes = new TreeSet<>(scopes);
        if (decision.equals("ALLOWED") && (!privacyReviewed || !thirdPartyReviewed
                || !normalizedScopes.containsAll(Set.of("STORE", "EXTRACT", "REVIEW")))) throw failure("SOURCE_USAGE_SCOPE_INVALID");
        String scopeText = String.join(",", normalizedScopes);
        List<UsageReview> previous = usageHistory(doc);
        String effectiveReason = reason == null || reason.isBlank()
                ? "이용조건 결정 " + switch (decision) { case "ALLOWED" -> "허용"; case "HOLD" -> "보류"; default -> "불가"; }
                    + ", 범위 " + (previous.isEmpty() ? "없음" : scopeNames(previous.getFirst().allowedScope())) + " → " + scopeNames(scopeText)
                : reason;
        if (!previous.isEmpty()) {
            UsageReview last = previous.getFirst();
            var priorScopes = new java.util.HashSet<>(java.util.Arrays.asList(last.allowedScope().split(",")));
            if (priorScopes.remove("STORE_EXTRACT_REVIEW")) priorScopes.addAll(Set.of("STORE", "EXTRACT", "REVIEW"));
            if (last.decision().equals(decision) && last.basisUrl().equals(basisUrl)
                    && last.allowedScope().equals(scopeText) && last.privacyReviewed() == privacyReviewed
                    && last.thirdPartyReviewed() == thirdPartyReviewed && last.reason().equals(effectiveReason)
                    && java.util.Objects.equals(last.previousReviewId(), expectedPreviousReviewId)) return last;
            if (!java.util.Objects.equals(last.id(), expectedPreviousReviewId)) throw failure("SOURCE_USAGE_STALE_DECISION");
            boolean valid = switch (last.decision()) {
                case "HOLD" -> decision.equals("ALLOWED") || decision.equals("REJECTED");
                case "ALLOWED" -> decision.equals("HOLD") || decision.equals("REJECTED")
                        || decision.equals("ALLOWED") && last.basisUrl().equals(basisUrl)
                           && normalizedScopes.containsAll(priorScopes);
                case "REJECTED" -> decision.equals("HOLD");
                default -> false;
            };
            if (!valid) throw failure("SOURCE_USAGE_TRANSITION_INVALID");
        } else if (expectedPreviousReviewId != null) {
            throw failure("SOURCE_USAGE_STALE_DECISION");
        }
        UUID id = UUID.randomUUID();
        jdbc.update("""
            INSERT INTO source_document_usage_review(id,source_document_id,document_version,raw_sha256,basis_url,
                allowed_scope,privacy_reviewed,third_party_reviewed,decision,reviewer_account_id,reason,previous_review_id)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
            """, id, documentId, expectedVersion, expectedRaw, basisUrl, scopeText, privacyReviewed,
                thirdPartyReviewed, decision, reviewer, effectiveReason, expectedPreviousReviewId);
        return usageHistory(doc).stream().filter(item -> item.id().equals(id)).findFirst().orElseThrow();
    }

    @Transactional(readOnly = true)
    public List<UsageReview> usageReviews(UUID documentId, String expectedRaw) {
        SourceReviewerService.requireReviewer(jdbc);
        SourceDocument doc = documents.findWithSourceRegistryById(documentId).orElseThrow(() -> failure("SOURCE_REVIEW_DOCUMENT_MISSING"));
        checkDocument(doc, expectedRaw);
        return usageHistory(doc);
    }

    List<UsageReview> usageHistory(SourceDocument doc) {
        Long leaves = jdbc.queryForObject("""
            SELECT count(*) FROM source_document_usage_review u
            WHERE u.source_document_id=? AND u.document_version=? AND u.raw_sha256=?
              AND NOT EXISTS (SELECT 1 FROM source_document_usage_review n WHERE n.previous_review_id=u.id)
            """, Long.class, doc.getId(), doc.getDocumentVersion(), doc.getRawSha256());
        if (leaves == null || leaves > 1) throw failure("SOURCE_USAGE_HISTORY_AMBIGUOUS");
        return jdbc.query("""
            SELECT u.id,u.basis_url,u.allowed_scope,u.privacy_reviewed,u.third_party_reviewed,u.decision,u.reviewer_account_id,u.decided_at,u.reason,u.previous_review_id
            FROM source_document_usage_review u WHERE u.source_document_id=? AND u.document_version=? AND u.raw_sha256=?
            ORDER BY EXISTS (SELECT 1 FROM source_document_usage_review n WHERE n.previous_review_id=u.id), u.decided_at DESC,u.id DESC
            """, (rs,n) -> new UsageReview((UUID)rs.getObject(1),doc.getId(),doc.getDocumentVersion(),doc.getRawSha256(),doc.getCanonicalUrl(),rs.getString(2),rs.getString(3),
                rs.getBoolean(4),rs.getBoolean(5),rs.getString(6),(UUID)rs.getObject(7),
                rs.getObject(8,java.time.OffsetDateTime.class),rs.getString(9),(UUID)rs.getObject(10)),
                doc.getId(),doc.getDocumentVersion(),doc.getRawSha256());
    }

    private SourceDocument locked(UUID id, String raw) {
        SourceDocument doc = documents.findForUpdateById(id).orElseThrow(() -> failure("SOURCE_REVIEW_DOCUMENT_MISSING"));
        checkDocument(doc, raw); return doc;
    }
    void checkDocument(SourceDocument doc, String raw) {
        if (doc.getStatus() != SourceDocumentStatus.ACTIVE || raw == null || !raw.equals(doc.getRawSha256())
                || !raw.equals(SourceHashing.sha256(doc.getOriginalContent()))
                || !doc.getContentSha256().equals(SourceHashing.sha256(doc.getNormalizedContent())))
            throw failure("SOURCE_REVIEW_VERSION_CHANGED");
    }
    void requireUsage(SourceDocument doc) {
        List<UsageReview> history = usageHistory(doc);
        if (history.isEmpty()) throw failure("SOURCE_USAGE_REVIEW_REQUIRED");
        UsageReview current = history.getFirst();
        Set<String> scopes = Set.of(current.allowedScope().split(","));
        if (!"ALLOWED".equals(current.decision()) || !current.privacyReviewed() || !current.thirdPartyReviewed()
                || !(scopes.containsAll(Set.of("STORE", "EXTRACT", "REVIEW")) || scopes.contains("STORE_EXTRACT_REVIEW")))
            throw failure("SOURCE_USAGE_REVIEW_REQUIRED");
    }
    private static String scopeNames(String text) {
        if (text == null || text.isBlank()) return "없음";
        return java.util.Arrays.stream(text.split(",")).map(scope -> switch (scope) {
            case "STORE" -> "본문 저장"; case "EXTRACT" -> "추출"; case "REVIEW" -> "검토";
            case "SEARCH" -> "검색"; case "EXCERPT" -> "원문 발췌"; case "EXTERNAL_AI" -> "외부 AI 전달";
            case "STORE_EXTRACT_REVIEW" -> "본문 저장, 추출, 검토"; default -> "확인 필요";
        }).collect(java.util.stream.Collectors.joining(", "));
    }
    void validateBasis(String basisUrl) {
        try {
            URI uri = URI.create(basisUrl);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                    || uri.getFragment() != null || uri.getPort() != -1 && uri.getPort() != 443)
                throw new IllegalArgumentException();
        } catch (RuntimeException invalid) { throw failure("SOURCE_USAGE_BASIS_INVALID"); }
    }

    private SourceReviewException failure(String code) { return new SourceReviewException(HttpStatus.CONFLICT, code); }
    public record UsageReview(UUID id, UUID documentId, int documentVersion, String rawSha256, String officialUrl,
                              String basisUrl, String allowedScope, boolean privacyReviewed,
                              boolean thirdPartyReviewed, String decision, UUID reviewerId,
                              java.time.OffsetDateTime decidedAt, String reason, UUID previousReviewId) {}
}
