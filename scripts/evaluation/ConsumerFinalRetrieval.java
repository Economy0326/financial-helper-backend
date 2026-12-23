package com.financialhelper.retrieval;

import org.springframework.context.ApplicationContext;
import tools.jackson.databind.JsonNode;
import java.nio.file.*;
import java.util.*;

import static com.financialhelper.retrieval.ConsumerPaidCampaign.*;

/** One separately authorized campaign; diagnostic IDs are used only to select frozen questions. */
final class ConsumerFinalRetrieval {
    static final List<String> IDS=List.of("H01","H12","N06","N08");
    static final long LIMIT=320_000_000L;
    static boolean active(Path out) {
        return out.getParent().endsWith("consumer-final-retrieval");
    }
    private final Set<String> sent=new HashSet<>();
    private final Map<String,JsonNode> generatedFrom=new HashMap<>();
    private String follow;
    boolean admit(String item,String arm,String phase,boolean review,JsonNode payload,long spent,long held,long reserve) {
        if(!IDS.contains(item) || !Set.of("KURE","RRF").contains(arm) || !Set.of("initial","followup").contains(phase)
                || held!=0 || reserve<=0 || spent+reserve>LIMIT || sent.size()>=18) return false;
        String pair=item+"/"+arm;
        boolean initial=phase.equals("initial");
        if(initial!=payload.path("selections").isEmpty() || !initial && follow!=null && !follow.equals(pair)) return false;
        String turn=pair+"/"+phase;
        var basis=(tools.jackson.databind.node.ObjectNode)payload.deepCopy();
        basis.remove("draft");
        if(review && !basis.equals(generatedFrom.get(turn))) return false;
        if(!sent.add(turn+"/"+review)) return false;
        if(!initial) follow=pair;
        if(!review) generatedFrom.put(turn,basis);
        return true;
    }
    static void check() {
        var b=new ConsumerFinalRetrieval();
        var p=ConsumerCampaignMeter.JSON.createObjectNode();
        p.putArray("selections");
        require(!b.admit("H01","RRF","initial",true,p,0,0,1),"Orphan review");
        require(!b.admit("H01","RRF","initial",false,p,1,0,LIMIT),"Budget overflow");
        require(!b.admit("H01","RRF","initial",false,p,0,1,1),"Unknown usage");
        require(b.admit("H01","RRF","initial",false,p,0,0,LIMIT),"Exact budget boundary");
        require(!b.admit("H01","RRF","initial",false,p,0,0,1),"Duplicate dispatch");
        require(b.admit("H01","RRF","initial",true,p,0,0,1),"Paired review");
        p.withArray("selections").add("fixture");
        require(b.admit("H01","RRF","followup",false,p,0,0,1),"Followup");
        require(!b.admit("H01","KURE","followup",false,p,0,0,1),"Second followup");
    }
    static JsonNode decision(Path out,String name) throws Exception {
        Path file=out.resolve(name+".json");
        long until=System.nanoTime()+600_000_000_000L;
        while(!Files.exists(file) && System.nanoTime()<until) Thread.sleep(300);
        require(Files.exists(file),"Review deadline");
        return read(file);
    }
    static void run(ApplicationContext ctx,Path out) throws Exception {
        check();
        var run=new ConsumerPairedCampaign(ctx,out);
        var m=run.meter;
        var qs=new HashMap<String,String>();
        for(var q:read(Path.of("scripts/evaluation/consumer-natural-queries.json"))) qs.put(q.path("id").asString(),q.path("question").asString());
        try {
            for(int i=0;i<IDS.size();i++) for(int j=0;j<2;j++) {
                run.campaign.semanticOnly=(i+j)%2==0;
                m.arm=run.campaign.semanticOnly?"KURE":"RRF";
                m.item=IDS.get(i);
                run.turn(m.item,Objects.requireNonNull(qs.get(m.item)));
                if(m.stopped!=null && !m.continueAfterSettledFailure()) return;
            }
        } finally {
            Files.writeString(out.resolve("campaign-summary.json"),ConsumerCampaignMeter.JSON.writeValueAsString(Map.of(
                    "generation",run.campaign.generation,"generations",m.generations,"reviews",m.reviews,
                    "confirmedNanoUsd",m.confirmed,"reservedUnknownNanoUsd",m.held,"stop",Objects.toString(m.stopped,""))),StandardOpenOption.CREATE_NEW);
        }
    }
}
