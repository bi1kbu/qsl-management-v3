package com.bi1kbu.qsl.backup;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.telemetry.TelemetryCredentials;
import com.bi1kbu.qsl.telemetry.TelemetrySettings;
import com.bi1kbu.qsl.telemetry.TelemetryModels;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;

/** Only the credential paired with the saved telemetry identity may cross the backup boundary. */
final class TelemetryBackup {
    static final String PATH = "telemetry/identity.json";
    private final ReactiveExtensionClient client;

    TelemetryBackup(ReactiveExtensionClient client) { this.client = client; }

    record Identity(String reference, String siteId, String registrationId, String value) {
        @Override public String toString() { return "TelemetryBackup.Identity[redacted]"; }
    }

    BackupManifest.TelemetryCredentialFile export(Path stage, TelemetrySettings settings) throws IOException {
        if (settings == null) { return null; }
        validateSettings(settings);
        var spec = settings.getSpec();
        var credential = new TelemetryCredentials(client)
            .find(spec.siteId(), spec.registrationId(), spec.credentialRef()).block();
        if (credential == null) { throw invalid("统计身份凭据缺失，不能生成可自动继续的备份"); }
        var path = stage.resolve(PATH);
        Files.createDirectories(path.getParent());
        BackupJson.write(path, new Identity(credential.reference(), credential.siteId(),
            credential.registrationId(), credential.value()));
        return new BackupManifest.TelemetryCredentialFile(PATH, Files.size(path), BackupArchive.sha256(path));
    }

    static void validate(Path stage, BackupManifest.TelemetryCredentialFile entry,
                         TelemetrySettings settings, Set<String> paths) throws IOException {
        if (settings == null) {
            if (entry != null) { throw invalid("统计凭据没有对应的站点身份"); }
            return;
        }
        validateSettings(settings);
        if (entry == null || !PATH.equals(entry.path()) || entry.size() <= 0 || entry.size() > 4096
            || !paths.add(PATH)) { throw invalid("统计身份与凭据必须成组备份"); }
        var path = stage.resolve(PATH);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) != entry.size()
            || !BackupArchive.sha256(path).equals(entry.sha256())) {
            throw invalid("统计身份凭据文件大小或摘要不一致");
        }
        var identity = BackupJson.read(path, Identity.class, 4096);
        var spec = settings.getSpec();
        if (!spec.siteId().equals(identity.siteId()) || !spec.registrationId().equals(identity.registrationId())
            || !spec.credentialRef().equals(identity.reference()) || identity.value() == null
            || !identity.value().matches("[A-Za-z0-9_-]{43}")) {
            throw invalid("统计身份与专用凭据不匹配");
        }
        try { TelemetryCredentials.validateValue(identity.value()); }
        catch (ResponseStatusException invalidCredential) { throw invalid("备份中的统计凭据格式无效"); }
    }

    void restore(Path stage, BackupManifest.TelemetryCredentialFile entry, String jobId) throws IOException {
        if (entry == null) { return; }
        var identity = BackupJson.read(stage.resolve(entry.path()), Identity.class, 4096);
        var existing = client.fetch(Secret.class, identity.reference()).block();
        if (existing != null) {
            // Never take over a host Secret merely because an imported archive names it.
            if (existing.getMetadata().getAnnotations() == null
                || !jobId.equals(existing.getMetadata().getAnnotations().get(BackupRestorer.RESTORE_JOB))) {
                throw invalid("目标已有不属于本恢复任务的统计凭据");
            }
            var credential = new TelemetryCredentials(client)
                .find(identity.siteId(), identity.registrationId(), identity.reference()).block();
            if (credential == null || !identity.value().equals(credential.value())) {
                throw invalid("续办时统计凭据内容已经变化");
            }
            return;
        }
        var secret = new Secret();
        secret.setMetadata(RequestIdentity.metadata(identity.reference()));
        secret.getMetadata().setAnnotations(Map.of(BackupRestorer.RESTORE_JOB, jobId));
        secret.setType(Secret.SECRET_TYPE_OPAQUE);
        secret.setStringData(Map.of("siteId", identity.siteId(), "registrationId", identity.registrationId(),
            "value", identity.value()));
        var saved = client.create(secret).block();
        if (saved == null) { throw invalid("统计凭据恢复未得到确认"); }
        var readback = new TelemetryCredentials(client)
            .find(identity.siteId(), identity.registrationId(), identity.reference()).block();
        if (readback == null || !identity.value().equals(readback.value())) {
            throw invalid("统计凭据恢复后校验失败");
        }
    }

    static void validateSettings(TelemetrySettings settings) {
        var spec = settings.getSpec();
        if (!TelemetrySettings.NAME.equals(settings.getMetadata().getName()) || spec == null
            || !uuid(spec.siteId()) || !uuid(spec.registrationId()) || spec.credentialRef() == null
            || !spec.credentialRef().matches("qsl-telemetry-[0-9a-f-]{36}")
            || !uuid(spec.credentialRef().substring("qsl-telemetry-".length()))
            || spec.revision() < 1 || spec.updatedAt() == null || spec.updatedBy() == null
            || spec.updatedBy().isBlank() || spec.enabled() && !spec.included()
            || !url(spec.receiverUrl()) || !url(spec.siteUrl()) || settings.getRemoteState() == null
            || settings.getLastResult() == null || settings.getLastResult().outcome() == null) {
            throw invalid("统计参与设置缺少有效身份、网址或状态");
        }
        Integer consent = settings.getConsentProtocolVersion();
        if (consent != null && consent != TelemetryModels.PROTOCOL_VERSION) {
            throw invalid("统计授权的协议版本无效");
        }
        var report = settings.getPendingReport();
        if (report != null && settings.getPendingReportTrigger() == null
            || settings.getReportToCancel() != null && !uuid(settings.getReportToCancel())) {
            throw invalid("统计待处理报告或取消记录无效");
        }
        try {
            if (settings.getScheduleTimeZone() == null) { throw new IllegalArgumentException(); }
            java.time.ZoneId.of(settings.getScheduleTimeZone());
            if (spec.enabled() && settings.getNextScheduledAt() == null) { throw new IllegalArgumentException(); }
            if (settings.getLastScheduledDate() != null && !java.time.LocalDate.parse(settings.getLastScheduledDate())
                .toString().equals(settings.getLastScheduledDate())) { throw new IllegalArgumentException(); }
        } catch (IllegalArgumentException | java.time.DateTimeException invalidSchedule) {
            throw invalid("统计调度时区或计划时刻无效");
        }
        if (report != null) { validateReport(report, spec.revision()); }
    }

    static void validateReport(TelemetryModels.Report report, long revision) {
        if (report == null) { throw invalid("统计报告内容缺失"); }
        var counts = report.counts();
        // 旧报告仅供恢复和查阅，不从恢复时的运行环境推断采样版本。
        boolean historical = report.protocolVersion() == 1 && report.pluginVersion() == null;
        if ((!historical && !TelemetryModels.sendable(report)) || !uuid(report.reportId()) || report.revision() != revision || revision < 1
            || report.startedAt() == null || report.completedAt() == null
            || report.completedAt().isBefore(report.startedAt()) || counts == null
            || counts.qsoTotal() < 0 || counts.paperTotal() < 0 || counts.eqslTotal() < 0
            || counts.qsoDeleted() < 0 || counts.qsoDeleted() > counts.qsoTotal()
            || counts.paperDeleted() < 0 || counts.paperDeleted() > counts.paperTotal()
            || counts.paperVoided() < 0 || counts.paperVoided() > counts.paperTotal()
            || counts.eqslVoided() < 0 || counts.eqslVoided() > counts.eqslTotal()) {
            throw invalid("待确认统计报告内容无效或参与版本不匹配");
        }
    }

    static boolean uuid(String value) {
        if (value == null) { return false; }
        try { return UUID.fromString(value).toString().equals(value); }
        catch (IllegalArgumentException invalid) { return false; }
    }

    static boolean url(String value) {
        if (value == null || value.length() > 2048) { return false; }
        try {
            var uri = java.net.URI.create(value);
            return ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) && uri.getHost() != null
                && uri.getUserInfo() == null && uri.getFragment() == null && uri.getQuery() == null;
        } catch (IllegalArgumentException invalid) { return false; }
    }

    private static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
