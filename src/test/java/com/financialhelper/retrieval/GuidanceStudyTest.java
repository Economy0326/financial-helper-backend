package com.financialhelper.retrieval;

import org.junit.jupiter.api.Test;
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
