package com.financialhelper.retrieval;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class GuidanceMixedTransportTest {
    private final GuidancePricing pricing = new GuidancePricing(GuidancePricing.GENERATOR);

    @Test void blocksOversizedInstructionsAndWrongSlotBeforeNetwork() throws Exception {
        try (var peer = new DocumentRagLoopback()) {
            var transport = new RagChatTransport(peer.endpoint(),"fixture","fixture");
            var observation = new RagChatTransport.Observation();
            observation.rate = pricing.slot(1);
            assertThrows(IllegalArgumentException.class, () -> transport.exchange("한".repeat(6000),Map.of(),
                    observation,Map.of("type","json_object")));
            observation.rate = pricing.slot(2);
            assertThrows(IllegalArgumentException.class, () -> transport.exchange("JSON",Map.of(),
                    observation,Map.of("type","json_object")));
            assertFalse(observation.attempted);
            peer.calls(0);
        }
    }

    @Test void tierMismatchAndImpossibleReasoningLeaveUsageUnconfirmed() throws Exception {
        try (var peer = new DocumentRagLoopback()) {
            var transport = new RagChatTransport(peer.endpoint(),"fixture","fixture");
            for (String defect : java.util.List.of("model","tier","reasoning","overInput")) {
                var usage = Map.of("prompt_tokens",defect.equals("overInput") ? 18001 : 100,
                        "completion_tokens",20,"prompt_tokens_details",Map.of("cached_tokens",10),
                        "completion_tokens_details",Map.of("reasoning_tokens",defect.equals("reasoning") ? 21 : 8));
                String raw = DocumentRagLoopback.JSON.writeValueAsString(Map.of("service_tier",defect.equals("tier")?"priority":"default",
                        "model",defect.equals("model")?"different":GuidancePricing.GENERATOR,"usage",usage));
                peer.respond(input -> new DocumentRagLoopback.HttpReply(200,"fixture",raw));
                var observation = new RagChatTransport.Observation();
                observation.rate = pricing.slot(1);
                assertThrows(IOException.class, () -> transport.exchange("JSON",Map.of(),observation));
                assertTrue(observation.attempted);
                if (defect.equals("overInput")) {
                    assertEquals(18001,observation.usage.inputTokens());
                    assertEquals(8,observation.fields.get("reasoningTokens"));
                } else assertNull(observation.usage.inputTokens());
                peer.calls(1);
            }
        }
    }
}
