package com.financialhelper.retrieval;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static com.financialhelper.retrieval.DocumentRagLoopback.*;
import static com.financialhelper.retrieval.DocumentRagService.Status.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** Recorded synthetic model content and source spans, replayed through the real HTTP transport. */
class DocumentRagReplayTest {
    @Test void replayRecordedDraftsAndDistinguishHistoricalReviewsFromNewContractFixtures() throws Exception {
        var cases = new HashMap<String,JsonNode>();
        try (var stream = getClass().getResourceAsStream("/document-quality/rubric.json")) {
            JSON.readTree(stream).get("cases").forEach(c -> cases.put(c.get("id").asString(),c));
        }
        try (var lines = new BufferedReader(new InputStreamReader(Objects.requireNonNull(
                getClass().getResourceAsStream("/document-rag-replay/5b.jsonl")), StandardCharsets.UTF_8));
             var peer = new DocumentRagLoopback()) {
            var corpus = JSON.readTree(lines.readLine());
            var search = mock(DocumentHybridSearch.class);
            var reader = mock(DocumentRagEvidence.class);
            var service = new DocumentRagService(search,reader,new RagChatTransport(peer.endpoint(),"fixture","fixture"),JSON);
            int historicalPairs = 0, scenarios = 0;
            for (String line; (line = lines.readLine()) != null;) {
                var row = JSON.readTree(line);
                String id = row.get("id").asString();
                var c = cases.get(row.get("caseId").asString());
                String previous = c.get("previous").asString();
                var request = new DocumentRagService.Request(previous.isEmpty() ? "" : cases.get(previous).get("question").asString(),
                        c.get("question").asString(),true);
                var evidence = evidence(corpus,row.get("offered"));
                var result = new DocumentHybridSearch.Result(UUID.randomUUID(),List.of(),List.of(),
                        evidence.stream().map(DocumentRagEvidence.Evidence::source).toList(),0,0,0);
                when(search.search(anyString(),eq(5))).thenReturn(result);
                when(reader.read(result)).thenReturn(evidence);
                var generation = row.get("generation");
                if (row.has("review")) {
                    peer.respond(i -> i.has("draft") ? row.get("review") : generation);
                    assertThat(service.answer(request).status()).as("old review schema: %s",id).isEqualTo(INVALID_RESPONSE);
                    peer.calls(2);
                    historicalPairs++;
                }
                // A scripted independent decision, not a correction of the historical model output.
                boolean reject = Set.of("Q09","Q18","Q20","Q21","Q23","Q33","Q34","Q35","Q37","Q38").contains(id)
                        || !id.startsWith("Q") && !id.startsWith("valid-");
                var status = DocumentRagService.Status.valueOf(generation.get("status").asString());
                var points = new Integer[generation.path("points").size()];
                Arrays.setAll(points, i -> i+1);
                peer.respond(input -> {
                    if (!input.has("draft")) return generation;
                    assertThat(input.get("draft")).isEqualTo(generation);
                    if (id.equals("Q21")) assertThat(input.get("passages").toString()).contains("별도 자격 확인");
                    return reject ? review("REJECT") : review(status.name(),points);
                });
                var answer = service.answer(request);
                // Q14 joined two original list lines with a space; the exact citation gate must still fail.
                boolean invalidQuote = id.equals("Q14");
                assertThat(answer.status()).as(id).isEqualTo(reject || invalidQuote ? INVALID_RESPONSE : status);
                if (status == INSUFFICIENT) assertThat(answer.missing()).isEmpty();
                peer.calls(invalidQuote ? 1 : 2);
                scenarios++;
            }
            assertThat(scenarios).isEqualTo(51);
            assertThat(historicalPairs).isEqualTo(38);
        }
    }

    private static List<DocumentRagEvidence.Evidence> evidence(JsonNode corpus, JsonNode aliases) {
        var evidence = new ArrayList<DocumentRagEvidence.Evidence>();
        for (var id : aliases.propertyNames()) {
            String label = aliases.get(id).asString();
            String document = corpus.get("sources").propertyNames().stream()
                    .filter(name -> name.startsWith(label.substring(0,2)+"-")).findFirst().orElseThrow();
            String original = corpus.get("sources").get(document).asString();
            var chunk = corpus.get("chunks").get(label);
            int start = chunk.get("start").asInt(), end = chunk.get("end").asInt();
            var spans = new ArrayList<DocumentRagEvidence.Span>();
            for (var range : chunk.get("context")) {
                int a = range.get("start").asInt(), b = range.get("end").asInt();
                if (a < start || b > end) spans.add(new DocumentRagEvidence.Span(a,original.substring(a,b)));
            }
            var body = new DocumentRagEvidence.Span(start,original.substring(start,end));
            var source = new DocumentHybridSearch.Passage(UUID.randomUUID(),UUID.randomUUID(),1,evidence.size(),
                    "https://example.invalid/"+document,document,"",start,end,"fixture","fixture",body.text(),"");
            var model = new DocumentRagEvidence.ModelPassage(id,evidence.size()+1,document,1,null,"",body,spans);
            evidence.add(new DocumentRagEvidence.Evidence(model,source,UUID.randomUUID()));
        }
        return evidence;
    }
}
