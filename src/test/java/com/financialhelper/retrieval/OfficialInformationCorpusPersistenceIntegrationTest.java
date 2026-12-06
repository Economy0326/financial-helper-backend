package com.financialhelper.retrieval;

import com.financialhelper.consultation.FinancialTopic;
import com.financialhelper.source.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Real source, chunk, index and active-generation repositories; no remote clients. */
@SpringBootTest
@ActiveProfiles("test")
@Transactional
class OfficialInformationCorpusPersistenceIntegrationTest {
    private static final OffsetDateTime NOW = OffsetDateTime.of(
            2026, 1, 3, 0, 0, 0, 0, ZoneOffset.UTC);
    @Autowired private JdbcTemplate jdbc;
    @Autowired private SourceRegistryRepository registries;
    @Autowired private SourceDocumentRepository documents;
    @Autowired private SourceChunkConfigurationRepository configurations;
    @Autowired private SourceChunkRepository chunks;
    @Autowired private RetrievalGenerationRepository generations;
    @Autowired private SourceChunkIndexingRepository indexings;
    @Autowired private ActiveRetrievalGenerationPersistenceService active;
    @Autowired private ReviewedSourceApplicabilityService applicability;

    private SourceChunk chunk;
    private RetrievalGeneration generation;
    private java.util.List<java.util.Map<String, Object>> previousActiveGeneration;

    @BeforeEach
    void createOwnedReadyCorpus() {
        previousActiveGeneration = jdbc.queryForList("SELECT retrieval_generation_id, switched_at, activation_revision FROM active_retrieval_generation WHERE singleton_key = TRUE");
        String suffix = UUID.randomUUID().toString().replace("-", "");
        UUID registryId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO source_registry (id, source_key, organization_name,
                    official_domain, canonical_url, acquisition_type, enabled,
                    created_at, updated_at, content_selector)
                VALUES (?, ?, ?, ?, ?, ?, TRUE, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, NULL)
                """, registryId, "r04-" + suffix, "㈜KB국민카드", "mapps.kbcard.com",
                "https://mapps.kbcard.com/r04-fixture/" + suffix,
                SourceAcquisitionType.HTML.name());
        SourceRegistry registry = registries.findById(registryId).orElseThrow();
        String body = "신용카드 분실 부정사용 공식 정보";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        SourceDocument document = new SourceDocument(registry, 1,
                new SourceIngestionData.Parsed(registry.getCanonicalUrl(), "공식 테스트 문서",
                        null, NOW, "text/html", null, null,
                        SourceHashing.sha256(bytes), SourceHashing.sha256(body), bytes, body));
        document.setApplicabilityWindow(LocalDate.of(2025, 1, 1),
                LocalDate.of(2026, 12, 31));
        document = documents.saveAndFlush(document);
        SourceChunkConfiguration config = configurations.saveAndFlush(
                new SourceChunkConfiguration("r04-" + suffix, "{}", NOW));
        chunk = new SourceChunk(document, config,
                new SourceChunkData.Definition(config.getConfigVersion(), "{}", 0, body,
                        null, "제1조", "1", "page:1", 0, body.length(), "{}"), NOW);
        chunk.approve(NOW);
        chunk = chunks.saveAndFlush(chunk);
        generation = generations.saveAndFlush(new RetrievalGeneration(
                new RetrievalGenerationData.Definition("r04-" + suffix,
                        "representation-v1", "model", "revision-1", "tokenizer",
                        "revision-1", "{}", "{}", "{}"), NOW));
        SourceChunkIndexing indexing = indexings.saveAndFlush(
                new SourceChunkIndexing(chunk, generation, NOW));
        indexing.markProcessing(NOW.plusSeconds(1));
        indexing.markReady(NOW.plusSeconds(2), "{}");
        indexings.saveAndFlush(indexing);
        generation.markProcessing(NOW.plusSeconds(1));
        generation.markReady(1, NOW.plusSeconds(3));
        generations.saveAndFlush(generation);
        active.activate(generation.getId());
    }

    @org.junit.jupiter.api.AfterEach
    void restoreActiveGeneration() {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) return;
        jdbc.update("DELETE FROM active_retrieval_generation WHERE singleton_key = TRUE");
        if (!previousActiveGeneration.isEmpty()) {
            var previous = previousActiveGeneration.getFirst();
            jdbc.update("INSERT INTO active_retrieval_generation(singleton_key, retrieval_generation_id, switched_at, activation_revision) VALUES (TRUE, ?, ?, ?)",
                    previous.get("retrieval_generation_id"), previous.get("switched_at"), previous.get("activation_revision"));
        }
    }

    @Test
    void topicReviewRequiresMatchingTopicScopeDateAndReadyChunk() {
        UUID id = UUID.randomUUID();
        SourceDocument document = chunk.getSourceDocument();
        jdbc.update("""
                INSERT INTO source_applicability_review (id, source_document_id, reviewed_raw_sha256,
                    scope_kind, scenario, review_target_kind, financial_topic, institution_name,
                    applicability_start_date, applicability_end_date, review_status,
                    conditions_reviewed, exceptions_reviewed, reviewed_by, reviewed_at)
                VALUES (?, ?, ?, 'INSTITUTION_SPECIFIC', NULL, 'TOPIC', 'DEPOSITS_ACCOUNTS',
                    '㈜KB국민카드', DATE '2025-01-01', DATE '2026-12-31',
                    'APPROVED', TRUE, TRUE, 'synthetic fixture', CURRENT_TIMESTAMP)
                """, id, document.getId(), document.getRawSha256());
        jdbc.update("""
                INSERT INTO source_applicability_chunk
                    (review_id, source_document_id, source_chunk_id, evidence_role)
                VALUES (?, ?, ?, 'SUPPORT')
                """, id, document.getId(), chunk.getId());
        var ready = new RetrievalCorpusSnapshotService(indexings).readyChunks(generation.getId());
        assertThat(applicability.eligibleTopic(FinancialTopic.DEPOSITS_ACCOUNTS,
                LocalDate.of(2026, 1, 2), "㈜KB국민카드", null, ready)).containsKey(chunk.getId());
        assertThat(applicability.eligibleTopic(FinancialTopic.DEPOSITS_ACCOUNTS,
                LocalDate.of(2026, 1, 2), null, null, ready)).isEmpty();
        assertThat(applicability.eligibleTopic(FinancialTopic.INSURANCE,
                LocalDate.of(2026, 1, 2), "㈜KB국민카드", null, ready)).isEmpty();
        assertThat(applicability.eligibleTopic(FinancialTopic.DEPOSITS_ACCOUNTS,
                LocalDate.of(2027, 1, 2), "㈜KB국민카드", null, ready)).isEmpty();
        jdbc.update("""
                UPDATE source_applicability_review SET review_status = 'REVOKED',
                    revoked_at = CURRENT_TIMESTAMP, revoked_by = 'synthetic fixture',
                    revocation_reason = 'test revocation' WHERE id = ?
                """, id);
        assertThat(applicability.eligibleTopic(FinancialTopic.DEPOSITS_ACCOUNTS,
                LocalDate.of(2026, 1, 2), "㈜KB국민카드", null, ready)).isEmpty();
    }

    @Test
    void parsedSyntheticHtmlVersionNeedsItsOwnReviewedChunkBeforeSearch() {
        SourceDocument previous = chunk.getSourceDocument();
        previous.supersede(NOW.plusSeconds(4));
        documents.saveAndFlush(previous);
        SourceRegistry registry = previous.getSourceRegistry();
        String html = "<html><body><main><h1>합성 카드 정보</h1><p>"
                + "접수와 조사 및 결과 확인은 각각 다른 단계입니다. ".repeat(8)
                + "</p></main></body></html>";
        byte[] raw = html.getBytes(StandardCharsets.UTF_8);
        var extracted = new HtmlSourceDocumentParser().parse(SourceIngestionData.Snapshot.from(registry),
                new SourceIngestionData.Fetched(registry.getCanonicalUrl(), "text/html", null, null,
                        raw, NOW.plusSeconds(5)));
        byte[] textBytes = extracted.normalizedContent().getBytes(StandardCharsets.UTF_8);
        String textHash = SourceHashing.sha256(textBytes);
        var parsed = new SourceIngestionData.Parsed(extracted.resolvedUrl(), extracted.title(), extracted.publishedAt(),
                extracted.retrievedAt(), "text/plain;charset=UTF-8", null, null,
                textHash, textHash, textBytes, extracted.normalizedContent());
        SourceDocument current = new SourceDocument(registry, 2, parsed);
        current.setApplicabilityWindow(LocalDate.of(2025, 1, 1), LocalDate.of(2026, 12, 31));
        current = documents.saveAndFlush(current);
        assertThat(current.getRawSha256()).isEqualTo(textHash);
        assertThat(current.getDocumentVersion()).isEqualTo(2);

        String body = parsed.normalizedContent();
        SourceChunk next = new SourceChunk(current, chunk.getChunkConfiguration(),
                new SourceChunkData.Definition(chunk.getChunkConfiguration().getConfigVersion(),
                        "{}", 0, body, null, null, null,
                        "normalized-content:utf16:0-" + body.length(), 0, body.length(), "{}"), NOW);
        next.approve(NOW);
        next = chunks.saveAndFlush(next);
        assertThat(next.getBody()).isEqualTo(current.getNormalizedContent());
        SourceChunkIndexing indexing = new SourceChunkIndexing(next, generation, NOW);
        indexing.markProcessing(NOW.plusSeconds(5));
        indexing.markReady(NOW.plusSeconds(6), "{}");
        indexings.saveAndFlush(indexing);

        chunk = next;
        assertThat(topicMatches()).doesNotContainKey(next.getId());
        UUID review = reviewed("COMMON", null);
        assertThat(topicMatches()).containsKey(next.getId());
        jdbc.update("""
                UPDATE source_applicability_review SET review_status = 'REVOKED',
                    revoked_at = CURRENT_TIMESTAMP, revoked_by = 'fixture',
                    revocation_reason = 'synthetic revocation' WHERE id = ?
                """, review);
        assertThat(topicMatches()).doesNotContainKey(next.getId());
    }

    @Test
    void revokedChunkIsExcludedEvenWhenItsIndexingRemainsReady() {
        chunk.revokeApproval(NOW.plusSeconds(4));
        chunks.saveAndFlush(chunk);
        assertThat(ready()).extracting(RetrievalCorpusSnapshotService.EligibleChunk::sourceChunkId)
                .doesNotContain(chunk.getId());
    }

    @Test
    void supersededDocumentIsExcludedEvenWhenItsChunkAndIndexingRemainReady() {
        SourceDocument document = documents.findById(chunk.getSourceDocument().getId()).orElseThrow();
        document.supersede(NOW.plusSeconds(4));
        documents.saveAndFlush(document);
        assertThat(ready()).extracting(RetrievalCorpusSnapshotService.EligibleChunk::sourceChunkId)
                .doesNotContain(chunk.getId());
    }

    @Test
    void commonReviewAllowsInstitutionUnknownOnlyForReviewedSupport() {
        assertThat(topicMatches()).isEmpty();
        UUID review = reviewed("COMMON", null);
        var matches = topicMatches();
        assertThat(matches).containsKey(chunk.getId());
        assertThat(matches.get(chunk.getId()).reviewId()).isEqualTo(review);
    }

    @Test
    void institutionReviewNeverLeaksToUnknownOrAnotherInstitution() {
        reviewed("INSTITUTION_SPECIFIC", "㈜KB국민카드");
        assertThat(topicMatches()).isEmpty();
        assertThat(applicability.eligibleTopic(FinancialTopic.DEPOSITS_ACCOUNTS,
                LocalDate.of(2026, 1, 2), "다른 카드사", "개인 신용카드", ready())).isEmpty();
        assertThat(applicability.eligibleTopic(FinancialTopic.DEPOSITS_ACCOUNTS,
                LocalDate.of(2026, 1, 2), "㈜KB국민카드", "개인 신용카드", ready())).containsKey(chunk.getId());
    }

    @Test
    void reviewIsBoundToProductDateAndCurrentApproval() {
        UUID review = reviewed("COMMON", null);
        assertThat(applicability.eligibleTopic(FinancialTopic.DEPOSITS_ACCOUNTS,
                LocalDate.of(2026, 1, 2), null, "체크카드", ready())).isEmpty();
        assertThat(applicability.eligibleTopic(FinancialTopic.DEPOSITS_ACCOUNTS,
                LocalDate.of(2027, 1, 2), null, "개인 신용카드", ready())).isEmpty();
        jdbc.update("""
                UPDATE source_applicability_review SET review_status = 'REVOKED',
                    revoked_at = CURRENT_TIMESTAMP, revoked_by = 'fixture',
                    revocation_reason = 'fixture revocation' WHERE id = ?
                """, review);
        assertThat(topicMatches()).isEmpty();
    }

    @Test
    void pendingReviewDoesNotBecomeSearchableFromAnApprovedChunk() {
        UUID review = UUID.randomUUID();
        SourceDocument document = chunk.getSourceDocument();
        jdbc.update("""
                INSERT INTO source_applicability_review (id, source_document_id,
                    reviewed_raw_sha256, scope_kind, review_target_kind, financial_topic, product_type,
                    applicability_start_date)
                VALUES (?, ?, ?, 'COMMON', 'TOPIC', 'DEPOSITS_ACCOUNTS',
                    '개인 신용카드', DATE '2025-01-01')
                """, review, document.getId(), document.getRawSha256());
        jdbc.update("""
                INSERT INTO source_applicability_chunk
                    (review_id, source_document_id, source_chunk_id, evidence_role)
                VALUES (?, ?, ?, 'SUPPORT')
                """, review, document.getId(), chunk.getId());
        assertThat(topicMatches()).isEmpty();
    }

    @Test
    void reviewWithWrongRawHashIsRejectedByDatabase() {
        SourceDocument document = chunk.getSourceDocument();
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO source_applicability_review (id, source_document_id,
                    reviewed_raw_sha256, scope_kind, scenario, product_type,
                    applicability_start_date)
                VALUES (?, ?, ?, 'COMMON', 'CARD_LOSS_UNAUTHORIZED_USE',
                    '개인 신용카드', DATE '2025-01-01')
                """, UUID.randomUUID(), document.getId(), "0".repeat(64)))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    @Test
    void revokedChunkCannotSatisfySupportOrQualifier() {
        reviewed("COMMON", null);
        chunk.revokeApproval(NOW.plusSeconds(4));
        chunks.saveAndFlush(chunk);
        assertThat(topicMatches()).isEmpty();
    }

    @Test
    void missingSupportAndUnreviewedConditionsFailClosed() {
        UUID review = reviewed("COMMON", null);
        jdbc.update("UPDATE source_applicability_review SET condition_required = TRUE WHERE id = ?", review);
        assertThat(topicMatches()).isEmpty();
        jdbc.update("UPDATE source_applicability_review SET condition_required = FALSE, exception_required = TRUE WHERE id = ?", review);
        assertThat(topicMatches()).isEmpty();
        jdbc.update("DELETE FROM source_applicability_chunk WHERE review_id = ?", review);
        assertThat(topicMatches()).isEmpty();
    }

    @Test
    void reviewCannotBorrowAChunkFromAnotherDocument() {
        UUID review = reviewed("COMMON", null);
        String suffix = UUID.randomUUID().toString().replace("-", "");
        UUID registryId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO source_registry (id, source_key, organization_name, official_domain,
                    canonical_url, acquisition_type, enabled, created_at, updated_at)
                VALUES (?, ?, '㈜KB국민카드', 'mapps.kbcard.com', ?, 'HTML', TRUE,
                    CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """, registryId, "r05-" + suffix, "https://mapps.kbcard.com/r05/" + suffix);
        SourceRegistry otherRegistry = registries.findById(registryId).orElseThrow();
        String text = "다른 문서";
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        SourceDocument otherDocument = documents.saveAndFlush(new SourceDocument(otherRegistry, 1,
                new SourceIngestionData.Parsed(otherRegistry.getCanonicalUrl(), "다른 문서", null,
                        NOW, "text/html", null, null, SourceHashing.sha256(bytes),
                        SourceHashing.sha256(text), bytes, text)));
        SourceChunk otherChunk = chunks.saveAndFlush(new SourceChunk(otherDocument,
                chunk.getChunkConfiguration(), new SourceChunkData.Definition(
                chunk.getChunkConfiguration().getConfigVersion(), "{}", 0, text,
                null, "제1조", "1", "page:1", 0, text.length(), "{}"), NOW));
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO source_applicability_chunk
                    (review_id, source_document_id, source_chunk_id, evidence_role)
                VALUES (?, ?, ?, 'CONDITION')
                """, review, chunk.getSourceDocument().getId(), otherChunk.getId()))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    @Test
    void conditionNotReadyInCurrentGenerationBlocksSupport() {
        UUID review = reviewed("COMMON", null);
        String body = chunk.getBody();
        SourceChunk condition = new SourceChunk(chunk.getSourceDocument(),
                chunk.getChunkConfiguration(), new SourceChunkData.Definition(
                chunk.getChunkConfiguration().getConfigVersion(), "{}", 1, body,
                null, "제2조", "1", "page:1#condition", 0, body.length(), "{}"), NOW);
        condition.approve(NOW);
        condition = chunks.saveAndFlush(condition);
        jdbc.update("""
                INSERT INTO source_applicability_chunk
                    (review_id, source_document_id, source_chunk_id, evidence_role)
                VALUES (?, ?, ?, 'CONDITION')
                """, review, chunk.getSourceDocument().getId(), condition.getId());
        assertThat(topicMatches()).isEmpty();
    }

    @Test
    void reviewDoesNotTransferToAnotherTopicOrDocumentVersion() {
        reviewed("COMMON", null);
        assertThat(applicability.eligibleTopic(FinancialTopic.INSURANCE, LocalDate.of(2026, 1, 2),
                null, "개인 신용카드", ready())).isEmpty();
        SourceDocument document = chunk.getSourceDocument();
        document.supersede(NOW.plusSeconds(4));
        documents.saveAndFlush(document);
        String body = chunk.getBody();
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        SourceDocument next = new SourceDocument(document.getSourceRegistry(), 2,
                new SourceIngestionData.Parsed(document.getCanonicalUrl(), "새 판본", null,
                        NOW.plusSeconds(5), "text/html", null, null,
                        SourceHashing.sha256(bytes), SourceHashing.sha256(body), bytes, body));
        next.setApplicabilityWindow(LocalDate.of(2025, 1, 1), LocalDate.of(2026, 12, 31));
        next = documents.saveAndFlush(next);
        SourceChunk nextChunk = new SourceChunk(next, chunk.getChunkConfiguration(),
                new SourceChunkData.Definition(chunk.getChunkConfiguration().getConfigVersion(),
                        "{}", 0, body, null, "제1조", "1", "page:1", 0, body.length(), "{}"), NOW);
        nextChunk.approve(NOW);
        nextChunk = chunks.saveAndFlush(nextChunk);
        SourceChunkIndexing indexing = new SourceChunkIndexing(nextChunk, generation, NOW);
        indexing.markProcessing(NOW.plusSeconds(1));
        indexing.markReady(NOW.plusSeconds(2), "{}");
        indexings.saveAndFlush(indexing);
        assertThat(topicMatches()).isEmpty();
    }

    private List<RetrievalCorpusSnapshotService.EligibleChunk> ready() {
        return new RetrievalCorpusSnapshotService(indexings).readyChunks(generation.getId());
    }

    private UUID reviewed(String scope, String institution) {
        UUID id = UUID.randomUUID();
        SourceDocument document = chunk.getSourceDocument();
        jdbc.update("""
                INSERT INTO source_applicability_review (id, source_document_id, reviewed_raw_sha256,
                    scope_kind, review_target_kind, financial_topic, product_type, institution_name, applicability_start_date,
                    applicability_end_date, review_status, conditions_reviewed, exceptions_reviewed,
                    reviewed_by, reviewed_at)
                VALUES (?, ?, ?, ?, 'TOPIC', 'DEPOSITS_ACCOUNTS', '개인 신용카드', ?,
                    DATE '2025-01-01', DATE '2026-12-31', 'APPROVED', TRUE, TRUE, 'fixture', CURRENT_TIMESTAMP)
                """, id, document.getId(), document.getRawSha256(), scope, institution);
        jdbc.update("""
                INSERT INTO source_applicability_chunk (review_id, source_document_id, source_chunk_id, evidence_role)
                VALUES (?, ?, ?, 'SUPPORT')
                """, id, document.getId(), chunk.getId());
        return id;
    }

    private java.util.Map<UUID, ReviewedSourceApplicabilityService.Match> topicMatches() {
        return applicability.eligibleTopic(FinancialTopic.DEPOSITS_ACCOUNTS,
                LocalDate.of(2026, 1, 2), null, "개인 신용카드", ready());
    }
}
