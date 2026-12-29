package com.financialhelper.source;

import com.financialhelper.consultation.ConsultationInputPrivacy;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Internal HTML registration. No search publication, indexing, or claim preparation. */
@Service
public class DocumentChunkRegistrationService {
    private final SourceRegistryRepository registries;
    private final SourceDocumentRepository documents;
    private final SourceDocumentWriter writer;
    private final SourceChunkingService chunking;
    private final SourceChunkPersistenceService chunks;
    private final DocumentUsageReviewService usage;
    private final OfficialSourceDomainRepository domains;
    private final SourceUrlPolicy urls;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public DocumentChunkRegistrationService(SourceRegistryRepository registries, SourceDocumentRepository documents,
            SourceDocumentWriter writer, SourceChunkingService chunking, SourceChunkPersistenceService chunks,
            DocumentUsageReviewService usage, OfficialSourceDomainRepository domains, SourceUrlPolicy urls,
            JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.registries = registries;
        this.documents = documents;
        this.writer = writer;
        this.chunking = chunking;
        this.chunks = chunks;
        this.usage = usage;
        this.domains = domains;
        this.urls = urls;
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactions);
    }

    public record Permission(String basisUrl, String reason, boolean storageAndExtractionApproved,
                             boolean privacyReviewed, boolean thirdPartyReviewed, String reviewedBodySha256, String reviewedEditionSha256) {
        public Permission(String basisUrl, String reason, boolean approved, boolean privacy, boolean thirdParty, String body) {
            this(basisUrl, reason, approved, privacy, thirdParty, body, null);
        }
        public Permission(String basisUrl, String reason, boolean approved, boolean privacy, boolean thirdParty) {
            this(basisUrl, reason, approved, privacy, thirdParty, null);
        }
    }
    public record Result(UUID documentId, int version, SourceIngestionResult.Outcome outcome, int chunks) {}

    @Transactional(propagation = Propagation.NEVER)
    public Result register(TextOnlySourceRegistrationService.FetchedRegistration input, Permission permission,
                           UUID expectedCurrentDocument) {
        return register(input, permission, expectedCurrentDocument, () -> {});
    }

    @Transactional(propagation = Propagation.NEVER)
    public Result register(TextOnlySourceRegistrationService.FetchedRegistration input, Permission permission,
                           UUID expectedCurrentDocument, Runnable guard) {
        return registerManaged(input, permission, expectedCurrentDocument, guard,
                () -> SourceReviewerService.requireReviewer(jdbc), List.of("STORE","EXTRACT","REVIEW"), () -> {}, ignored -> {},null);
    }

    Result registerManaged(TextOnlySourceRegistrationService.FetchedRegistration input, Permission permission,
            UUID expectedCurrentDocument, Runnable guard, java.util.function.Supplier<UUID> authority,
            List<String> approvedScopes, Runnable onChanged, java.util.function.Consumer<UUID> onDecision,
            OfficialDocumentAttachments.Preview pdf) {
        authority.get();
        if (permission == null || !permission.storageAndExtractionApproved() || !permission.privacyReviewed()
                || !permission.thirdPartyReviewed()) throw conflict("SOURCE_TEXT_REVIEW_REQUIRED");
        var source = input.snapshot();
        boolean syndicated = "korea.kr".equalsIgnoreCase(source.officialDomain());
        if (source.acquisitionType() != SourceAcquisitionType.HTML ||
                (syndicated ? pdf != null : !"fsc.go.kr".equalsIgnoreCase(source.officialDomain())))
            throw conflict("SOURCE_TEXT_REGISTRY_INVALID");
        urls.validate(source.canonicalUrl(), source.officialDomain());
        if (input.title() == null || input.title().isBlank() || input.title().length() > 500)
            throw conflict("SOURCE_TEXT_METADATA_REVIEW_REQUIRED");
        String title = input.title().strip();
        ConsultationInputPrivacy.requireSafe(title);
        var uri = java.net.URI.create(source.canonicalUrl());
        boolean news = syndicated && !KoreaPolicyNews.mobilePress(uri);
        // Check the registry and latest rights before extraction, then recheck under the write locks.
        String priorScope = transaction.execute(status -> {
            guard.run();
            checkRegistry(source);
            var active=current(source.sourceRegistryId());
            if (active!=null && !Boolean.TRUE.equals(jdbc.queryForObject("""
                    select exists(select from source_text_registration where source_document_id=? and extraction_version=?)
                    """,Boolean.class,active.getId(),pdf==null ? DocumentHtmlText.VERSION : OfficialDocumentAttachments.POLICY)))
                throw conflict("DOCUMENT_ATTACHMENT_REVIEW_REQUIRED");
            if (news && !Objects.equals(expectedCurrentDocument, active == null ? null : active.getId()))
                throw conflict("SOURCE_DOCUMENT_VERSION_CHANGED");
            return news && active != null ? jdbc.queryForObject(
                    "select reviewed_body_sha256 from source_text_registration where source_document_id=?",
                    String.class, active.getId()) : null;
        });
        String scope = null;
        DocumentHtmlText article;
        try {
            if (syndicated) {
                if (input.publishedAt()==null || input.html().length()>2_000_000)
                    throw new IllegalArgumentException("Incomplete syndicated edition");
                var dom = org.jsoup.Jsoup.parse(input.html());
                if (news && !dom.select(KoreaPolicyNews.BODY + " > div.imageWrap").isEmpty()) {
                    scope = permission.reviewedBodySha256() == null ? priorScope : permission.reviewedBodySha256();
                }
                String reviewedBody = permission.reviewedBodySha256() == null ? scope : permission.reviewedBodySha256();
                if (permission.reviewedEditionSha256() != null && (reviewedBody == null ||
                        !KoreaPolicyNews.editionFingerprint(reviewedBody, title, input.publishedAt()).equals(permission.reviewedEditionSha256())))
                    throw conflict("SOURCE_DOCUMENT_VERSION_CHANGED");
                article=KoreaPolicyNews.reviewedText(dom,uri,reviewedBody);
            } else article = pdf==null ? DocumentHtmlText.extract(input.html()) : OfficialDocumentAttachments.blocks(pdf.text());
        }
        catch (IllegalArgumentException unsupported) { throw new UnsupportedStructure(unsupported); }
        final String reviewedScope = scope;
        boolean scopeChanged = !Objects.equals(priorScope, reviewedScope);
        byte[] bytes = article.text().getBytes(StandardCharsets.UTF_8);
        String hash = SourceHashing.sha256(bytes);
        var parsed = new SourceIngestionData.Parsed(source.canonicalUrl(), title, input.publishedAt(),
                OffsetDateTime.now(), "text/plain;charset=UTF-8", null, null, hash, hash, bytes, article.text());
        String submittedHash = SourceHashing.sha256(input.html());
        boolean unchanged = transaction.execute(status -> {
            guard.run();
            checkRegistry(source);
            var previous=current(source.sourceRegistryId());
            if ((news || previous==null || !hash.equals(previous.getContentSha256()))
                    && !Objects.equals(expectedCurrentDocument, previous==null ? null : previous.getId()))
                throw conflict("SOURCE_DOCUMENT_VERSION_CHANGED");
            return previous!=null && hash.equals(previous.getContentSha256()) && !scopeChanged && sameAttachment(previous,pdf);
        });
        if (!unchanged && expectedCurrentDocument!=null) onChanged.run();
        var definitions = unchanged ? List.<SourceChunkData.Definition>of() : chunking.prepareHtml(title,article);
        return transaction.execute(status -> {
            UUID reviewer = authority.get();
            guard.run();
            checkRegistry(source);
            var previous = current(source.sourceRegistryId());
            boolean same = previous != null && hash.equals(previous.getContentSha256()) && !scopeChanged && sameAttachment(previous,pdf);
            if ((news || !same) && !Objects.equals(expectedCurrentDocument, previous == null ? null : previous.getId()))
                throw conflict("SOURCE_DOCUMENT_VERSION_CHANGED");
            if (same && (!title.equals(previous.getTitle()) || !Objects.equals(input.publishedAt(), previous.getPublishedAt())))
                throw conflict("SOURCE_TEXT_METADATA_REVIEW_REQUIRED");
            if (!same && pdf==null) {
                // Serialize the cross-site duplicate check with the insertion, after tokenization.
                jdbc.query("select pg_advisory_xact_lock(hashtextextended('managed HTML editions',0))", rs -> {});
                checkHtmlDuplicate(source.sourceRegistryId(), source.officialDomain(), title, input.publishedAt(), hash);
            }
            if (pdf!=null) {
                String identity=pdf.selection().sha256();
                jdbc.query("select pg_advisory_xact_lock(hashtextextended(?,0))",rs->{},identity);
                if (Boolean.TRUE.equals(jdbc.queryForObject("""
                        select exists(select from source_text_registration t join source_document d on d.id=t.source_document_id
                        where t.attachment_sha256=? and d.status='ACTIVE' and d.source_registry_id<>?)
                        """,Boolean.class,identity,source.sourceRegistryId()))) throw conflict("DOCUMENT_ATTACHMENT_ALREADY_REGISTERED");
            }
            var saved = writer.saveIfCurrent(source, parsed,previous!=null && !same && (pdf!=null || scopeChanged));
            documents.flush();
            var document = documents.findBySourceRegistry_IdAndStatus(source.sourceRegistryId(), SourceDocumentStatus.ACTIVE)
                    .orElseThrow();
            if (!same) {
                if (syndicated) document.recordSyndicatedAuthor(KoreaPolicyNews.ISSUER);
                var decision = usage.recordDecision(reviewer, document.getId(), hash, document.getDocumentVersion(), permission.basisUrl(),
                        approvedScopes, true, true, "ALLOWED", permission.reason(), null);
                jdbc.update("""
                        INSERT INTO source_text_registration(source_document_id, submitted_html_sha256, extraction_selector,
                            extraction_version, usage_review_id, document_version, stored_text_sha256, registered_by,attachment_url,attachment_sha256,syndicated_text_license,reviewed_body_sha256)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                        """, document.getId(), submittedHash, article.selector(), pdf==null ? DocumentHtmlText.VERSION : OfficialDocumentAttachments.POLICY, decision.id(),
                        document.getDocumentVersion(), hash, reviewer,pdf==null?null:pdf.selection().url(),pdf==null?null:pdf.selection().sha256(),
                        syndicated ? "KOGL-1" : null, reviewedScope);
                onDecision.accept(decision.id());
            }
            for (var definition : definitions) chunks.saveIfAbsent(document, definition);
            return new Result(document.getId(), document.getDocumentVersion(), saved.outcome(), unchanged
                    ? jdbc.queryForObject("select count(*) from source_chunk where source_document_id=?",Integer.class,document.getId())
                    : definitions.size());
        });
    }

    private boolean sameAttachment(SourceDocument previous,OfficialDocumentAttachments.Preview pdf) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists(select from source_text_registration where source_document_id=?
                and attachment_url is not distinct from ? and attachment_sha256 is not distinct from ?)
                """,Boolean.class,previous.getId(),pdf==null?null:pdf.selection().url(),pdf==null?null:pdf.selection().sha256()));
    }

    void checkHtmlDuplicate(UUID registryId, String domain, String title, java.time.LocalDate published, String hash) {
        String titleKey=editionTitle(title);
        var matches=jdbc.query("""
                select d.title,d.content_sha256 from source_document d
                join source_text_registration t on t.source_document_id=d.id
                where d.status='ACTIVE' and d.source_registry_id is distinct from ? and t.extraction_version=?
                and (d.content_sha256=? or (d.official_domain<>? and d.published_at=?))
                """,(rs,n)->hash.equals(rs.getString(2)) || titleKey.equals(editionTitle(rs.getString(1))),
                registryId,DocumentHtmlText.VERSION,hash,domain,published);
        if (matches.contains(true))
            throw conflict("DOCUMENT_SYNDICATED_DUPLICATE");
    }

    private static String editionTitle(String title) {
        return java.text.Normalizer.normalize(title, java.text.Normalizer.Form.NFKC)
                .replaceFirst("^\\[(?:보도자료|보도참고)\\]","").replaceAll("[\\p{P}\\p{Z}\\s]+","");
    }

    private void checkRegistry(SourceIngestionData.Snapshot snapshot) {
        var registry = registries.findForUpdateById(snapshot.sourceRegistryId()).orElseThrow();
        if (!registry.isEnabled() || !snapshot.equals(SourceIngestionData.Snapshot.from(registry))
                || !domains.existsByDomainAndEnabledTrue(snapshot.officialDomain())) throw conflict("SOURCE_REGISTRY_CHANGED");
    }

    private SourceDocument current(UUID registry) {
        var active = documents.findBySourceRegistry_IdAndStatus(registry, SourceDocumentStatus.ACTIVE).orElse(null);
        if (active == null) return null;
        var document = documents.findForUpdateById(active.getId()).orElseThrow();
        if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM source_text_registration WHERE source_document_id=? AND extraction_version in (?,?))
                """, Boolean.class, document.getId(), DocumentHtmlText.VERSION,OfficialDocumentAttachments.POLICY))) throw conflict("SOURCE_TEXT_LEGACY_VERSION_REVIEW_REQUIRED");
        usage.checkDocument(document, document.getRawSha256());
        usage.requireUsage(document);
        return document;
    }

    static final class UnsupportedStructure extends IllegalArgumentException {
        UnsupportedStructure(IllegalArgumentException cause) { super(cause.getMessage(),cause); }
    }

    private static SourceReviewException conflict(String code) { return new SourceReviewException(HttpStatus.CONFLICT, code); }
}
