package com.financialhelper.retrieval;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class GuidanceDeadlineTest {
    @Test void expiredTurnDoesNotAttemptDispatchOrLeakIntoNextRequest() throws Exception {
        try (var peer = new DocumentRagLoopback()) {
            var transport = new RagChatTransport(peer.endpoint(), "fixture", "fixture");
            var observation = new RagChatTransport.Observation();
            var expired = new GuidanceDeadline(System.nanoTime()-1);
            expired.during(() -> assertThrows(GuidanceApiException.class,
                    () -> transport.exchange("json", Map.of(), observation)));
            assertFalse(observation.attempted);
            peer.calls(0);
            assertFalse(GuidanceDeadline.active());
            assertEquals(Duration.ofMinutes(10), GuidanceDeadline.limit(Duration.ofMinutes(10)));
        }
    }

    @Test void stalledSearchBodyUsesRemainingTurnBudget() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var headers = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        server.createContext("/v1/runtime", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200,0);
                exchange.getResponseBody().write('{');
                exchange.getResponseBody().flush();
                headers.countDown();
                try { release.await(8,TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
        });
        server.start();
        try {
            var properties = new KureRuntimeProperties(true,"http://127.0.0.1:"+server.getAddress().getPort(),
                    Duration.ofSeconds(2),Duration.ofMinutes(10),"fixture","1","fixture","1",64,8192,1,"fixture",1);
            var client = new KureRuntimeHttpClient(properties,JsonMapper.builder().build());
            long start = System.nanoTime();
            GuidanceDeadline.start(Duration.ofSeconds(2)).during(() ->
                    assertThrows(KureRuntimeException.class, client::metadata));
            assertEquals(0,headers.getCount());
            assertTrue(Duration.ofNanos(System.nanoTime()-start).compareTo(Duration.ofSeconds(6))<0);
        } finally {
            release.countDown();
            server.stop(0);
        }
    }
}
