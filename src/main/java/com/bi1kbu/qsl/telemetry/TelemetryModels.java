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
    public static final int PROTOCOL_VERSION = 2;

    public static boolean validPluginVersion(String value) {
        return value != null && value.matches("[23](?:\\.(?:0|[1-9][0-9]{0,8})){2}");
    }

    public static boolean sendable(Report report) {
        return report != null && report.protocolVersion() == PROTOCOL_VERSION && validPluginVersion(report.pluginVersion());
    }

    public record Counts(long qsoTotal, long qsoDeleted, long paperTotal, long paperDeleted,
                         long paperVoided, long eqslTotal, long eqslVoided) { }
    public record Preview(String siteUrl, Instant startedAt, Instant completedAt, Counts counts, String pluginVersion) {
        public Report report(String reportId, long revision) {
            if (!validPluginVersion(pluginVersion)) { throw new IllegalStateException("运行插件版本无效，未生成统计报告"); }
            return new Report(PROTOCOL_VERSION, reportId, revision, startedAt, completedAt, counts, pluginVersion);
        }
    }
    public record PreviewView(String siteUrl, Instant startedAt, Instant completedAt, Counts counts,
                              String pluginVersion, String requestBody) { }
    public record Report(int protocolVersion, String reportId, long revision, Instant startedAt,
                         Instant completedAt, Counts counts, String pluginVersion) { }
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
                       RemoteState remoteState, Integer consentProtocolVersion) { }
    public record VersionInput(@JsonDeserialize(using = IntegerInput.class) Long version) { }
    public record ParticipationInput(@JsonDeserialize(using = IntegerInput.class) Long version,
                                     @JsonDeserialize(using = BooleanInput.class) Boolean enabled,
                                     @JsonDeserialize(using = BooleanInput.class) Boolean included, String confirmSiteUrl,
                                     @JsonDeserialize(using = IntegerInput.class) Long consentProtocolVersion) { }
    public static class BooleanInput extends ValueDeserializer<Boolean> {
        @Override public Boolean deserialize(JsonParser parser, DeserializationContext context) {
            if (parser.hasToken(JsonToken.VALUE_TRUE)) { return true; }
            if (parser.hasToken(JsonToken.VALUE_FALSE)) { return false; }
            return context.reportInputMismatch(Boolean.class, "参与和统计选项须使用 JSON 布尔值");
        }
    }
}
