package com.financialhelper.retrieval;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.*;
import static com.financialhelper.retrieval.DocumentRagLoopback.JSON;
import static org.assertj.core.api.Assertions.*;

class GuidanceStudyTest {
    @Test void submitOnlyAnUnambiguousServerChoiceForTheFrozenDimension() {
        var persona=JSON.valueToTree(List.of(Map.of("promptCues",List.of("보관함"),"labels",List.of("안쪽"))));
        var option=new FinancialGuidance.Option(UUID.randomUUID(),"안쪽");
        var question=new FinancialGuidance.Question(UUID.randomUUID(),"어느 보관함인가요?",List.of(option));
        assertThat(GuidanceStudy.select(List.of(question),persona))
                .containsExactly(new GuidanceSessions.Choice(question.id(),option.id()));
        assertThat(GuidanceStudy.select(List.of(question,question),persona)).isEmpty();
        assertThat(GuidanceStudy.select(List.of(new FinancialGuidance.Question(question.id(),"다른 질문",List.of(option))),persona)).isEmpty();
        assertThat(GuidanceStudy.select(List.of(),persona)).isEmpty();
    }

    @TempDir Path output;

    @ParameterizedTest
    @ValueSource(strings = {"schema", "json", "review-schema", "missing-usage", "length"})
    void fatalReplyIsSettledOnceAndTheNextCallNeverReachesHttp(String failure) throws Exception {
        try (var peer = new DocumentRagLoopback()) {
            var meter = new GuidanceStudyMeter(peer.endpoint(), "fixture", "fixture", false, output);
            meter.scenario = "synthetic";
            meter.phase = "control";
            Map<String, Object> input = new HashMap<>();
            input.put("passages", List.of());
            input.put("selections", List.of());
            boolean review = failure.equals("review-schema");
            if (review) input.put("draft", Map.of("status","INSUFFICIENT","questions",List.of()));
            var schema = review ? HistoricalDocumentFormats.REVIEW : FinancialGuidance.INITIAL;
            if (!failure.equals("missing-usage")) peer.fixtureUsage(Map.of("prompt_tokens",12,"completion_tokens",9,
                    "prompt_tokens_details",Map.of("cached_tokens",2)));
            peer.respond(ignored -> switch (failure) {
                case "json" -> "{";
                case "review-schema" -> Map.of("verdict","REJECT","checkedPoints",List.of());
                case "length" -> new DocumentRagLoopback.HttpReply(200,"fixture",
                        "{\"choices\":[{\"finish_reason\":\"length\"}],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":9,\"prompt_tokens_details\":{\"cached_tokens\":2}}}");
                default -> Map.of("status","INSUFFICIENT","questions","wrong type");
            });
            assertThatThrownBy(() -> meter.complete("JSON",input,schema)).isInstanceOf(IOException.class);
            assertThat(meter.budget.stop).isTrue();
            assertThatThrownBy(() -> meter.complete("JSON",input,schema)).hasMessage("Study already stopped");
            assertThat(peer.requests).hasSize(1);
            assertThat(meter.budget.calls).isOne();
            var call = meter.calls.getFirst();
            var transport = (Map<?,?>) call.get("transport");
            switch (failure) {
                case "json" -> assertThat(transport.get("failure")).isEqualTo("INVALID_COMPLETION_JSON");
                case "schema", "review-schema" -> assertThat(transport.get("failure")).isEqualTo("SCHEMA_VIOLATION");
                case "length" -> assertThat(transport.get("failure")).isEqualTo("OUTPUT_LIMIT");
                case "missing-usage" -> assertThat(transport.get("usageStatus")).isEqualTo("MISSING");
            }
            if (failure.equals("missing-usage")) {
                int bound = (int) call.get("reservedInput");
                assertThat(meter.budget.tokens).isEqualTo(bound + 800);
                assertThat(meter.budget.nanoUsd).isEqualTo(DocumentQualityRun.Budget.reservation(bound,800));
            } else {
                assertThat(meter.budget.tokens).isEqualTo(21);
                assertThat(meter.budget.nanoUsd).isEqualTo(10*750 + 2*75 + 9*4500);
            }
            assertThat(Files.readAllLines(output.resolve("reservations.jsonl"))).hasSize(1);
            assertThat(Files.readAllLines(output.resolve("calls.jsonl"))).hasSize(1);
        }
    }

    @Test void validSemanticRejectionAllowsNextScheduledReview() throws Exception {
        try (var peer = new DocumentRagLoopback()) {
            var meter = new GuidanceStudyMeter(peer.endpoint(),"fixture","fixture",false,output);
            meter.scenario = "synthetic";
            meter.phase = "control";
            peer.fixtureUsage(Map.of("prompt_tokens",12,"completion_tokens",9,"prompt_tokens_details",Map.of("cached_tokens",0)));
            peer.respond(input -> Map.of("verdict","REJECT"));
            for (int i=0; i<2; i++) {
                var reply = meter.complete("JSON",Map.of("draft",Map.of(),"passages",List.of()),HistoricalDocumentFormats.REVIEW);
                assertThat(DocumentRagService.result(reply).path("verdict").asString()).isEqualTo("REJECT");
            }
            assertThat(meter.budget.stop).isFalse();
            assertThat(peer.requests).hasSize(2);
        }
    }

    @Test void everyFixedControlPassesTheGenerationContractAndResolvesItsQuotes() throws Exception {
        var controls=JSON.readTree(Files.readAllBytes(GuidanceStudy.DATA.resolve("controls.json")));
        for(var c:controls) {
            var input=c.get("input"); var raw=input.get("draft");
            var refs=new LinkedHashMap<String,DocumentRagEvidence.Evidence>();
            for(var p:input.get("passages")) {
                var m=JSON.treeToValue(p,DocumentRagEvidence.ModelPassage.class);
                var id=UUID.randomUUID();
                var source=new DocumentHybridSearch.Passage(id,id,m.version(),0,"https://example.invalid/synthetic",m.title(),
                        m.section(),m.body().start(),m.body().start()+m.body().text().length(),"fixture","fixture",m.body().text(),"");
                refs.put(m.id(),new DocumentRagEvidence.Evidence(m,source,id));
            }
            assertThat(DocumentReasoningStudy.matches(JSON.valueToTree(FinancialGuidance.INITIAL).at("/json_schema/schema"),
                    JSON.valueToTree(Map.of("result",raw)))).as(c.get("id").asString()).isTrue();
            assertThat(FinancialGuidance.parse(raw,refs,true,JSON).guide()).isNotNull();
        }
    }
}
