package com.financialhelper.retrieval;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;

/** Rebuild archived synthetic consultations through the shipped request builder. No HTTP client. */
public final class FreeGuidanceRequestReplay {
    private static final JsonMapper JSON=new JsonMapper();
    private static JsonNode read(Path file) throws IOException { return JSON.readTree(Files.readAllBytes(file)); }
    private static String instruction(String name) throws ReflectiveOperationException {
        var field=GuidanceTurn.class.getDeclaredField(name);
        field.setAccessible(true);
        return (String)field.get(null);
    }
    private static Map<String,?> measure(JsonNode payload,int slot,String prompt,Map<String,?> format) throws IOException {
        var rate=new GuidancePricing(GuidancePricing.GENERATOR).slot(slot);
        var input=JSON.convertValue(payload,new tools.jackson.core.type.TypeReference<LinkedHashMap<String,Object>>(){});
        var request=new ResponsesRequest(rate,prompt,input,format);
        var sizes=new LinkedHashMap<String,Object>();
        var stop=new IOException("End of offline measurement");
        try {
            request.exchange(rate.reserve(),()->{},new GuidanceModel.Observation(),(suffix,bytes,deadline,paid)->{
                if (paid==null) {
                    sizes.put("countBytes",bytes.length);
                    return JSON.readTree("{\"object\":\"response.input_tokens\",\"input_tokens\":18000}");
                }
                var wire=JSON.readTree(bytes);
                if (!JSON.readTree(wire.path("input").asString()).equals(payload)) throw new AssertionError("Input changed");
                sizes.put("createBytes",bytes.length);
                sizes.put("payloadBytes",JSON.writeValueAsBytes(payload).length);
                sizes.put("schemaBytes",JSON.writeValueAsBytes(wire.get("text")).length);
                sizes.put("instructionsBytes",prompt.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
                if(payload.has("draft")) sizes.put("draftBytes",JSON.writeValueAsBytes(payload.get("draft")).length);
                throw stop;
            });
        } catch(IOException error) { if(error!=stop) throw error; }
        if(!sizes.containsKey("createBytes")) throw new AssertionError("Missing create envelope");
        return sizes;
    }
    public static void main(String[] args) throws Exception {
        var results=new ArrayList<Object>();
        for(var sample:read(Path.of(args[0]))) {
            int slot=sample.path("slot").asInt();
            boolean generation=slot==1 || slot==3;
            var payload=sample.get("input");
            var draft=payload.path("draft");
            var format=generation?(slot==1?FinancialGuidance.INITIAL:FinancialGuidance.FINAL):
                    DocumentResponseFormat.guidanceReview(GuidanceContract.Status.valueOf(draft.path("status").asString()),draft.path("blocks").size());
            var prompt=generation?instruction("GENERATE")+(slot==1?instruction("INITIAL"):"후속 최종 안내다. 추가질문을 생성하지 않는다."):instruction("REVIEW");
            results.add(Map.of("id",sample.path("id").asString(),"slot",slot,"archivedBytes",sample.path("bytes").asInt(),
                    "reconstructed",sample.path("reconstructed").asBoolean(),"current",measure(payload,slot,prompt,format)));
        }
        Files.write(Path.of(args[1]),JSON.writeValueAsBytes(results),StandardOpenOption.CREATE_NEW);
    }
}
