package com.financialhelper.retrieval;

import com.financialhelper.source.SourceHashing;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.json.JsonMapper;
import java.nio.file.*;
import java.util.*;

/** Offline replay of the December paid receipts using the current product contracts. No transport or database. */
public final class ConsumerQualityReplay {
    private static final JsonMapper JSON = new JsonMapper();

    private static void check(boolean value, String message) {
        if (!value) throw new IllegalStateException(message);
    }

    public static void main(String[] args) throws Exception {
        Path receipts = Path.of(args[0]), output = Files.createDirectory(Path.of(args[1]));
        Map<String,JsonNode> members = new HashMap<>();
        for (var row : JSON.readTree(Files.readAllBytes(receipts.resolve("index.json"))).get("members")) {
            String key = row.get("bodySha256").asString()+"/"+row.get("start").asInt();
            check(members.put(key,row)==null,"Ambiguous archived member");
        }
        check(members.size()==45,"Wrong corpus");
        var rows = new ArrayList<Object>();
        var latestDraft = new HashMap<Integer,JsonNode>();
        for (String line : Files.readAllLines(receipts.resolve("reservations.jsonl"))) {
            var receipt = JSON.readTree(line);
            int n = receipt.get("attempt").asInt(), id = receipt.get("case").asInt();
            byte[] raw = Files.readAllBytes(receipts.resolve("request-"+n+".json"));
            var wire = JSON.readTree(raw);
            var input = JSON.readTree(wire.at("/messages/1/content").asString());
            String content = Files.readString(receipts.resolve("completion-"+n+".json"));
            var response = DocumentRagService.result(content);
            boolean review = input.has("draft");
            boolean initial = input.get("selections").isEmpty();
            var draft = review ? input.get("draft") : response;
            var status = DocumentRagService.Status.valueOf(draft.get("status").asString());
            var format = review ? DocumentResponseFormat.guidanceReview(status) : initial ? FinancialGuidance.INITIAL : FinancialGuidance.FINAL;
            check(JSON.valueToTree(format).equals(wire.get("response_format")),"Schema drift");
            check(DocumentReasoningStudy.matches(wire.at("/response_format/json_schema/schema"),JSON.readTree(content)),"Schema rejected historical response");
            var offered = new LinkedHashMap<String,DocumentRagEvidence.Evidence>();
            for (var p : input.get("passages")) {
                var model = JSON.treeToValue(p,DocumentRagEvidence.ModelPassage.class);
                var body = model.body();
                String hash = SourceHashing.sha256(body.text());
                var m = Objects.requireNonNull(members.get(hash+"/"+body.start()));
                int end = body.start()+body.text().length();
                check(m.get("end").asInt()==end,"Offset mismatch");
                UUID chunk = UUID.fromString(m.get("chunk").asString());
                // The replay only consumes archived wire text. No synthetic identity represents a live rights check.
                var passage = new DocumentHybridSearch.Passage(chunk,chunk,model.version(),0,m.get("url").asString(),
                        model.title(),model.section(),body.start(),end,"offline",hash,body.text(),body.text());
                offered.put(model.id(),new DocumentRagEvidence.Evidence(model,passage,UUID.fromString(m.get("usageReview").asString())));
            }
            String outcome;
            if (!review) latestDraft.put(id,draft);
            if (review && receipt.get("phase").asString().equals("initial"))
                check(draft.equals(latestDraft.get(id)),"Verifier received a different draft");
            try {
                var parsed = FinancialGuidance.parse(draft,offered,initial,JSON);
                outcome = review ? (DocumentRagService.approved(response,status,parsed.guide().blocks().size())
                        ? "APPROVE" : "REJECT") : "PARSED";
            } catch (IllegalArgumentException invalid) {
                if (n!=1 || review) throw invalid;
                var cite = draft.at("/blocks/0/citations/0");
                String quote = cite.get("quote").asString(), body = offered.get(cite.get("id").asString()).model().body().text();
                check(body.indexOf(quote)>=0 && body.indexOf(quote)!=body.lastIndexOf(quote),"Different citation fault");
                // Separate local counterfactual for the section heading, never submitted or graded as a model answer.
                var variant = draft.deepCopy();
                ((ObjectNode)variant.at("/blocks/0/citations/0")).put("quote","◆ "+quote);
                FinancialGuidance.parse(variant,offered,initial,JSON);
                outcome = "AMBIGUOUS_CITATION";
            }
            String prompt = review ? (String)GuidanceStudy.field(GuidanceTurn.class,"REVIEW").get(null)
                    : (String)GuidanceStudy.field(GuidanceTurn.class,"GENERATE").get(null)
                    + (String)GuidanceStudy.field(GuidanceTurn.class,"INITIAL").get(null);
            check(initial,"Unexpected historical follow-up");
            ((ObjectNode)wire.at("/messages/0")).put("content",prompt);
            Files.write(output.resolve("wire-"+n+".json"),JSON.writeValueAsBytes(wire),StandardOpenOption.CREATE_NEW);
            rows.add(Map.of("attempt",n,"case",id,"outcome",outcome,"role",receipt.get("role").asString()));
        }
        check(rows.size()==15,"Incomplete historical receipts");
        Files.writeString(output.resolve("replay.json"),JSON.writeValueAsString(rows));
    }
}
