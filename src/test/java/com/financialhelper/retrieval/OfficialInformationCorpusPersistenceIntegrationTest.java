package com.financialhelper.retrieval;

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

    private SourceChunk chunk;
    private RetrievalGeneration generation;

    @BeforeEach
    void createOwnedReadyCorpus() {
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

}
