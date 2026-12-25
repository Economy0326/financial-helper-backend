package com.financialhelper.testsafety;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Run pre-retirement constraints in their own schema while Spring boots against the current schema. */
@SpringBootTest
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Transactional
public abstract class HistoricalV76DatabaseTest {
    private final String schema = "history_" + UUID.randomUUID().toString().replace("-", "");
    @Autowired private DataSource dataSource;
    @Autowired protected JdbcTemplate jdbc;

    @BeforeAll
    void migrateHistoricalSchema() {
        Flyway.configure().locations("classpath:db/historical-versions").dataSource(dataSource).schemas(schema).defaultSchema(schema)
                .target("76").load().migrate();
    }

    @BeforeEach
    void useHistoricalSchemaForThisTransaction() {
        jdbc.execute("SET LOCAL search_path TO " + schema);
        assertEquals(schema, jdbc.queryForObject("SELECT current_schema()", String.class));
    }

    @AfterAll
    void discardHistoricalSchema() {
        jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }
}
