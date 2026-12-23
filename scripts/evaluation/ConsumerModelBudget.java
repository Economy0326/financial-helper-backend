package com.financialhelper.retrieval;

/** Integer nano-USD. One synchronized campaign meter owns both model accounts. */
final class ConsumerModelBudget {
    static final String FULL = "gpt-5.4-2026-03-05";
    static final long TOTAL = 500_000_000L;
    record Rate(int input, int cached, int output, int calls, long limit) {
        long cost(int in, int cache, int out) {
            return (long)(in-cache)*input + (long)cache*cached + (long)out*output;
        }
    }
    final Rate rate;
    int attempts;
    long confirmed;
    long priorUnknown;
    ConsumerModelBudget(boolean full) {
        rate = full ? new Rate(2500,250,15000,9,220_000_000L)
                    : new Rate(750,75,4500,47,280_000_000L);
    }
    boolean admits(int bound, long totalConfirmed, long pending, int count) {
        long reserve = rate.cost(bound,0,800);
        return bound>=128 && bound<=18000 && pending==0 && count<56 && attempts<rate.calls()
                && confirmed+priorUnknown+reserve<=rate.limit() && totalConfirmed+reserve<=TOTAL;
    }
}
