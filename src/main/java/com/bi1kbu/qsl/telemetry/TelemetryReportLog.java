package com.bi1kbu.qsl.telemetry;

import com.bi1kbu.qsl.QslStorage;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/** One immutable report and its bounded, durable delivery schedule. */
@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "TelemetryReportLog",
    plural = "telemetryreportlogs", singular = "telemetryreportlog")
public class TelemetryReportLog extends AbstractExtension {
    public enum Trigger { AUTOMATIC, STARTUP }
    public record Spec(String siteId, String receiverUrl, String siteUrl,
                       TelemetryModels.Report report, Trigger trigger, Instant createdAt) { }
    private Spec spec;
    private TelemetryModels.Outcome outcome = TelemetryModels.Outcome.UNKNOWN;
    private Instant finishedAt;
    private String message;
    private int attemptCount;
    private Instant lastAttemptAt;
    private Instant nextRetryAt;
    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public TelemetryModels.Outcome getOutcome() { return outcome; }
    public void setOutcome(TelemetryModels.Outcome value) { outcome = value; }
    public Instant getFinishedAt() { return finishedAt; }
    public void setFinishedAt(Instant value) { finishedAt = value; }
    public String getMessage() { return message; }
    public void setMessage(String value) { message = value; }
    public int getAttemptCount() { return attemptCount; }
    public void setAttemptCount(int value) { attemptCount = value; }
    public Instant getLastAttemptAt() { return lastAttemptAt; }
    public void setLastAttemptAt(Instant value) { lastAttemptAt = value; }
    public Instant getNextRetryAt() { return nextRetryAt; }
    public void setNextRetryAt(Instant value) { nextRetryAt = value; }
}
