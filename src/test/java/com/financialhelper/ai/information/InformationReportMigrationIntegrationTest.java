package com.financialhelper.ai.information;

import com.financialhelper.law.KoreanLawOpenApiClient;
import com.financialhelper.retrieval.KureRuntimeHttpClient;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import javax.sql.DataSource;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The Spring isolation initializer validates the container before this DataSource is created. */
@SpringBootTest
@ActiveProfiles("test")
class InformationReportMigrationIntegrationTest {
    @Autowired DataSource dataSource;
    @MockitoBean KureRuntimeHttpClient kure;
    @MockitoBean KoreanLawOpenApiClient law;

    @Test
    void v40AddsExplanationsWhilePreservingV39EvidenceAndOwnership() {
        String schema = "upgrade_" + UUID.randomUUID().toString().replace("-", "");
        Flyway v39 = Flyway.configure().locations("classpath:db/historical-versions").dataSource(dataSource).schemas(schema).defaultSchema(schema)
                .target("39").load();
        try {
            v39.migrate();
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            UUID guest = UUID.randomUUID(), consultation = UUID.randomUUID(), report = UUID.randomUUID();
            UUID generation = UUID.randomUUID(), chunk = UUID.randomUUID();
            String candidates = """
                    {"consultationId":"%s","status":"FOUND","candidates":[]}
                    """.formatted(consultation);
            String evidence = """
                    [{"supportChunkId":"%s","documentVersion":1,"supportLocator":"page:1","supportText":"합성 근거"}]
                    """.formatted(chunk);
            String snapshot = """
                    {"consultationId":"%s","retrievalGenerationId":"%s","evidence":%s}
                    """.formatted(consultation, generation, evidence.strip());
            jdbc.update("INSERT INTO " + schema + ".guest_session (id, token_hash, created_at, expires_at) VALUES (?, ?, now(), now() + interval '1 day')", guest, "fixture-token");
            jdbc.update("INSERT INTO " + schema + ".consultation (id, guest_session_id, status, current_step, created_at, updated_at) VALUES (?, ?, 'IN_PROGRESS', 'CATEGORY', now(), now())", consultation, guest);
            jdbc.update("INSERT INTO " + schema + ".information_report (id, consultation_id, case_input_revision, follow_up_answer_revision, retrieval_generation_id, candidates_json, snapshot_json, selected_evidence_json, generated_at) VALUES (?, ?, 0, 0, ?, ?, ?, ?, now())",
                    report, consultation, generation, candidates, snapshot, evidence);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + schema + ".information_report", Integer.class)).isEqualTo(1);
            Flyway.configure().locations("classpath:db/historical-versions").dataSource(dataSource).schemas(schema).defaultSchema(schema).target("40").load().migrate();
            var row = jdbc.queryForMap("SELECT id, consultation_id, retrieval_generation_id, candidates_json, snapshot_json, selected_evidence_json, explanations_json FROM " + schema + ".information_report WHERE id = ?", report);
            assertThat(row.get("id")).isEqualTo(report);
            assertThat(row.get("consultation_id")).isEqualTo(consultation);
            assertThat(row.get("retrieval_generation_id")).isEqualTo(generation);
            assertThat(row.get("candidates_json")).isEqualTo(candidates);
            assertThat(row.get("snapshot_json")).isEqualTo(snapshot);
            assertThat(row.get("selected_evidence_json")).isEqualTo(evidence);
            assertThat(row.get("explanations_json")).isNull();
        } finally {
            new JdbcTemplate(dataSource).execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }
}
