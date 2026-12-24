package com.financialhelper.retrieval;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/** Operator-configured Chat Completions endpoint; no default host, model or credentials. */
@Component
@ConditionalOnProperty(name = "app.rag.enabled", havingValue = "true")
class RagChatTransport {
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final int MAX_RESPONSE_BYTES = 32_768;
    private static final int MIXED_REQUEST_MAX_BYTES = 18_000;
    private static final int MIXED_INPUT_TOKEN_BUDGET = 18_000;
    static final int MAX_COMPLETION_TOKENS = 800;
    private final URI endpoint;
    private final String model;
    private final String key;
    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(38);
    private final OkHttpClient http = new OkHttpClient.Builder()
            .callTimeout(CALL_TIMEOUT).connectTimeout(Duration.ofSeconds(3))
            .writeTimeout(Duration.ofSeconds(10)).readTimeout(Duration.ofSeconds(30))
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .addNetworkInterceptor(chain -> {
                var sent = chain.request().tag(AtomicBoolean.class);
                if (sent == null || !sent.compareAndSet(false, true)) throw new IOException("Repeated model request blocked");
                return chain.proceed(chain.request());
            }).build();

    RagChatTransport(@Value("${app.rag.endpoint}") URI endpoint, @Value("${app.rag.model}") String model,
                   @Value("${app.rag.api-key}") String key) {
        boolean loopback = "http".equals(endpoint.getScheme()) && "127.0.0.1".equals(endpoint.getHost());
        if ((!loopback && !"https".equals(endpoint.getScheme())) || endpoint.getHost() == null
                || endpoint.getUserInfo() != null || endpoint.getQuery() != null || endpoint.getFragment() != null
                || model.isBlank() || key.isBlank()) throw new IllegalArgumentException("Invalid RAG provider configuration");
        this.endpoint = endpoint;
        this.model = model;
        this.key = key;
    }

    String complete(String instructions, Map<String, ?> payload) throws IOException {
        return exchange(instructions, payload).content();
    }

    String complete(String instructions, Map<String, ?> payload, Map<String, ?> format) throws IOException {
        return exchange(instructions, payload, new Observation(), format).content();
    }

    record Completion(String content, Integer inputTokens, Integer outputTokens, Integer cachedInputTokens) {}

    // One observation per exchange. Only explicitly permitted protocol metadata leaves the transport.
    static final class Observation {
        GuidancePricing.Call rate;
        final Map<String,Object> fields = new LinkedHashMap<>();
        Completion usage = new Completion(null,null,null,null);
        boolean attempted;

        private IOException failure(String kind) {
            fields.put("failure",kind);
            return new IOException(kind);
        }
    }

    private static final Set<String> ERROR_LABELS = Set.of("invalid_request_error","authentication_error",
            "permission_error","rate_limit_error","rate_limit_exceeded","insufficient_quota","invalid_api_key",
            "server_error","internal_server_error","model_not_found","context_length_exceeded","invalid_value",
            "unsupported_value","unsupported_parameter","invalid_json","billing_hard_limit_reached",
            "access_terminated","tokens","requests");

    Completion exchange(String instructions, Map<String, ?> payload) throws IOException {
        return exchange(instructions,payload,new Observation());
    }

    Completion exchange(String instructions, Map<String, ?> payload, Observation observation) throws IOException {
        return exchange(instructions, payload, observation, Map.of("type", "json_object"));
    }

    Completion exchange(String instructions, Map<String, ?> payload, Observation observation,
                        Map<String, ?> responseFormat) throws IOException {
        var fields = observation.fields;
        fields.put("startedAt",Instant.now().toString());
        long start = System.nanoTime();
        try {
            return send(instructions,payload,observation,responseFormat);
        } catch (IOException failure) {
            if (failure instanceof InterruptedIOException) fields.put("networkError","TIMEOUT");
            else if (failure instanceof UnknownHostException) fields.put("networkError","DNS");
            else if (failure instanceof ConnectException) fields.put("networkError","CONNECT");
            else if (!fields.containsKey("failure")) fields.put("networkError","IO");
            fields.putIfAbsent("failure",fields.get("networkError"));
            // Never retain exception text from a peer or HTTP library.
            throw new IOException((String)fields.get("failure"));
        } catch (IllegalArgumentException invalid) {
            fields.put("failure","LOCAL_VALIDATION");
            throw new IllegalArgumentException("Invalid RAG request");
        } finally {
            fields.put("endedAt",Instant.now().toString());
            fields.put("ms",(System.nanoTime()-start)/1e6);
            fields.put("attempted",observation.attempted);
            fields.put("responseReceived",fields.containsKey("httpStatus"));
        }
    }

    private Completion send(String instructions, Map<String, ?> payload, Observation observation, Map<String, ?> responseFormat) throws IOException {
        String input = JSON.writeValueAsString(payload);
        observation.fields.put("mentionsJson",instructions.toLowerCase(Locale.ROOT).contains("json")
                || input.toLowerCase(Locale.ROOT).contains("json"));
        if (input.length() > 12_000) throw new IllegalArgumentException("RAG input exceeds budget");
        var rate = observation.rate;
        boolean mixed = rate != null && rate.mixed();
        var body = new LinkedHashMap<String, Object>(Map.of("model", rate == null ? model : rate.model(),
                "max_completion_tokens", rate == null ? MAX_COMPLETION_TOKENS : rate.outputLimit(), "n", 1,
                "response_format", responseFormat, "messages", List.of(
                Map.of("role", "system", "content", instructions), Map.of("role", "user", "content", input))));
        if (DocumentResponseFormat.isReview(responseFormat)) body.put("reasoning_effort", "low");
        if (mixed) {
            if (!"127.0.0.1".equals(endpoint.getHost())
                    && !URI.create("https://api.openai.com/v1/chat/completions").equals(endpoint))
                throw new IllegalArgumentException("Unpriced guidance endpoint");
            if (rate.generation() == DocumentResponseFormat.isReview(responseFormat))
                throw new IllegalArgumentException("Budget slot does not match response format");
            body.put("service_tier", "default");
        }
        byte[] wire = JSON.writeValueAsBytes(body);
        if (mixed && wire.length > MIXED_REQUEST_MAX_BYTES) throw new IllegalArgumentException("Serialized guidance request too large");
        var request = new Request.Builder().url(endpoint.toString()).header("Authorization", "Bearer " + key)
                .tag(AtomicBoolean.class, new AtomicBoolean())
                .post(RequestBody.create(wire, MediaType.get("application/json"))).build();
        var fields = observation.fields;
        var call = http.newCall(request);
        call.timeout().timeout(GuidanceDeadline.limit(CALL_TIMEOUT).toNanos(), java.util.concurrent.TimeUnit.NANOSECONDS);
        observation.attempted = true;
        try (var response = call.execute()) {
            int status = response.code();
            fields.put("httpStatus",status);
            String requestId = response.header("x-request-id");
            if (requestId != null && requestId.matches("(?:req[_-])?[a-fA-F0-9-]{16,64}") && !requestId.contains(key))
                fields.put("requestId",requestId);
            if (!response.isSuccessful()) {
                String kind = switch (status) {
                    case 401,403 -> "HTTP_AUTH";
                    case 429 -> "HTTP_LIMIT";
                    default -> status >= 500 ? "HTTP_PROVIDER" : status >= 400 ? "HTTP_REQUEST" : "HTTP_OTHER";
                };
                fields.put("failure",kind);
            }
            if (response.body() == null) throw observation.failure((String)fields.getOrDefault("failure","MISSING_BODY"));
            byte[] bytes = response.body().byteStream().readNBytes(MAX_RESPONSE_BYTES + 1);
            if (bytes.length > MAX_RESPONSE_BYTES) throw observation.failure((String)fields.getOrDefault("failure","RESPONSE_TOO_LARGE"));
            var envelope = JSON.readTree(bytes);
            if (envelope == null || !envelope.isObject()) throw observation.failure((String)fields.getOrDefault("failure","INVALID_ENVELOPE"));
            var usage = envelope.path("usage");
            if (mixed && (!rate.model().equals(envelope.path("model").asString(""))
                    || !"default".equals(envelope.path("service_tier").asString(""))))
                throw observation.failure("UNCONFIRMED_RATE");
            var counts = new Completion(null,count(usage.path("prompt_tokens")),count(usage.path("completion_tokens")),
                    count(usage.path("prompt_tokens_details").path("cached_tokens")));
            var details = usage.path("completion_tokens_details");
            if (details.has("reasoning_tokens") && !details.path("reasoning_tokens").isNull()) {
                Integer reasoning = count(details.path("reasoning_tokens"));
                if (reasoning == null || counts.outputTokens() == null || reasoning > counts.outputTokens())
                    throw observation.failure("INVALID_REASONING_USAGE");
                fields.put("reasoningTokens",reasoning);
            }
            observation.usage = counts;
            if (mixed && (counts.inputTokens()==null || counts.cachedInputTokens()==null || counts.outputTokens()==null
                    || counts.cachedInputTokens()>counts.inputTokens() || counts.inputTokens()>MIXED_INPUT_TOKEN_BUDGET
                    || counts.outputTokens()>rate.outputLimit()))
                throw observation.failure("USAGE_LIMIT_OR_UNKNOWN");
            fields.put("usageStatus",counts.inputTokens()!=null && counts.outputTokens()!=null && counts.cachedInputTokens()!=null
                    && counts.cachedInputTokens()<=counts.inputTokens() ? "COMPLETE" : usage.isObject() ? "INVALID_OR_PARTIAL" : "MISSING");
            var choices = envelope.path("choices");
            var choice = choices.path(0);
            var finish = choice.path("finish_reason");
            String reason = finish.asString("");
            if (finish.isString()) fields.put("finishReason",Set.of("stop","length","content_filter","tool_calls","function_call")
                    .contains(reason) ? reason : "other");
            if (!response.isSuccessful()) {
                for (String name : List.of("type","code")) {
                    var value = envelope.path("error").path(name);
                    if (value.isString()) fields.put("provider_"+name,ERROR_LABELS.contains(value.asString()) ? value.asString() : "other");
                }
                var parameter = envelope.path("error").path("param");
                if (parameter.isString()) fields.put("provider_param",Set.of("model","messages","response_format",
                        "max_completion_tokens","n").contains(parameter.asString()) ? parameter.asString() : "other");
                throw observation.failure((String)fields.get("failure"));
            }
            var message = choice.path("message");
            var content = message.path("content");
            if (!choices.isArray() || choices.size()!=1 || !finish.isString()) throw observation.failure("INVALID_ENVELOPE");
            if ("length".equals(reason)) throw observation.failure("OUTPUT_LIMIT");
            if (!"stop".equals(reason) || message.has("refusal") && !message.path("refusal").isNull())
                throw observation.failure("ABNORMAL_COMPLETION");
            if (!content.isString()) throw observation.failure("INVALID_ENVELOPE");
            return new Completion(content.asString(),counts.inputTokens(),counts.outputTokens(),counts.cachedInputTokens());
        } catch (tools.jackson.core.JacksonException invalidEnvelope) {
            fields.put("jsonParseFailed",true);
            throw observation.failure((String)fields.getOrDefault("failure","INVALID_JSON"));
        }
    }

    private static Integer count(tools.jackson.databind.JsonNode n) {
        return n.isInt() && n.asInt() >= 0 ? n.asInt() : null;
    }

    static tools.jackson.databind.JsonNode parseDecision(String output) {
        return JSON.readTree(output);
    }
}
