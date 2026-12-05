package com.financialhelper.retrieval;

import com.financialhelper.consultation.ConsultationInputPrivacy;
import okhttp3.OkHttpClient;
import okio.Buffer;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.nio.file.*;
import java.util.*;

import static com.financialhelper.retrieval.DocumentRagLoopback.JSON;

/** Observes the production serialization and parser. Sequential, synthetic study only. */
final class GuidanceStudyMeter extends RagChatTransport {
    final DocumentQualityRun.Budget budget = new DocumentQualityRun.Budget(36,208800,30);
    final List<Map<String,Object>> calls = new ArrayList<>();
    final boolean paid;
    final Path out;
    private final String credential;
    private int inputSpent, bound;
    private Map<String,Object> call;
    String scenario, phase;
    Map<String,Object> lastGeneration;

    GuidanceStudyMeter(URI uri,String model,String key,boolean paid,Path out) throws ReflectiveOperationException {
        super(uri,model,key);
        this.paid=paid;
        this.credential=key;
        this.out=out;
        var clientField=GuidanceStudy.field(RagChatTransport.class,"http");
        var http=(OkHttpClient)clientField.get(this);
        clientField.set(this,http.newBuilder().addInterceptor(chain -> {
            var req=chain.request();
            Buffer buffer=new Buffer();
            Objects.requireNonNull(req.body()).writeTo(buffer);
            var bytes=buffer.readByteArray();
            var wire=JSON.readTree(bytes);
            boolean review="document_review".equals(wire.at("/response_format/json_schema/name").asString());
            if (!model.equals(wire.path("model").asString()) || wire.path("max_completion_tokens").asInt()!=800
                    || !wire.at("/response_format/json_schema/strict").asBoolean()
                    || (review ? !"low".equals(wire.path("reasoning_effort").asString("")) : wire.has("reasoning_effort")))
                throw new IOException("Unexpected wire contract");
            int reservation=bytes.length+128;
            if(inputSpent+reservation>180000) { budget.stop=true; throw new IOException("Input budget"); }
            budget.reserve(reservation);
            bound=reservation;
            call.put("requestBytes",bytes.length);
            call.put("reservedInput",bound);
            call.put("serializedSha256",DocumentReasoningStudy.hash(bytes));
            append("reservations",Map.of("attempt",budget.calls,"case",scenario,"phase",phase,
                    "role",call.get("role"),"inputBound",bound,"nanoUsd",DocumentQualityRun.Budget.reservation(bound)));
            var response=chain.proceed(req);
            try {
                byte[] body=response.peekBody(32769).bytes();
                call.put("responseBytes",body.length);
                var envelope=JSON.readTree(body);
                var reasoning=envelope.at("/usage/completion_tokens_details/reasoning_tokens");
                call.put("reasoningTokens",reasoning.isIntegralNumber()?reasoning.asInt():null);
                call.put("refusal",envelope.at("/choices/0/message/refusal").isString());
            } catch (RuntimeException ignored) { /* Production transport classifies malformed envelopes. */ }
            return response;
        }).build());
    }

    void append(String name,Object data) throws IOException {
        Files.writeString(out.resolve(name+".jsonl"),JSON.writeValueAsString(data)+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND);
    }

    @Override String complete(String prompt,Map<String,?> payload,Map<String,?> format) throws IOException {
        boolean review=payload.containsKey("draft");
        call=new LinkedHashMap<>();
        call.put("case",scenario);
        call.put("phase",phase);
        call.put("role",review?"verification":"generation");
        call.put("input",JSON.valueToTree(payload));
        if(review && !"control".equals(phase)) {
            if(lastGeneration==null || !Objects.equals(lastGeneration.get("result"),JSON.valueToTree(payload.get("draft"))))
                throw new IllegalStateException("Draft changed before verification");
            var first=(JsonNode)lastGeneration.get("input");
            for(String field:List.of("passages","selections","question"))
                if(!first.get(field).equals(JSON.valueToTree(payload.get(field)))) throw new IllegalStateException("Changed A/B context");
            call.put("generationRequest",lastGeneration.get("serializedSha256"));
        }
        bound=0;
        var observed=new Observation();
        try {
            var response=super.exchange(prompt,payload,observed,format);
            if(!"COMPLETE".equals(observed.fields.get("usageStatus"))) throw new IOException("Incomplete usage");
            String content=response.content();
            if(paid && content.contains(credential)) throw new IOException("Unsafe output");
            ConsultationInputPrivacy.requireSafe(content);
            var output=RagChatTransport.parseDecision(content);
            call.put("contentBytes",content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
            call.put("schemaValid",DocumentReasoningStudy.matches(JSON.valueToTree(format).at("/json_schema/schema"),output));
            call.put("result",output.path("result"));
            return content;
        } catch(IOException failed) {
            budget.stop=true;
            throw failed;
        } finally {
            call.put("transport",observed.fields);
            var usage=observed.usage;
            call.put("inputTokens",usage.inputTokens());
            call.put("outputTokens",usage.outputTokens());
            call.put("cachedTokens",usage.cachedInputTokens());
            if(bound>0) {
                Long charge=budget.settle(bound,usage);
                inputSpent+=charge==null?bound:usage.inputTokens();
                call.put("usageNanoUsd",paid?charge:null);
            }
            call.put("providerAttempt",paid && bound>0);
            calls.add(call);
            append("calls",call);
            if(!review) lastGeneration=call;
        }
    }
}
