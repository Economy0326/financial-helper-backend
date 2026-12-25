package com.financialhelper.retrieval;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/** Old Chat study admission amounts. Only the archived runners select this test profile. */
@Primary
@Component
@ConditionalOnProperty(name="app.rag.historical-chat-fixture", havingValue="true")
class HistoricalGuidancePricing extends GuidancePricing {
    static final long MINI_RESERVE = 303_600_000L;
    private final String model;

    HistoricalGuidancePricing(@Value("${app.rag.guidance-generation-model:${app.rag.model:fixture}}") String model) {
        super(model);
        this.model=model;
    }
    @Override boolean supported() { return GENERATOR.equals(model) || REVIEWER.equals(model) || "fixture".equals(model); }
    @Override long reservation(int slot) {
        var rate=slot(slot);
        return rate.cost(rate.mixed() ? rate.context()-rate.outputLimit() : rate.context(),0,rate.outputLimit());
    }
}
