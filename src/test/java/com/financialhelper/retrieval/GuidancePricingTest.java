package com.financialhelper.retrieval;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GuidancePricingTest {
    @Test void standardSlotsAndLongContextCeiling() {
        var prices = new GuidancePricing(GuidancePricing.GENERATOR);
        var initial = prices.slot(1);
        var follow = prices.slot(3);
        var review = prices.slot(2);
        assertEquals(1200, initial.outputLimit());
        assertEquals(800, follow.outputLimit());
        assertEquals(review, prices.slot(4));
        assertEquals(505000, initial.cost(100, 20, 20));
        assertEquals(151500, review.cost(100, 20, 20));
        assertEquals(272000L * 2500 + 15000, initial.cost(272000, 0, 1));
        assertEquals(272001L * 5000 + 22500, initial.cost(272001, 0, 1));
        assertEquals(80100000, initial.cost(18000,0,1200) + review.cost(18000,0,800));
        assertEquals(74100000, follow.cost(18000,0,800) + review.cost(18000,0,800));
        assertEquals(11141000000L, prices.sessionReserve());
        assertEquals(5277000000L, initial.previousReserve());
        for (var call : java.util.List.of(initial, follow, review)) {
            for (int output=0; output<=call.outputLimit(); output++)
                assertTrue(call.cost(call.context()-output,0,output)<=call.reserve());
        }
        assertEquals(1214400000L, new GuidancePricing(GuidancePricing.REVIEWER).sessionReserve());
    }

    @Test void unknownRateOrImpossibleUsageCannotBeSettledAtMiniPrices() {
        var unknown = new GuidancePricing("unpriced");
        assertFalse(unknown.supported());
        assertThrows(IllegalStateException.class, unknown::sessionReserve);
        assertThrows(IllegalArgumentException.class, () -> new GuidancePricing.Call("unpriced",800,true,false));
        var prices = new GuidancePricing(GuidancePricing.GENERATOR);
        assertThrows(IllegalStateException.class, () -> prices.slot(5));
        assertThrows(IllegalArgumentException.class, () -> prices.slot(4).cost(100,101,0));
        assertThrows(IllegalArgumentException.class, () -> prices.slot(3).cost(100,0,801));
    }
}
