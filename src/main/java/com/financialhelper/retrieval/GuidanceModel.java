package com.financialhelper.retrieval;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

interface GuidanceModel {
    Completion exchange(String instructions, Map<String,?> payload, Observation observation,
                        Map<String,?> format) throws IOException;

    record Completion(String content, Integer inputTokens, Integer outputTokens, Integer cachedInputTokens) {}

    // One observation per exchange. Only explicitly permitted protocol metadata leaves the transport.
    final class Observation {
        GuidancePricing.Call rate;
        final Map<String,Object> fields = new LinkedHashMap<>();
        Completion usage = new Completion(null,null,null,null);
        boolean attempted;
        Runnable requireCurrent;

        IOException failure(String kind) {
            fields.put("failure",kind);
            return new IOException(kind);
        }
    }

}
