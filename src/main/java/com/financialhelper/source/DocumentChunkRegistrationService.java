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
                             boolean privacyReviewed, boolean thirdPartyReviewed) {}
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
                () -> SourceReviewerService.requireReviewer(jdbc), List.of("STORE","EXTRACT","REVIEW"), () -> {}, ignored -> {});
    }

    Result registerManaged(TextOnlySourceRegistrationService.FetchedRegistration input, Permission permission,
            UUID expectedCurrentDocument, Runnable guard, java.util.function.Supplier<UUID> authority,
            List<String> approvedScopes, Runnable onChanged, java.util.function.Consumer<UUID> onDecision) {
        authority.get();
        if (permission == null || !permission.storageAndExtractionApproved() || !permission.privacyReviewed()
                || !permission.thirdPartyReviewed()) throw conflict("SOURCE_TEXT_REVIEW_REQUIRED");
        var source = input.snapshot();
        if (source.acquisitionType() != SourceAcquisitionType.HTML || !"fsc.go.kr".equalsIgnoreCase(source.officialDomain())
                || LegacyHtmlSourcePolicy.allowsLegacyPath(source.sourceRegistryId(), source.sourceKey()))
            throw conflict("SOURCE_TEXT_REGISTRY_INVALID");
        urls.validate(source.canonicalUrl(), source.officialDomain());
        if (input.title() == null || input.title().isBlank() || input.title().length() > 500)
            throw conflict("SOURCE_TEXT_METADATA_REVIEW_REQUIRED");
        String title = input.title().strip();
        ConsultationInputPrivacy.requireSafe(title);
        // Check the registry and latest rights before extraction, then recheck under the write locks.
        transaction.executeWithoutResult(status -> {
            guard.run();
            checkRegistry(source);
            current(source.sourceRegistryId());
        });
        DocumentHtmlText article;
        try { article = DocumentHtmlText.extract(input.html()); }
        catch (IllegalArgumentException unsupported) { throw new UnsupportedStructure(unsupported); }
        byte[] bytes = article.text().getBytes(StandardCharsets.UTF_8);
        String hash = SourceHashing.sha256(bytes);
        var parsed = new SourceIngestionData.Parsed(source.canonicalUrl(), title, input.publishedAt(),
                OffsetDateTime.now(), "text/plain;charset=UTF-8", null, null, hash, hash, bytes, article.text());
        String submittedHash = SourceHashing.sha256(input.html());
        boolean unchanged = transaction.execute(status -> {
            guard.run();
            checkRegistry(source);
            var previous=current(source.sourceRegistryId());
            if ((previous==null || !hash.equals(previous.getContentSha256()))
                    && !Objects.equals(expectedCurrentDocument, previous==null ? null : previous.getId()))
                throw conflict("SOURCE_DOCUMENT_VERSION_CHANGED");
            return previous!=null && hash.equals(previous.getContentSha256());
        });
        if (!unchanged && expectedCurrentDocument!=null) onChanged.run();
        var definitions = unchanged ? List.<SourceChunkData.Definition>of() : chunking.prepareHtml(title,article);
        return transaction.execute(status -> {
            UUID reviewer = authority.get();
            guard.run();
            checkRegistry(source);
            var previous = current(source.sourceRegistryId());
            boolean same = previous != null && hash.equals(previous.getContentSha256());
            if (!same && !Objects.equals(expectedCurrentDocument, previous == null ? null : previous.getId()))
                throw conflict("SOURCE_DOCUMENT_VERSION_CHANGED");
            if (same && (!title.equals(previous.getTitle()) || !Objects.equals(input.publishedAt(), previous.getPublishedAt())))
                throw conflict("SOURCE_TEXT_METADATA_REVIEW_REQUIRED");
            var saved = writer.saveIfCurrent(source, parsed);
            documents.flush();
            var document = documents.findBySourceRegistry_IdAndStatus(source.sourceRegistryId(), SourceDocumentStatus.ACTIVE)
                    .orElseThrow();
            if (!same) {
                var decision = usage.recordDecision(reviewer, document.getId(), hash, document.getDocumentVersion(), permission.basisUrl(),
                        approvedScopes, true, true, "ALLOWED", permission.reason(), null);
                jdbc.update("""
                        INSERT INTO source_text_registration(source_document_id, submitted_html_sha256, extraction_selector,
                            extraction_version, usage_review_id, document_version, stored_text_sha256, registered_by)
                        VALUES (?,?,?,?,?,?,?,?)
                        """, document.getId(), submittedHash, article.selector(), DocumentHtmlText.VERSION, decision.id(),
                        document.getDocumentVersion(), hash, reviewer);
                onDecision.accept(decision.id());
            }
            for (var definition : definitions) chunks.saveIfAbsent(document, definition);
            return new Result(document.getId(), document.getDocumentVersion(), saved.outcome(), unchanged
                    ? jdbc.queryForObject("select count(*) from source_chunk where source_document_id=?",Integer.class,document.getId())
                    : definitions.size());
        });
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
                SELECT EXISTS (SELECT 1 FROM source_text_registration WHERE source_document_id=? AND extraction_version=?)
                """, Boolean.class, document.getId(), DocumentHtmlText.VERSION))) throw conflict("SOURCE_TEXT_LEGACY_VERSION_REVIEW_REQUIRED");
        usage.checkDocument(document, document.getRawSha256());
        usage.requireUsage(document);
        return document;
    }

    static final class UnsupportedStructure extends IllegalArgumentException {
        UnsupportedStructure(IllegalArgumentException cause) { super(cause.getMessage(),cause); }
    }

    private static SourceReviewException conflict(String code) { return new SourceReviewException(HttpStatus.CONFLICT, code); }
}
