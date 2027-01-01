package com.financialhelper.retrieval;

import java.nio.file.*;
import java.util.Map;
import java.util.List;
import okhttp3.*;
import okio.Buffer;
import static com.financialhelper.retrieval.ConsumerPaidCampaign.require;
import static com.financialhelper.retrieval.ConsumerCampaignMeter.JSON;

/** Exercise the same two accounts and reservation predicate used immediately before dispatch. */
public class ConsumerGenerationMeterCheck {
    public static void main(String[] args) throws Exception {
        var mini=new ConsumerModelBudget(false);
        var full=new ConsumerModelBudget(true);
        for(var a:java.util.List.of(mini,full)) {
            long reserve=a.rate.cost(18_000,0,800);
            require(reserve==(a==mini?17_100_000L:57_000_000L),"Reservation rate");
            require(a.rate.cost(100,20,10)==(a==mini?106_500L:355_000L),"Cash settlement");
            a.confirmed=a.rate.limit()-reserve;
            require(a.admits(18_000,ConsumerModelBudget.TOTAL-reserve,0,55),"Exact cap");
            require(!a.admits(18_001,0,0,0),"Input cap");
            require(!a.admits(18_000,ConsumerModelBudget.TOTAL-reserve+1,0,0),"Total cost cap");
            require(!a.admits(18_000,0,1,0),"Unsettled request");
            a.priorUnknown=1;
            require(!a.admits(18_000,0,0,0),"Carried unknown exceeds model cap");
            a.priorUnknown=0;
            require(!a.admits(18_000,0,0,56),"Total count");
            a.confirmed++;
            require(!a.admits(18_000,0,0,0),"Model cost cap");
            a.confirmed=0; a.attempts=a.rate.calls();
            require(!a.admits(18_000,0,0,0),"Model call cap");
        }
        ConsumerMeterCheck.main(java.util.Arrays.copyOf(args,3));
        var base=Path.of(args[0]);
        var original=Files.readAllBytes(Path.of(args[1]));
        var frozen=JSON.readTree(Files.readAllBytes(Path.of(args[2])));
        var candidate=JSON.readTree(Files.readAllBytes(Path.of(args[3])));
        for(String arm:List.of("A","B","C")) {
            var m=new ConsumerCampaignMeter(Files.createDirectory(base.resolve("arm-"+arm)),p->{},frozen);
            var payload=JSON.readTree(JSON.readTree(original).at("/messages/1/content").asString());
            m.original=payload.path("question").asString(); m.item="fixture"; m.arm=arm;
            m.phase="initial"; m.caseLimit=2; m.variant=candidate;
            var media=MediaType.get("application/json");
            var client=new OkHttpClient.Builder().addInterceptor(m).addInterceptor(chain->{
                var wire=new Buffer();
                chain.request().body().writeTo(wire);
                var sent=JSON.readTree(wire.readByteArray());
                String model=arm.equals("C")?ConsumerModelBudget.FULL:ConsumerCampaignMeter.MODEL;
                var contract=arm.equals("B")?candidate:frozen;
                require(sent.path("model").asString().equals(model) && sent.at("/messages/0/content").equals(contract.at("/prompts/initial"))
                    && sent.path("response_format").equals(contract.at("/schemas/initial"))
                    && JSON.readTree(sent.at("/messages/1/content").asString()).equals(payload),"Transformed request drift");
                var envelope=Map.of("model",model,"service_tier","default","usage",Map.of("prompt_tokens",100,
                    "completion_tokens",10,"prompt_tokens_details",Map.of("cached_tokens",20),"completion_tokens_details",Map.of("reasoning_tokens",4)),
                    "choices",List.of(Map.of("finish_reason","stop","message",Map.of("content","{\"result\":{\"status\":\"INSUFFICIENT\",\"questions\":[]}}"))));
                return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                    .body(ResponseBody.create(JSON.writeValueAsBytes(envelope),media)).build();
            }).build();
            var req=new Request.Builder().url(ConsumerCampaignMeter.ENDPOINT).post(RequestBody.create(original,media)).build();
            try(var response=client.newCall(req).execute()) {
                require(m.held==0 && m.confirmed==(arm.equals("C")?355000:106500) && m.stopped==null,"Arm settlement");
            }
        }
        Files.createFile(base.resolve("passed"));
        System.out.println("VERIFIED both rate cards, per-model and total admission boundaries; zero paid calls.");
    }
}
