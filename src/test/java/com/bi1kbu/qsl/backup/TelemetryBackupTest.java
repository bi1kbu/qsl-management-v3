package com.bi1kbu.qsl.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.telemetry.TelemetryCredentials;
import com.bi1kbu.qsl.telemetry.TelemetryModels;
import com.bi1kbu.qsl.telemetry.TelemetrySettings;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;

class TelemetryBackupTest {
    static final String SITE = "a0000000-0000-4000-8000-000000000001";
    static final String REGISTRATION = "b0000000-0000-4000-8000-000000000001";
    static final String REFERENCE = "qsl-telemetry-c0000000-0000-4000-8000-000000000001";
    static final String TOKEN = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
    @TempDir Path stage;
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);

    static TelemetrySettings settings() {
        var value = new TelemetrySettings();
        value.setMetadata(RequestIdentity.metadata(TelemetrySettings.NAME));
        value.setSpec(new TelemetrySettings.Spec(SITE, REGISTRATION, REFERENCE, "https://bi1kbu.com",
            "https://station.example.test", true, true, 1, "admin", Instant.EPOCH));
        value.setScheduleTimeZone("UTC");
        value.setNextScheduledAt(Instant.parse("2026-12-08T00:00:00Z"));
        value.setLastScheduledDate("2026-12-07");
        value.setPendingReportTrigger(com.bi1kbu.qsl.telemetry.TelemetryReportLog.Trigger.AUTOMATIC);
        value.setPendingReport(new TelemetryModels.Report(1, "d0000000-0000-4000-8000-000000000001", 1,
            Instant.EPOCH, Instant.EPOCH, new TelemetryModels.Counts(100, 5, 5, 3, 4, 7, 2), null));
        return value;
    }

    static BackupManifest.TelemetryCredentialFile credential(Path stage) throws Exception {
        Files.createDirectories(stage.resolve("telemetry"));
        var path = stage.resolve(TelemetryBackup.PATH);
        BackupJson.write(path, new TelemetryBackup.Identity(REFERENCE, SITE, REGISTRATION, TOKEN));
        return new BackupManifest.TelemetryCredentialFile(TelemetryBackup.PATH, Files.size(path), BackupArchive.sha256(path));
    }

    static com.bi1kbu.qsl.telemetry.TelemetryReportLog log() {
        var log = new com.bi1kbu.qsl.telemetry.TelemetryReportLog();
        String id = settings().getPendingReport().reportId();
        log.setMetadata(RequestIdentity.metadata(id));
        log.setSpec(new com.bi1kbu.qsl.telemetry.TelemetryReportLog.Spec(SITE, "https://bi1kbu.com",
            "https://station.example.test", settings().getPendingReport(),
            com.bi1kbu.qsl.telemetry.TelemetryReportLog.Trigger.AUTOMATIC, Instant.EPOCH));
        log.setAttemptCount(1);
        log.setLastAttemptAt(Instant.EPOCH);
        log.setNextRetryAt(Instant.EPOCH.plusSeconds(60));
        log.setMessage("等待接收端确认");
        return log;
    }

    @Test
    void reportHistoryRoundtripsWithoutTurningUncertainAttemptIntoSuccess() throws Exception {
        var log = log();
        TelemetryLogBackupValidation.validate(log);
        BackupJson.write(stage.resolve("log.json"), log);
        var restored = BackupJson.read(stage.resolve("log.json"), com.bi1kbu.qsl.telemetry.TelemetryReportLog.class);
        assertThat(restored.getSpec()).isEqualTo(log.getSpec());
        assertThat(restored.getOutcome()).isEqualTo(TelemetryModels.Outcome.UNKNOWN);
        assertThat(restored.getFinishedAt()).isNull();
        assertThat(restored.getAttemptCount()).isEqualTo(1);
        assertThat(restored.getNextRetryAt()).isEqualTo(log.getNextRetryAt());
        assertThat(restored.getLastAttemptAt()).isEqualTo(log.getLastAttemptAt());
        restored.setOutcome(TelemetryModels.Outcome.SUCCEEDED);
        assertThatThrownBy(() -> TelemetryLogBackupValidation.validate(restored)).hasMessageContaining("执行结果");
        restored.setNextRetryAt(null);
        restored.setFinishedAt(Instant.EPOCH.plusSeconds(1));
        TelemetryLogBackupValidation.validate(restored);
    }

    private static Secret secret() {
        var secret = new Secret();
        secret.setMetadata(RequestIdentity.metadata(REFERENCE));
        secret.setType(Secret.SECRET_TYPE_OPAQUE);
        secret.setStringData(Map.of("siteId", SITE, "registrationId", REGISTRATION, "value", TOKEN));
        return secret;
    }

    @Test
    void exportsOnlyDedicatedCredentialAndPreservesImmutablePendingReport() throws Exception {
        when(client.fetch(Secret.class, REFERENCE)).thenReturn(Mono.just(secret()));
        var settings = settings();
        var entry = new TelemetryBackup(client).export(stage, settings);
        var paths = new HashSet<String>();
        TelemetryBackup.validate(stage, entry, settings, paths);
        assertThat(paths).containsExactly(TelemetryBackup.PATH);
        var identity = BackupJson.read(stage.resolve(entry.path()), TelemetryBackup.Identity.class);
        assertThat(identity.value()).isEqualTo(TOKEN);
        assertThat(identity.toString()).doesNotContain(TOKEN);
        BackupJson.write(stage.resolve("settings.json"), settings);
        assertThat(Files.readString(stage.resolve("settings.json"))).doesNotContain(TOKEN);
        var restored = BackupJson.read(stage.resolve("settings.json"), TelemetrySettings.class);
        assertThat(restored.getSpec()).isEqualTo(settings.getSpec());
        assertThat(restored.getPendingReport()).isEqualTo(settings.getPendingReport());
        assertThat(restored.getScheduleTimeZone()).isEqualTo(settings.getScheduleTimeZone());
        assertThat(restored.getNextScheduledAt()).isEqualTo(settings.getNextScheduledAt());
        assertThat(restored.getLastScheduledDate()).isEqualTo(settings.getLastScheduledDate());
        assertThat(restored.getPendingReportTrigger()).isEqualTo(settings.getPendingReportTrigger());
    }

    @Test
    void restorePreservesSamplingVersionAndValidatesConsentWithoutUpgradingHistoricalReports() throws Exception {
        var settings = settings();
        var old = settings.getPendingReport();
        TelemetryBackup.validateSettings(settings);
        assertThat(settings.requiresConsent()).isTrue();
        assertThat(old.pluginVersion()).isNull();
        settings.setConsentProtocolVersion(2);
        settings.setPendingReport(new TelemetryModels.Report(2, old.reportId(), 1, old.startedAt(),
            old.completedAt(), old.counts(), "2.3.37"));
        TelemetryBackup.validateSettings(settings);
        BackupJson.write(stage.resolve("settings.json"), settings);
        var restored = BackupJson.read(stage.resolve("settings.json"), TelemetrySettings.class);
        assertThat(restored.getConsentProtocolVersion()).isEqualTo(2);
        assertThat(restored.getPendingReport().pluginVersion()).isEqualTo("2.3.37");
        restored.setConsentProtocolVersion(3);
        assertThatThrownBy(() -> TelemetryBackup.validateSettings(restored)).hasMessageContaining("协议版本");
        settings.setPendingReport(new TelemetryModels.Report(2, old.reportId(), 1, old.startedAt(),
            old.completedAt(), old.counts(), null));
        assertThatThrownBy(() -> TelemetryBackup.validateSettings(settings)).hasMessageContaining("报告内容无效");
    }

    @Test
    void acceptsOldArchiveWithoutTelemetryAndRejectsUnpairedIdentity() throws Exception {
        TelemetryBackup.validate(stage, null, null, new HashSet<>());
        assertThatThrownBy(() -> TelemetryBackup.validate(stage, null, settings(), new HashSet<>()))
            .hasMessageContaining("成组");
        var entry = credential(stage);
        assertThatThrownBy(() -> TelemetryBackup.validate(stage, entry, null, new HashSet<>()))
            .hasMessageContaining("没有对应");
    }

    @Test
    void rejectsTamperingMismatchedCredentialAndInvalidCounts() throws Exception {
        var entry = credential(stage);
        Files.writeString(stage.resolve(TelemetryBackup.PATH), "{}");
        assertThatThrownBy(() -> TelemetryBackup.validate(stage, entry, settings(), new HashSet<>()))
            .hasMessageContaining("摘要");
        Files.delete(stage.resolve(TelemetryBackup.PATH));
        var matchedEntry = credential(stage);
        var wrong = settings();
        var spec = wrong.getSpec();
        wrong.setSpec(new TelemetrySettings.Spec("a0000000-0000-4000-8000-000000000002", spec.registrationId(),
            spec.credentialRef(), spec.receiverUrl(), spec.siteUrl(), true, true, 1, "admin", Instant.EPOCH));
        var validEntry = matchedEntry;
        assertThatThrownBy(() -> TelemetryBackup.validate(stage, validEntry, wrong, new HashSet<>()))
            .hasMessageContaining("不匹配");
        var invalid = settings();
        var report = invalid.getPendingReport();
        invalid.setPendingReport(new TelemetryModels.Report(1, report.reportId(), 1, Instant.EPOCH, Instant.EPOCH,
            new TelemetryModels.Counts(1, 2, 0, 0, 0, 0, 0), null));
        assertThatThrownBy(() -> TelemetryBackup.validateSettings(invalid)).hasMessageContaining("报告内容无效");
    }

    @Test
    void refusesExportWhenCredentialIsMissingOrBelongsToOtherIdentity() {
        when(client.fetch(Secret.class, REFERENCE)).thenReturn(Mono.empty());
        assertThatThrownBy(() -> new TelemetryBackup(client).export(stage, settings())).hasMessageContaining("凭据不存在");
        var wrong = secret();
        wrong.setStringData(Map.of("siteId", "different-site", "registrationId", REGISTRATION, "value", TOKEN));
        when(client.fetch(Secret.class, REFERENCE)).thenReturn(Mono.just(wrong));
        assertThatThrownBy(() -> new TelemetryBackup(client).export(stage, settings())).hasMessageContaining("不匹配");
    }

    @Test
    void restoresIntoSecretAndOnlyResumesOwnExactCredential() throws Exception {
        var entry = credential(stage);
        final Secret[] saved = {null};
        when(client.fetch(Secret.class, REFERENCE)).thenAnswer(call -> Mono.justOrEmpty(saved[0]));
        when(client.create(any(Secret.class))).thenAnswer(call -> { saved[0] = call.getArgument(0); return Mono.just(saved[0]); });
        var backup = new TelemetryBackup(client);
        backup.restore(stage, entry, "restore-one");
        backup.restore(stage, entry, "restore-one");
        verify(client).create(any(Secret.class));
        assertThat(new TelemetryCredentials(client).find(SITE, REGISTRATION, REFERENCE).block().value()).isEqualTo(TOKEN);
        assertThatThrownBy(() -> backup.restore(stage, entry, "restore-two")).hasMessageContaining("不属于本恢复任务");
    }

    @Test
    void doesNotOverwriteExistingHostSecretEvenWithMatchingContent() throws Exception {
        var entry = credential(stage);
        when(client.fetch(Secret.class, REFERENCE)).thenReturn(Mono.just(secret()));
        assertThatThrownBy(() -> new TelemetryBackup(client).restore(stage, entry, "restore-one"))
            .hasMessageContaining("不属于本恢复任务");
        verify(client, never()).update(any(Secret.class));
    }
}
