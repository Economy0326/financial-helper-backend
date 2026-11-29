package com.financialhelper.source;

import com.financialhelper.retrieval.DocumentClaimSnapshotService;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReviewedClaimChangeService {
    public enum Decision { NOTIFY, NO_NOTICE, HOLD }
    public record Request(@NotNull @Pattern(regexp="[a-f0-9]{64}") String expectedRawSha256,
                          @NotNull @Pattern(regexp="[a-f0-9]{64}") String previousClaimId,
                          @NotNull @Pattern(regexp="[a-f0-9]{64}") String currentClaimId,
                          @NotNull Decision decision, boolean confirmedOneToOne, UUID expectedDecisionId) {}
    public record Entry(UUID id, String previousClaimId, String currentClaimId, Decision decision,
                        OffsetDateTime decidedAt, UUID previousApprovalId, UUID currentApprovalId, UUID supersedes) {}
    public record Summary(Entry entry, boolean displayEligible) {}
    private record Pair(SourceDocument previous, UUID oldAudit, UUID newAudit, boolean unique, DocumentClaimReviewerService.Claim oldClaim) {}

    private final SourceDocumentRepository documents;
    private final DocumentClaimReviewerService reviews;
    private final DocumentClaimSnapshotService snapshots;
    private final JdbcTemplate jdbc;

    public ReviewedClaimChangeService(SourceDocumentRepository documents, DocumentClaimReviewerService reviews,
                                     DocumentClaimSnapshotService snapshots, JdbcTemplate jdbc) {
        this.documents = documents;
        this.reviews = reviews;
        this.snapshots = snapshots;
        this.jdbc = jdbc;
    }

    @Transactional
    public UUID save(UUID documentId, Request input) {
        UUID reviewer = SourceReviewerService.requireReviewer(jdbc);
        // Serializes both ends of all links into this revision, including concurrent first submissions.
        SourceDocument current = documents.findForUpdateById(documentId).orElseThrow(() -> conflict("VERSION"));
        reviews.checkDocument(current, input.expectedRawSha256());
        Pair pair = inspect(current, input.previousClaimId(), input.currentClaimId(), false);
        var latest = latest(documentId);
        var prior = latest.stream().filter(e -> e.previousClaimId().equals(input.previousClaimId())
                && e.currentClaimId().equals(input.currentClaimId())).findFirst().orElse(null);
        if (input.decision() != Decision.HOLD) {
            if (!input.confirmedOneToOne() || !pair.unique() || !comparable(current, pair.previous()))
                throw conflict("AMBIGUOUS");
            if (pair.oldAudit() == null || pair.newAudit() == null) throw conflict("APPROVAL");
            boolean occupied = latest.stream().anyMatch(e -> e.decision() != Decision.HOLD && !e.equals(prior)
                    && (e.previousClaimId().equals(input.previousClaimId()) || e.currentClaimId().equals(input.currentClaimId())));
            if (occupied) throw conflict("CONFLICT");
        }
        if (prior != null && prior.decision() == input.decision()
                && Objects.equals(prior.previousApprovalId(), pair.oldAudit()) && Objects.equals(prior.currentApprovalId(), pair.newAudit())
                && (Objects.equals(input.expectedDecisionId(), prior.supersedes()) || prior.id().equals(input.expectedDecisionId())))
            return prior.id();
        if (!Objects.equals(input.expectedDecisionId(), prior == null ? null : prior.id())) throw conflict("STALE");
        // A revoked grant cannot win the race between reading the comparison and committing the decision.
        if (jdbc.query("""
                SELECT g.account_id FROM source_reviewer_grant g JOIN account a ON a.id=g.account_id
                WHERE g.account_id=? AND g.revoked_at IS NULL AND a.status='ACTIVE' FOR SHARE OF g,a
                """,(rs,n) -> rs.getObject(1,UUID.class), reviewer).isEmpty())
            throw new SourceReviewException(HttpStatus.FORBIDDEN, "SOURCE_REVIEW_FORBIDDEN");
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO reviewed_claim_change(id, previous_document_id,current_document_id,previous_version,current_version,
                    previous_claim_id,current_claim_id,previous_raw_sha256,current_raw_sha256,previous_approval_id,current_approval_id,
                    decision,reviewer_id,supersedes) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, id, pair.previous().getId(), documentId, pair.previous().getDocumentVersion(), current.getDocumentVersion(),
                input.previousClaimId(), input.currentClaimId(), pair.previous().getRawSha256(), input.expectedRawSha256(),
                pair.oldAudit(), pair.newAudit(), input.decision().name(), reviewer, input.expectedDecisionId());
        return id;
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public List<Summary> list(UUID documentId, String hash) {
        SourceReviewerService.requireReviewer(jdbc);
        SourceDocument current = documents.findWithSourceRegistryById(documentId).orElseThrow(() -> conflict("VERSION"));
        reviews.checkDocument(current, hash);
        reviews.requireUsage(current);
        return latest(documentId).stream().map(entry -> new Summary(entry, displayEligible(current, entry))).toList();
    }

    // Never persist eligibility. Resolve the current approval and the active generation's public evidence on every read.
    private boolean displayEligible(SourceDocument current, Entry entry) {
        if (entry.decision() != Decision.NOTIFY) return false;
        var step = verifiedStep(current, entry, false);
        return step != null && step.current() != null;
    }

    public record Excerpt(String title, String officialUrl, int version, String statement,
                          List<String> conditions, List<String> exceptions) {}
    public record Comparison(int previousVersion, Excerpt previous, Excerpt current) {}
    record Step(Excerpt previous, Excerpt current, boolean historicalEndpointPermitted) {}

    // Historical steps validate the original extraction and approval. Only the active endpoint can supply current text.
    Step verifiedStep(SourceDocument current, Entry entry, boolean inherited) {
        if (entry.decision() == Decision.HOLD) return null;
        boolean historical = current.getStatus() == SourceDocumentStatus.SUPERSEDED;
        try {
            if (historical) {
                if (!intact(current)) return null;
            } else reviews.checkDocument(current, current.getRawSha256());
            var pair = inspect(current, entry.previousClaimId(), entry.currentClaimId(), inherited);
            if (!pair.unique() || !comparable(current, pair.previous()) || pair.oldAudit() == null || pair.newAudit() == null
                    || !pair.oldAudit().equals(entry.previousApprovalId()) || !pair.newAudit().equals(entry.currentApprovalId())) return null;
            if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT count(*)=2 FROM source_review_decision_audit WHERE id IN (?,?) AND decided_at<=?
                    """, Boolean.class, pair.oldAudit(), pair.newAudit(), entry.decidedAt()))) return null;
            var oldRights = reviewedScopesAt(pair.previous(), entry.decidedAt());
            var newRights = reviewedScopesAt(current, entry.decidedAt());
            if (oldRights.isEmpty() || newRights.isEmpty()) return null;
            Excerpt after = null;
            if (!historical) {
                var ready = snapshots.currentClaimEvidence(entry.currentClaimId());
                if (ready.size() != 1) return null;
                var item = ready.getFirst();
                if (!item.claimId().equals(entry.currentClaimId()) || !item.documentId().equals(current.getId())
                        || item.documentVersion() != current.getDocumentVersion()) return null;
                after = new Excerpt(item.title(), item.officialUrl(), item.documentVersion(), item.excerpt(),
                        item.related().stream().filter(r -> "CONDITION".equals(r.role())).map(r -> r.text()).toList(),
                        item.related().stream().filter(r -> "EXCEPTION".equals(r.role())).map(r -> r.text()).toList());
            }
            var previous = pair.previous();
            Excerpt before = null;
            if (oldRights.contains("EXCERPT") && mayExcerpt(previous)) {
                var old = pair.oldClaim();
                before = new Excerpt(previous.getTitle(), previous.getCanonicalUrl(), previous.getDocumentVersion(), old.body(),
                        old.relations().stream().filter(r -> "CONDITION".equals(r.role())).map(r -> r.text()).toList(),
                        old.relations().stream().filter(r -> "EXCEPTION".equals(r.role())).map(r -> r.text()).toList());
            }
            return new Step(before, after, historical && newRights.contains("EXCERPT") && mayExcerpt(current));
        } catch (SourceReviewException | IllegalArgumentException unavailable) {
            return null;
        }
    }

    // An approved version-specific grant must already exist when the link is recorded.
    // Follow predecessors as of that instant; tied timestamps must not select an arbitrary row.
    private Set<String> reviewedScopesAt(SourceDocument doc, OffsetDateTime when) {
        var grants = jdbc.query("""
                SELECT CASE WHEN u.decision='ALLOWED' AND u.privacy_reviewed AND u.third_party_reviewed AND
                       (string_to_array(u.allowed_scope,',') @> ARRAY['STORE','EXTRACT','REVIEW']
                        OR 'STORE_EXTRACT_REVIEW'=ANY(string_to_array(u.allowed_scope,','))) THEN u.allowed_scope ELSE '' END
                FROM source_document_usage_review u WHERE u.source_document_id=? AND u.document_version=? AND u.raw_sha256=?
                    AND u.decided_at<=? AND NOT EXISTS (SELECT 1 FROM source_document_usage_review s
                        WHERE s.previous_review_id=u.id AND s.decided_at<=?)
                LIMIT 2
                """, (rs,n) -> rs.getString(1), doc.getId(),doc.getDocumentVersion(),doc.getRawSha256(),when,when);
        return grants.size() == 1 && !grants.getFirst().isBlank() ? Set.of(grants.getFirst().split(",")) : Set.of();
    }

    boolean mayMentionGap(UUID lastVerified, String lastClaim) {
        var previous = documents.findWithSourceRegistryById(lastVerified).orElseThrow();
        var next = documents.findBySourceRegistry_IdAndDocumentVersion(previous.getSourceRegistry().getId(),previous.getDocumentVersion()+1);
        if (next.isEmpty() || next.get().getStatus()!=SourceDocumentStatus.ACTIVE) return false;
        var doc = next.get();
        try {
            reviews.checkDocument(doc,doc.getRawSha256());
            reviews.requireUsage(doc);
            return previous.getCanonicalUrl().equals(doc.getCanonicalUrl()) && mayExcerpt(doc) && comparable(doc,previous)
                    && Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT count(*)=1 AND bool_and(current_candidate_id IS NULL AND outcome='NOT_IN_LATEST_EXTRACTION')
                        FROM source_claim_version_comparison WHERE current_document_id=? AND previous_candidate_id=?
                        """, Boolean.class, doc.getId(),lastClaim));
        } catch (SourceReviewException unavailable) {
            return false;
        }
    }

    private boolean mayExcerpt(SourceDocument document) {
        return Set.of(reviews.usageHistory(document).getFirst().allowedScope().split(",")).contains("EXCERPT");
    }

    private boolean intact(SourceDocument doc) {
        return doc.getOriginalContent() != null && doc.getNormalizedContent() != null
                && doc.getRawSha256().equals(SourceHashing.sha256(doc.getOriginalContent()))
                && doc.getContentSha256().equals(SourceHashing.sha256(doc.getNormalizedContent()));
    }

    private Pair inspect(SourceDocument current, String oldId, String newId, boolean inherited) {
        var previous = documents.findBySourceRegistry_IdAndDocumentVersion(current.getSourceRegistry().getId(), current.getDocumentVersion() - 1)
                .filter(v -> v.getStatus() == SourceDocumentStatus.SUPERSEDED).orElseThrow(() -> conflict("VERSION"));
        if (!intact(previous) || !previous.getCanonicalUrl().equals(current.getCanonicalUrl())) throw conflict("VERSION");
        reviews.requireUsage(previous);
        reviews.requireUsage(current);
        var oldClaims = reviews.readClaims(previous);
        var newClaims = reviews.readClaims(current);
        var oldClaim = oldClaims.stream().filter(c -> c.candidateId().equals(oldId)).findFirst().orElseThrow(() -> conflict("PAIR"));
        var newClaim = newClaims.stream().filter(c -> c.candidateId().equals(newId)).findFirst().orElseThrow(() -> conflict("PAIR"));
        var links = jdbc.query("SELECT previous_candidate_id,current_candidate_id FROM source_claim_version_comparison WHERE current_document_id=?",
                (rs,n) -> new Link(rs.getString(1), rs.getString(2)), current.getId());
        var linkedOld = links.stream().filter(l -> l.current() != null).map(Link::previous).collect(Collectors.toSet());
        var linkedNew = links.stream().map(Link::current).filter(Objects::nonNull).collect(Collectors.toSet());
        if (!inherited && (links.stream().noneMatch(l -> l.previous().equals(oldId) && l.current() == null) || linkedNew.contains(newId)))
            throw conflict("PAIR");
        var oldBundle = reviews.validateBundle(previous, oldClaim, true);
        var newBundle = reviews.validateBundle(current, newClaim, current.getStatus() == SourceDocumentStatus.SUPERSEDED);
        String before = previous.getNormalizedContent(), after = current.getNormalizedContent();
        // Count ALL unmatched candidates in this section, including pending or rejected alternatives.
        boolean unique = !oldBundle.hold() && !newBundle.hold() && !oldClaim.hold() && !newClaim.hold()
                && java.util.stream.Stream.concat(oldClaim.relations().stream(), newClaim.relations().stream()).noneMatch(r -> r.ambiguous())
                && oldClaim.extractorVersion().equals(newClaim.extractorVersion())
                && Objects.equals(previous.getTitle(), current.getTitle())
                && ClaimVersionMatcher.hasUnambiguousSection(previous.getTitle(), before, oldClaim.start())
                && ClaimVersionMatcher.sameSection(before, oldClaim.start(), after, newClaim.start());
        if (inherited) {
            unique = unique && links.stream().filter(l -> newId.equals(l.current())).count() == 1
                    && links.contains(new Link(oldId, newId)) && ClaimVersionMatcher.same(oldClaim, newClaim)
                    && oldClaims.stream().filter(c -> ClaimVersionMatcher.same(c, newClaim)
                        && ClaimVersionMatcher.sameSection(before,c.start(),after,newClaim.start())).count() == 1
                    && newClaims.stream().filter(c -> ClaimVersionMatcher.same(oldClaim,c)
                        && ClaimVersionMatcher.sameSection(before,oldClaim.start(),after,c.start())).count() == 1;
        } else {
            unique = unique && oldClaims.stream().filter(c -> !linkedOld.contains(c.candidateId())
                        && ClaimVersionMatcher.sameSection(before,c.start(),before,oldClaim.start())).count() == 1
                    && newClaims.stream().filter(c -> !linkedNew.contains(c.candidateId())
                        && ClaimVersionMatcher.sameSection(after,c.start(),after,newClaim.start())).count() == 1;
        }
        return new Pair(previous, approval(oldClaim), approval(newClaim), unique, oldClaim);
    }

    private boolean comparable(SourceDocument current, SourceDocument previous) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM source_registry r JOIN official_source_domain o
                    ON o.domain=r.official_domain AND o.organization_name=r.organization_name
                    WHERE r.id=? AND r.canonical_url=? AND r.enabled AND o.enabled)
                AND NOT EXISTS (SELECT 1 FROM document_change_observation
                  WHERE (source_document_id IN (?,?) AND last_result='INCOMPARABLE') OR (source_document_id=? AND change_detected AND ?))
                """, Boolean.class, current.getSourceRegistry().getId(), current.getCanonicalUrl(), current.getId(), previous.getId(), current.getId(), current.getStatus() == SourceDocumentStatus.ACTIVE));
    }

    private UUID approval(DocumentClaimReviewerService.Claim c) {
        return jdbc.query("""
                SELECT a.id FROM source_applicability_review r JOIN source_review_decision_audit a ON a.id=r.current_claim_approval_id
                JOIN source_chunk s ON s.id=? AND s.source_document_id=a.source_document_id
                JOIN source_document_claim c ON c.review_id=r.id AND c.source_chunk_id=s.id AND c.raw_sha256=a.reviewed_raw_sha256
                WHERE r.id=? AND a.review_id=r.id AND a.source_document_id=? AND a.reviewed_raw_sha256=?
                  AND r.review_target_kind='DOCUMENT_CLAIM' AND r.reviewed_raw_sha256=a.reviewed_raw_sha256
                  AND a.decision='APPROVED' AND r.review_status='APPROVED' AND s.review_status='APPROVED'
                  AND r.conditions_reviewed AND r.exceptions_reviewed AND r.revoked_at IS NULL AND r.reviewed_by=a.reviewer_account_id::text
                """, (rs,n) -> rs.getObject(1,UUID.class), c.chunkId(), c.reviewId(), c.documentId(), c.rawSha256()).stream().findFirst().orElse(null);
    }

    private List<Entry> latest(UUID doc) {
        return jdbc.query("""
                SELECT id,previous_claim_id,current_claim_id,decision,decided_at,previous_approval_id,current_approval_id,supersedes
                FROM reviewed_claim_change c WHERE current_document_id=?
                  AND NOT EXISTS (SELECT 1 FROM reviewed_claim_change n WHERE n.supersedes=c.id)
                ORDER BY decided_at,id
                """, (r,n) -> new Entry(r.getObject(1,UUID.class),r.getString(2),r.getString(3),Decision.valueOf(r.getString(4)),
                r.getObject(5,OffsetDateTime.class),r.getObject(6,UUID.class),r.getObject(7,UUID.class),r.getObject(8,UUID.class)), doc);
    }
    private record Link(String previous, String current) {}
    private static SourceReviewException conflict(String reason) {
        return new SourceReviewException(HttpStatus.CONFLICT, "CLAIM_CHANGE_" + reason);
    }
}
