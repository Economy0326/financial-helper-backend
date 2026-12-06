package com.financialhelper.source;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class ActiveRetrievalGenerationIntegrationTest {
    @Autowired private RetrievalGenerationRepository generationRepository;
    @Autowired private ActiveRetrievalGenerationPersistenceService activeService;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void readsHistoricalPointerAndHandlesItsAbsence() {
        jdbc.update("DELETE FROM active_retrieval_generation WHERE singleton_key = TRUE");
        assertThat(activeService.currentId()).isEmpty();
        assertThat(activeService.current()).isEmpty();
        var generation = generationRepository.saveAndFlush(new RetrievalGeneration(definition(), now()));
        generation.markProcessing(now());
        generation.markReady(1, now());
        generationRepository.saveAndFlush(generation);
        jdbc.update("""
                INSERT INTO active_retrieval_generation(singleton_key, retrieval_generation_id, switched_at)
                VALUES (TRUE, ?, CURRENT_TIMESTAMP)
                """, generation.getId());
        assertThat(activeService.currentId()).contains(generation.getId());
        assertThat(activeService.current()).get().extracting(RetrievalGeneration::getId).isEqualTo(generation.getId());
    }

    private RetrievalGenerationData.Definition definition() {
        return new RetrievalGenerationData.Definition(
                "test-active-" + UUID.randomUUID(),
                "kure-v2-plaid-v1",
                "nlpai-lab/KURE-v2",
                "3431f86d399d666083890dbb882aced6708873bc",
                "nlpai-lab/KURE-v2",
                "3431f86d399d666083890dbb882aced6708873bc",
                "{\"queryLength\":64,\"documentMaxTokens\":8192,\"doQueryExpansion\":true,\"queryPrefix\":\"\",\"documentPrefix\":\"\"}",
                "{\"backend\":\"PLAID\"}",
                "{}",
                "structure-first-v1",
                null
        );
    }

    private static OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }
}
