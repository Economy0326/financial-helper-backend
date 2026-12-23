package com.financialhelper.retrieval;

import org.springframework.context.ApplicationContext;
import java.nio.file.*;
import java.util.*;
import static com.financialhelper.retrieval.ConsumerPaidCampaign.*;
import static com.financialhelper.retrieval.ConsumerCampaignMeter.JSON;

public class ConsumerGenerationCampaign {
    public static void run(ApplicationContext ctx, Path out) throws Exception {
        var run=new ConsumerPairedCampaign(ctx,out);
        var m=run.meter;
        var dir=Path.of("scripts/evaluation");
        var cases=new LinkedHashMap<String,String>();
        for(var c:read(dir.resolve("consumer-generation-holdout.json")).path("cases"))
            cases.put(c.path("id").asString(),c.path("question").asString());
        var regression=new HashMap<String,String>();
        for(var group:List.of(read(dir.resolve("consumer-natural-protocol.json")).path("cases"),
                read(dir.resolve("consumer-quality-holdout.json")).path("liveCases")))
            for(var c:group) regression.put(c.path("id").asString(),c.path("question").asString());
        for(String id:List.of("N04","C1")) cases.put(id,Objects.requireNonNull(regression.get(id)));
        require(cases.size()==8,"Unexpected case count");
        m.variant=read(out.resolve("candidate.json"));
        int ordinal=0;
        try {
            for(var c:cases.entrySet()) {
                m.item=c.getKey();
                for(int j=0;j<3;j++) {
                    m.arm=List.of("A","B","C").get((ordinal+j)%3);
                    run.turn(m.item,c.getValue());
                    if(m.stopped!=null) return;
                    // A reviewer checks any delivered result before the next paid turn.
                    var turns=Files.readAllLines(out.resolve("turns.jsonl"));
                    var view=JSON.readTree(turns.getLast()).path("view");
                    if(!view.path("guide").isNull() && view.path("guide").isObject()) {
                        Path flag=out.resolve("review-"+m.question+".json");
                        Files.createFile(out.resolve("await-review-"+m.question));
                        long limit=System.nanoTime()+600_000_000_000L;
                        while (!Files.exists(flag) && System.nanoTime()<limit) Thread.sleep(300);
                        if(!Files.exists(flag) || !read(flag).path("continue").asBoolean(false)) {
                            m.stop("DELIVERED_RESULT_REVIEW"); return;
                        }
                    }
                }
                ordinal++;
            }
            m.item="A2"; m.arm="B"; run.controls();
        } finally {
            Files.writeString(out.resolve("campaign-summary.json"),JSON.writeValueAsString(Map.of(
                    "generation",run.campaign.generation,"generations",m.generations,"reviews",m.reviews,
                    "confirmedNanoUsd",m.confirmed,"reservedUnknownNanoUsd",m.held,
                    "stop",Objects.toString(m.stopped,""))),StandardOpenOption.CREATE_NEW);
        }
    }
}
