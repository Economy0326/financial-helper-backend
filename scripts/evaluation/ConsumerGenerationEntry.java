package com.financialhelper.retrieval;

import java.nio.file.*;

/** Allow a local operator to inspect current rights and release one frozen comparison. */
public class ConsumerGenerationEntry {
    public static void main(String[] args) throws Exception {
        ConsumerRagPreflight.run(args, (ctx, out) -> {
            Files.createFile(out.resolve("preflight-ready"));
            long deadline = System.nanoTime() + 3600_000_000_000L;
            while (!Files.exists(out.resolve("dispatch-authorized")) && System.nanoTime() < deadline)
                Thread.sleep(1000);
            if (!Files.exists(out.resolve("dispatch-authorized"))) throw new IllegalStateException("Release timeout");
            Files.createFile(out.resolve("dispatch-started"));
            ConsumerGenerationCampaign.run(ctx, out);
        });
    }
}
