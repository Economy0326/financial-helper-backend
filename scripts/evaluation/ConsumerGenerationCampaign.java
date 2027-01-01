package com.financialhelper.retrieval;

import org.springframework.context.ApplicationContext;
import java.nio.file.*;
import java.util.*;
import static com.financialhelper.retrieval.ConsumerPaidCampaign.*;
import static com.financialhelper.retrieval.ConsumerCampaignMeter.JSON;

public class ConsumerGenerationCampaign {
    public static void run(ApplicationContext ctx, Path out) throws Exception {
        if (ConsumerFinalRetrieval.active(out)) { ConsumerFinalRetrieval.run(ctx,out); return; }
        var run=new ConsumerPairedCampaign(ctx,out);
        var m=run.meter;
        if (out.getParent().getFileName().toString().equals("consumer-minimal")) {
            ConsumerMinimalBudget.check();
            m.minimalPlan=read(out.resolve("minimal-plan.json"));
            m.variant=JSON.createObjectNode();
            var client=(okhttp3.OkHttpClient)GuidanceStudy.field(RagChatTransport.class,"http").get(run.campaign.paid);
            require(client.connectTimeoutMillis()==3000 && client.readTimeoutMillis()==30000 && client.callTimeoutMillis()==38000
                    && !client.retryOnConnectionFailure(),"Unexpected minimal timeout");
            try {
                for(String label:List.of("normal","applicability","temporal","procedure")) {
                    m.item=label; m.arm="A"; m.question++; m.caseCalls=0; m.caseLimit=1;
                    m.original=read(out.resolve("control-"+label+".json")).path("question").asString();
                    run.campaign.replayFrozenControls(List.of(label));
                    if(m.stopped!=null) return;
                }
                m.item="G05"; m.arm="C";
                run.turn(m.item,m.minimalPlan.path("question").asString());
            } finally {
                Files.writeString(out.resolve("campaign-summary.json"),JSON.writeValueAsString(Map.of(
                        "generation",run.campaign.generation,"generations",m.generations,"reviews",m.reviews,
                        "confirmedNanoUsd",m.confirmed,"reservedUnknownNanoUsd",m.held,
                        "stop",Objects.toString(m.stopped,""))),StandardOpenOption.CREATE_NEW);
            }
            return;
        }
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
        var attempted = new HashSet<String>();
        if (ConsumerResumeTimeout.resumed(out)) {
            var client=(okhttp3.OkHttpClient)GuidanceStudy.field(RagChatTransport.class,"http").get(run.campaign.paid);
            require(client.readTimeoutMillis()==30_000 && client.callTimeoutMillis()==38_000
                    && client.connectTimeoutMillis()==3_000 && client.writeTimeoutMillis()==10_000
                    && !client.retryOnConnectionFailure(),"Unverified timeout configuration");
            var carry=read(out.resolve("carry.json"));
            for(var call:carry.path("calls")) {
                require(call.path("attempt").asInt()==m.generations+m.reviews+1,"Prior attempt discontinuity");
                boolean generation=call.path("role").asString().equals("generation");
                var account=call.path("requestedModel").asString().equals(ConsumerModelBudget.FULL)?m.full:m.mini;
                account.attempts++;
                account.confirmed+=call.path("confirmedNanoUsd").asLong(0);
                account.priorUnknown+=call.path("heldNanoUsd").asLong();
                if(generation) {
                    m.generations++;
                    String item=call.path("item").asString();
                    require(attempted.add(item+"/"+call.path("arm").asString()),"Duplicate prior generation");
                    String hash=call.path("inputSha256").asString();
                    require(hash.equals(m.sharedInputs.computeIfAbsent(item,k->hash)), "Prior pair differed");
                } else m.reviews++;
                m.question=Math.max(m.question,call.path("case").asInt());
            }
            m.confirmed=m.full.confirmed+m.mini.confirmed;
            require(m.confirmed==carry.at("/summary/confirmedNanoUsd").asLong()
                    && m.priorUnknown()==carry.at("/summary/reservedUnknownNanoUsd").asLong(),"Prior ledger mismatch");
            m.record("continuation",Map.of("previousAttempts",m.generations+m.reviews,"heldNanoUsd",m.priorUnknown(),
                    "confirmedNanoUsd",m.confirmed,"readMs",client.readTimeoutMillis(),"callMs",client.callTimeoutMillis()));
        }
        int ordinal=0;
        if (ConsumerResumeTimeout.remaining(out)) {
            cases.remove("G01");
            cases.remove("G02");
            ordinal=2;
            m.question=Math.max(6,m.question); // Previous case 6 stopped before sending.
            var checks=read(out.resolve("preflight.json"));
            require(checks.size()==cases.size(),"Incomplete question freeze");
            for(var check:checks) {
                String id=check.path("item").asString();
                var wire=read(out.resolve("wire-"+check.path("case").asInt()+".json"));
                String message=wire.at("/messages/1/content").asString();
                String digest=com.financialhelper.source.SourceHashing.sha256(message);
                require(Objects.equals(cases.get(id),JSON.readTree(message).path("question").asString())
                        && digest.equals(m.sharedInputs.computeIfAbsent(id,k->digest)),
                        "Missing or repeated question in freeze");
            }
        }
        try {
            for(var c:cases.entrySet()) {
                m.item=c.getKey();
                if (ConsumerResumeTimeout.closeout(out) && m.item.equals("C1")) {
                    for (var source : List.of("actualError","actualNormal")) {
                        m.arm=source.equals("actualError")?"A":"B";
                        m.question++; m.caseCalls=0; m.caseLimit=1;
                        m.original=read(out.resolve("control-"+source+".json")).path("question").asString();
                        run.campaign.replayFrozenControls(List.of(source));
                        if (m.stopped!=null) return;
                    }
                    m.item="A2"; m.arm="B"; run.controls();
                    if (m.stopped!=null) return;
                    m.item=c.getKey();
                }
                for(int j=0;j<3;j++) {
                    m.arm=List.of("A","B","C").get((ordinal+j)%3);
                    if(attempted.contains(m.item+"/"+m.arm)) continue;
                    run.turn(m.item,c.getValue());
                    if (m.continueAfterSettledFailure()) continue;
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
            if (!ConsumerResumeTimeout.closeout(out)) { m.item="A2"; m.arm="B"; run.controls(); }
        } finally {
            Files.writeString(out.resolve("campaign-summary.json"),JSON.writeValueAsString(Map.of(
                    "generation",run.campaign.generation,"generations",m.generations,"reviews",m.reviews,
                    "confirmedNanoUsd",m.confirmed,"reservedUnknownNanoUsd",m.priorUnknown()+m.held,
                    "stop",Objects.toString(m.stopped,""))),StandardOpenOption.CREATE_NEW);
        }
    }
}
