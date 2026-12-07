package com.financialhelper.source;

import org.junit.jupiter.api.Test;
import java.time.OffsetDateTime;
import static org.assertj.core.api.Assertions.assertThat;

class CurrentGuidanceTimeBoundariesTest {
    @Test void verificationFreshnessIncludesCheckTimeAndExcludesExpiry() {
        OffsetDateTime checked = OffsetDateTime.parse("2026-11-14T14:30:00+09:00");
        OffsetDateTime expires = checked.plusHours(1);
        assertThat(CurrentGuidanceTimeBoundaries.verificationFresh(checked, expires, checked)).isTrue();
        assertThat(CurrentGuidanceTimeBoundaries.verificationFresh(checked, expires, expires.minusNanos(1))).isTrue();
        assertThat(CurrentGuidanceTimeBoundaries.verificationFresh(checked, expires, expires)).isFalse();
        assertThat(CurrentGuidanceTimeBoundaries.verificationFresh(checked, expires, checked.minusNanos(1))).isFalse();
        assertThat(CurrentGuidanceTimeBoundaries.verificationFresh(checked, checked, checked)).isFalse();
    }
}
