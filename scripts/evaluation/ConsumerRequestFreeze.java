package com.financialhelper.retrieval;

import java.nio.file.*;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/** Extract runtime strings and schemas without a provider, user data, or a Spring context. */
public final class ConsumerRequestFreeze {
    public static void main(String[] args) throws Exception {
        String base = (String)GuidanceStudy.field(GuidanceTurn.class,"GENERATE").get(null);
        String suffix = (String)GuidanceStudy.field(GuidanceTurn.class,"INITIAL").get(null);
        String review = (String)GuidanceStudy.field(GuidanceTurn.class,"REVIEW").get(null);
        String follow = Files.readString(Path.of("src/main/java/com/financialhelper/retrieval/GuidanceTurn.java"))
                .split("GENERATE\\+\\(initial\\?INITIAL:\"",2)[1].split("\"\\)",2)[0];
        var schemas=new TreeMap<String,Object>();
        schemas.put("initial",FinancialGuidance.INITIAL);
        schemas.put("follow",FinancialGuidance.FINAL);
        for(var status:List.of(DocumentRagService.Status.FULL,DocumentRagService.Status.PARTIAL,DocumentRagService.Status.INSUFFICIENT))
            schemas.put("review-"+status.name(),DocumentResponseFormat.guidanceReview(status));
        Files.write(Path.of(args[0]),new JsonMapper().writeValueAsBytes(Map.of("prompts",Map.of("initial",base+suffix,
                "follow",base+follow,"review",review),"schemas",schemas)));
    }
}
