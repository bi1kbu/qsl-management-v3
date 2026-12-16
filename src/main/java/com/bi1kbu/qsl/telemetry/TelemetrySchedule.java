package com.bi1kbu.qsl.telemetry;

import java.time.Instant;
import java.time.ZoneId;

final class TelemetrySchedule {
    private TelemetrySchedule() { }

    /** Local calendar boundaries must be resolved by the zone, rather than adding twenty-four hours. */
    static Instant nextMidnight(Instant now, ZoneId zone) {
        return now.atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant();
    }
}
