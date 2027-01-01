package com.financialhelper.retrieval;

import com.sun.net.httpserver.HttpServer;
import org.springframework.jdbc.core.JdbcTemplate;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static com.financialhelper.retrieval.DocumentRagLoopback.check;

/** A single browser fetch loses its response. Every received POST reaches the real admission service. */
final class GuidanceDisconnectScenario {
    static Map<String,Object> run(GuidanceApiScenario api, DocumentRagLoopback peer, JdbcTemplate db) throws Exception {
        Path chrome = Path.of(System.getenv("ProgramFiles"), "Google/Chrome/Application/chrome.exe");
        if (!Files.isRegularFile(chrome)) return Map.of("status","Chrome unavailable");
        var owner = api.user();
        var key = UUID.randomUUID();
        var done = new CountDownLatch(1);
        var jsStarts = new AtomicInteger();
        var deliveries = new CopyOnWriteArrayList<Future<Integer>>();
        var relay = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        peer.respond(input -> GuidanceSessionScenario.reply(input,1));
        try (var forwards = Executors.newVirtualThreadPerTaskExecutor()) {
            relay.createContext("/", e -> {
                try (e) {
                    String path = e.getRequestURI().getPath();
                    if ("/start-marker".equals(path)) jsStarts.incrementAndGet();
                    if ("/done".equals(path)) done.countDown();
                    if ("/lost".equals(path)) {
                        var received = new String(e.getRequestBody().readNBytes(64), StandardCharsets.US_ASCII);
                        if (!received.equals(key.toString()) || !"POST".equals(e.getRequestMethod())) {
                            e.sendResponseHeaders(400,-1);
                            return;
                        }
                        deliveries.add(forwards.submit(() -> api.call(owner,"guidance",
                                GuidanceApiScenario.start(UUID.fromString(received))).code()));
                        return; // Close before sending any HTTP response headers.
                    }
                    if (!"/".equals(path)) { e.sendResponseHeaders(204,-1); return; }
                    byte[] page = ("""
                            <script>(async()=>{await fetch('/start-marker');
                            try {await fetch('/lost',{method:'POST',body:'%s'})} catch {}
                            await fetch('/done')})();</script>
                            """.formatted(key)).getBytes(StandardCharsets.UTF_8);
                    e.getResponseHeaders().add("Content-Type","text/html;charset=utf-8");
                    e.sendResponseHeaders(200,page.length);
                    e.getResponseBody().write(page);
                }
            });
            relay.start();
            var profile = Files.createTempDirectory(Path.of(System.getenv("VERIFY_SYNC")), "chrome-");
            var browser = new ProcessBuilder(chrome.toString(),"--headless=new","--disable-gpu","--no-first-run",
                    "--no-default-browser-check","--disable-background-networking","--disable-component-update",
                    "--no-proxy-server","--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1",
                    "--user-data-dir="+profile, "http://127.0.0.1:"+relay.getAddress().getPort()+"/")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try { check(done.await(30,TimeUnit.SECONDS),"browser completed one lost fetch"); }
            finally {
                browser.destroy();
                if (!browser.waitFor(5,TimeUnit.SECONDS)) browser.destroyForcibly().waitFor();
            }
            check(jsStarts.get()==1 && !deliveries.isEmpty(),"one JS start and one or more deliveries");
            var statuses = new TreeMap<Integer,Integer>();
            for (var reply:deliveries) statuses.merge(reply.get(40,TimeUnit.SECONDS),1,Integer::sum);
            check(statuses.containsKey(200) && Set.of(200,202).containsAll(statuses.keySet()),
                    "only completed or in-progress replays: "+statuses);
            System.out.println("VERIFIED browser start deliveries by HTTP status "+statuses);
            var restored = api.call(owner,"guidance/start-status",Map.of("startKey",key));
            check(restored.code()==200 && restored.body().path("state").asString("").equals("CHOOSING"),"lost start restored");
            var session = UUID.fromString(restored.body().get("id").asString());
            check(api.used(owner)==1 && db.queryForObject(
                    "select count(*) from document_guidance_session where account_id=?",Integer.class,owner.id())==1,"single charge/session");
            var slots=db.queryForMap("""
                    select count(*) as slots,count(sent_at) as sent,count(cost_nano_usd) as settled,
                    sum(cost_nano_usd) as nano from guidance_call_budget where session_id=?
                    """, session);
            check(((Number)slots.get("slots")).intValue()==4 && ((Number)slots.get("sent")).intValue()==2
                    && ((Number)slots.get("settled")).intValue()==2 && ((Number)slots.get("nano")).longValue()==656500,"no duplicate billing");
            peer.calls(2);
            return Map.of("jsFetch",jsStarts.get(),"relayPosts",deliveries.size(),"forwarded",deliveries.size(),
                    "httpStatuses",statuses,"restored",true,"charges",1,"ledger",slots);
        } finally { relay.stop(0); }
    }
}
