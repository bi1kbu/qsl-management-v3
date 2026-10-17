package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.qso.Qso;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;

public final class ApiModels {
    private ApiModels() {
    }

    public record CreateInstance(String requestId, String callsign) {
    }

    public record DefaultActivity(String activityId, String name) {
    }

    public record Instance(String callsignId, String callsign, String ownerUsername,
                           Instant createdAt, DefaultActivity defaultActivity, boolean canWrite) {
    }

    public record Instances(List<Instance> items, boolean canCreate) {
    }

    public record CreateQso(String requestId, String qsoDate, String timeOn,
                            String stationCallsign, String call, String mode, String band,
                            String freq, String myCity, String myGridsquare, String qth,
                            String address, String gridsquare) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record QsoView(String qsoId, String callsignId, String activityId, String qsoDate,
                          String timeOn, String stationCallsign, String call, String mode,
                          String band, String freq, String myCity, String myGridsquare,
                          String qth, String address, String gridsquare, String createdBy,
                          Instant createdAt) {
        public static QsoView from(Qso qso) {
            var spec = qso.getSpec();
            var fields = spec.fields();
            return new QsoView(qso.getMetadata().getName(), spec.callsignId(), spec.activityId(),
                fields.qsoDate().toString(), fields.timeOn(), fields.stationCallsign(), fields.call(),
                fields.mode(), fields.band(), fields.freq() == null ? null : fields.freq().toPlainString(), fields.myCity(),
                fields.myGridsquare(), fields.qth(), fields.address(), fields.gridsquare(),
                spec.createdBy(), spec.createdAt());
        }
    }

    public record Qsos(List<QsoView> items, int page, int size, long total) {
    }

    public record Error(int status, String message) {
    }
}
