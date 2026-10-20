package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.callsign.CallsignProfile;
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

    public record EditProfile(
        @tools.jackson.databind.annotation.JsonDeserialize(using = IntegerInput.class) Long version,
        String callsign, String grid, String address, String recipient, String postalCode,
        String country, String phone, String email) {
    }

    public record Instance(String callsignId, String callsign, String ownerUsername,
                           Instant createdAt, DefaultActivity defaultActivity, boolean canWrite,
                           long version, CallsignProfile profile, String updatedBy,
                           Instant updatedAt, boolean auditPending) {
    }

    public record IncompleteInstance(String callsignId, String callsign, String ownerUsername,
                                     Instant createdAt) {
    }

    public record Instances(List<Instance> items, List<IncompleteInstance> incompleteItems, boolean canCreate) {
    }

    public record CreateQso(String requestId, String qsoDate, String timeOn,
                            String stationCallsign, String call, String mode, String band,
                            String freq, String myCity, String myGridsquare, String qth,
                            String address, String gridsquare) implements QsoInput.Fields {
    }

    public record EditQso(
        @tools.jackson.databind.annotation.JsonDeserialize(using = IntegerInput.class) Long version,
        String qsoDate, String timeOn, String stationCallsign, String call, String mode, String band,
        String freq, String myCity, String myGridsquare, String qth, String address, String gridsquare)
        implements QsoInput.Fields {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record QsoView(String qsoId, String callsignId, String activityId, String qsoDate,
                          String timeOn, String stationCallsign, String call, String mode,
                          String band, String freq, String myCity, String myGridsquare,
                          String qth, String address, String gridsquare, String createdBy,
                          Instant createdAt, long version, String updatedBy, Instant updatedAt,
                          boolean auditPending) {
        public static QsoView from(Qso qso) {
            var spec = qso.getSpec();
            var fields = spec.fields();
            return new QsoView(qso.getMetadata().getName(), spec.callsignId(), spec.activityId(),
                fields.qsoDate().toString(), fields.timeOn(), fields.stationCallsign(), fields.call(),
                fields.mode(), fields.band(), fields.freq() == null ? null : fields.freq().toPlainString(), fields.myCity(),
                fields.myGridsquare(), fields.qth(), fields.address(), fields.gridsquare(),
                spec.createdBy(), spec.createdAt(), qso.getMetadata().getVersion(),
                spec.updatedBy(), spec.updatedAt(), qso.getPendingAudit() != null);
        }
    }

    public record Qsos(List<QsoView> items, int page, int size, long total) {
    }

    public record Error(int status, String message) {
    }
}
