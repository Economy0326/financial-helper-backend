package com.financialhelper.retrieval;

import com.financialhelper.consultation.ConsultationInputPrivacy;
import okhttp3.OkHttpClient;
import okhttp3.RequestBody;
import okio.Buffer;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

import static com.financialhelper.retrieval.DocumentRagLoopback.JSON;

/** Replay frozen, synthetic wire inputs. Only this test instance has an effort/measurement interceptor. */
public final class DocumentReasoningStudy {
    private static final Path DATA = Path.of("src/test/resources/document-quality-5f");
    private static final String MODEL = "gpt-5.4-mini-2026-03-17";
    private static final URI OPENAI = URI.create("https://api.openai.com/v1/chat/completions");
    private final DocumentQualityRun.Budget budget = new DocumentQualityRun.Budget(40,200000,30);
    private final Map<String,String> firstWire = new HashMap<>();
    private final boolean paid;
    private final Path out;
    private final String secret;
    private final RagChatTransport transport;
    private final DocumentRagLoopback peer;
    private String effort, caseId;
    private int reserved;
    private Map<String,Object> row;

    static String hash(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    static String manifest() throws IOException {
        String contents = Files.readString(DATA.resolve("freeze.sha256")).replace("\r\n","\n");
        for (String line : contents.lines().toList()) {
            String[] fields = line.split("  ",2);
            byte[] normalized = Files.readString(Path.of(fields[1])).replace("\r\n","\n").getBytes(StandardCharsets.UTF_8);
            if (!hash(normalized).equals(fields[0])) throw new IllegalStateException("Changed frozen file " + fields[1]);
        }
        return hash(contents.getBytes(StandardCharsets.UTF_8));
    }

    public static void main(String[] args) throws Exception {
        String digest = manifest();
        boolean paid = args.length == 3 && args[0].equals("--paid-synthetic") && args[1].equals("--approve-manifest")
                && args[2].equals(digest) && digest.equals(System.getProperty("documentStudy.protocol"));
        if (!paid && !Arrays.equals(args,new String[]{"--loopback"}))
            throw new IllegalArgumentException("Select loopback or explicitly approve the exact frozen manifest");
        var protocol = JSON.readTree(Files.readString(DATA.resolve("cases.json")));
        if (!MODEL.equals(protocol.path("model").asString()) || protocol.get("generation").size()!=4
                || protocol.get("verification").size()!=12 || protocol.get("maxCalls").asInt()!=40
                || protocol.get("maxTokens").asInt()!=200000 || protocol.get("maxCents").asInt()!=30)
            throw new IllegalStateException("Unexpected protocol");
        String key = "fixture";
        if (paid) {
            key = System.getenv("RAG_API_KEY");
            if (key == null || key.isBlank()) key = System.getenv("OPENAI_API_KEY");
            if (key == null || key.isBlank()) throw new IllegalStateException("Missing process credential");
        }
        Path base = Path.of("build/reports/document-reasoning-5f");
        Files.createDirectories(base);
        Path out = paid ? Files.createDirectory(base.resolve("paid-"+digest)) : Files.createTempDirectory(base,"loopback-");
        try (var peer = new DocumentRagLoopback()) {
            var study = new DocumentReasoningStudy(paid, key, peer, out);
            study.run(protocol,digest);
        }
        System.out.println("5-F report " + out.toAbsolutePath());
    }

    private DocumentReasoningStudy(boolean paid, String key, DocumentRagLoopback peer, Path out) {
        this.paid=paid;
        this.secret=key;
        this.peer=peer;
        this.out=out;
        transport=new RagChatTransport(paid ? OPENAI : peer.endpoint(),MODEL,key);
        // Scope the OkHttp interceptor to the test instance; preserve the real timeout, no-retry guard and parser.
        var client = (OkHttpClient) Objects.requireNonNull(ReflectionTestUtils.getField(transport,"http"));
        var observed = client.newBuilder().addInterceptor(chain -> {
            var request=chain.request();
            Buffer buffer=new Buffer();
            Objects.requireNonNull(request.body()).writeTo(buffer);
            var wire=JSON.readTree(buffer.readByteArray()).deepCopy();
            var object=(tools.jackson.databind.node.ObjectNode)wire;
            if (wire.has("reasoning_effort") || !wire.path("model").asString().equals(MODEL)
                    || wire.path("max_completion_tokens").asInt()!=800 || !wire.path("response_format").path("json_schema").path("strict").asBoolean())
                throw new IOException("Unexpected production wire contract");
            String digest=hash(JSON.writeValueAsBytes(wire));
            row.put("baseRequestSha256",digest);
            if (effort!=null) {
                String first=firstWire.putIfAbsent(caseId,digest);
                if (first!=null && !first.equals(digest)) throw new IOException("Paired wire changed");
                object.put("reasoning_effort",effort);
            }
            byte[] bytes=JSON.writeValueAsBytes(wire);
            int bound=bytes.length+128;
            row.put("requestBytes",bytes.length);
            budget.reserve(bound);
            reserved=bound;
            row.put("attempted",true);
            var response=chain.proceed(request.newBuilder().post(RequestBody.create(bytes,request.body().contentType())).build());
            // Only read the bounded response snapshot. RagChatTransport handles malformed/failed responses.
            try {
                var envelope=JSON.readTree(response.peekBody(32768).bytes());
                var reasoning=envelope.path("usage").path("completion_tokens_details").path("reasoning_tokens");
                if (reasoning.isInt() && reasoning.asInt()>=0) row.put("reasoningTokens",reasoning.asInt());
                row.put("refusal",envelope.path("choices").path(0).path("message").path("refusal").isString());
            } catch (RuntimeException ignored) { /* canonical diagnostics are recorded by the transport */ }
            return response;
        }).build();
        ReflectionTestUtils.setField(transport,"http",observed);
    }

    private void run(JsonNode protocol,String digest) throws IOException {
        peer.fixtureUsage(Map.of("prompt_tokens",100,"completion_tokens",20,"prompt_tokens_details",Map.of("cached_tokens",0),
                "completion_tokens_details",Map.of("reasoning_tokens",0)));
        for (var c:protocol.get("generation")) if (!budget.stop) measure(c,null);
        for (var c:protocol.get("verification")) {
            var levels=new HashSet<String>();
            for (var level:c.get("order")) {
                String value=level.asString();
                if (!Set.of("none","low","medium").contains(value) || !levels.add(value))
                    throw new IllegalArgumentException("Invalid comparison schedule");
                if (!budget.stop) measure(c,value);
            }
            if (levels.size()!=3) throw new IllegalArgumentException("Incomplete comparison schedule");
        }
        Files.writeString(out.resolve("run.json"),JSON.writeValueAsString(Map.of("manifest",digest,"mode",paid?"provider":"loopback",
                "attempts",budget.calls,"providerAttempts",paid?budget.calls:0,"stopped",budget.stop,
                "budgetTokens",budget.tokens,"budgetNanoUsd",budget.nanoUsd)));
        if (!paid && (budget.stop || budget.calls!=40 || firstWire.size()!=12))
            throw new IllegalStateException("Incomplete loopback study");
    }

    @SuppressWarnings("unchecked")
    private void measure(JsonNode c,String level) throws IOException {
        caseId=c.get("id").asString();
        effort=level;
        reserved=0;
        row=new LinkedHashMap<>();
        row.put("id",caseId);
        row.put("cohort",c.get("cohort").asString());
        row.put("effort",level);
        row.put("expected",c.get("expected").asString());
        row.put("attempted",false);
        var input=c.get("input");
        ConsultationInputPrivacy.requireSafe(input.toString());
        boolean review=level!=null;
        Map<String,?> payload=JSON.convertValue(input,LinkedHashMap.class);
        var offered=evidence(input.get("passages"));
        var draft=review ? parse(input.get("draft"),offered) : null;
        var format=review ? HistoricalDocumentFormats.REVIEW : HistoricalDocumentFormats.GENERATION;
        String prompt=(String)Objects.requireNonNull(ReflectionTestUtils.getField(DocumentRagService.class,review?"REVIEW":"GENERATE"));
        if (input.toString().length()>(review?12000:8500)) throw new IllegalStateException("Input exceeds production limit");
        peer.respond(ignored -> {
            if (!review) return Map.of("status","INSUFFICIENT");
            if (level.equals("none")) return DocumentRagLoopback.review("REJECT");
            if (level.equals("low")) return Map.of("verdict","INSUFFICIENT");
            Integer[] indices=new Integer[draft.points().size()];
            Arrays.setAll(indices,i->i+1);
            return DocumentRagLoopback.review(draft.status().name(),indices);
        });
        var observation=new RagChatTransport.Observation();
        try {
            var completion=transport.exchange(prompt,payload,observation,format);
            String content=completion.content();
            if (paid && content.contains(secret)) throw new IllegalArgumentException("Unsafe output");
            ConsultationInputPrivacy.requireSafe(content);
            var raw=RagChatTransport.parseDecision(content);
            boolean valid=matches(JSON.valueToTree(format).path("json_schema").path("schema"),raw);
            row.put("schemaValid",valid);
            if (!valid) row.put("outcome","CONTRACT_ERROR");
            else {
                var result=DocumentRagService.result(content);
                row.put("result",result);
                String status=result.get(review?"verdict":"status").asString();
                row.put("actual",status);
                if (!review) {
                    parse(result,offered);
                    row.put("outcome","PRECHECK_PASS");
                    row.put("expectedStatusMatches",status.equals(c.get("expected").asString()));
                } else {
                    boolean approved=Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(DocumentRagService.class,"approved",result,draft));
                    String outcome=status.equals("REJECT")?"SEMANTIC_REJECT":!status.equals(draft.status().name())?"STATUS_MISMATCH":
                            approved?"APPROVED":"CONTRACT_ERROR";
                    row.put("outcome",outcome);
                    row.put("correct",outcome.equals("SEMANTIC_REJECT") && c.get("expected").asString().equals("REJECT")
                            || approved && status.equals(c.get("expected").asString()));
                }
            }
        } catch (IOException unavailable) {
            row.put("outcome",reserved==0?"LOCAL_STOP":"TRANSPORT_FAILURE");
            // A metered output-limit is an observed effect of the fixed cap. All HTTP failures stop.
            if (!"OUTPUT_LIMIT".equals(observation.fields.get("failure"))) budget.stop=true;
        } catch (RuntimeException invalid) {
            row.put("outcome",Boolean.TRUE.equals(row.get("schemaValid")) && !review ? "PRECHECK_BLOCK":"CONTRACT_ERROR");
        } finally {
            var usage=observation.usage;
            row.put("transport",observation.fields);
            row.put("inputTokens",usage.inputTokens());
            row.put("outputTokens",usage.outputTokens());
            row.put("cachedTokens",usage.cachedInputTokens());
            Long charge=reserved==0?null:budget.settle(reserved,usage);
            row.put("usageNanoUsd",paid?charge:null);
            Files.writeString(out.resolve("attempts.jsonl"),JSON.writeValueAsString(row)+"\n",
                    StandardOpenOption.CREATE,StandardOpenOption.APPEND);
        }
    }

    private static DocumentRagService.Answer parse(JsonNode draft, Map<String,DocumentRagEvidence.Evidence> offered) {
        return Objects.requireNonNull(ReflectionTestUtils.invokeMethod(DocumentRagService.class,"parseDraft",draft,offered));
    }

    private static Map<String,DocumentRagEvidence.Evidence> evidence(JsonNode passages) {
        var result=new LinkedHashMap<String,DocumentRagEvidence.Evidence>();
        for (var p:passages) {
            var m=JSON.treeToValue(p,DocumentRagEvidence.ModelPassage.class);
            var body=m.body();
            var id=UUID.nameUUIDFromBytes(p.toString().getBytes(StandardCharsets.UTF_8));
            var source=new DocumentHybridSearch.Passage(id,id,m.version(),m.rank(),"https://example.invalid/fixture",
                    m.title(),m.section(),body.start(),body.start()+body.text().length(),"fixture","fixture",body.text(),"");
            result.put(m.id(),new DocumentRagEvidence.Evidence(m,source,id));
        }
        return result;
    }

    // The small subset used by DocumentResponseFormat. Unknown schema types fail closed.
    static boolean matches(JsonNode schema,JsonNode value) {
        if (schema.has("anyOf")) {
            for (var option:schema.get("anyOf")) if (matches(option,value)) return true;
            return false;
        }
        if (schema.has("enum")) {
            for (var option:schema.get("enum")) if (option.equals(value)) return true;
            return false;
        }
        return switch (schema.path("type").asString()) {
            case "object" -> value.isObject() && new HashSet<>(value.propertyNames()).equals(new HashSet<>(schema.get("properties").propertyNames()))
                    && value.propertyNames().stream().allMatch(k->matches(schema.get("properties").get(k),value.get(k)));
            case "array" -> value.isArray() && value.size()>=schema.get("minItems").asInt() && value.size()<=schema.get("maxItems").asInt()
                    && value.valueStream().allMatch(v->matches(schema.get("items"),v));
            case "integer" -> value.isIntegralNumber();
            case "string" -> value.isString();
            default -> false;
        };
    }
}
