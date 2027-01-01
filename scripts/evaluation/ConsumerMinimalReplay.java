package com.financialhelper.retrieval;

import java.nio.file.*;
import java.util.*;
import tools.jackson.databind.JsonNode;
import static com.financialhelper.retrieval.ConsumerCampaignMeter.JSON;
import static com.financialhelper.retrieval.ConsumerPaidCampaign.require;
import static com.financialhelper.source.SourceHashing.sha256;

/** Re-run the frozen product's parser and verdict contract on archived paid bytes. No DB or transport. */
public final class ConsumerMinimalReplay {
    public static void main(String[] args) throws Exception {
        Path folder=Path.of(args[0]);
        var members=new HashMap<String,JsonNode>();
        for(var m:JSON.readTree(Files.readAllBytes(folder.resolve("index.json"))).path("members"))
            members.put(m.path("bodySha256").asString()+"/"+m.path("start").asInt(),m);
        int number=0;
        for(String line:Files.readAllLines(folder.resolve("responses.jsonl"))) {
            var receipt=JSON.readTree(line);
            number=receipt.path("attempt").asInt();
            if(!"stop".equals(receipt.path("finish").asString())) continue;
            var request=JSON.readTree(Files.readAllBytes(folder.resolve("request-"+number+".json")));
            var input=JSON.readTree(request.at("/messages/1/content").asString());
            var reply=JSON.readTree(Files.readAllBytes(folder.resolve("completion-"+number+".json"))).path("result");
            var draft=input.has("draft")?input.path("draft"):reply;
            var offered=new LinkedHashMap<String,DocumentRagEvidence.Evidence>();
            for(var p:input.path("passages")) {
                var model=JSON.treeToValue(p,DocumentRagEvidence.ModelPassage.class);
                var b=model.body();
                String hash=sha256(b.text());
                var member=Objects.requireNonNull(members.get(hash+"/"+b.start()));
                int end=member.path("end").asInt();
                require(end==b.start()+b.text().length(),"Offset mismatch");
                UUID id=UUID.fromString(member.path("chunk").asString());
                var source=new DocumentHybridSearch.Passage(id,id,model.version(),0,member.path("url").asString(),
                        model.title(),model.section(),b.start(),end,"offline",hash,b.text(),b.text());
                offered.put(model.id(),new DocumentRagEvidence.Evidence(model,source,UUID.fromString(member.path("usageReview").asString())));
            }
            try {
                var parsed=FinancialGuidance.parse(draft,offered,input.path("selections").isEmpty(),JSON);
                boolean approved=!input.has("draft") ||
                        DocumentRagService.approved(reply,parsed.guide().status(),parsed.guide().blocks().size());
                System.out.println(number+" "+(approved?"accepted":"rejected"));
            } catch(IllegalArgumentException invalid) {
                boolean cite=Arrays.stream(invalid.getStackTrace()).anyMatch(
                        f->f.getClassName().equals(DocumentRagService.class.getName()) && f.getMethodName().equals("locate"));
                System.out.println(number+" "+(cite?"citation location failure":"other contract failure"));
            }
        }
    }
}
