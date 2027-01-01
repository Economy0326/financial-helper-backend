package com.financialhelper.retrieval;

import java.net.URI;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GuidanceAdmissionTest {
    private boolean admitted(String url, boolean enabled, boolean published) {
        return new GuidanceAllowance(null, null, enabled, published, url,
                new GuidancePricing(GuidancePricing.GENERATOR)).admitsPublicTurns();
    }

    @Test void bothFlagsAndTheTransportAllowlistGateAdmission() {
        for (String url : List.of("https://api.openai.com/v1/responses", "http://127.0.0.1:8089/v1/responses")) {
            assertTrue(admitted(url, true, true));
            assertFalse(admitted(url, false, true));
            assertFalse(admitted(url, true, false));
            assertDoesNotThrow(() -> new ResponsesTransport(URI.create(url), "fixture"));
            assertThrows(IllegalArgumentException.class, () -> new ResponsesTransport(URI.create(url), ""));
        }
        for (String url : List.of("https://example.org/v1/responses", "https://api.openai.com:8443/v1/responses",
                "https://api.openai.com/v1/responses?test", "https://api.openai.com/v1/responses/",
                "https://name@api.openai.com/v1/responses", "http://127.0.0.1:8089/other")) {
            assertFalse(admitted(url, true, true));
            assertThrows(IllegalArgumentException.class, () -> new ResponsesTransport(URI.create(url), "fixture"));
        }
    }
}
