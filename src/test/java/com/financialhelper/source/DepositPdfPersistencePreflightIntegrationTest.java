package com.financialhelper.source;

import com.financialhelper.retrieval.KureRuntimeHttpClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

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

    @Test
    void officialPdfRetainsOriginalBytesPageOffsetsAndFootnotes() throws Exception {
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
        assertThat(parsed.title()).isNotBlank();
        assertThat(parsed.publishedAt()).isNull();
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
        assertThat(saved).isNotEmpty().hasSameSizeAs(created);
        assertThat(saved).allSatisfy(chunk -> {
            assertThat(chunk.getReviewStatus()).isEqualTo(SourceChunkReviewStatus.PENDING);
            assertThat(chunk.getBody()).isEqualTo(document.getNormalizedContent().substring(
                    chunk.getSourceStartOffset(), chunk.getSourceEndOffset()));
            assertThat(chunk.getBodySha256()).isEqualTo(SourceHashing.sha256(chunk.getBody()));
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
        assertThat(document.getMetadataSourceUrl()).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM source_document_usage_review WHERE source_document_id = ?",
                Integer.class, documentId)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM eligible_document_search_chunk WHERE document_id = ?",
                Integer.class, documentId)).isZero();
    }
}
