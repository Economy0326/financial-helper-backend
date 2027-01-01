package com.financialhelper.retrieval;

import com.sun.net.httpserver.HttpServer;
import okhttp3.*;
import java.io.IOException;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static com.financialhelper.retrieval.ConsumerPaidCampaign.require;

/** A local peer accepts the complete POST and delays headers, or drips response bytes. */
public final class ConsumerTimeoutCheck {
    static Map<String,Object> probe(OkHttpClient client, int delay, boolean trickle, boolean success) throws Exception {
        var requests = new AtomicInteger();
        var sent = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/", e -> {
            try(e) {
                e.getRequestBody().readAllBytes();
                requests.incrementAndGet();
                Thread.sleep(delay);
                e.sendResponseHeaders(200,2);
                var stream=e.getResponseBody();
                stream.write(65); stream.flush();
                if(trickle) {
                    // Keep each read below 30s while exceeding the total 38s ceiling.
                    Thread.sleep(delay);
                }
                stream.write(66);
            } catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); }
              catch(IOException closedClient) { /* A timed-out caller may already have closed its socket. */ }
            finally { sent.countDown(); }
        });
        server.start();
        long start=System.nanoTime();
        boolean received=false;
        String error="";
        var request=new Request.Builder().url("http://127.0.0.1:"+server.getAddress().getPort()+"/")
                .tag(AtomicBoolean.class,new AtomicBoolean()).post(RequestBody.create(new byte[]{1},null)).build();
        try {
            try(var response=client.newCall(request).execute()) {
                received=Arrays.equals(response.body().bytes(),new byte[]{65,66});
            } catch(IOException ex) {error=ex.getClass().getSimpleName();}
            long elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);
            require(sent.await(45,TimeUnit.SECONDS),"Late peer did not finish");
            require(requests.get()==1 && received==success && (success || !error.isEmpty()),"Failure or replay mismatch");
            return Map.of("elapsedMs",elapsed,"received",received,"peerRequests",requests.get(),"error",error);
        } finally { server.stop(0); }
    }
    public static void main(String[] args) throws Exception {
        var dir=Path.of(args[0]); Files.createDirectories(dir);
        var product=new RagChatTransport(URI.create("http://127.0.0.1:1"),"offline","inert");
        var http=(OkHttpClient)GuidanceStudy.field(RagChatTransport.class,"http").get(product);
        var old=http.newBuilder().proxy(Proxy.NO_PROXY).build();
        var next=ConsumerResumeTimeout.configure(http.newBuilder()).proxy(Proxy.NO_PROXY).build();
        require(old.connectTimeoutMillis()==3000 && old.readTimeoutMillis()==10000 && old.writeTimeoutMillis()==10000
                && old.callTimeoutMillis()==15000 && !old.retryOnConnectionFailure(),"Old defaults changed");
        require(next.connectTimeoutMillis()==3000 && next.writeTimeoutMillis()==10000 && next.readTimeoutMillis()==30000
                && next.callTimeoutMillis()==38000 && !next.retryOnConnectionFailure(),"Continuation limits changed");
        try(var threads=Executors.newFixedThreadPool(4)) {
            var a=threads.submit(()->probe(old,11200,false,false));
            var b=threads.submit(()->probe(next,11200,false,true));
            var c=threads.submit(()->probe(next,31100,false,false));
            var d=threads.submit(()->probe(next,20500,true,false));
            var results=Map.of("oldDelayed",a.get(),"newDelayed",b.get(),"newReadTimeout",c.get(),"totalTimeout",d.get());
            Files.writeString(dir.resolve("results.json"),ConsumerCampaignMeter.JSON.writeValueAsString(results),StandardOpenOption.CREATE_NEW);
        }
        Files.createFile(dir.resolve("passed"));
    }
}
