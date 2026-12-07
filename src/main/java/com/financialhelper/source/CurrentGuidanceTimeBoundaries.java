package com.financialhelper.source;

import java.time.OffsetDateTime;

/** Reuse a URL verification only within its recorded time window. */
final class CurrentGuidanceTimeBoundaries {
    private CurrentGuidanceTimeBoundaries() {}

    static boolean verificationFresh(OffsetDateTime checkedAt, OffsetDateTime reusableUntil, OffsetDateTime now) {
        return checkedAt != null && reusableUntil != null && now != null
                && reusableUntil.isAfter(checkedAt) && !now.isBefore(checkedAt) && now.isBefore(reusableUntil);
    }
}
