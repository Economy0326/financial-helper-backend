package com.financialhelper.procedure;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
class ProcedureVersionIntegrationTest {
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @Transactional
    void migrationAllowsLegacyAndActionScopedContractShapes() {
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from flyway_schema_history where version = '36' and success = true",
                Integer.class)).isEqualTo(1);
        for (String json : new String[]{"[]", "[{\"sourceKey\":\"legacy\"}]",
                "{\"contract\":\"ACTION_SCOPED\",\"references\":[]}",
                "{\"contract\":\"ACTION_SCOPED\",\"references\":[{}]}"}) {
            assertThat(insertDraft(json)).isOne();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}", "{\"contract\":\"LEGACY\",\"references\":[]}",
            "{\"contract\":\"ACTION_SCOPED\"}",
            "{\"contract\":\"ACTION_SCOPED\",\"references\":null}",
            "{\"contract\":\"ACTION_SCOPED\",\"references\":{}}",
            "\"text\"", "null"
    })
    @Transactional
    void migrationRejectsInvalidContractShapes(String json) {
        assertThatThrownBy(() -> insertDraft(json))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasStackTraceContaining("ck_procedure_version_evidence_references_json");
    }

    private int insertDraft(String references) {
        return jdbcTemplate.update("""
                INSERT INTO procedure_version (
                    id, scenario, institution, product_type, version, status,
                    required_facts_json, condition_rules_json, action_steps_json,
                    document_requirements_json, evidence_references_json,
                    reviewed_contacts_json, reviewed_values_json, conditions_exceptions_json)
                VALUES (?, 'TEST_SCENARIO', 'TEST_INSTITUTION', ?, 1, 'DRAFT',
                    '[]', '[]', '[]', '[]', ?, '[]', '[]', '[]')
                """, UUID.randomUUID(), UUID.randomUUID().toString(), references);
    }
}
