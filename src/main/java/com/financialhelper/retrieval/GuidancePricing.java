package com.financialhelper.retrieval;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Standard, text-only Chat Completions snapshots. Amounts are nano-USD per token. */
@Component
final class GuidancePricing {
    static final String GENERATOR = "gpt-5.4-2026-03-05";
    static final String REVIEWER = "gpt-5.4-mini-2026-03-17";
    private final String configured;

    GuidancePricing(@Value("${app.rag.guidance-generation-model:${app.rag.model:}}") String configured) {
        this.configured = configured;
    }

    boolean supported() {
        return GENERATOR.equals(configured) || REVIEWER.equals(configured) || "fixture".equals(configured);
    }

    record Call(String model, int outputLimit, boolean mixed, boolean generation) {
        Call {
            boolean pricedMini = REVIEWER.equals(model) || "fixture".equals(model) && !mixed;
            boolean priced = mixed && generation ? GENERATOR.equals(model) : pricedMini;
            if (!priced)
                throw new IllegalArgumentException("Unpriced model");
            if (outputLimit != 800 && !(mixed && generation && outputLimit == 1200))
                throw new IllegalArgumentException("Unpriced completion limit");
        }
        boolean flagship() { return GENERATOR.equals(model); }
        int context() { return flagship() ? 1_050_000 : 400_000; }

        long cost(int input, int cached, int output) {
            if (input < 0 || cached < 0 || cached > input || input > context() || output < 0 || output > outputLimit)
                throw new IllegalArgumentException("Invalid token usage");
            boolean extended = flagship() && input > 272_000;
            long standard = flagship() ? 2500 : 750;
            long cache = flagship() ? 250 : 75;
            long completion = flagship() ? 15000 : 4500;
            return ((input - cached) * standard + cached * cache) * (extended ? 2 : 1)
                    + output * (extended ? completion * 3 / 2 : completion);
        }

        long reserve() {
            // Input and output share the context. In both tiers output costs more per token.
            // The legacy mini-only profile retains its existing four-slot reservation contract.
            return cost(mixed ? context() - outputLimit : context(), 0, outputLimit);
        }

        long previousReserve() {
            return cost(context(), 0, outputLimit);
        }
    }

    Call slot(int slot) {
        if (!supported() || slot < 1 || slot > 4) throw new IllegalStateException("Unpriced guidance call");
        boolean mixed = GENERATOR.equals(configured);
        boolean generation = slot == 1 || slot == 3;
        String model = mixed && !generation ? REVIEWER : configured;
        return new Call(model, mixed && slot == 1 ? 1200 : 800, mixed, generation);
    }

    long sessionReserve() {
        return slot(1).reserve() + slot(2).reserve() + slot(3).reserve() + slot(4).reserve();
    }
}
