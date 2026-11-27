package com.financialhelper.source;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

final class DocumentEvidenceBrowser {
    interface Revocation { void run() throws Exception; }

    static int freePort() {
        try (var socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        } catch (java.io.IOException ex) { throw new IllegalStateException(ex); }
    }

    static void run(int api, int web, String user, String other, String editor,
                    java.util.UUID documentId, java.util.UUID inheritedDocument, Revocation revoke, Revocation activateChange, Revocation thirdVersion) throws Exception {

        var pending = new CountDownLatch(1);
        var activation = new CountDownLatch(1);
        var third = new CountDownLatch(1);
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
        env.put("FH_UI_INHERITED_DOCUMENT_ID", inheritedDocument.toString());
        var child = builder.start();
        var last = new java.util.concurrent.atomic.AtomicReference<>("START");
        var reader = Thread.ofVirtual().start(() -> {
            try (var lines = child.inputReader()) {
                lines.lines().filter(line -> line.matches("(PASS|STEP) [a-z0-9-]{1,100}")).forEach(line -> {
                    if (line.equals("STEP withdraw-fixture")) pending.countDown();
                    if (line.equals("STEP activate-change-fixture")) activation.countDown();
                    if (line.equals("STEP third-version-fixture")) third.countDown();
                    last.set(line);
                    System.out.println(line);
                });
            } catch (java.io.IOException ignored) { /* process exit is checked below */ }
        });
        try {
            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(6);
            boolean withdrawn = false, activated = false, advanced = false;
            while (child.isAlive() && System.nanoTime() < deadline) {
                if (pending.getCount() == 0 && !withdrawn) {
                    revoke.run();
                    withdrawn = true;
                }
                if (activation.getCount() == 0 && !activated) {
                    activateChange.run();
                    activated = true;
                }
                if (third.getCount() == 0 && !advanced) {
                    thirdVersion.run();
                    advanced = true;
                }
                child.waitFor(250, TimeUnit.MILLISECONDS);
            }
            assertFalse(child.isAlive(), () -> "Browser timed out at " + last.get());
            reader.join(2000);
            assertEquals(0, child.exitValue(), () -> "Browser stopped at " + last.get());
            assertEquals("PASS completed", last.get());
        } finally {
            if (child.isAlive()) {
                child.descendants().forEach(ProcessHandle::destroyForcibly);
                child.destroyForcibly();
            }
        }
    }
}
