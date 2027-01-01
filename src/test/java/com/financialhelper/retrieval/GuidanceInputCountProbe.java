package com.financialhelper.retrieval;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import tools.jackson.databind.json.JsonMapper;

import java.net.Proxy;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** Manually invoked, synthetic data only. The sole network destination is the free count endpoint. */
public final class GuidanceInputCountProbe {
    private static final String COUNT_URL = "https://api.openai.com/v1/responses/input_tokens";

    public static void main(String[] args) throws Exception {
        if (args.length != 1 || !"--synthetic-count-only".equals(args[0])) {
            throw new IllegalArgumentException("Explicit count-only invocation required");
        }
        String key = System.getenv("OPENAI_API_KEY");
        if (key == null || key.isBlank()) throw new IllegalStateException("Project credential unavailable");
        var client = new OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
                .connectTimeout(Duration.ofSeconds(3)).callTimeout(Duration.ofSeconds(5))
                .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                .addNetworkInterceptor(chain -> {
                    if (!chain.request().tag(AtomicBoolean.class).compareAndSet(false, true)) {
                        throw new java.io.IOException("Repeated count request");
                    }
                    return chain.proceed(chain.request());
                }).build();
        var pricing = new GuidancePricing(GuidancePricing.GENERATOR);
        int successful = 0;
        try {
            for (int slot : new int[]{1, 2}) {
                var rate = pricing.slot(slot);
                var format = rate.generation() ? FinancialGuidance.INITIAL :
                        DocumentResponseFormat.guidanceReview(DocumentRagService.Status.INSUFFICIENT);
                var fixture = new CountedResponseCandidate(1, rate, "Synthetic JSON protocol check.",
                        Map.of("question", "Sample text for counting."), format);
                var request = new Request.Builder().url(COUNT_URL)
                        .header("Authorization", "Bearer " + key)
                        .tag(AtomicBoolean.class, new AtomicBoolean())
                        .post(RequestBody.create(fixture.frozenCountRequest(), MediaType.get("application/json")))
                        .build();
                long start = System.nanoTime();
                try (var response = client.newCall(request).execute()) {
                    var body = new JsonMapper().readTree(response.body().bytes());
                    long ms = Duration.ofNanos(System.nanoTime() - start).toMillis();
                    var count = body.path("input_tokens");
                    if (!response.isSuccessful() || !"response.input_tokens".equals(body.path("object").asString(""))
                            || !count.isInt() || count.asInt() < 1 || count.asInt() > 18_000) {
                        // Only metadata, never echo headers, keys or provider messages.
                        System.out.printf("%s HTTP %d (%d ms), parameter=%s%n", rate.model(),
                                response.code(), ms, body.at("/error/param").asString(""));
                        continue;
                    }
                    System.out.printf("%s HTTP %d, %d tokens, %d ms%n", rate.model(),
                            response.code(), count.asInt(), ms);
                    successful++;
                } catch (java.io.IOException failure) {
                    System.out.printf("%s %s, %d ms%n", rate.model(), failure.getClass().getSimpleName(),
                            Duration.ofNanos(System.nanoTime() - start).toMillis());
                }
            }
        } finally {
            client.connectionPool().evictAll();
            client.dispatcher().executorService().shutdown();
        }
        if (successful != 2) throw new IllegalStateException("Incomplete synthetic count verification");
    }
}
