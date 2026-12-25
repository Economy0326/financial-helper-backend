package com.financialhelper.retrieval;

import com.financialhelper.consultation.ConsultationInputPrivacy;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;
import java.util.stream.Stream;

class GuidanceContract {
    private static final JsonMapper STRICT = JsonMapper.builder()
            .enable(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    static JsonNode parseDecision(String output) { return STRICT.readTree(output); }
    public enum Status { FULL, PARTIAL, INSUFFICIENT, CLARIFICATION, BLOCKED, STALE, INVALID_RESPONSE,
                         SEARCH_UNAVAILABLE, MODEL_UNAVAILABLE }
    public record Citation(UUID chunkId, UUID documentId, int version, String url, String title,
                           int start, int end, String quote) {}
    static JsonNode result(String response) {
        var wrapper = parseDecision(response);
        fields(wrapper, "result");
        return wrapper.get("result");
    }

    static Map<String,DocumentRagEvidence.Evidence> offer(Map<String,Object> input,
            List<DocumentRagEvidence.Evidence> eligible, JsonMapper json) {
        var passages = new ArrayList<DocumentRagEvidence.ModelPassage>();
        input.put("passages", passages);
        var offered = new LinkedHashMap<String,DocumentRagEvidence.Evidence>();
        // Reserve space for review and never truncate a table, condition or exception.
        for (var e : eligible) {
            passages.add(e.model());
            if (json.writeValueAsString(input).length() > 8500) passages.removeLast();
            else offered.put(e.model().id(), e);
        }
        return offered;
    }

    static Citation locate(DocumentRagEvidence.Evidence e, String quote) {
        require(!quote.isBlank());
        var locations = new HashSet<Integer>();
        var m = e.model();
        Stream.concat(Stream.of(m.body()), m.tableContext().stream()).forEach(span -> {
            int pos = span.text().indexOf(quote);
            if (pos >= 0) {
                require(span.text().indexOf(quote,pos+1) < 0);
                locations.add(span.start()+pos);
            }
        });
        require(locations.size() == 1);
        int start = locations.iterator().next();
        var p = e.source();
        return new Citation(p.chunkId(),p.documentId(),p.version(),p.url(),p.title(),start,start+quote.length(),quote);
    }

    static boolean approved(JsonNode review, Status status, int count) {
        var verdict = string(review,"verdict",20);
        if (!status.name().equals(verdict)) return false;
        if (count == 0) {
            fields(review, "verdict");
            return true;
        }
        fields(review, "verdict", "checkedPoints");
        var checked = array(review,"checkedPoints",8);
        var seen = new HashSet<Integer>();
        for (var id : checked) {
            require(id.isInt() && id.asInt() >= 1 && id.asInt() <= count && seen.add(id.asInt()));
        }
        return seen.size() == count;
    }

    static String string(JsonNode obj,String key,int max) {
        var n = obj.path(key);
        require(n.isString() && n.asString().length() <= max);
        ConsultationInputPrivacy.requireSafe(n.asString());
        return n.asString();
    }
    static JsonNode array(JsonNode obj,String key,int max) {
        var n = obj.path(key);
        require(n.isArray() && n.size() <= max);
        return n;
    }
    static void fields(JsonNode n,String... names) {
        require(n != null && n.isObject() && n.size() == names.length);
        for (String name : names) require(n.has(name));
    }
    static void require(boolean ok) {
        if (!ok) throw new IllegalArgumentException("Invalid document RAG response");
    }
}
