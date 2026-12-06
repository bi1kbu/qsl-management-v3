package com.bi1kbu.qsl.eyeball;

import com.bi1kbu.qsl.api.IntegerInput;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class EyeballModels {
    private EyeballModels() { }

    public record Create(String requestId, String source, EyeballFields fields,
                         EyeballExchange.Kind kind, EyeballExchange.Offline offline, String activityId) {
        public Create(String requestId, String source, EyeballFields fields) {
            this(requestId, source, fields, null, null, null);
        }
        public Create(String requestId, String source, EyeballFields fields,
                      EyeballExchange.Kind kind, EyeballExchange.Offline offline) {
            this(requestId, source, fields, kind, offline, null);
        }
    }
    public record Edit(@JsonDeserialize(using = IntegerInput.class) Long version,
                       String source, EyeballFields fields, EyeballExchange.Offline offline) {
        public Edit(Long version, String source, EyeballFields fields) {
            this(version, source, fields, null);
        }
    }
    public record Page(List<Summary> items, int page, int size, long total) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record View(String id, String callsignId, Long version, String source, EyeballFields fields,
                       String createdBy, Instant createdAt, String updatedBy, Instant updatedAt,
                       boolean auditPending, EyeballExchange.Kind kind, EyeballExchange.Offline offline,
                       EyeballActivity.Snapshot activity) {
        public View(String id, String callsignId, Long version, String source, EyeballFields fields,
                    String createdBy, Instant createdAt, String updatedBy, Instant updatedAt, boolean auditPending) {
            this(id, callsignId, version, source, fields, createdBy, createdAt, updatedBy, updatedAt,
                auditPending, EyeballExchange.Kind.ONLINE, null, null);
        }
        static View from(EyeballExchange value) {
            var s = value.getSpec();
            return new View(value.getMetadata().getName(), s.callsignId(), value.getMetadata().getVersion(),
                s.source(), s.fields(), s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt(),
                value.getPendingAudit() != null, value.kind(), value.getOffline(), value.getActivity());
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Summary(String id, String callsignId, Long version, String stationCallsign,
                          String call, String exchangeDate, String exchangeTime,
                          String createdBy, Instant createdAt, String updatedBy, Instant updatedAt,
                          boolean auditPending, EyeballExchange.Kind kind, String occasion,
                          EyeballExchange.Giving ownGiving, EyeballExchange.Giving partnerGiving,
                          EyeballActivity.Snapshot activity) {
        static Summary from(EyeballExchange value) {
            var s = value.getSpec();
            var f = s.fields();
            return new Summary(value.getMetadata().getName(), s.callsignId(), value.getMetadata().getVersion(),
                f.stationCallsign(), f.call(), f.exchangeDate(), f.exchangeTime(), s.createdBy(), s.createdAt(),
                s.updatedBy(), s.updatedAt(), value.getPendingAudit() != null, value.kind(),
                value.getOffline() == null ? null : value.getOffline().occasion(),
                value.getOffline() == null ? null : value.getOffline().ownGiving(),
                value.getOffline() == null ? null : value.getOffline().partnerGiving(), value.getActivity());
        }
    }
}
