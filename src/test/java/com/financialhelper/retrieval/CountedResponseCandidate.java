package com.financialhelper.retrieval;

import java.io.IOException;
import java.net.URI;
import java.util.Map;

/** Loopback address for the archived protocol probes; uses the shipped wire contract. */
final class CountedResponseCandidate extends ResponsesRequest {
    private final ResponsesTransport transport;

    CountedResponseCandidate(int port, GuidancePricing.Call rate, String prompt, Map<String,?> input, Map<String,?> format) {
        super(rate,prompt,input,format);
        transport=new ResponsesTransport(URI.create("http://127.0.0.1:"+port+"/v1/responses"),"fixture");
    }

    GuidanceModel.Completion exchange(long held, Runnable current, GuidanceModel.Observation observation) throws IOException {
        return exchange(held,current,observation,transport::post);
    }
}
