package com.financialhelper.retrieval;

import okhttp3.Interceptor;
import okhttp3.Response;
import okio.Buffer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Single-threaded, one-shot study. Persist an attempt before giving OkHttp permission to send. */
final class ConsumerCampaignMeter implements Interceptor {
    static final String MODEL = "gpt-5.4-mini-2026-03-17";
    static final String ENDPOINT = "https://api.openai.com/v1/chat/completions";
    static final JsonMapper JSON = new JsonMapper();
    final Path out;
    final Thread owner = Thread.currentThread();
    int question, caseLimit, caseCalls, generations, reviews;
    String phase, original, stopped;
    long confirmed, held;
    long priorUnknown() { return mini.priorUnknown+full.priorUnknown; }
    final java.util.function.Consumer<JsonNode> verifyPassages;
    final JsonNode frozen;
    JsonNode variant;
    JsonNode minimalPlan;
    final ConsumerMinimalBudget minimalBudget = new ConsumerMinimalBudget();
    final ConsumerFinalRetrieval finalBudget = new ConsumerFinalRetrieval();
    String arm, item;
    final ConsumerModelBudget mini = new ConsumerModelBudget(false), full = new ConsumerModelBudget(true);
    final Map<String,String> sharedInputs = new HashMap<>();

    ConsumerCampaignMeter(Path out, java.util.function.Consumer<JsonNode> verifyPassages) {
        this(out,verifyPassages,null);
    }

    ConsumerCampaignMeter(Path out, java.util.function.Consumer<JsonNode> verifyPassages, JsonNode frozen) {
        this.out = out;
        this.verifyPassages = verifyPassages;
        this.frozen = frozen;
    }

    void record(String name,Object event) throws IOException {
        Files.writeString(out.resolve(name+".jsonl"), JSON.writeValueAsString(event)+"\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.SYNC);
    }

    void stop(String why) throws IOException {
        if (stopped==null) {
            stopped=why;
            record("stops",Map.of("case",question,"phase",phase,"reason",why,"confirmedNanoUsd",confirmed,"heldNanoUsd",held));
        }
    }

    private void gate(boolean ok,String reason) throws IOException {
        if (!ok) { stop(reason); throw new IOException(reason); }
    }

    boolean continueAfterSettledFailure() throws IOException {
        if (!ConsumerResumeTimeout.restored(out) || held!=0 || stopped==null ||
                !(stopped.equals("FINISH_length") || stopped.equals("STRUCTURED_OUTPUT"))) return false;
        var response=JSON.readTree(Files.readAllLines(out.resolve("responses.jsonl")).getLast());
        if (!response.path("costNanoUsd").isNumber() || !response.path("usage").isObject()
                || response.path("attempt").asInt()!=generations+reviews || response.path("case").asInt()!=question
                || !stopped.equals(response.path("stopReason").asString())) return false;
        record("settled-case-failures",Map.of("case",question,"attempt",generations+reviews,"reason",stopped));
        stopped=null;
        return true;
    }

    @Override public synchronized Response intercept(Chain chain) throws IOException {
        if ((frozen==null && Thread.currentThread()!=owner) || original==null || stopped!=null) throw new IOException("Campaign closed");
        var request=chain.request();
        var buffer=new Buffer();
        Objects.requireNonNull(request.body()).writeTo(buffer);
        byte[] bytes=buffer.readByteArray();
        var wire=JSON.readTree(bytes);
        boolean review="document_review".equals(wire.at("/response_format/json_schema/name").asString());
        gate(ENDPOINT.equals(request.url().toString()) && MODEL.equals(wire.path("model").asString())
                && wire.path("max_completion_tokens").asInt()==800 && wire.path("n").asInt()==1
                && wire.at("/response_format/json_schema/strict").asBoolean() && !wire.path("store").asBoolean(false)
                && (review ? "low".equals(wire.path("reasoning_effort").asString("")) : !wire.has("reasoning_effort")), "WIRE_CONFIG");
        var input=JSON.readTree(wire.at("/messages/1/content").asString());
        gate(original.equals(input.path("question").asString()) && input.has("draft")==review, "CASE_MISMATCH");
        if(frozen!=null) {
            String stage=review?"review":input.path("selections").isEmpty()?"initial":"follow";
            String schema=review?"review-"+input.at("/draft/status").asString():stage;
            gate(frozen.path("prompts").path(stage).equals(wire.at("/messages/0/content"))
                    && frozen.path("schemas").path(schema).equals(wire.path("response_format")), "FROZEN_CONTRACT");
        }
        var baselineSchema=wire.at("/response_format/json_schema/schema");
        int outputCap=800;
        String actualModel=MODEL;
        ConsumerModelBudget account=mini;
        boolean finalStudy=ConsumerFinalRetrieval.active(out);
        if(finalStudy && !review) {
            actualModel=ConsumerModelBudget.FULL;
            account=full;
            outputCap=phase.equals("initial")?1200:800;
            var adapted=(tools.jackson.databind.node.ObjectNode)wire.deepCopy();
            adapted.put("model",actualModel);
            adapted.put("max_completion_tokens",outputCap);
            bytes=JSON.writeValueAsBytes(adapted);
            request=request.newBuilder().post(okhttp3.RequestBody.create(bytes,okhttp3.MediaType.get("application/json"))).build();
        }
        if(variant!=null) {
            gate(Set.of("A","B","C").contains(arm),"ARM");
            if(!review && input.path("selections").isEmpty()) {
                String digest=com.financialhelper.source.SourceHashing.sha256(wire.at("/messages/1/content").asString());
                var previous=sharedInputs.putIfAbsent(item,digest);
                gate(previous==null || previous.equals(digest),"PAIRED_INPUT_DRIFT");
            }
            var adapted=(tools.jackson.databind.node.ObjectNode)wire.deepCopy();
            if("C".equals(arm) && !review) { actualModel=ConsumerModelBudget.FULL; account=full; }
            adapted.put("model",actualModel);
            if(minimalPlan!=null) {
                boolean diagnostic=ConsumerMinimalBudget.group(phase).equals("reviews");
                gate(diagnostic ? review && "A".equals(arm) : "C".equals(arm), "MINIMAL_STAGE");
                if(diagnostic) ((tools.jackson.databind.node.ObjectNode)adapted.at("/messages/0"))
                        .put("content",minimalPlan.path("review").asString());
                if(!review) { outputCap=1200; adapted.put("max_completion_tokens",outputCap); }
            }
            if("B".equals(arm)) {
                String stage=review?"review":input.path("selections").isEmpty()?"initial":"follow";
                String schema=review?"review-"+input.at("/draft/status").asString():stage;
                ((tools.jackson.databind.node.ObjectNode)adapted.at("/messages/0")).put("content",variant.path("prompts").path(stage).asString());
                adapted.set("response_format",variant.path("schemas").path(schema));
            }
            bytes=JSON.writeValueAsBytes(adapted);
            if(minimalPlan!=null && minimalPlan.path("pinned").has(phase) && !(review && phase.equals("initial"))) {
                // Map iteration order can change between JVMs. Keep the exact archived serialization
                // only after proving that even the inner user message is identical to the live request.
                String archived=minimalPlan.path("wire").path(phase).asString();
                gate(adapted.equals(JSON.readTree(archived)) && minimalPlan.path("pinned").path(phase).asString().equals(
                        com.financialhelper.source.SourceHashing.sha256(archived)),
                        "MINIMAL_PIN_MISMATCH");
                bytes=archived.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            }
            request=request.newBuilder().post(okhttp3.RequestBody.create(bytes,okhttp3.MediaType.get("application/json"))).build();
        }
        try {
            if(review) com.financialhelper.consultation.ConsultationInputPrivacy.requireSafe(input.path("draft").toString());
            verifyPassages.accept(input.path("passages"));
        } catch(RuntimeException invalid) {
            stop("EDITION_RIGHTS_OR_PRIVACY");
            throw new IOException(stopped);
        }
        int bound=Math.addExact(bytes.length,128);
        long reserve=account.rate.cost(bound,0,outputCap);
        if(frozen!=null && minimalPlan==null && (bound>18_000 || (finalStudy ? confirmed+held+reserve>ConsumerFinalRetrieval.LIMIT : variant==null ? confirmed+held+reserve>200_000_000L : !account.admits(bound,confirmed+priorUnknown(),held,generations+reviews)))) {
            record("blocked-reservations",Map.of("case",question,"phase",phase,"role",review?"verification":"generation",
                    "bound",bound,"nextNanoUsd",reserve,"confirmedNanoUsd",confirmed,"heldNanoUsd",held));
        }
        gate(bound<=18_000, "REQUEST_RESERVATION");
        if(finalStudy) {
            gate(caseCalls<caseLimit && finalBudget.admit(item,arm,phase,review,input,confirmed,held,reserve),"FINAL_ADMISSION");
        } else if(minimalPlan!=null) {
            gate(caseCalls<caseLimit && minimalBudget.admit(phase,review,confirmed,held,reserve),"MINIMAL_ADMISSION");
        } else if(variant!=null) {
            gate(account.admits(bound,confirmed+priorUnknown(),held,generations+reviews),"CAMPAIGN_OR_MODEL_BUDGET");
            gate(caseCalls<caseLimit && (review ? reviews<29 : generations<27 && (account==full || mini.attempts-reviews<18)), "CALL_LIMIT");
        } else {
            gate(held==0 && confirmed+held+reserve<=(frozen==null?159_300_000L:200_000_000L), "CAMPAIGN_BUDGET");
            gate(caseCalls<caseLimit && generations+reviews<(frozen==null?18:38)
                    && (review ? reviews<(frozen==null?11:20) : generations<(frozen==null?7:18)), "CALL_LIMIT");
        }
        int n=generations+reviews+1;
        var attempt=new LinkedHashMap<String,Object>();
        attempt.put("attempt",n); attempt.put("case",question); attempt.put("phase",phase);
        attempt.put("role",review?"verification":"generation"); attempt.put("inputReservation",bound);
        attempt.put("reservedNanoUsd",reserve); attempt.put("priorConfirmedNanoUsd",confirmed);
        if(variant!=null || finalStudy) { attempt.put("arm",arm); attempt.put("item",item); attempt.put("requestedModel",actualModel); }
        if(frozen!=null) attempt.put("meterEnteredNs",System.nanoTime());
        Files.write(out.resolve("request-"+n+".json"),bytes,StandardOpenOption.CREATE_NEW);
        record("reservations",attempt);
        held=reserve;
        account.attempts++;
        if(review) reviews++; else generations++;
        caseCalls++;
        long start=System.nanoTime();
        Response response=null;
        try {
            response=chain.proceed(request);
            var log=new LinkedHashMap<String,Object>(attempt);
            log.put("httpStatus",response.code());
            var raw=response.peekBody(32_769).bytes();
            var envelope=raw.length<=32_768 ? JSON.readTree(raw) : JSON.createObjectNode();
            var usage=envelope.path("usage");
            var inputTokens=usage.path("prompt_tokens"); var outputTokens=usage.path("completion_tokens");
            var cached=usage.at("/prompt_tokens_details/cached_tokens");
            var reasoning=usage.at("/completion_tokens_details/reasoning_tokens");
            String model=envelope.path("model").asString("");
            String tier=envelope.path("service_tier").asString("default");
            boolean known=inputTokens.isInt() && inputTokens.asInt()>=0 && outputTokens.isInt() && outputTokens.asInt()>=0
                    && cached.isInt() && cached.asInt()>=0 && cached.asInt()<=inputTokens.asInt()
                    && actualModel.equals(model) && "default".equals(tier);
            if (known) {
                long cost=account.rate.cost(inputTokens.asInt(),cached.asInt(),outputTokens.asInt());
                account.confirmed+=cost;
                if(minimalPlan!=null) minimalBudget.settle(phase,cost);
                confirmed+=cost; held=0;
                log.put("costNanoUsd",cost); log.put("usage",usage);
            }
            var choice=envelope.at("/choices/0");
            String finish=choice.path("finish_reason").asString("");
            log.put("serviceTier",tier);
            if(frozen!=null) log.put("providerReturnedNs",System.nanoTime());
            log.put("model",model); log.put("finish",finish); log.put("latencyMs",(System.nanoTime()-start)/1e6);
            log.put("reasoningTokens",reasoning.isInt()?reasoning.asInt():null);
            log.put("heldNanoUsd",held);
            String content=choice.at("/message/content").asString("");
            if (!content.isEmpty()) Files.writeString(out.resolve("completion-"+n+".json"),content,StandardOpenOption.CREATE_NEW);
            String reason=null;
            if(!response.isSuccessful()) reason="HTTP_"+response.code();
            else if(!actualModel.equals(model)) reason="RESPONSE_MODEL";
            else if(!"default".equals(tier)) reason="RESPONSE_PRICING_TIER";
            else if(!known) reason="UNKNOWN_USAGE";
            else if(inputTokens.asInt()>bound || outputTokens.asInt()>outputCap) reason="OBSERVED_RESERVATION_EXCEEDED";
            else if(!finish.equals("stop")) reason="FINISH_"+finish;
            else {
                try {
                    if(!DocumentReasoningStudy.matches(baselineSchema,RagChatTransport.parseDecision(content)))
                        reason="STRUCTURED_OUTPUT";
                } catch(RuntimeException malformed) { reason="STRUCTURED_OUTPUT"; }
            }
            log.put("stopReason",reason);
            record("responses",log);
            if(reason!=null) {
                stop(reason);
                if(response.isSuccessful() && finish.equals("stop")) throw new IOException(reason);
            }
            return response;
        } catch(IOException | RuntimeException ex) {
            if(response!=null) response.close();
            record("transport-errors",Map.of("attempt",n,"case",question,"errorClass",ex.getClass().getSimpleName(),
                    "latencyMs",(System.nanoTime()-start)/1e6,"heldNanoUsd",held));
            stop("TRANSPORT_OR_ENVELOPE");
            throw ex;
        }
    }
}
