package com.bi1kbu.qsl.telemetry;

import static org.assertj.core.api.Assertions.assertThat;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;

class TelemetryScheduleTest {
    @Test void exactMidnightParticipationWaitsForFollowingMidnight() {
        assertThat(TelemetrySchedule.nextMidnight(Instant.parse("2026-12-07T16:00:00Z"), ZoneId.of("Asia/Shanghai")))
            .isEqualTo(Instant.parse("2026-12-08T16:00:00Z"));
    }
    @Test void daylightSavingDaysUseCalendarMidnightInsteadOfTwentyFourHours() {
        var zone = ZoneId.of("America/Los_Angeles");
        var spring = Instant.parse("2026-03-08T08:00:00Z");
        var autumn = Instant.parse("2026-11-01T07:00:00Z");
        assertThat(Duration.between(spring, TelemetrySchedule.nextMidnight(spring, zone))).isEqualTo(Duration.ofHours(23));
        assertThat(Duration.between(autumn, TelemetrySchedule.nextMidnight(autumn, zone))).isEqualTo(Duration.ofHours(25));
    }
}
