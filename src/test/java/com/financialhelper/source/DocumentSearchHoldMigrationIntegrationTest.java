package com.financialhelper.source;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
class DocumentSearchHoldMigrationIntegrationTest {
    @Autowired private DataSource dataSource;

    @Test
    void v76CarriesChangeAndIncomparableHoldsToTheirOwnDocumentVersions() {
        String schema = "upgrade_" + UUID.randomUUID().toString().replace("-", "");
        var migration = Flyway.configure().locations("classpath:db/historical-versions").dataSource(dataSource).schemas(schema).defaultSchema(schema);
        var jdbc = new JdbcTemplate(dataSource);
        try {
            migration.target("75").load().migrate();
            jdbc.update("INSERT INTO " + schema + ".official_source_domain(domain, organization_name) VALUES ('fixture.invalid', 'Fixture')");
            jdbc.update("""
                    INSERT INTO %s.source_registry(id, source_key, organization_name, official_domain,
                        canonical_url, acquisition_type, enabled)
                    VALUES (?, 'hold-fixture', 'Fixture', 'fixture.invalid', 'https://fixture.invalid/archive', 'HTML', false)
                    """.formatted(schema), UUID.randomUUID());
            jdbc.update("""
                    INSERT INTO %1$s.source_document(id, source_registry_id, document_version, status, organization_name,
                        official_domain, canonical_url, resolved_url, title, retrieved_at, last_checked_at,
                        raw_sha256, content_sha256, original_content, normalized_content, created_at, superseded_at)
                    SELECT gen_random_uuid(), r.id, n, 'SUPERSEDED', r.organization_name, r.official_domain,
                        r.canonical_url, r.canonical_url, 'Fixture', now(), now(),
                        encode(sha256(convert_to(n::text,'UTF8')),'hex'), encode(sha256(convert_to(n::text,'UTF8')),'hex'),
                        convert_to(n::text,'UTF8'), n::text, now(), now()
                    FROM %1$s.source_registry r CROSS JOIN generate_series(1,4) n WHERE r.source_key='hold-fixture'
                    """.formatted(schema));
            jdbc.update("""
                    INSERT INTO %1$s.document_change_observation(source_document_id, document_version, content_sha256,
                        checked_at, last_result, change_detected)
                    SELECT d.id, d.document_version, d.content_sha256, now(), o.result, o.changed
                    FROM %1$s.source_document d JOIN %1$s.source_registry r ON r.id=d.source_registry_id
                    JOIN (VALUES (1,'CHANGED',true),(2,'INCOMPARABLE',false),(3,'UNCHANGED',false))
                        o(version,result,changed) ON o.version=d.document_version WHERE r.source_key='hold-fixture'
                    """.formatted(schema));

            migration.target("76").load().migrate();
            assertThat(jdbc.queryForList("""
                    SELECT d.search_change_hold FROM %1$s.source_document d
                    JOIN %1$s.source_registry r ON r.id=d.source_registry_id
                    WHERE r.source_key='hold-fixture' ORDER BY d.document_version
                    """.formatted(schema), Boolean.class)).containsExactly(true, true, false, false);
        } finally {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }
}
