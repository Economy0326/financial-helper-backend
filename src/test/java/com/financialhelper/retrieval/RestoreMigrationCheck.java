package com.financialhelper.retrieval;

import org.flywaydb.core.Flyway;

/** Each invocation is bound to a verified ephemeral cluster before Flyway opens a connection. */
public final class RestoreMigrationCheck {
    public static void main(String[] args) throws Exception {
        DocumentHybridScenario.verifyIsolation();
        String owner = System.getenv("VERIFY_DATABASE_OWNER");
        if (owner == null || owner.isBlank()) throw new IllegalStateException("Missing restore owner");
        var flyway=Flyway.configure().dataSource(System.getenv("SPRING_DATASOURCE_URL"),
                System.getenv("SPRING_DATASOURCE_USERNAME"), System.getenv("SPRING_DATASOURCE_PASSWORD"))
                .initSql("SET ROLE \"" + owner.replace("\"", "\"\"") + "\"").load();
        var run=flyway.migrate();
        flyway.validate();
        System.out.println("VERIFIED migrations applied "+run.migrationsExecuted);
    }
}
