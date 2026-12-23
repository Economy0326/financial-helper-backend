package com.financialhelper.retrieval;

import java.nio.file.*;

/** Keep this disposable corpus available while the local campaign preconditions are checked. */
public class ConsumerPairEntry {
    public static void main(String[] args) throws Exception {
        ConsumerRagPreflight.run(args,(ctx,out) -> {
            Files.createFile(out.resolve("preflight-ready"));
            Path release=out.resolve("dispatch-authorized");
            long deadline=System.nanoTime()+3600_000_000_000L;
            while(!Files.exists(release) && System.nanoTime()<deadline) Thread.sleep(1000);
            if(!Files.exists(release)) throw new IllegalStateException("Preflight release timed out before dispatch");
            Files.createFile(out.resolve("dispatch-started"));
            ConsumerPairedCampaign.run(ctx,out);
        });
    }
}
