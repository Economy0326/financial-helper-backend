package com.financialhelper.retrieval;

import okhttp3.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static com.financialhelper.retrieval.ConsumerCampaignMeter.*;

/** The terminal interceptor returns in-process fixtures. No socket or API credential is used. */
final class ConsumerMeterCheck {
    public static void main(String[] args) throws Exception {
        var root=Path.of(args[0]);
        var wire=JSON.readTree(Files.readAllBytes(Path.of(args[1])));
        var type=MediaType.get("application/json");
        var freeze=args.length==3?JSON.readTree(Files.readAllBytes(Path.of(args[2]))):null;
        var tests=new ArrayList<>(List.of("settle","oversize","campaign","generation","review","count","unknown","timeout","length","schema","rights"));
        if(freeze!=null) tests.addAll(List.of("prompt-drift","schema-drift"));
        for(String test:tests) {
            var out=Files.createDirectory(root.resolve(test));
            var m=new ConsumerCampaignMeter(out,p -> { if(test.equals("rights")) throw new IllegalStateException(); },freeze);
            m.phase="fixture"; m.question=1; m.caseLimit=4;
            var w=(tools.jackson.databind.node.ObjectNode)wire.deepCopy();
            var payload=JSON.readTree(w.at("/messages/1/content").asString());
            m.original=payload.path("question").asString();
            if(test.equals("oversize")) w.put("padding","x".repeat(18_000));
            if(test.equals("generation")) m.generations=freeze==null?7:18;
            if(test.equals("review") || test.equals("count")) {
                m.reviews=freeze==null?11:20;
                if(test.equals("count")) m.generations=freeze==null?7:18;
                ((tools.jackson.databind.node.ObjectNode)payload).set("draft",JSON.valueToTree(Map.of("status","FULL")));
                ((tools.jackson.databind.node.ObjectNode)w.at("/messages/1")).put("content",payload.toString());
                w.put("reasoning_effort","low"); w.set("response_format",JSON.valueToTree(DocumentResponseFormat.guidanceReview(DocumentRagService.Status.FULL)));
                if(freeze!=null) ((tools.jackson.databind.node.ObjectNode)w.at("/messages/0")).set("content",freeze.at("/prompts/review"));
            }
            if(test.equals("prompt-drift")) ((tools.jackson.databind.node.ObjectNode)w.at("/messages/0")).put("content","fixture");
            if(test.equals("schema-drift")) ((tools.jackson.databind.node.ObjectNode)w.at("/response_format/json_schema")).put("name","fixture");
            if(test.equals("campaign")) m.confirmed=freeze==null?159_299_999:199_999_999;
            AtomicInteger sent=new AtomicInteger();
            var http=new OkHttpClient.Builder().addInterceptor(m).addInterceptor(chain -> {
                sent.incrementAndGet();
                if(!Files.exists(out.resolve("reservations.jsonl")) || m.held<=0) throw new AssertionError("Unreserved");
                if(test.equals("timeout")) throw new java.net.SocketTimeoutException();
                var envelope=new HashMap<String,Object>();
                envelope.put("model",MODEL);
                if(!test.equals("unknown")) envelope.put("usage",Map.of("prompt_tokens",100,"completion_tokens",10,
                        "prompt_tokens_details",Map.of("cached_tokens",20),"completion_tokens_details",Map.of("reasoning_tokens",4)));
                envelope.put("choices",List.of(Map.of("finish_reason",test.equals("length")?"length":"stop","message",
                        Map.of("content",test.equals("schema")?"{}":"{\"result\":{\"status\":\"INSUFFICIENT\",\"questions\":[]}}"))));
                return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                        .body(ResponseBody.create(JSON.writeValueAsBytes(envelope),type)).build();
            }).build();
            var req=new Request.Builder().url(ENDPOINT).post(RequestBody.create(JSON.writeValueAsBytes(w),type)).build();
            try(var response=http.newCall(req).execute()) { /* metered */ } catch(IOException expected) { /* inspect below */ }
            boolean dispatched=Set.of("settle","schema","length","timeout","unknown").contains(test);
            if(sent.get()!=(dispatched?1:0) || (m.stopped==null)!=test.equals("settle")) throw new AssertionError(test);
            if(dispatched) {
                boolean uncertain=test.equals("timeout") || test.equals("unknown");
                if(uncertain ? m.held<=0 || m.confirmed!=0 : m.held!=0 || m.confirmed!=106_500) throw new AssertionError(test+" settlement");
            }
            if(m.stopped!=null) {
                int old=sent.get();
                try(var response=http.newCall(req).execute()) { throw new AssertionError("Repeat"); } catch(IOException expected) {}
                if(sent.get()!=old) throw new AssertionError(test+" repeated");
            }
            if (ConsumerResumeTimeout.restored(out)) {
                boolean localFailure=test.equals("length") || test.equals("schema");
                if (m.continueAfterSettledFailure()!=localFailure)
                    throw new AssertionError("Wrong scope for failure: "+test);
            }
        }
        System.out.println("VERIFIED "+tests.size()+" local reservation, settlement and stop cases; no sockets.");
    }
}
