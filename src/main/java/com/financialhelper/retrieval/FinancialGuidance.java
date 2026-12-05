package com.financialhelper.retrieval;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.*;
import static com.financialhelper.retrieval.DocumentRagService.*;
import static com.financialhelper.retrieval.DocumentResponseFormat.*;

/** Wire drafts use evidence aliases. Only server-resolved citations and choice IDs leave this contract. */
final class FinancialGuidance {
    record Guide(Status status, List<JsonNode> blocks, List<String> missing) {}
    record Option(UUID id, String label) {}
    record Question(UUID id, String prompt, List<Option> options) {}
    record Draft(Guide guide, List<Question> questions) {}

    private static final Map<String,?> TEXT = Map.of("type","string");
    private static final Map<String,?> BLOCK = Map.of("anyOf", List.of(
            object(Map.of("kind",values("PARAGRAPH","NOTICE"),"text",TEXT,"citations",CITATIONS)),
            object(Map.of("kind",values("LIST","STEPS"),"items",array(TEXT,1,8),"citations",CITATIONS)),
            object(Map.of("kind",values("TABLE"),"columns",array(TEXT,2,6),
                    "rows",array(array(TEXT,2,6),1,8),"citations",CITATIONS))));
    private static final Map<String,?> QUESTION = object(Map.of("prompt",TEXT,"options",array(TEXT,2,5)));
    static final Map<String,?> INITIAL = generation(true);
    static final Map<String,?> FINAL = generation(false);

    private static Map<String,?> generation(boolean initial) {
        var variants = new ArrayList<Map<String,?>>();
        for (var status : List.of(Status.FULL,Status.PARTIAL,Status.INSUFFICIENT)) {
            var props = new LinkedHashMap<String,Object>();
            props.put("status",values(status.name()));
            if (status != Status.INSUFFICIENT) props.put("blocks",array(BLOCK,1,8));
            if (status == Status.PARTIAL) props.put("missing",array(TEXT,1,8));
            if (initial) props.put("questions",array(QUESTION,0,5));
            variants.add(object(props));
        }
        return format(initial ? "guidance_initial" : "guidance_final", variants);
    }

    static Draft parse(JsonNode draft, Map<String,DocumentRagEvidence.Evidence> offered, boolean initial, JsonMapper json) {
        Status status = Status.valueOf(string(draft,"status",20));
        var keys = new ArrayList<>(List.of("status"));
        var blocks = new ArrayList<JsonNode>();
        var missing = new ArrayList<String>();
        var questions = new ArrayList<Question>();
        if (status == Status.FULL || status == Status.PARTIAL) {
            keys.add("blocks");
            for (var block : DocumentRagService.array(draft,"blocks",8)) blocks.add(resolve(block,offered,json));
            require(!blocks.isEmpty());
        } else require(status == Status.INSUFFICIENT);
        if (status == Status.PARTIAL) {
            keys.add("missing");
            missing.addAll(strings(draft.get("missing"),1,8,240));
        }
        if (initial) {
            keys.add("questions");
            var prompts = new HashSet<String>();
            for (var q : DocumentRagService.array(draft,"questions",5)) {
                fields(q,"prompt","options");
                String prompt = plain(q.get("prompt"),200);
                require(prompts.add(prompt));
                var labels = strings(q.get("options"),2,5,100);
                require(new HashSet<>(labels).size() == labels.size());
                var options = labels.stream().map(label -> new Option(UUID.randomUUID(),label)).toList();
                questions.add(new Question(UUID.randomUUID(),prompt,options));
            }
        }
        fields(draft,keys.toArray(String[]::new));
        return new Draft(new Guide(status,List.copyOf(blocks),List.copyOf(missing)),List.copyOf(questions));
    }

    private static JsonNode resolve(JsonNode block, Map<String,DocumentRagEvidence.Evidence> offered, JsonMapper json) {
        String kind = string(block,"kind",16);
        switch (kind) {
            case "PARAGRAPH","NOTICE" -> {
                fields(block,"kind","text","citations");
                plain(block.get("text"),700);
            }
            case "LIST","STEPS" -> {
                fields(block,"kind","items","citations");
                strings(block.get("items"),1,8,300);
            }
            case "TABLE" -> {
                fields(block,"kind","columns","rows","citations");
                int width = strings(block.get("columns"),2,6,100).size();
                var rows = DocumentRagService.array(block,"rows",8);
                require(!rows.isEmpty());
                for (var row : rows) strings(row,width,width,200);
            }
            default -> throw new IllegalArgumentException("Unknown guidance block");
        }
        var citations = new LinkedHashSet<Citation>();
        for (var ref : DocumentRagService.array(block,"citations",5)) {
            fields(ref,"id","quote");
            var evidence = offered.get(string(ref,"id",8));
            require(evidence != null && citations.add(locate(evidence,string(ref,"quote",600))));
        }
        require(!citations.isEmpty());
        var resolved = (ObjectNode)block.deepCopy();
        resolved.set("citations",json.valueToTree(citations));
        return resolved;
    }

    private static List<String> strings(JsonNode node,int min,int max,int length) {
        require(node != null && node.isArray() && node.size() >= min && node.size() <= max);
        var items = new ArrayList<String>();
        for (var item : node) items.add(plain(item,length));
        return items;
    }

    private static String plain(JsonNode node,int max) {
        require(node != null && node.isString());
        String value = node.asString();
        require(!value.isBlank() && value.equals(value.strip()) && value.length() <= max && !value.contains("://")
                && !value.matches("(?s).*<[/!a-zA-Z][^>]*>.*") && value.codePoints().noneMatch(Character::isISOControl));
        com.financialhelper.consultation.ConsultationInputPrivacy.requireSafe(value);
        return value;
    }

    private FinancialGuidance() {}
}
