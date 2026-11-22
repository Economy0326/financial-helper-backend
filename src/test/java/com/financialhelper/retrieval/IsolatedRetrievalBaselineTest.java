package com.financialhelper.retrieval;

import com.financialhelper.source.ActiveRetrievalGenerationPersistenceService;
import com.financialhelper.source.RetrievalGenerationStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Manual, anonymous in-process baseline on an already provisioned test DB and index. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "spring.flyway.enabled=false", "spring.sql.init.mode=never",
        "spring.jpa.hibernate.ddl-auto=validate", "app.ai.enabled=false", "app.law-open-api.enabled=false"
})
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "FH_BASELINE_MODE", matches = "inspect|capture")
class IsolatedRetrievalBaselineTest {
    @LocalServerPort int port;
    @Autowired DocumentClaimSnapshotController controller;
    @Autowired ActiveRetrievalGenerationPersistenceService active;
    @Autowired RetrievalCorpusSnapshotService corpus;
    @Autowired KureRuntimeProperties kure;
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void verifiedWorker() throws Exception {
        if (!kure.enabled() || !kure.endpoint().equals(System.getenv("KURE_RUNTIME_ENDPOINT"))) {
            throw new IllegalStateException("Unexpected effective KURE endpoint");
        }
        var process = new ProcessBuilder("python", "-B", "scripts/evaluation/baseline.py", "worker", Integer.toString(port))
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try (var reader = process.inputReader(StandardCharsets.UTF_8);
             var writer = process.outputWriter(StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                var command = json.readTree(line);
                var generation = UUID.fromString(command.required("generation").asText());
                Object reply = switch (command.required("op").asText()) {
                    case "identify" -> identify(generation);
                    case "search" -> observe(command, generation);
                    default -> throw new IllegalStateException("Unexpected evaluation operation");
                };
                writer.write(json.writeValueAsString(reply));
                writer.newLine();
                writer.flush();
            }
            if (process.waitFor() != 0) throw new IllegalStateException("Baseline preflight, input lock or capture failed");
        } finally {
            process.destroy();
        }
    }

    private Map<String, Object> identify(UUID generation) {
        var current = active.current().orElseThrow();
        if (!generation.equals(current.getId()) || current.getStatus() != RetrievalGenerationStatus.READY
                || !corpus.matchesStoredCorpus(current)) throw new IllegalStateException("Active corpus mismatch");
        var chunks = corpus.readyChunks(generation).stream().filter(RetrievalCorpusSnapshotService.EligibleChunk::documentClaim).toList();
        return Map.of("chunks", chunks.stream().map(RetrievalCorpusSnapshotService.EligibleChunk::sourceChunkId).toList(),
                "documents", chunks.stream().map(RetrievalCorpusSnapshotService.EligibleChunk::sourceDocumentId).distinct().count(),
                "corpusHash", current.getCorpusSnapshotSha256(), "rrfK", ReciprocalRankFusion.DEFAULT_K,
                "worker", Map.of("java", Runtime.version().toString(), "arch", System.getProperty("os.arch"),
                        "os", System.getProperty("os.name"), "osVersion", System.getProperty("os.version"),
                        "processors", Runtime.getRuntime().availableProcessors(),
                        "kureTimeout", kure.requestTimeout().toString(), "connectTimeout", kure.connectTimeout().toString()));
    }

    private Map<String, ?> observe(JsonNode command, UUID generation) {
        if (!"capture".equals(System.getenv("FH_BASELINE_MODE"))
                || !"true".equals(System.getenv("FH_APPROVE_BASELINE_CAPTURE"))) {
            throw new IllegalStateException("Capture requires explicit approval");
        }
        Map<UUID, String> mapping = new HashMap<>();
        command.required("mapping").properties().forEach(e -> mapping.put(UUID.fromString(e.getKey()), e.getValue().asText()));
        var request = new DocumentClaimSnapshotController.Request(command.required("question").asText());
        long start = System.nanoTime();
        try {
            var trace = DocumentSearchTrace.observe(controller, request, generation, mapping);
            return Map.of("trace", trace, "elapsed_ns", System.nanoTime() - start);
        } catch (RuntimeException error) {
            return Map.of("failure", DocumentSearchStages.Failure.from(error).name(), "elapsed_ns", System.nanoTime() - start);
        }
    }
}
