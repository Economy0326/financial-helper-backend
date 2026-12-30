package com.financialhelper.retrieval;

import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** Immutable count/create inputs for one reserved slot. */
class ResponsesRequest {
    // Bound each serialized HTTP body. Billing is gated separately by the official input count.
    static final int MAX_WIRE_BYTES = 64 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private final GuidancePricing.Call rate;
    private final byte[] countBody;
    private final byte[] createBody;
    private final AtomicBoolean used = new AtomicBoolean();

    ResponsesRequest(GuidancePricing.Call rate, String instructions,
                             Map<String,?> payload, Map<String,?> format) {
        if (!rate.mixed() || rate.generation() == DocumentResponseFormat.isReview(format)
                || !"json_schema".equals(format.get("type")) || !(format.get("json_schema") instanceof Map<?,?> schema)
                || !Boolean.TRUE.equals(schema.get("strict"))) throw new IllegalArgumentException("Invalid priced slot");
        this.rate=rate;
        String input=JSON.writeValueAsString(payload);
        com.financialhelper.consultation.ConsultationInputPrivacy.requireSafe(input);
        if (input.length()>12_000) throw new IllegalArgumentException("Input too large");
        tools.jackson.databind.node.ObjectNode flatFormat=JSON.valueToTree(schema);
        flatFormat.put("type","json_schema");
        var common=JSON.createObjectNode();
        common.put("model",rate.model());
        common.put("instructions",instructions);
        common.put("input",input);
        common.putObject("text").set("format",flatFormat);
        if (!rate.generation()) common.putObject("reasoning").put("effort","low");
        // Capture the entire input, including the schema, before the first network boundary.
        countBody=JSON.writeValueAsBytes(common);
        common.put("max_output_tokens",rate.outputLimit());
        common.put("service_tier","default");
        common.put("store",false);
        createBody=JSON.writeValueAsBytes(common);
        if (createBody.length>MAX_WIRE_BYTES) throw new IllegalArgumentException("Request too large");
    }

    byte[] frozenCountRequest() {
        return countBody.clone();
    }

    interface Sender {
        JsonNode send(String suffix, byte[] body, Duration limit, GuidanceModel.Observation paid) throws IOException;
    }

    GuidanceModel.Completion exchange(long heldNanoUsd, Runnable requireCurrent,
                                         GuidanceModel.Observation observation, Sender sender) throws IOException {
        if (!used.compareAndSet(false,true)) throw new IOException("Slot already claimed");
        requireCurrent.run();
        var count=sender.send("/input_tokens",countBody,Duration.ofSeconds(5),null);
        int tokens=integer(count.path("input_tokens"));
        if (!"response.input_tokens".equals(count.path("object").asString("")) || tokens<1 || tokens>GuidancePricing.INPUT_LIMIT)
            throw new IOException("Invalid input count");
        long maximum=rate.cost(tokens,0,rate.outputLimit());
        if (maximum>heldNanoUsd) throw new IOException("Insufficient reservation");
        requireCurrent.run();
        var response=sender.send("",createBody,Duration.ofSeconds(38),observation);
        if (!"response".equals(response.path("object").asString("")) || !rate.model().equals(response.path("model").asString(""))
                || !"default".equals(response.path("service_tier").asString(""))) throw new IOException("Unconfirmed rate");
        var usage=response.path("usage");
        int input=integer(usage.path("input_tokens"));
        int cached=integer(usage.path("input_tokens_details").path("cached_tokens"));
        int output=integer(usage.path("output_tokens"));
        int reasoning=integer(usage.path("output_tokens_details").path("reasoning_tokens"));
        if (input!=tokens || cached>input || output>rate.outputLimit() || reasoning>output)
            throw new IOException("Meter discrepancy");
        observation.usage=new GuidanceModel.Completion(null,input,output,cached);
        String status=response.path("status").asString("");
        if ("incomplete".equals(status) && "max_output_tokens".equals(response.at("/incomplete_details/reason").asString("")))
            throw new IOException("OUTPUT_LIMIT");
        if (!"completed".equals(status) || response.hasNonNull("error") || !response.path("output").isArray())
            throw new IOException("Response did not complete");
        String text=null;
        for (var item:response.path("output")) {
            if ("reasoning".equals(item.path("type").asString(""))) continue;
            var parts=item.path("content");
            if (parts.isArray() && parts.size()==1 && "refusal".equals(parts.get(0).path("type").asString("")))
                throw new IOException("REFUSAL");
            if (text!=null || !"message".equals(item.path("type").asString(""))
                    || !"completed".equals(item.path("status").asString(""))
                    || !"assistant".equals(item.path("role").asString("")) || !parts.isArray() || parts.size()!=1
                    || !"output_text".equals(parts.get(0).path("type").asString("")) || !parts.get(0).path("text").isString())
                throw new IOException("Unexpected answer");
            text=parts.get(0).get("text").asString();
        }
        if (text==null || text.isBlank()) throw new IOException("Missing answer");
        return new GuidanceModel.Completion(text,input,output,cached);
    }

    private static int integer(JsonNode value) throws IOException {
        if (!value.isInt() || value.asInt()<0) throw new IOException("Missing or invalid metering");
        return value.asInt();
    }
}
