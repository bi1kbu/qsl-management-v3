package com.bi1kbu.qsl.backup;

import com.bi1kbu.qsl.telemetry.TelemetryModels.Outcome;
import com.bi1kbu.qsl.telemetry.TelemetryReportLog;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

final class TelemetryLogBackupValidation {
    private TelemetryLogBackupValidation() { }

    static void validate(TelemetryReportLog log) {
        var spec = log.getSpec();
        if (spec == null || spec.report() == null || !TelemetryBackup.uuid(spec.report().reportId())
            || !spec.report().reportId().equals(log.getMetadata().getName()) || !TelemetryBackup.uuid(spec.siteId())
            || !TelemetryBackup.url(spec.receiverUrl()) || !TelemetryBackup.url(spec.siteUrl())
            || spec.createdAt() == null || spec.trigger() == null || spec.report() == null
            || log.getOutcome() == null || !Set.of(Outcome.SUCCEEDED, Outcome.FAILED, Outcome.UNKNOWN, Outcome.CANCELLED).contains(log.getOutcome())
            || log.getMessage() == null || log.getMessage().isBlank() || log.getMessage().length() > 2048
            || log.getAttemptCount() < 0 || log.getAttemptCount() > 4
            || log.getAttemptCount() > 0 && log.getLastAttemptAt() == null
            || log.getAttemptCount() == 0 && (log.getLastAttemptAt() != null || log.getNextRetryAt() != null
                || log.getOutcome() != Outcome.UNKNOWN && log.getOutcome() != Outcome.CANCELLED)
            || log.getLastAttemptAt() != null && log.getLastAttemptAt().isBefore(spec.createdAt())
            || log.getFinishedAt() != null && log.getFinishedAt().isBefore(spec.createdAt())
            || log.getNextRetryAt() != null && (log.getAttemptCount() >= 4 || log.getFinishedAt() != null
                || log.getNextRetryAt().isBefore(log.getLastAttemptAt())
                || log.getOutcome() == Outcome.SUCCEEDED || log.getOutcome() == Outcome.CANCELLED)
            || (log.getOutcome() == Outcome.SUCCEEDED || log.getOutcome() == Outcome.CANCELLED)
                && log.getFinishedAt() == null
            || log.getOutcome() == Outcome.FAILED && log.getNextRetryAt() == null && log.getFinishedAt() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "上报日志缺少有效身份、内容或执行结果");
        }
        TelemetryBackup.validateReport(spec.report(), spec.report().revision());
        if (spec.createdAt().isBefore(spec.report().completedAt())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "上报日志时间早于统计采集完成时间");
        }
    }
}
