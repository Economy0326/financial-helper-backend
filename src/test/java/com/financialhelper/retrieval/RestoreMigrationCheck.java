package com.financialhelper.retrieval;

import org.flywaydb.core.Flyway;

/** Each invocation is bound to a verified ephemeral cluster before Flyway opens a connection. */
public final class RestoreMigrationCheck {
    public static void main(String[] args) throws Exception {
        DocumentHybridScenario.verifyIsolation();
        String owner = System.getenv("VERIFY_DATABASE_OWNER");
        if (owner == null || owner.isBlank()) throw new IllegalStateException("Missing restore owner");
        var config=Flyway.configure().locations("classpath:db/migration", "classpath:db/migration-history")
                .dataSource(System.getenv("SPRING_DATASOURCE_URL"),
                System.getenv("SPRING_DATASOURCE_USERNAME"), System.getenv("SPRING_DATASOURCE_PASSWORD"))
                .initSql("SET ROLE \"" + owner.replace("\"", "\"\"") + "\"");
        if (args.length == 1 && !args[0].equals("smoke")) config.locations("filesystem:" + args[0]);
        var flyway = config.load();
        var run=flyway.migrate();
        flyway.validate();
        System.out.println("VERIFIED migrations applied "+run.migrationsExecuted);
        if (args.length == 1 && args[0].equals("smoke")) {
            try (var context = org.springframework.boot.SpringApplication.run(
                    com.financialhelper.FinancialHelperBackendApplication.class,
                    "--server.address=127.0.0.1", "--server.port=0", "--spring.jpa.hibernate.ddl-auto=validate",
                    "--app.managed-documents.check-cron=-", "--app.retrieval.kure.enabled=false",
                    "--app.rag.enabled=false", "--app.law-open-api.enabled=false", "--logging.level.root=WARN")) {
                var http = java.net.http.HttpClient.newHttpClient();
                var base = "http://127.0.0.1:" + context.getEnvironment().getRequiredProperty("local.server.port") + "/api/v1/";
                for (String route : java.util.List.of("official-documents", "official-documents?forGuidance=true",
                        "source-review/managed-documents")) {
                    var response = http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base+route)).GET().build(),
                            java.net.http.HttpResponse.BodyHandlers.ofString());
                    if (route.startsWith("source-review")) {
                        if (response.statusCode()!=401 && response.statusCode()!=403) throw new AssertionError("Admin access");
                    } else if (response.statusCode()!=200 || !new tools.jackson.databind.json.JsonMapper()
                            .readTree(response.body()).path("documents").isArray()) throw new AssertionError("Document list");
                }
            }
        }
    }
}
