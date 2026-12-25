package com.financialhelper.retrieval;

import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/** Scripted test peer. Only synthetic requests in memory, never logged. */
final class DocumentRagLoopback implements AutoCloseable {
    record HttpReply(int status, String requestId, String body) {}
    record LateReply(Object value, long delayMillis) {}
    static final JsonMapper JSON = JsonMapper.builder().build();
    final List<JsonNode> formats = new CopyOnWriteArrayList<>();
    final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    final List<Integer> requestBytes = new CopyOnWriteArrayList<>();
    final List<Integer> outputBytes = new CopyOnWriteArrayList<>();
    private volatile Function<JsonNode,Object> script;
    private volatile Throwable failure;
    private Map<String,Object> fixtureUsage;
    private volatile int expectedOutputLimit = 800;
    final java.util.concurrent.atomic.AtomicInteger inputCounts=new java.util.concurrent.atomic.AtomicInteger();
    private final HttpServer server;
    private final java.util.concurrent.ExecutorService concurrentHandlers;
    DocumentRagLoopback() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        concurrentHandlers = "1".equals(System.getenv("VERIFY_LOAD"))
                ? java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor() : null;
        if (concurrentHandlers != null) server.setExecutor(concurrentHandlers);
        server.createContext("/model", exchange -> {
            try (exchange) {
                var bytesIn = exchange.getRequestBody().readAllBytes();
                requestBytes.add(bytesIn.length);
                var envelope = JSON.readTree(bytesIn);
                var messages = envelope.get("messages");
                var input = JSON.readTree(messages.get(1).get("content").asString());
                boolean mixed = envelope.has("service_tier");
                boolean review = input.has("draft");
                int limit = mixed && !review && input.path("selections").isEmpty() ? 1200 : expectedOutputLimit;
                if (mixed) check(envelope.path("model").asString().equals(review ? GuidancePricing.REVIEWER : GuidancePricing.GENERATOR)
                        && envelope.path("service_tier").asString().equals("default"),"priced model and tier");
                requests.add(input);
                formats.add(envelope.get("response_format"));
                check(messages.size()==2 && messages.get(0).get("role").asString().equals("system")
                        && messages.get(1).get("role").asString().equals("user") && !envelope.has("tools"),"message roles");
                if ("document_review".equals(envelope.path("response_format").path("json_schema").path("name").asString(""))) {
                    check("low".equals(envelope.path("reasoning_effort").asString("")), "document review effort");
                } else {
                    check(!envelope.has("reasoning_effort"), "generation or legacy effort");
                }
                if (input.has("passages")) {
                    check(envelope.path("n").asInt() == 1 && envelope.path("max_completion_tokens").asInt() == limit,
                            "document RAG completion budget");
                    var format = envelope.path("response_format");
                    var schema = format.path("json_schema");
                    String name = input.has("draft") ? "document_review" : input.has("selections")
                            ? (input.get("selections").isEmpty() ? "guidance_initial" : "guidance_final") : "document_answer";
                    if (!"json_schema".equals(format.path("type").asString(""))
                            || !schema.path("strict").asBoolean()
                            || !name.equals(schema.path("name").asString())
                            || !schema.path("schema").path("properties").path("result").path("anyOf").isArray()
                            || !messages.get(0).get("content").asString().contains("JSON")) {
                        exchange.sendResponseHeaders(400,-1);
                        return;
                    }
                }
                var output = script.apply(input);
                boolean late = output instanceof LateReply;
                if (output instanceof LateReply delayed) {
                    Thread.sleep(delayed.delayMillis());
                    output = delayed.value();
                }
                if (output instanceof HttpReply raw) {
                    byte[] bytes = raw.body().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("x-request-id",raw.requestId());
                    exchange.sendResponseHeaders(raw.status(),bytes.length);
                    exchange.getResponseBody().write(bytes);
                    return;
                }
                if (output == null) {
                    exchange.sendResponseHeaders(503,-1);
                    return;
                }
                String content = output instanceof String s ? s : JSON.writeValueAsString(
                        input.has("passages") ? Map.of("result", output) : output);
                outputBytes.add(content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
                var replyBody = new LinkedHashMap<String,Object>();
                if (mixed) {
                    replyBody.put("model",envelope.get("model"));
                    replyBody.put("service_tier","default");
                }
                replyBody.put("choices",List.of(Map.of("finish_reason","stop","message",Map.of("content",content))));
                if (fixtureUsage != null) replyBody.put("usage",fixtureUsage);
                byte[] reply = JSON.writeValueAsBytes(replyBody);
                try {
                    exchange.sendResponseHeaders(200,reply.length);
                    exchange.getResponseBody().write(reply);
                } catch (IOException closed) {
                    if (!late) throw closed;
                }
            } catch (Throwable t) {
                failure = t;
            }
        });
        server.createContext("/v1/responses", exchange -> {
            try (exchange) {
                var body=JSON.readTree(exchange.getRequestBody().readAllBytes());
                Object result;
                if (exchange.getRequestURI().getPath().equals("/v1/responses/input_tokens")) {
                    inputCounts.incrementAndGet();
                    result=Map.of("object","response.input_tokens","input_tokens",100);
                } else {
                    var input=JSON.readTree(body.get("input").asString());
                    requests.add(input);
                    var text=JSON.writeValueAsString(Map.of("result",script.apply(input)));
                    result=Map.of("object","response","status","completed","model",body.get("model"),"service_tier","default",
                            "usage",Map.of("input_tokens",100,"output_tokens",20,"input_tokens_details",Map.of("cached_tokens",20),
                                    "output_tokens_details",Map.of("reasoning_tokens",8)),
                            "output",List.of(Map.of("type","message","status","completed","role","assistant",
                                    "content",List.of(Map.of("type","output_text","text",text)))));
                }
                byte[] bytes=JSON.writeValueAsBytes(result);
                exchange.sendResponseHeaders(200,bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch (Throwable t) { failure=t; }
        });
        server.start();
    }
    URI endpoint() { return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/model"); }
    void expectOutputLimit(int limit) { expectedOutputLimit = limit; }
    void fixtureUsage(Map<String,Object> usage) { fixtureUsage = Map.copyOf(usage); }
    void respond(Function<JsonNode,Object> script) {
        requests.clear();
        formats.clear();
        requestBytes.clear();
        outputBytes.clear();
        this.script = script;
    }
    void calls(int count) {
        if (failure != null) throw new AssertionError("loopback handler",failure);
        check(requests.size()==count,"HTTP call count " + requests.size() + " expected " + count);
        if (count >= 1) check(!requests.getFirst().has("draft"),"generation first");
        if (count == 2) {
            var second = requests.getLast();
            check(second.has("draft"),"review second");
            String context = requests.getFirst().has("selections") ? "selections" : "previousUserQuestion";
            for (String key : List.of(context,"question","passages"))
                check(requests.getFirst().get(key).equals(second.get(key)),"review input " + key);
        }
    }
    static Object draft(String status,List<?> points,List<String> missing,String question) {
        var fields = new LinkedHashMap<String,Object>();
        fields.put("status",status);
        if (!points.isEmpty()) fields.put("points",points);
        if (!missing.isEmpty()) fields.put("missing",missing);
        if (!question.isEmpty()) fields.put("clarification",question);
        return fields;
    }
    static Object point(String id,String quote,String explanation) {
        return Map.of("explanation",explanation,"citations",List.of(Map.of("id",id,"quote",quote)));
    }
    static Object review(String verdict, Integer... points) {
        if (points.length == 0 && Set.of("REJECT","INSUFFICIENT","CLARIFICATION").contains(verdict))
            return Map.of("verdict",verdict);
        return Map.of("verdict",verdict,"checkedPoints",List.of(points));
    }
    static void check(boolean ok,String message) { if (!ok) throw new AssertionError(message); }
    @Override public void close() {
        server.stop(0);
        if (concurrentHandlers != null) concurrentHandlers.close();
    }
}
