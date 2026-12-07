package com.financialhelper.source;

import com.financialhelper.testsafety.HistoricalV76DatabaseTest;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ActiveRetrievalGenerationIntegrationTest extends HistoricalV76DatabaseTest {

    @Test
    void historicalPointerRetainsItsGeneration() {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO retrieval_generation (id, generation_key, representation_config_version,
                    model_identifier, model_revision, tokenizer_identifier, tokenizer_revision,
                    encoding_config_json, index_config_json, metadata_json, status, ready_chunk_count, ready_at)
                VALUES (?, ?, 'fixture', 'fixture', '1', 'fixture', '1', '{}', '{}', '{}', 'READY', 1, now())
                """, id, id.toString());
        jdbc.update("""
                INSERT INTO active_retrieval_generation (singleton_key, retrieval_generation_id, switched_at)
                VALUES (TRUE, ?, now()) ON CONFLICT (singleton_key) DO UPDATE
                SET retrieval_generation_id = EXCLUDED.retrieval_generation_id, switched_at = EXCLUDED.switched_at
                """, id);
        assertThat(jdbc.queryForObject("SELECT retrieval_generation_id FROM active_retrieval_generation WHERE singleton_key",
                UUID.class)).isEqualTo(id);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM retrieval_generation WHERE id = ?", id))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("fk_active_retrieval_generation_generation");
    }
}
