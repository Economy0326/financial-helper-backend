package com.financialhelper.retrieval;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.financialhelper.retrieval.DocumentRagLoopback.JSON;

class CountedResponseCandidateTest {
    private final GuidancePricing prices=new GuidancePricing(GuidancePricing.GENERATOR);
    private final List<JsonNode> counts=new CopyOnWriteArrayList<>(), creates=new CopyOnWriteArrayList<>();
    private HttpServer peer;
    private volatile String fault="";
    private final CountDownLatch release=new CountDownLatch(1);

    @BeforeEach void open() throws IOException {
        peer=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        peer.createContext("/v1/responses", exchange -> {
            try (exchange) {
                var body=JSON.readTree(exchange.getRequestBody().readAllBytes());
                boolean count=exchange.getRequestURI().getPath().endsWith("/input_tokens");
                (count?counts:creates).add(body);
                if (fault.equals(count?"slowCount":"slowCreate")) {
                    try { release.await(6,TimeUnit.SECONDS); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                    return;
                }
                Object reply;
                if (count) {
                    reply=Map.of("object","response.input_tokens","input_tokens",
                            fault.equals("oversize") ? 18_001 : fault.equals("malformed") ? "100" : countValue());
                } else {
                    var input=JSON.readTree(body.get("input").asString());
                    var schemaName=body.at("/text/format/name").asString();
                    Object result;
                    if (input.has("draft") && fault.equals("reject")) result=Map.of("verdict","REJECT");
                    else if (input.has("draft") && fault.equals("blockMismatch")) result=Map.of("verdict","PARTIAL","checkedPoints",List.of(1,2));
                    else if (input.has("passages")) result=GuidanceSessionScenario.reply(input,1);
                    else if (schemaName.equals("document_review")) result=Map.of("verdict","INSUFFICIENT");
                    else if (schemaName.equals("guidance_initial")) result=Map.of("status","INSUFFICIENT","questions",List.of());
                    else result=Map.of("status","INSUFFICIENT");
                    var text=Map.of("type","output_text","text",JSON.writeValueAsString(Map.of("result",result)));
                    var message=Map.of("type","message","status","completed","role","assistant",
                            "content",List.of(fault.equals("refusal") ? Map.of("type","refusal","refusal","fixture") : text));
                    String status=switch (fault) { case "length" -> "incomplete"; case "failed" -> "failed"; default -> "completed"; };
                    var envelope=new HashMap<String,Object>(Map.of("object","response","status",status,
                            "model",body.get("model"),"service_tier",fault.equals("tier")?"priority":"default",
                            "output",List.of(Map.of("type","reasoning"),message),
                            "usage",fault.equals("unknown") ? Map.of() : Map.of("input_tokens",fault.equals("drift")?101:countValue(),
                                    "output_tokens",20,"input_tokens_details",Map.of("cached_tokens",20),
                                    "output_tokens_details",Map.of("reasoning_tokens",8))));
                    if (fault.equals("length")) envelope.put("incomplete_details",Map.of("reason","max_output_tokens"));
                    reply=envelope;
                }
                byte[] bytes=JSON.writeValueAsBytes(reply);
                exchange.sendResponseHeaders(count && fault.equals("rateLimit") ? 429 : 200,bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        peer.start();
    }
    private int countValue() { return fault.equals("boundary") ? 18_000 : 100; }
    @AfterEach void close() { release.countDown(); peer.stop(0); }

    private CountedResponseCandidate candidate(int slot, Map<String,?> payload, Map<String,?> format) {
        return new CountedResponseCandidate(peer.getAddress().getPort(),prices.slot(slot),"JSON fixture",payload,format);
    }
    @Test void fourExistingStageSchemasShareIdenticalFrozenInputsAndReturnUsage() throws Exception {
        long total=0;
        for (int slot=1;slot<=4;slot++) {
            var rate=prices.slot(slot);
            var schema=rate.generation() ? (slot==1 ? FinancialGuidance.INITIAL : FinancialGuidance.FINAL)
                    : DocumentResponseFormat.guidanceReview(DocumentRagService.Status.INSUFFICIENT);
            var payload=new HashMap<>(Map.of("question","synthetic input"));
            var probe=candidate(slot,payload,schema);
            payload.put("question","different input");
            var obs=new RagChatTransport.Observation();
            var checks=new AtomicInteger();
            var result=probe.exchange(rate.cost(100,0,rate.outputLimit()),checks::incrementAndGet,obs);
            assertEquals(2,checks.get());
            var parsed=DocumentRagService.result(result.content());
            if (rate.generation())
                assertEquals(DocumentRagService.Status.INSUFFICIENT,FinancialGuidance.parse(parsed,Map.of(),slot==1,JSON).guide().status());
            else assertTrue(DocumentRagService.approved(parsed,DocumentRagService.Status.INSUFFICIENT,0));
            assertEquals(100,obs.usage.inputTokens());
            assertEquals(rate.generation()?505000:151500,rate.cost(result.inputTokens(),result.cachedInputTokens(),result.outputTokens()));
            var sent=(ObjectNode)creates.getLast().deepCopy();
            assertEquals(false,sent.remove("store").asBoolean());
            assertEquals("default",sent.remove("service_tier").asString());
            assertEquals(rate.outputLimit(),sent.remove("max_output_tokens").asInt());
            assertEquals(counts.getLast(),sent);
            assertEquals("JSON fixture",sent.get("instructions").asString());
            assertEquals("synthetic input",JSON.readTree(sent.get("input").asString()).get("question").asString());
            assertEquals(rate.model(),sent.get("model").asString());
            assertEquals(JSON.valueToTree(schema.get("json_schema")).get("schema"),sent.at("/text/format/schema"));
            assertTrue(sent.at("/text/format/strict").asBoolean());
            assertEquals(rate.generation()?"":"low",sent.at("/reasoning/effort").asString(""));
            assertFalse(sent.has("conversation") || sent.has("previous_response_id") || sent.has("tools"));
            assertThrows(IOException.class,()->probe.exchange(Long.MAX_VALUE,()->{},obs));
            total+=rate.cost(18000,0,rate.outputLimit());
        }
        assertEquals(154200000L,total);
        assertEquals(4,counts.size());
        assertEquals(4,creates.size());
    }

    @ParameterizedTest @ValueSource(strings={"approve","reject","blockMismatch","revokedAfterCount"})
    void actualTurnUsesItsOriginalPromptsCitationsAndReturnedChoice(String scenario) throws Exception {
        fault=scenario;
        var search=mock(DocumentHybridSearch.class);
        var reader=mock(DocumentRagEvidence.class);
        var catalog=mock(PublicDocumentCatalog.class);
        var budget=mock(GuidanceBudget.class);
        var transport=new ResponsesTransport(java.net.URI.create("http://127.0.0.1:"+peer.getAddress().getPort()+"/v1/responses"),"fixture");
        var billing=new GuidanceTurn.Billing(UUID.randomUUID(),UUID.randomUUID());
        String quote="접수 내역을 확인합니다.";
        var passage=new DocumentHybridSearch.Passage(UUID.randomUUID(),UUID.randomUUID(),1,0,
                "https://example.invalid/synthetic","fixture","시연",0,quote.length(),"document","chunk",quote,quote);
        var ref=new DocumentRagEvidence.Reference(passage.chunkId(),"fixture",UUID.randomUUID());
        var source=new DocumentRagEvidence.Evidence(new DocumentRagEvidence.ModelPassage("E1",1,passage.title(),1,null,
                "시연",new DocumentRagEvidence.Span(0,quote),List.of()),passage,ref.permission());
        var hits=new DocumentHybridSearch.Result(UUID.randomUUID(),List.of(),List.of(),List.of(passage),0,0,0);
        when(search.searchPublic(anyString())).thenReturn(hits);
        when(reader.read(hits)).thenReturn(List.of(source));
        when(reader.reference(source)).thenReturn(ref);
        when(catalog.current(anyList())).thenAnswer(i -> !fault.equals("revokedAfterCount") || counts.isEmpty());
        when(budget.dispatch(eq(billing.session()),eq(billing.attempt()),anyInt())).thenAnswer(call ->
                new GuidanceBudget.Dispatch(call.<Integer>getArgument(2),prices.slot(call.getArgument(2))));
        var turn=new GuidanceTurn(search,reader,transport,JSON,catalog,budget);
        String original="시연 안내를 확인하고 싶어요.";
        if (scenario.equals("revokedAfterCount")) {
            assertThrows(IllegalStateException.class,()->turn.run(original,List.of(),List.of(),()->true,billing));
            assertEquals(1,counts.size());
            assertTrue(creates.isEmpty());
            return;
        }
        if (!scenario.equals("approve")) {
            assertThrows(IllegalArgumentException.class,()->turn.run(original,List.of(),List.of(),()->true,billing));
            assertEquals(scenario.equals("reject") ? GuidanceTrace.Stage.REVIEW_REJECTED : GuidanceTrace.Stage.REVIEW_BLOCKS,
                    billing.trace().stage);
            assertEquals(2,counts.size());
            assertEquals(2,creates.size());
            verify(budget,times(2)).finish(any(),any());
            return;
        }
        var first=turn.run(original,List.of(),List.of(),()->true,billing);
        var question=first.draft().questions().getFirst();
        var choice=new GuidanceTurn.Selection(question.prompt(),question.options().getFirst().label());
        var follow=turn.run(original,List.of(choice),first.basis(),()->true,billing);
        assertTrue(follow.draft().questions().isEmpty());
        assertEquals(List.of(ref),follow.basis());
        assertEquals(DocumentRagService.Status.PARTIAL,follow.draft().guide().status());
        assertEquals(3,follow.draft().guide().blocks().size());
        verify(search).searchPublic(original+"\n"+choice.prompt()+" "+choice.label());
        verify(budget,times(4)).finish(any(),any());
        assertEquals(4,counts.size());
        assertEquals(4,creates.size());
        for (int i:List.of(0,2)) {
            var gen=JSON.readTree(creates.get(i).get("input").asString());
            var review=JSON.readTree(creates.get(i+1).get("input").asString());
            assertEquals(original,gen.get("question").asString());
            assertEquals(gen.get("passages"),review.get("passages"));
            assertEquals(gen.get("selections"),review.get("selections"));
            assertEquals("PARTIAL",review.at("/draft/status").asString());
        }
    }

    @ParameterizedTest @ValueSource(strings={"oversize","malformed","rateLimit","budget","revoked"})
    void gateStopsBeforeGeneration(String failure) {
        fault=failure;
        var probe=candidate(1,Map.of(),FinancialGuidance.INITIAL);
        var obs=new RagChatTransport.Observation();
        var checks=new AtomicInteger();
        Class<? extends Exception> expected=failure.equals("revoked")?IllegalStateException.class:IOException.class;
        assertThrows(expected,()->probe.exchange(failure.equals("budget")?1:63000000,()->{
            if (checks.incrementAndGet()==2 && failure.equals("revoked")) throw new IllegalStateException("revoked");
        },obs));
        assertFalse(obs.attempted);
        assertEquals(1,counts.size());
        assertTrue(creates.isEmpty());
    }

    @Test void sensitivePayloadIsBlockedBeforeEitherRequest() {
        assertThrows(com.financialhelper.consultation.UnsafeConsultationInputException.class,
                ()->candidate(1,Map.of("question","fixture@example.invalid"),FinancialGuidance.INITIAL));
        assertTrue(counts.isEmpty());
        assertTrue(creates.isEmpty());
    }

    @Test void acceptsExactly18000AndTheExactMaximumForThisSlot() throws Exception {
        fault="boundary";
        assertEquals(18000,candidate(1,Map.of(),FinancialGuidance.INITIAL)
                .exchange(63000000,()->{},new RagChatTransport.Observation()).inputTokens());
        assertThrows(IOException.class,()->candidate(1,Map.of(),FinancialGuidance.INITIAL)
                .exchange(62999999,()->{},new RagChatTransport.Observation()));
        assertEquals(2,counts.size());
        assertEquals(1,creates.size());
    }

    @Test void koreanPayloadCanCrossOldWireLimitButBothSerializedBodiesRemainBounded() throws Exception {
        var payload=Map.of("question","가".repeat(7_000));
        var format=FinancialGuidance.INITIAL;
        var rate=prices.slot(1);
        var baseline=new CountedResponseCandidate(peer.getAddress().getPort(),rate,"",payload,format);
        baseline.exchange(rate.reserve(),()->{},new RagChatTransport.Observation());
        int bytes=JSON.writeValueAsBytes(creates.getFirst()).length;
        assertTrue(bytes>18_000 && bytes<ResponsesRequest.MAX_WIRE_BYTES);
        String padding="x".repeat(ResponsesRequest.MAX_WIRE_BYTES-bytes);
        var boundary=new CountedResponseCandidate(peer.getAddress().getPort(),rate,padding,payload,format);
        boundary.exchange(rate.reserve(),()->{},new RagChatTransport.Observation());
        assertEquals(ResponsesRequest.MAX_WIRE_BYTES,JSON.writeValueAsBytes(creates.getLast()).length);
        assertTrue(JSON.writeValueAsBytes(counts.getLast()).length<ResponsesRequest.MAX_WIRE_BYTES);
        assertThrows(IllegalArgumentException.class,()->new CountedResponseCandidate(
                peer.getAddress().getPort(),rate,padding+"x",payload,format));
        assertEquals(2,counts.size());
        assertEquals(2,creates.size());
    }

    @Test void approvalSchemaRequiresTheActualBlockCountAndParserStillChecksEveryId() {
        for(int count=1; count<=8; count++) {
            var schema=JSON.valueToTree(DocumentResponseFormat.guidanceReview(GuidanceContract.Status.PARTIAL,count));
            var variants=schema.at("/json_schema/schema/properties/result/anyOf");
            var points=variants.get(0).at("/properties/checkedPoints");
            assertEquals(count,points.get("minItems").asInt());
            assertEquals(count,points.get("maxItems").asInt());
            assertEquals(count,points.at("/items/maximum").asInt());
            assertEquals(1,points.at("/items/minimum").asInt());
            assertFalse(variants.get(1).get("properties").has("checkedPoints"));
        }
        var missing=JSON.readTree("{\"verdict\":\"FULL\",\"checkedPoints\":[1,2,3]}");
        assertFalse(GuidanceContract.approved(missing,GuidanceContract.Status.FULL,4));
        var repeated=JSON.readTree("{\"verdict\":\"FULL\",\"checkedPoints\":[1,2,3,3]}");
        assertThrows(IllegalArgumentException.class,()->GuidanceContract.approved(repeated,GuidanceContract.Status.FULL,4));
    }

    @ParameterizedTest @ValueSource(strings={"fingerprint","permission","scope"})
    void rechecksTheFrozenBasisAfterCounting(String change) {
        var db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        var corpus = mock(DocumentSearchCorpus.class);
        var evidence = new DocumentRagEvidence(db, corpus, JSON);
        UUID generation = UUID.randomUUID(), chunk = UUID.randomUUID(), grant = UUID.randomUUID();
        var ref = new DocumentRagEvidence.Reference(chunk, "edition-one", grant);
        var original = new DocumentSearchCorpus.Member(null, grant, ref.fingerprint(), "fixture");
        var current = new DocumentSearchCorpus.Member(null, change.equals("permission") ? UUID.randomUUID() : grant,
                change.equals("fingerprint") ? "edition-two" : ref.fingerprint(), "fixture");
        when(db.queryForObject(anyString(), eq(UUID.class))).thenReturn(generation);
        when(corpus.read(generation, List.of(chunk))).thenAnswer(call ->
                Map.of(chunk, counts.isEmpty() ? original : current));
        when(db.queryForObject(anyString(), eq(Boolean.class), eq(grant))).thenAnswer(call ->
                counts.isEmpty() || !change.equals("scope"));
        var observation = new RagChatTransport.Observation();
        var probe = candidate(1, Map.of(), FinancialGuidance.INITIAL);
        assertThrows(IllegalStateException.class, () -> probe.exchange(63_000_000, () -> {
            if (!evidence.current(List.of(ref))) throw new IllegalStateException("Basis changed");
        }, observation));
        assertEquals(1, counts.size());
        assertTrue(creates.isEmpty());
        assertFalse(observation.attempted);
    }

    @ParameterizedTest @ValueSource(strings={"slowCount","slowCreate"})
    void timeoutHonorsTurnBudgetAndDistinguishesPaidExposure(String failure) {
        fault=failure;
        var probe=candidate(1,Map.of(),FinancialGuidance.INITIAL);
        var obs=new RagChatTransport.Observation();
        GuidanceDeadline.start(Duration.ofSeconds(1)).during(() ->
                assertThrows(IOException.class,()->probe.exchange(63000000,()->{},obs)));
        assertEquals(failure.equals("slowCreate"),obs.attempted);
        assertNull(obs.usage.inputTokens());
        assertEquals(1,counts.size());
        assertEquals(obs.attempted ? 1 : 0,creates.size());
    }

    @ParameterizedTest @ValueSource(strings={"length","refusal","failed","unknown","tier","drift"})
    void failuresNeverReturnAnAnswerOrResend(String failure) {
        fault=failure;
        var probe=candidate(1,Map.of(),FinancialGuidance.INITIAL);
        var obs=new RagChatTransport.Observation();
        var error=assertThrows(IOException.class,()->probe.exchange(63000000,()->{},obs));
        if (failure.equals("length")) assertEquals("OUTPUT_LIMIT",error.getMessage());
        if (failure.equals("refusal")) assertEquals("REFUSAL",error.getMessage());
        assertTrue(obs.attempted);
        assertEquals(List.of("length","refusal","failed").contains(failure),obs.usage.inputTokens()!=null);
        assertThrows(IOException.class,()->probe.exchange(63000000,()->{},obs));
        assertEquals(1,creates.size());
        assertEquals(1,counts.size());
    }

    @Test void expiredTurnCannotEvenSendTheFreeCount() {
        var probe=candidate(1,Map.of(),FinancialGuidance.INITIAL);
        new GuidanceDeadline(System.nanoTime()-Duration.ofSeconds(1).toNanos()).during(() ->
                assertThrows(GuidanceApiException.class,()->probe.exchange(63000000,()->{},new RagChatTransport.Observation())));
        assertTrue(counts.isEmpty() && creates.isEmpty());
    }
}
