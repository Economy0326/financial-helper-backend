package com.financialhelper.retrieval;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static com.financialhelper.retrieval.DocumentRagLoopback.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class FinancialGuidanceTest {
    private static final String QUESTION = "안내에 적용되는 기준은 무엇인가요?";
    private static final String SOURCE = "기본 한도는 500만 원입니다. 신청 이후의 절차 순서는 정하지 않습니다.";
    private final DocumentHybridSearch search = mock();
    private final PublicDocumentCatalog catalog = mock();
    private final DocumentRagEvidence reader = mock();
    private final DocumentHybridSearch.Passage passage = new DocumentHybridSearch.Passage(UUID.randomUUID(),
            UUID.randomUUID(), 1, 0, "https://example.invalid/synthetic", "합성 안내", "기준", 0,
            SOURCE.length(), "document-sha", "chunk-sha", SOURCE, SOURCE);
    private final DocumentRagEvidence.Evidence source = new DocumentRagEvidence.Evidence(
            new DocumentRagEvidence.ModelPassage("E1",1,passage.title(),1,null,"기준",
                    new DocumentRagEvidence.Span(0,SOURCE),List.of()), passage,UUID.randomUUID());
    private final DocumentRagEvidence.Reference basis = new DocumentRagEvidence.Reference(
            passage.chunkId(),"fingerprint",source.usageReview());
    private DocumentRagLoopback peer;
    private GuidanceTurn turns;
    private final GuidanceTurn.Billing billing=new GuidanceTurn.Billing(UUID.randomUUID(),UUID.randomUUID());

    @BeforeEach void open() throws Exception {
        peer = new DocumentRagLoopback();
        var budget = mock(GuidanceBudget.class);
        var pricing = new HistoricalGuidancePricing("fixture");
        when(budget.dispatch(eq(billing.session()), eq(billing.attempt()), anyInt()))
                .thenAnswer(call -> new GuidanceBudget.Dispatch(1L, pricing.slot(call.getArgument(2))));
        turns = new GuidanceTurn(search,reader,new RagChatTransport(peer.endpoint(),"fixture","fixture"),JSON,catalog,budget);
        var result = new DocumentHybridSearch.Result(UUID.randomUUID(),List.of(),List.of(),List.of(passage),0,0,0);
        when(search.searchPublic(anyString())).thenReturn(result);
        when(reader.read(result)).thenReturn(List.of(source));
        when(reader.reference(source)).thenReturn(basis);
        when(catalog.current(anyList())).thenReturn(true);
    }

    @AfterEach void close() { peer.close(); }

    private ObjectNode insufficient(int count) {
        var questions = IntStream.range(0,count).mapToObj(i -> Map.of("prompt","확인할 대상 "+i,
                "options",List.of("첫 번째","두 번째"))).toList();
        return JSON.valueToTree(Map.of("status","INSUFFICIENT","questions",questions));
    }

    private ObjectNode full(String text) {
        var ref = Map.of("id","E1","quote","기본 한도는 500만 원입니다.");
        return JSON.valueToTree(Map.of("status","FULL","questions",List.of(),
                "blocks",List.of(Map.of("kind","PARAGRAPH","text",text,"citations",List.of(ref)))));
    }

    private GuidanceTurn.Verified initial() throws Exception {
        return turns.run(QUESTION,List.of(),List.of(),() -> true,billing);
    }

    @ParameterizedTest @ValueSource(ints={0,1,5})
    void verifiedQuestionsAreIndependentOfWhetherAnyFactsCanBePublished(int count) throws Exception {
        var draft = insufficient(count);
        peer.respond(input -> input.has("draft") ? review("INSUFFICIENT") : draft);
        var result = initial();
        assertThat(result.draft().guide().blocks()).isEmpty();
        assertThat(result.draft().questions()).hasSize(count);
        assertThat(result.basis()).containsExactly(basis);
        peer.calls(2);
        assertThat(peer.requests.getLast().get("draft")).isEqualTo(draft);
    }

    @Test void verifiedFullResolvesAliasToTheServerDocumentAndExactOffset() throws Exception {
        peer.respond(input -> input.has("draft") ? review("FULL",1) : full("기본 한도는 500만 원입니다."));
        var guide = initial().draft().guide();
        var citation = guide.blocks().getFirst().at("/citations/0");
        assertThat(citation.get("documentId").asString()).isEqualTo(passage.documentId().toString());
        assertThat(citation.get("start").asInt()).isZero();
        assertThat(citation.get("end").asInt()).isEqualTo(citation.get("quote").asString().length());
        peer.calls(2);
    }

    @Test void separatedSourceRangesAreResolvedIndividuallyAndCannotBeJoinedIntoOneQuote() {
        String first = "기본 한도는";
        String second = "절차 순서는 정하지 않습니다.";
        var draft = full("안내된 한도와 절차를 확인합니다.");
        var block = (ObjectNode) draft.at("/blocks/0");
        block.set("citations", JSON.valueToTree(List.of(
                Map.of("id", "E1", "quote", first), Map.of("id", "E1", "quote", second))));
        var offered = Map.of("E1", source);
        var citations = FinancialGuidance.parse(draft, offered, true, JSON)
                .guide().blocks().getFirst().get("citations");
        assertThat(citations.size()).isEqualTo(2);
        for (int i = 0; i < citations.size(); i++) {
            var citation = citations.get(i);
            String quote = List.of(first, second).get(i);
            assertThat(citation.get("chunkId").asString()).isEqualTo(passage.chunkId().toString());
            assertThat(citation.get("quote").asString()).isEqualTo(quote);
            assertThat(citation.get("start").asInt()).isEqualTo(SOURCE.indexOf(quote));
            assertThat(citation.get("end").asInt()).isEqualTo(SOURCE.indexOf(quote) + quote.length());
        }
        block.set("citations", JSON.valueToTree(List.of(Map.of("id", "E1", "quote", first + " … " + second))));
        assertThatIllegalArgumentException().isThrownBy(() -> FinancialGuidance.parse(draft, offered, true, JSON));
    }

    @Test void repeatedCitationNeedsEnoughContinuousContextForOneUtf16Location() {
        String text = "📄 안내 시작 / 참고 문장 / 안내 종료 / 참고 문장";
        var span = new DocumentRagEvidence.Span(27,text);
        var model = new DocumentRagEvidence.ModelPassage("E1",1,"안내",1,null,null,span,List.of());
        var repeated = new DocumentHybridSearch.Passage(passage.chunkId(),passage.documentId(),1,0,
                passage.url(),model.title(),null,span.start(),span.start()+text.length(),
                passage.documentHash(),com.financialhelper.source.SourceHashing.sha256(text),text,text);
        var entry = new DocumentRagEvidence.Evidence(model,repeated,source.usageReview());
        for (String quote : List.of("안내","참고 문장","안내 시작 종료")) {
            assertThatIllegalArgumentException().isThrownBy(() -> DocumentRagService.locate(entry,quote));
        }
        String unique = "안내 종료 / 참고 문장";
        var citation = DocumentRagService.locate(entry,unique);
        assertThat(citation.start()).isEqualTo(span.start()+text.indexOf(unique));
        assertThat(citation.end()).isEqualTo(citation.start()+unique.length());
        assertThat(citation.quote()).isEqualTo(unique);
    }

    @ParameterizedTest @ValueSource(strings={"FULL","PARTIAL","INSUFFICIENT"})
    void reviewCanOnlyConfirmTheDraftWithItsQuestionsOrRejectIt(String status) throws Exception {
        var draft = full("기본 한도는 500만 원입니다.");
        draft.put("status",status);
        draft.set("questions",insufficient(1).get("questions"));
        if (status.equals("PARTIAL")) draft.set("missing",JSON.valueToTree(List.of("기간은 확인할 수 없습니다.")));
        if (status.equals("INSUFFICIENT")) draft.remove("blocks");
        var approval = status.equals("INSUFFICIENT") ? review(status) : review(status,1);
        peer.respond(input -> input.has("draft") ? approval : draft);
        var verified = initial();
        peer.calls(2);
        assertThat(verified.draft().questions()).hasSize(1);
        var schema = peer.formats.getLast().at("/json_schema/schema");
        for (var verdict : List.of("FULL","PARTIAL","INSUFFICIENT","CLARIFICATION","REJECT")) {
            var response = switch (verdict) {
                case "FULL","PARTIAL" -> review(verdict,1);
                default -> review(verdict);
            };
            assertThat(DocumentReasoningStudy.matches(schema,JSON.valueToTree(Map.of("result",response))))
                    .as("verdict %s for draft %s",verdict,status)
                    .isEqualTo(verdict.equals(status) || verdict.equals("REJECT"));
        }
    }

    @Test void unexpectedClarificationVerdictCannotReleaseTheDraft() {
        peer.respond(input -> input.has("draft") ? review("CLARIFICATION") : insufficient(1));
        assertThatThrownBy(this::initial).isInstanceOf(IllegalArgumentException.class);
        peer.calls(2);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "REJECT,REVIEW_REJECTED,REJECT", "BROKEN,REVIEW_JSON,INVALID_JSON",
            "WRONG_STATUS,REVIEW_SCHEMA,INVALID_SCHEMA", "MISSING,REVIEW_BLOCKS,BLOCK_MISMATCH",
            "OUTSIDE,REVIEW_BLOCKS,BLOCK_MISMATCH", "EXTRA,REVIEW_SCHEMA,INVALID_SCHEMA"})
    void recordsOnlyTheFailedReviewBoundary(String fault, String stage, String code) {
        peer.respond(input -> {
            if (!input.has("draft")) return full("합성 안내입니다.");
            return switch (fault) {
                case "REJECT" -> review("REJECT");
                case "BROKEN" -> "{";
                case "WRONG_STATUS" -> review("PARTIAL",1);
                case "MISSING" -> review("FULL");
                case "OUTSIDE" -> review("FULL",2);
                case "EXTRA" -> review("REJECT",1);
                default -> throw new AssertionError();
            };
        });
        Exception error=org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class,this::initial);
        assertThat(billing.trace().stage.name()).isEqualTo(stage);
        assertThat(billing.trace().code(error,GuidanceDeadline.start(java.time.Duration.ofSeconds(5)))).isEqualTo(code);
        assertThat(billing.trace().blocks).isOne();
        peer.calls(2);
    }

    @Test void finalEvidenceLossIsDistinctFromAReviewRejection() {
        when(catalog.current(List.of(basis))).thenReturn(true,true,false);
        peer.respond(input -> input.has("draft") ? review("FULL",1) : full("합성 안내입니다."));
        assertThatThrownBy(this::initial).isInstanceOf(IllegalStateException.class);
        assertThat(billing.trace().stage).isEqualTo(GuidanceTrace.Stage.FINAL_EVIDENCE);
        assertThat(billing.trace().checked).isOne();
        peer.calls(2);
    }

    @ParameterizedTest @ValueSource(strings={"six","duplicate-question","duplicate-option","wrong-type",
            "missing-option","invented-id","html","invalid-alias","invalid-quote","ragged-table","extra-set"})
    void invalidDraftIsBlockedBeforeReview(String fault) {
        var d = insufficient(1);
        var q = (ObjectNode)d.at("/questions/0");
        switch (fault) {
            case "six" -> d = insufficient(6);
            case "duplicate-question" -> d.withArray("questions").add(q.deepCopy());
            case "duplicate-option" -> q.set("options",JSON.valueToTree(List.of("하나","하나")));
            case "wrong-type" -> q.put("options","하나");
            case "missing-option" -> q.set("options",JSON.valueToTree(List.of("하나")));
            case "invented-id" -> q.put("id","untrusted");
            case "html" -> q.put("prompt","<button>선택</button>");
            case "invalid-alias","invalid-quote" -> {
                d = full("설명");
                var ref = (ObjectNode)d.at("/blocks/0/citations/0");
                if (fault.equals("invalid-alias")) ref.put("id","E9"); else ref.put("quote","없는 원문");
            }
            case "ragged-table" -> {
                d = full("설명");
                var block = (ObjectNode)d.at("/blocks/0");
                block.remove("text");
                block.put("kind","TABLE");
                block.set("columns",JSON.valueToTree(List.of("항목","설명")));
                block.set("rows",JSON.valueToTree(List.of(List.of("기준"))));
            }
        }
        var draft = d;
        peer.respond(input -> draft);
        var selections = fault.equals("extra-set") ? List.of(new GuidanceTurn.Selection("대상","하나"))
                : List.<GuidanceTurn.Selection>of();
        assertThatThrownBy(() -> turns.run(QUESTION,selections,List.of(),() -> true,billing))
                .isInstanceOf(IllegalArgumentException.class);
        peer.calls(1);
    }

    @ParameterizedTest @ValueSource(strings={"금액은 5,000만 원입니다.","자격 확인 없이 우대 한도가 적용됩니다.",
            "준비 이후에는 반드시 순서대로 방문합니다.","비교표의 두 행에는 같은 기간과 단위가 적용됩니다."})
    void semanticRejectionWithValidSyntaxAndCitationWithholdsWholeGuide(String error) {
        peer.respond(input -> input.has("draft") ? review("REJECT") : full(error));
        assertThatThrownBy(this::initial).isInstanceOf(IllegalArgumentException.class);
        peer.calls(2);
    }

    @Test void unnecessaryQuestionRejectedEvenWithoutFinancialBlocks() {
        peer.respond(input -> input.has("draft") ? review("REJECT") : insufficient(1));
        assertThatThrownBy(this::initial).isInstanceOf(IllegalArgumentException.class);
        peer.calls(2);
    }

    @Test void separateEditionsCanSupportDifferentPartsOfOneAnswer() throws Exception {
        String proposal = "기본 한도는 500만 원입니다. 내년 도입을 추진합니다.";
        var announcement = new DocumentHybridSearch.Passage(passage.chunkId(),passage.documentId(),1,0,
                passage.url(),"합성 계획 발표","계획",0,proposal.length(),"planned-document","planned-body",proposal,proposal);
        var planned = new DocumentRagEvidence.Evidence(new DocumentRagEvidence.ModelPassage("E1",1,
                announcement.title(),1,java.time.LocalDate.of(2025,12,1),announcement.section(),
                new DocumentRagEvidence.Span(0,proposal),List.of()),announcement,source.usageReview());
        String schedule = "이 기준은 3월부터 신규 신청에 시행합니다.";
        var second = new DocumentHybridSearch.Passage(UUID.randomUUID(),UUID.randomUUID(),1,0,
                "https://example.invalid/effective","합성 시행 안내","신청",0,schedule.length(),
                "second-document","second-body",schedule,schedule);
        var effective = new DocumentRagEvidence.Evidence(new DocumentRagEvidence.ModelPassage("E2",2,
                second.title(),1,java.time.LocalDate.of(2026,3,1),second.section(),
                new DocumentRagEvidence.Span(0,schedule),List.of()),second,UUID.randomUUID());
        var hits = new DocumentHybridSearch.Result(UUID.randomUUID(),List.of(),List.of(),List.of(announcement,second),0,0,0);
        when(search.searchPublic(QUESTION)).thenReturn(hits);
        when(reader.read(hits)).thenReturn(List.of(planned,effective));
        when(reader.reference(planned)).thenReturn(basis);
        when(reader.reference(effective)).thenReturn(new DocumentRagEvidence.Reference(second.chunkId(),"second",effective.usageReview()));
        var draft = full("기본 한도는 신규 신청의 시행 범위 안에서 적용됩니다.");
        ((ObjectNode)draft.at("/blocks/0")).withArray("citations").add(JSON.valueToTree(Map.of("id","E2","quote",schedule)));
        peer.respond(input -> {
            assertThat(input.at("/passages/0/published").asString()).isEqualTo("2025-12-01");
            assertThat(input.at("/passages/1/published").asString()).isEqualTo("2026-03-01");
            return input.has("draft") ? review("FULL",1) : draft;
        });
        var citations = initial().draft().guide().blocks().getFirst().path("citations");
        assertThat(citations.valueStream().map(c->c.path("documentId").asString()).toList())
                .containsExactly(passage.documentId().toString(),second.documentId().toString());
        peer.calls(2);
    }

    @ParameterizedTest @ValueSource(strings={
            "작년 예시 금액이므로 올해도 누구나 정확히 같은 금액을 받습니다.",
            "계획을 발표했으므로 이미 모든 신청에 시행 중입니다.",
            "다른 제도의 사고 접수 조건이 이 신청에도 적용됩니다."})
    void exactQuoteCannotCorrectAMistakenSemanticApproval(String erroneousClaim) throws Exception {
        var draft = full(erroneousClaim);
        peer.respond(input -> input.has("draft") ? review("REJECT") : draft);
        assertThatThrownBy(this::initial).isInstanceOf(IllegalArgumentException.class);
        peer.respond(input -> input.has("draft") ? review("FULL",1) : draft);
        assertThat(initial().draft().guide().blocks().getFirst().path("text").asString()).isEqualTo(erroneousClaim);
    }

    @Test void changedRevisionBetweenGenerationAndReviewSuppressesNextCall() {
        when(catalog.current(List.of(basis))).thenReturn(true,false);
        peer.respond(input -> full("확인된 한도입니다."));
        assertThatThrownBy(this::initial).isInstanceOf(IllegalStateException.class);
        peer.calls(1);
    }
}
