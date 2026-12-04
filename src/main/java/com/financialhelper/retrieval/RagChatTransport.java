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
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** Operator-configured Chat Completions endpoint; no default host, model or credentials. */
@Component
@ConditionalOnProperty(name = "app.rag.enabled", havingValue = "true")
class RagChatTransport {
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final int MAX_RESPONSE_BYTES = 32_768;
    private final URI endpoint;
    private final String model;
    private final String key;
    private final OkHttpClient http = new OkHttpClient.Builder()
            .callTimeout(Duration.ofSeconds(15)).connectTimeout(Duration.ofSeconds(3))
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

    record Completion(String content, Integer inputTokens, Integer outputTokens, Integer cachedInputTokens) {}

    Completion exchange(String instructions, Map<String, ?> payload) throws IOException {
        String input = JSON.writeValueAsString(payload);
        if (input.length() > 12_000) throw new IllegalArgumentException("RAG input exceeds budget");
        var body = Map.of("model", model, "max_completion_tokens", 800, "n", 1,
                "response_format", Map.of("type", "json_object"), "messages", List.of(
                Map.of("role", "system", "content", instructions), Map.of("role", "user", "content", input)));
        var request = new Request.Builder().url(endpoint.toString()).header("Authorization", "Bearer " + key)
                .tag(AtomicBoolean.class, new AtomicBoolean())
                .post(RequestBody.create(JSON.writeValueAsBytes(body), MediaType.get("application/json"))).build();
        try (var response = http.newCall(request).execute()) {
            if (!response.isSuccessful() || response.body() == null) throw new IOException("Model unavailable");
            byte[] bytes = response.body().byteStream().readNBytes(MAX_RESPONSE_BYTES + 1);
            if (bytes.length > MAX_RESPONSE_BYTES) throw new IOException("Model response exceeds budget");
            var envelope = JSON.readTree(bytes);
            if (envelope == null || !envelope.isObject()) throw new IOException("Invalid model envelope");
            var choices = envelope.path("choices");
            var choice = choices.path(0);
            var message = choice.path("message");
            var content = message.path("content");
            if (!choices.isArray() || choices.size() != 1 || !"stop".equals(choice.path("finish_reason").asString())
                    || !content.isString() || (message.has("refusal") && !message.path("refusal").isNull()))
                throw new IOException("Incomplete model response");
            var usage = envelope.path("usage");
            return new Completion(content.asString(), count(usage.path("prompt_tokens")), count(usage.path("completion_tokens")),
                    count(usage.path("prompt_tokens_details").path("cached_tokens")));
        } catch (tools.jackson.core.JacksonException invalidEnvelope) {
            throw new IOException("Invalid model envelope");
        }
    }

    private static Integer count(tools.jackson.databind.JsonNode n) {
        return n.isInt() && n.asInt() >= 0 ? n.asInt() : null;
    }

    static tools.jackson.databind.JsonNode parseDecision(String output) {
        return JSON.readTree(output);
    }
}
