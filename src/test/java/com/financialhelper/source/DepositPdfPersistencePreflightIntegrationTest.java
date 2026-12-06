package com.financialhelper.source;

import com.financialhelper.retrieval.KureRuntimeHttpClient;
import com.financialhelper.retrieval.KureRuntimeClient;
import com.financialhelper.retrieval.RetrievalCorpusSnapshotService;
import com.financialhelper.retrieval.ReviewedSourceApplicabilityService;
import com.financialhelper.retrieval.OfficialSourceRetrievalService;
import com.financialhelper.retrieval.SourceKeywordSearchService;
import com.financialhelper.retrieval.OfficialSearchRequest;
import com.financialhelper.consultation.FinancialTopic;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/** Explicit, isolated preflight only. Never registers or approves an operating source. */
@SpringBootTest
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "DEPOSIT_PDF_PREFLIGHT_PATH", matches = ".+")
class DepositPdfPersistencePreflightIntegrationTest {
    private static final String URL = "https://www.fsc.go.kr/comm/getFile?srvcId=BBSTY1&upperNo=84975&fileTy=ATTACH&fileNo=1";
    private static final String OBSERVED_HASH = "1b9df7cae3c3563f08e26194abb1c9735cd81dbe08dd79c9d7198066bcd4e989";

    @Autowired PdfSourceDocumentParser parser;
    @Autowired SourceDocumentWriter writer;
    @Autowired SourceDocumentRepository documents;
    @Autowired SourceChunkingService chunking;
    @Autowired SourceChunkRepository chunks;
    @Autowired JdbcTemplate jdbc;
    @Autowired KureRuntimeHttpClient kure;
    @Autowired RetrievalGenerationRepository generations;
    @Autowired SourceChunkIndexingRepository indexings;
    @Autowired ActiveRetrievalGenerationPersistenceService activeGeneration;
    @Autowired RetrievalCorpusSnapshotService corpus;
    @Autowired ReviewedSourceApplicabilityService applicability;
    @Autowired OfficialSourceRetrievalService retrieval;
    @Autowired SourceKeywordSearchService keywordSearch;

    @Test
    void officialPdfChunksPersistThenOnlySyntheticReviewedQuestionsBecomeSearchable() throws Exception {
        byte[] raw = Files.readAllBytes(Path.of(System.getenv("DEPOSIT_PDF_PREFLIGHT_PATH")));
        assertThat(SourceHashing.sha256(raw)).isEqualTo(OBSERVED_HASH);
        assertThat(kure.identifier()).isEqualTo("nlpai-lab/KURE-v2");
        assertThat(kure.revision()).isEqualTo("3431f86d399d666083890dbb882aced6708873bc");

        UUID sourceId = UUID.randomUUID();
        String key = "test-deposit-pdf-" + sourceId.toString().replace("-", "").substring(0, 20);
        jdbc.update("""
                INSERT INTO source_registry (id, source_key, organization_name, official_domain,
                  canonical_url, acquisition_type, enabled, created_at, updated_at, content_selector)
                VALUES (?, ?, '금융위원회', 'fsc.go.kr', ?, 'PDF', TRUE,
                  CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, NULL)
                """, sourceId, key, URL);
        var snapshot = new SourceIngestionData.Snapshot(sourceId, key, "금융위원회",
                "fsc.go.kr", URL,
                SourceAcquisitionType.PDF, null);
        var parsed = parser.parse(snapshot, new SourceIngestionData.Fetched(URL,
                "application/octet-stream", null, null, raw, OffsetDateTime.now(ZoneOffset.UTC)));
        assertThat(parsed.rawSha256()).isEqualTo(OBSERVED_HASH);
        assertThat(parsed.title()).isEqualTo("예금보호한도 상향 관련 주요 QA");
        assertThat(parsed.publishedAt()).isEqualTo(java.time.LocalDate.of(2025, 7, 22));
        writer.saveIfCurrent(snapshot, parsed);
        SourceDocument document = documents.findBySourceRegistry_IdAndStatus(sourceId,
                SourceDocumentStatus.ACTIVE).orElseThrow();
        UUID documentId = document.getId();
        assertThat(document.getDocumentVersion()).isEqualTo(1);
        assertThat(document.getRawSha256()).isEqualTo(OBSERVED_HASH);
        assertThat(document.getTitle()).isEqualTo(parsed.title());
        assertThat(document.getPublishedAt()).isEqualTo(parsed.publishedAt());

        List<SourceChunk> created = chunking.chunk(document);
        assertThat(created).allSatisfy(chunk -> assertThat(chunk.getId()).isNotNull());
        List<SourceChunk> saved = chunks.findAllBySourceDocument_IdOrderBySequenceAsc(documentId);
        assertThat(saved).hasSameSizeAs(created);
        assertThat(saved).allSatisfy(chunk -> {
            assertThat(chunk.getReviewStatus()).isEqualTo(SourceChunkReviewStatus.PENDING);
            assertThat(chunk.getBody()).isEqualTo(document.getNormalizedContent().substring(
                    chunk.getSourceStartOffset(), chunk.getSourceEndOffset()));
            assertThat(chunk.getLocator()).isEqualTo("normalized-content:utf16:"
                    + chunk.getSourceStartOffset() + "-" + chunk.getSourceEndOffset());
            assertThat(chunk.getPageReference()).startsWith("p.");
            assertThat(chunk.getSourceDocument().getId()).isEqualTo(documentId);
        });
        for (int number = 1; number <= 10; number++) {
            int questionNumber = number;
            String marker = questionNumber + ". ";
            List<SourceChunk> question = saved.stream()
                    .filter(chunk -> chunk.getParentSection() != null
                            && chunk.getParentSection().startsWith(marker)).toList();
            assertThat(question).as("question " + questionNumber).isNotEmpty();
            assertThat(question.getFirst().getBody()).contains(marker);
            assertThat(question).allSatisfy(chunk -> assertThat(chunk.getBody())
                    .doesNotContain((questionNumber == 10 ? 1 : questionNumber + 1) + ". "));
        }
        String ten = saved.stream().filter(chunk -> chunk.getParentSection() != null
                && chunk.getParentSection().startsWith("10. "))
                .map(SourceChunk::getBody).reduce("", (left, right) -> left + "\n" + right);
        assertThat(ten).contains("사고보험금", "※ (예)", "별도보호한도",
                "예금 등 보호상품으로 운용되는 금액");
        String two = saved.stream().filter(chunk -> chunk.getParentSection() != null
                && chunk.getParentSection().startsWith("2. "))
                .map(SourceChunk::getBody).reduce("", String::concat);
        assertThat(two).contains("보호상품으로 운용되는 경우", "ISA", "DC형");
        String six = saved.stream().filter(chunk -> chunk.getParentSection() != null
                && chunk.getParentSection().startsWith("6. "))
                .map(SourceChunk::getBody).reduce("", String::concat);
        assertThat(six).contains("이자", "약정이율", "중앙회가 정하는 이율");
        var reviewCandidates = new DepositPdfReviewCandidateSelector().select(document, saved);
        assertThat(reviewCandidates).extracting(DepositPdfReviewCandidateSelector.Candidate::question)
                .containsExactly(1, 2, 3, 5, 6, 7, 8, 9, 10);
        assertThat(reviewCandidates).extracting(DepositPdfReviewCandidateSelector.Candidate::supportChunkId)
                .doesNotContain(saved.get(0).getId(), saved.get(4).getId());
        assertThat(reviewCandidates.stream().filter(candidate -> Set.of(2, 6, 10)
                .contains(candidate.question())).toList())
                .allSatisfy(candidate -> assertThat(candidate.mandatoryContextPassages()).isNotEmpty());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM source_applicability_review WHERE source_document_id = ?",
                Integer.class, documentId)).isZero();
        document.setApplicabilityWindow(LocalDate.of(2025, 9, 1), null);
        documents.saveAndFlush(document);
        var generation = generations.saveAndFlush(new RetrievalGeneration(
                new RetrievalGenerationData.Definition("deposit-preflight-" + sourceId,
                        "representation-v1", "model", "revision-1", kure.identifier(),
                        kure.revision(), "{}", "{}", "{}"), OffsetDateTime.now(ZoneOffset.UTC)));
        var now = OffsetDateTime.now(ZoneOffset.UTC);
        for (var candidate : reviewCandidates) {
            SourceChunk chunk = chunks.findWithDocumentById(candidate.supportChunkId()).orElseThrow();
            chunk.approve(now);
            chunks.saveAndFlush(chunk);
            var indexing = indexings.saveAndFlush(new SourceChunkIndexing(chunk, generation, now));
            indexing.markProcessing(now.plusSeconds(1));
            indexing.markReady(now.plusSeconds(2), "{}");
            indexings.saveAndFlush(indexing);
            UUID reviewId = UUID.randomUUID();
            boolean condition = Set.of(2, 6, 10).contains(candidate.question());
            boolean exception = Set.of(2, 10).contains(candidate.question());
            jdbc.update("""
                    INSERT INTO source_applicability_review (id, source_document_id, reviewed_raw_sha256,
                        scope_kind, scenario, review_target_kind, financial_topic,
                        applicability_start_date, review_status, condition_required, exception_required,
                        conditions_reviewed, exceptions_reviewed, reviewed_by, reviewed_at)
                    VALUES (?, ?, ?, 'COMMON', NULL, 'TOPIC', 'DEPOSITS_ACCOUNTS',
                        DATE '2025-09-01', 'APPROVED', ?, ?, TRUE, TRUE,
                        'isolated synthetic fixture', CURRENT_TIMESTAMP)
                    """, reviewId, documentId, OBSERVED_HASH, condition, exception);
            jdbc.update("""
                    INSERT INTO source_applicability_chunk
                        (review_id, source_document_id, source_chunk_id, evidence_role)
                    VALUES (?, ?, ?, 'SUPPORT')
                    """, reviewId, documentId, chunk.getId());
            if (condition) jdbc.update("""
                    INSERT INTO source_applicability_chunk
                        (review_id, source_document_id, source_chunk_id, evidence_role)
                    VALUES (?, ?, ?, 'CONDITION')
                    """, reviewId, documentId, chunk.getId());
            if (exception) jdbc.update("""
                    INSERT INTO source_applicability_chunk
                        (review_id, source_document_id, source_chunk_id, evidence_role)
                    VALUES (?, ?, ?, 'EXCEPTION')
                    """, reviewId, documentId, chunk.getId());
        }
        generation.markProcessing(now.plusSeconds(1));
        generation.markReady(9, now.plusSeconds(3));
        generations.saveAndFlush(generation);
        activeGeneration.activate(generation.getId());
        var ready = corpus.readyChunks(generation.getId());
        var eligible = applicability.eligibleTopic(FinancialTopic.DEPOSITS_ACCOUNTS,
                LocalDate.of(2026, 11, 9), null, null, ready);
        assertThat(eligible).hasSize(9).doesNotContainKeys(saved.get(0).getId(), saved.get(4).getId());
        boolean realKure = "true".equalsIgnoreCase(System.getenv("DEPOSIT_REAL_KURE_EVAL"));
        if (realKure) {
            var indexed = reviewCandidates.stream().map(candidate -> {
                var chunk = saved.stream().filter(item -> item.getId().equals(candidate.supportChunkId()))
                        .findFirst().orElseThrow();
                return new KureRuntimeClient.KureRuntimeBuildRequest.Document(chunk.getId(), chunk.getBody());
            }).toList();
            var built = kure.build(new KureRuntimeClient.KureRuntimeBuildRequest(
                    generation.getId(), "isolated-deposit-" + generation.getId(),
                    "nlpai-lab/KURE-v2", "3431f86d399d666083890dbb882aced6708873bc",
                    kure.identifier(), kure.revision(), "deposit-fsc-q-v1",
                    SourceHashing.sha256(document.getNormalizedContent()),
                    "{\"queryLength\":64,\"documentMaxTokens\":8192,\"doQueryExpansion\":true,\"queryPrefix\":\"\",\"documentPrefix\":\"\"}",
                    "{\"backend\":\"PLAID\",\"nbits\":4,\"seed\":42,\"useFast\":true,\"useTriton\":false}",
                    indexed));
            assertThat(built.readyDocumentIds()).containsExactlyInAnyOrderElementsOf(
                    indexed.stream().map(KureRuntimeClient.KureRuntimeBuildRequest.Document::id).toList());
            assertThat(kure.readiness(generation.getId()).ready()).isTrue();
        }
        var search = retrieval.searchReviewedCandidates(new OfficialSearchRequest(
                "예금", FinancialTopic.DEPOSITS_ACCOUNTS.name(), null, null,
                null, List.of(), 10, null), eligible.keySet());
        assertThat(search.status()).isEqualTo(com.financialhelper.retrieval.RetrievalStatus.FOUND);
        assertThat(search.candidates()).isNotEmpty();
        assertThat(search.candidates()).allSatisfy(candidate ->
                assertThat(eligible).containsKey(candidate.sourceChunkId()));
        if (realKure) {
            assertThat(search.candidates()).anySatisfy(candidate ->
                    assertThat(candidate.semanticScore()).isNotNull());
            assertThat(search.candidates()).allSatisfy(candidate ->
                    assertThat(candidate.rrfScore()).isPositive());
            var keywordHits = keywordSearch.searchApproved("예금", 100).stream()
                    .filter(chunk -> eligible.containsKey(chunk.getId())).toList();
            assertThat(keywordHits).isNotEmpty();
            System.out.println("DEPOSIT_REAL_BRANCH semantic=" + search.candidates().stream()
                    .filter(candidate -> candidate.semanticScore() != null).count()
                    + " keyword=" + keywordHits.size()
                    + " topRrf=" + search.candidates().getFirst().rrfScore());
        }
        UUID q2Review = eligible.get(saved.get(2).getId()).reviewId();
        jdbc.update("""
                DELETE FROM source_applicability_chunk
                WHERE review_id = ? AND evidence_role = 'CONDITION'
                """, q2Review);
        assertThat(applicability.eligibleTopic(FinancialTopic.DEPOSITS_ACCOUNTS,
                LocalDate.of(2026, 11, 9), null, null, corpus.readyChunks(generation.getId())))
                .doesNotContainKey(saved.get(2).getId());
        UUID q10Review = eligible.get(saved.get(10).getId()).reviewId();
        jdbc.update("DELETE FROM source_applicability_chunk WHERE review_id = ? AND evidence_role = 'EXCEPTION'", q10Review);
        assertThat(applicability.eligibleTopic(FinancialTopic.DEPOSITS_ACCOUNTS,
                LocalDate.of(2026, 11, 9), null, null, corpus.readyChunks(generation.getId())))
                .doesNotContainKey(saved.get(10).getId());
        assertThat(applicability.eligibleTopic(FinancialTopic.DEPOSITS_ACCOUNTS,
                LocalDate.of(2026, 11, 9), null, null, List.of())).isEmpty();
        UUID q6Review = eligible.get(saved.get(6).getId()).reviewId();
        jdbc.update("""
                UPDATE source_applicability_review SET review_status = 'REVOKED',
                    revoked_at = CURRENT_TIMESTAMP, revoked_by = 'isolated synthetic fixture',
                    revocation_reason = 'test revocation' WHERE id = ?
                """, q6Review);
        assertThat(applicability.eligibleTopic(FinancialTopic.DEPOSITS_ACCOUNTS,
                LocalDate.of(2026, 11, 9), null, null, corpus.readyChunks(generation.getId())))
                .doesNotContainKey(saved.get(6).getId());
        System.out.println("DEPOSIT_PDF_PREFLIGHT document=" + documentId
                + " rawSha256=" + document.getRawSha256()
                + " version=" + document.getDocumentVersion()
                + " chunks=" + saved.size());
        saved.forEach(chunk -> System.out.println("DEPOSIT_PDF_CHUNK id=" + chunk.getId()
                + " question=" + (chunk.getParentSection() == null ? "preamble"
                : chunk.getParentSection().split("\\.", 2)[0])
                + " page=" + chunk.getPageReference()
                + " offset=" + chunk.getSourceStartOffset() + "-" + chunk.getSourceEndOffset()));
    }
}
