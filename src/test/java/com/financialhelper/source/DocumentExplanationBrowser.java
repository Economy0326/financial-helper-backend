package com.financialhelper.source;

import com.financialhelper.ai.OpenAiStructuredClient;
import com.financialhelper.retrieval.DocumentClaimExplanationService.*;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

/** In-process provider double; the real explanation service owns every validation and reservation. */
final class DocumentExplanationBrowser {
    interface Revocation { void run() throws Exception; }

    static int freePort() {
        try (var socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        } catch (java.io.IOException ex) { throw new IllegalStateException(ex); }
    }

    static void run(int api, int web, String user, String other, String editor, OpenAiStructuredClient provider,
                    java.util.UUID documentId, String claimId, Revocation revoke) throws Exception {
        var generations = new AtomicInteger();
        var verifications = new AtomicInteger();
        var pending = new CountDownLatch(1);
        var revoked = new CountDownLatch(1);
        when(provider.generateStructured(anyString(), anyString(), eq(GeneratedBatch.class), eq(2048L))).thenAnswer(call -> {
            int attempt = generations.incrementAndGet();
            if (attempt == 1) throw new IllegalStateException("synthetic generation failure");
            if (attempt == 7) {
                pending.countDown();
                assertTrue(revoked.await(30, TimeUnit.SECONDS));
            }
            return new GeneratedBatch(List.of(new Generated(claimId,
                    attempt == 3 ? "private@example.invalid" : "합성 대출 신청은 공식 채널에서 확인해야 해요.")));
        });
        when(provider.generateStructured(anyString(), anyString(), eq(SemanticBatch.class), eq(1024L))).thenAnswer(call ->
                new SemanticBatch(List.of(new SemanticDecision(claimId,
                        verifications.incrementAndGet() == 1 ? "UNSUPPORTED" : "SUPPORTED"))));

        var builder = new ProcessBuilder("node", "tests/isolated-document-evidence-e2e.mjs")
                .directory(Path.of("..", "financial-helper-frontend").toAbsolutePath().normalize().toFile())
                .redirectErrorStream(true);
        var env = builder.environment();
        var allowed = Set.of("systemroot", "windir", "comspec", "path", "pathext", "temp", "tmp",
                "userprofile", "localappdata", "appdata", "programfiles", "programfiles(x86)", "number_of_processors");
        env.keySet().removeIf(key -> !allowed.contains(key.toLowerCase(java.util.Locale.ROOT)));
        env.put("FH_UI_E2E", "true");
        env.put("FH_DOCUMENT_BROWSER", "true");
        env.put("FH_UI_BACKEND_PORT", Integer.toString(api));
        env.put("FH_UI_FRONTEND_PORT", Integer.toString(web));
        env.put("FH_UI_ACCOUNT_SESSION", user);
        env.put("FH_UI_OTHER_SESSION", other);
        env.put("FH_UI_REVIEW_SESSION", editor);
        env.put("FH_UI_REVIEW_DOCUMENT_ID", documentId.toString());
        var child = builder.start();
        var last = new java.util.concurrent.atomic.AtomicReference<>("START");
        var reader = Thread.ofVirtual().start(() -> {
            try (var lines = child.inputReader()) {
                lines.lines().filter(line -> line.matches("(PASS|STEP) [a-z0-9-]{1,100}")).forEach(line -> {
                    last.set(line);
                    System.out.println(line);
                });
            } catch (java.io.IOException ignored) { /* process exit is checked below */ }
        });
        try {
            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(6);
            while (child.isAlive() && System.nanoTime() < deadline) {
                if (pending.getCount() == 0 && revoked.getCount() != 0) {
                    revoke.run();
                    revoked.countDown();
                }
                child.waitFor(250, TimeUnit.MILLISECONDS);
            }
            assertFalse(child.isAlive(), () -> "Browser timed out at " + last.get());
            reader.join(2000);
            assertEquals(0, child.exitValue(), () -> "Browser stopped at " + last.get());
            assertEquals("PASS completed", last.get());
            assertEquals(7, generations.get());
            assertEquals(4, verifications.get());
        } finally {
            revoked.countDown();
            if (child.isAlive()) {
                child.descendants().forEach(ProcessHandle::destroyForcibly);
                child.destroyForcibly();
            }
        }
    }
}
