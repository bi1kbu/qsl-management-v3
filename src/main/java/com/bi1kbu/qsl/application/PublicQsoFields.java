package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.qso.QsoFields;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;

/** Public field projection only; callers enforce instance, callsign and visibility checks. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record PublicQsoFields(@Schema(nullable = true) String stationCallsign,
                              @Schema(nullable = true) String call,
                              @Schema(nullable = true) String qsoDate,
                              @Schema(nullable = true) String timeOn,
                              @Schema(nullable = true) String mode,
                              @Schema(nullable = true) String band,
                              @Schema(nullable = true) String freq,
                              @Schema(nullable = true) String qth) {
    public static PublicQsoFields from(QsoFields fields) {
        return new PublicQsoFields(fields.stationCallsign(), fields.call(),
            fields.qsoDate() == null ? null : fields.qsoDate().toString(), fields.timeOn(),
            fields.mode(), fields.band(), fields.freq() == null ? null : fields.freq().toPlainString(),
            fields.qth());
    }
}
