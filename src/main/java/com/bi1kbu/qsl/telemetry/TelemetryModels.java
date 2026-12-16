package com.bi1kbu.qsl.telemetry;

import com.bi1kbu.qsl.api.IntegerInput;
import java.time.Instant;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

public final class TelemetryModels {
    private TelemetryModels() { }

    public record Counts(long qsoTotal, long qsoDeleted, long paperTotal, long paperDeleted,
                         long paperVoided, long eqslTotal, long eqslVoided) { }
    public record Preview(String siteUrl, Instant startedAt, Instant completedAt, Counts counts) { }
    public record Report(int protocolVersion, String reportId, long revision, Instant startedAt,
                         Instant completedAt, Counts counts) { }
    public record Participation(int protocolVersion, String registrationId, long revision,
                                String siteUrl, boolean enabled, boolean included) { }
    public record RemoteStatus(String siteId, String registrationId, Long revision, String siteUrl,
                               Boolean enabled, Boolean included) { }
    public record Receipt(String siteId, String reportId, Long revision, Boolean accepted) { }
    public enum Outcome { NOT_ATTEMPTED, SUCCEEDED, FAILED, UNKNOWN, PAUSED, CANCELLED }
    public enum RemoteState { UNKNOWN, ENABLED, STOPPED, EXCLUDED }
    public record Result(String operation, Outcome outcome, Instant at, String message, String reportId) { }
    public record View(long version, String receiverUrl, boolean receiverConfigured, String siteUrl,
                       String currentSiteUrl, String siteId, boolean enabled, boolean included, long revision,
                       boolean participationPending, boolean urlChanged, boolean auditPending,
                       String pendingReportId, int pendingReportAttemptCount, Instant pendingReportNextRetryAt,
                       String scheduleTimeZone, Instant nextScheduledAt, String lastScheduledDate, Result lastResult,
                       RemoteState remoteState) { }
    public record VersionInput(@JsonDeserialize(using = IntegerInput.class) Long version) { }
    public record ParticipationInput(@JsonDeserialize(using = IntegerInput.class) Long version,
                                     @JsonDeserialize(using = BooleanInput.class) Boolean enabled,
                                     @JsonDeserialize(using = BooleanInput.class) Boolean included, String confirmSiteUrl) { }
    public static class BooleanInput extends ValueDeserializer<Boolean> {
        @Override public Boolean deserialize(JsonParser parser, DeserializationContext context) {
            if (parser.hasToken(JsonToken.VALUE_TRUE)) { return true; }
            if (parser.hasToken(JsonToken.VALUE_FALSE)) { return false; }
            return context.reportInputMismatch(Boolean.class, "参与和统计选项须使用 JSON 布尔值");
        }
    }
}
