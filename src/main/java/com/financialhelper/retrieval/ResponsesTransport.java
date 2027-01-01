package com.financialhelper.retrieval;

import org.springframework.stereotype.Component;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;
import java.net.URI;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
@ConditionalOnProperty(name="app.rag.enabled",havingValue="true")
class ResponsesTransport implements GuidanceModel {
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private final URI endpoint;
    private final String key;

    ResponsesTransport(@Value("${app.rag.responses-endpoint:https://api.openai.com/v1/responses}") URI endpoint,
                       @Value("${app.rag.api-key:}") String key) {
        if (!allows(endpoint) || key.isBlank())
            throw new IllegalArgumentException("Invalid Responses provider configuration");
        this.endpoint=endpoint;
        this.key=key;
    }

    static boolean allows(URI endpoint) {
        return "https://api.openai.com/v1/responses".equals(endpoint.toString()) ||
                "http".equals(endpoint.getScheme()) && "127.0.0.1".equals(endpoint.getHost())
                && "/v1/responses".equals(endpoint.getRawPath()) && endpoint.getRawQuery()==null
                && endpoint.getRawFragment()==null && endpoint.getRawUserInfo()==null;
    }

    @Override public Completion exchange(String instructions, Map<String,?> payload, Observation observation,
                                         Map<String,?> format) throws IOException {
        var rate=observation.rate;
        var request=new ResponsesRequest(rate,instructions,payload,format);
        return request.exchange(rate.reserve(),observation.requireCurrent,observation,this::post);
    }
    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .proxy(java.net.Proxy.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(3)).writeTimeout(Duration.ofSeconds(10))
            .readTimeout(Duration.ofSeconds(30)).retryOnConnectionFailure(false)
            .followRedirects(false).followSslRedirects(false)
            .addNetworkInterceptor(chain -> {
                if (!chain.request().tag(AtomicBoolean.class).compareAndSet(false,true))
                    throw new IOException("Repeated transmission");
                return chain.proceed(chain.request());
            }).build();
    JsonNode post(String suffix,byte[] wire,Duration limit,Observation paid) throws IOException {
        var request=new Request.Builder().url(endpoint.toASCIIString()+suffix)
                .header("Authorization","Bearer "+key)
                .tag(AtomicBoolean.class,new AtomicBoolean()).post(RequestBody.create(wire, MediaType.get("application/json"))).build();
        var call=HTTP.newCall(request);
        call.timeout().timeout(GuidanceDeadline.limit(limit).toNanos(),TimeUnit.NANOSECONDS);
        if (paid!=null) paid.attempted=true;
        try (var reply=call.execute()) {
            if (!reply.isSuccessful() || reply.body()==null) throw new IOException("Unconfirmed response");
            byte[] bytes=reply.body().byteStream().readNBytes(32_769);
            if (bytes.length>32_768) throw new IOException("Response too large");
            var node=JSON.readTree(bytes);
            if (node==null || !node.isObject()) throw new IOException("Malformed envelope");
            return node;
        }
    }

}
