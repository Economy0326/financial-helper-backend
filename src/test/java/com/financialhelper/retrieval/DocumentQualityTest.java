package com.financialhelper.retrieval;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class DocumentQualityTest {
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
