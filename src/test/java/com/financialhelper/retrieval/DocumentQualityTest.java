package com.financialhelper.retrieval;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class DocumentQualityTest {
    private static final String REQUEST_ID = "req_0123456789abcdef0123456789abcdef";
    private static final String PRIVATE = "fixture-sensitive-value";
    private static final String USAGE = "\"usage\":{\"prompt_tokens\":20,\"completion_tokens\":5,\"prompt_tokens_details\":{\"cached_tokens\":10}}";

    @ParameterizedTest
    @CsvSource({"400,HTTP_REQUEST","401,HTTP_AUTH","403,HTTP_AUTH","429,HTTP_LIMIT","500,HTTP_PROVIDER","503,HTTP_PROVIDER"})
    void httpErrorsPreserveMeteringWithoutMessageOrUnknownProviderFields(int status,String failure) throws Exception {
        try (var peer = new DocumentRagLoopback()) {
            String body = "{"+USAGE+",\"error\":{\"type\":\"invalid_request_error\",\"param\":\"messages\",\"code\":\""+PRIVATE+"\",\"message\":\""+PRIVATE+"\"}}";
            peer.respond(i -> new DocumentRagLoopback.HttpReply(status,REQUEST_ID,body));
            var seen = new RagChatTransport.Observation();
            var transport = new RagChatTransport(peer.endpoint(),"fixture",PRIVATE);
            assertThatThrownBy(() -> transport.exchange("test",Map.of(),seen)).hasMessage(failure);
            assertThat(seen.fields).containsEntry("httpStatus",status).containsEntry("responseReceived",true)
                    .containsEntry("attempted",true).containsEntry("requestId",REQUEST_ID)
                    .containsEntry("provider_type","invalid_request_error").containsEntry("provider_code","other")
                    .containsEntry("provider_param","messages").containsEntry("mentionsJson",false)
                    .containsKeys("startedAt","endedAt","ms");
            assertThat(seen.fields.toString()).doesNotContain(PRIVATE,"Authorization");
            var budget = new DocumentQualityRun.Budget(92,650000,100);
            budget.reserve(500);
            assertThat(budget.settle(500,seen.usage)).isEqualTo(30750L);
            peer.calls(1);
        }
    }

    @Test void invalidJsonRequiredFieldsAndFinishReasonsRemainDistinct() throws Exception {
        try (var peer = new DocumentRagLoopback()) {
            var transport = new RagChatTransport(peer.endpoint(),"fixture",PRIVATE);
            for (var entry : Map.of("INVALID_JSON","{","INVALID_ENVELOPE","{"+USAGE+"}",
                    "OUTPUT_LIMIT","{"+USAGE+",\"choices\":[{\"finish_reason\":\"length\"}]}",
                    "ABNORMAL_COMPLETION","{"+USAGE+",\"choices\":[{\"finish_reason\":\"content_filter\"}]}").entrySet()) {
                peer.respond(i -> new DocumentRagLoopback.HttpReply(200,PRIVATE,entry.getValue()));
                var seen = new RagChatTransport.Observation();
                assertThatThrownBy(() -> transport.exchange("test",Map.of(),seen)).hasMessage(entry.getKey());
                assertThat(seen.fields).containsEntry("httpStatus",200).doesNotContainKey("requestId");
                if (entry.getKey().equals("INVALID_JSON")) assertThat(seen.fields).containsEntry("jsonParseFailed",true);
                else assertThat(seen.usage.inputTokens()).isEqualTo(20);
                if (entry.getKey().equals("OUTPUT_LIMIT")) assertThat(seen.fields).containsEntry("finishReason","length");
                peer.calls(1);
            }
            peer.respond(i -> new DocumentRagLoopback.HttpReply(200,REQUEST_ID,"{"+USAGE+
                    ",\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"refusal\":\"declined\",\"content\":\"{}\"}}]}"));
            var refusal = new RagChatTransport.Observation();
            assertThatThrownBy(() -> transport.exchange("test",Map.of(),refusal,HistoricalDocumentFormats.REVIEW))
                    .hasMessage("ABNORMAL_COMPLETION");
            assertThat(refusal.usage.inputTokens()).isEqualTo(20);
            peer.respond(i -> Map.of("verdict","REJECT"));
            var seen = new RagChatTransport.Observation();
            assertThat(transport.exchange("test",Map.of(),seen).content()).contains("REJECT");
            assertThat(peer.formats.getFirst().path("type").asString()).isEqualTo("json_object");
            assertThat(seen.fields).containsEntry("usageStatus","MISSING").doesNotContainKey("failure");
        }
    }

    @Test void separatesLocalRejectionConnectionFailureAndTimeout() throws Exception {
        var peer = new DocumentRagLoopback();
        var release = new java.util.concurrent.CountDownLatch(1);
        var transport = new RagChatTransport(peer.endpoint(),"fixture",PRIVATE);
        try (peer) {
            var local = new RagChatTransport.Observation();
            assertThatThrownBy(() -> transport.exchange("test",Map.of("question","x".repeat(12001)),local))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(local.fields).containsEntry("attempted",false).containsEntry("failure","LOCAL_VALIDATION");
            peer.respond(i -> {
                try { release.await(20,java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                return null;
            });
            var timeout = new RagChatTransport.Observation();
            try {
                GuidanceDeadline.start(java.time.Duration.ofSeconds(2)).during(() ->
                        assertThatThrownBy(() -> transport.exchange("test",Map.of(),timeout)).hasMessage("TIMEOUT"));
                assertThat(timeout.fields).containsEntry("attempted",true).containsEntry("responseReceived",false);
            } finally { release.countDown(); }
        }
        var connect = new RagChatTransport.Observation();
        assertThatThrownBy(() -> transport.exchange("test",Map.of(),connect)).hasMessage("CONNECT");
        assertThat(connect.fields).containsEntry("responseReceived",false);
    }

    @Test void independentlyLimitsCallsTokensAndSpendBeforeSending() {
        for (var budget : new DocumentQualityRun.Budget[]{new DocumentQualityRun.Budget(1,100000,100),
                new DocumentQualityRun.Budget(20,1800,100),new DocumentQualityRun.Budget(20,100000,1)}) {
            int reserve=budget.maxNanoUsd==10_000_000L?3000:1000;
            assertThatCode(()->budget.reserve(reserve)).doesNotThrowAnyException();
            assertThatThrownBy(()->budget.reserve(reserve)).isInstanceOf(IOException.class);
            assertThat(budget.calls).isOne();
        }
    }

    @Test void missingUsageKeepsReservationAndStopsFurtherCalls() throws Exception {
        var budget=new DocumentQualityRun.Budget(10,100000,200);
        budget.reserve(900);
        budget.cancelUnsent(900);
        assertThat(budget.calls).isZero();
        assertThat(budget.nanoUsd).isZero();
        budget.reserve(300);
        assertThat(budget.settle(300,new RagChatTransport.Completion("{}",null,null,null))).isNull();
        assertThat(budget.tokens).isEqualTo(1100);
        assertThatThrownBy(()->budget.reserve(300)).isInstanceOf(IOException.class);
    }

    @Test void readsProviderUsageFromRealHttpEnvelopeWithCachedInputDiscount() throws Exception {
        try(var peer=new DocumentRagLoopback()) {
            peer.fixtureUsage(Map.of("prompt_tokens",200,"completion_tokens",50,"prompt_tokens_details",Map.of("cached_tokens",100)));
            peer.respond(input->Map.of("fixture",true));
            var transport=new RagChatTransport(peer.endpoint(),"fixture","fixture");
            var completion=transport.exchange("fixture",Map.of("question","합성 사용량 예시"));
            var budget=new DocumentQualityRun.Budget(10,100000,200);
            budget.reserve(600);
            assertThat(budget.settle(600,completion)).isEqualTo(307500L);
            assertThat(budget.tokens).isEqualTo(250);
            assertThat(budget.stop).isFalse();
            peer.calls(1);
        }
    }
}
