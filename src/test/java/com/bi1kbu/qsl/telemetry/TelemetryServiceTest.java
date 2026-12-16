package com.bi1kbu.qsl.telemetry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;
import run.halo.app.infra.ExternalUrlSupplier;
import tools.jackson.databind.json.JsonMapper;

class TelemetryServiceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-07T12:00:00Z");
    private static final String SITE = "https://site.example";
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final AccessControl access = mock(AccessControl.class);
    private final TelemetryCounts counts = mock(TelemetryCounts.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final ExternalUrlSupplier urls = mock(ExternalUrlSupplier.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final TelemetryOperations operations = new TelemetryOperations(maintenance);
    private final FakeReceiver receiver = new FakeReceiver();
    private final Actor admin = new Actor("admin", true, true, true);
    private final Map<String, Secret> secrets = new HashMap<>();
    private final Map<String, TelemetryReportLog> logs = new HashMap<>();
    private final MutableClock clock = new MutableClock();
    private final AtomicReference<ZoneId> zone = new AtomicReference<>(ZoneOffset.UTC);
    private final TelemetryService service = new TelemetryService(client, access, operations,
        new TelemetryCredentials(client), receiver, counts, audit, urls, maintenance,
        new TelemetryLogService(client, access, operations), clock, zone::get);
    private TelemetrySettings stored;
    private boolean failStorage;
    private boolean failLog;

    @BeforeEach void setup() throws Exception {
        operations.indexesReady();
        when(access.requireSuperuser(admin)).thenReturn(Mono.just(admin));
        when(urls.getRaw()).thenReturn(URI.create(SITE + "/").toURL());
        when(counts.collect(anyString())).thenAnswer(call -> Mono.fromSupplier(() -> new TelemetryModels.Preview(
            SITE, clock.instant(), clock.instant(), new TelemetryModels.Counts(100, 5, 40, 3, 8, 20, 2), "3.0.47")));
        when(audit.append(any())).thenReturn(Mono.empty());
        when(client.fetch(TelemetrySettings.class, TelemetrySettings.NAME)).thenAnswer(call ->
            Mono.defer(() -> Mono.justOrEmpty(stored).map(TelemetryServiceTest::copy)));
        when(client.create(any(TelemetrySettings.class))).thenAnswer(call -> persist(call.getArgument(0)));
        when(client.update(any(TelemetrySettings.class))).thenAnswer(call -> persist(call.getArgument(0)));
        when(client.create(any(Secret.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            Secret value = call.getArgument(0); secrets.put(value.getMetadata().getName(), value); return value;
        }));
        when(client.fetch(eq(Secret.class), anyString())).thenAnswer(call -> Mono.defer(() ->
            Mono.justOrEmpty(secrets.get(call.getArgument(1)))));
        when(client.create(any(TelemetryReportLog.class))).thenAnswer(call -> persistLog(call.getArgument(0)));
        when(client.update(any(TelemetryReportLog.class))).thenAnswer(call -> persistLog(call.getArgument(0)));
        when(client.fetch(eq(TelemetryReportLog.class), anyString())).thenAnswer(call -> Mono.defer(() ->
            Mono.justOrEmpty(logs.get(call.getArgument(1))).map(TelemetryServiceTest::copyLog)));
        when(client.listBy(eq(TelemetryReportLog.class), any(ListOptions.class), any(PageRequest.class)))
            .thenAnswer(call -> Mono.fromSupplier(() -> {
                var queued = queued();
                return new ListResult<>(1, 1, queued.size(), queued.stream().limit(1).toList());
            }));
        when(client.listAll(eq(TelemetryReportLog.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.defer(() -> Flux.fromIterable(queued())));
    }

    private List<TelemetryReportLog> queued() {
        return logs.values().stream().filter(log -> log.getAttemptCount() == 0 && log.getOutcome() == TelemetryModels.Outcome.UNKNOWN)
            .sorted(Comparator.comparing((TelemetryReportLog log) -> log.getSpec().createdAt())
                .thenComparing(log -> log.getMetadata().getName())).map(TelemetryServiceTest::copyLog).toList();
    }
    private TelemetryModels.View startup() {
        service.schedulingStarted(); service.automatic().block(); return service.get(admin).block();
    }
    private void midnight() { clock.now = stored.getNextScheduledAt(); service.automatic().block(); }

    @Test void disabledReadPreviewAndStartupNeverRegisterOrReport() {
        assertThat(service.get(admin).block().enabled()).isFalse();
        var preview = service.preview(admin).block();
        assertThat(preview.counts().qsoTotal()).isEqualTo(100);
        var report = JSON.readValue(preview.requestBody(), TelemetryModels.Report.class);
        assertThat(report.revision()).isEqualTo(1);
        assertThat(java.util.UUID.fromString(report.reportId()).toString()).isEqualTo(report.reportId());
        assertThat(report.counts()).isEqualTo(preview.counts());
        assertThat(report.startedAt()).isEqualTo(preview.startedAt());
        assertThat(report.completedAt()).isEqualTo(preview.completedAt());
        assertThat(report.pluginVersion()).isEqualTo(preview.pluginVersion());
        assertThat(preview.requestBody()).isEqualTo(TelemetryReportBody.encode(report))
            .doesNotContain(SITE, "X-QSL-Telemetry-Key", "registrationId", "siteId", "receiverUrl");
        assertThat(logs).isEmpty();
        startup(); assertThat(stored).isNull(); assertThat(secrets).isEmpty(); assertThat(receiver.requests).isEmpty();
    }

    @Test void previewUsesTheApplicableRevisionWithoutSavingOrContactingTheReceiver() {
        join();
        receiver.requests.clear();
        var before = version();
        var active = service.preview(admin).block();
        var report = JSON.readValue(active.requestBody(), TelemetryModels.Report.class);
        assertThat(report.revision()).isEqualTo(stored.getSpec().revision());
        assertThat(version()).isEqualTo(before);
        assertThat(receiver.requests).isEmpty();
        participation(false, false);
        receiver.requests.clear();
        var stopped = service.preview(admin).block();
        var example = JSON.readValue(stopped.requestBody(), TelemetryModels.Report.class);
        assertThat(example.revision()).isEqualTo(stored.getSpec().revision() + 1);
        assertThat(example.reportId()).isNotEqualTo(report.reportId());
        assertThat(receiver.requests).isEmpty();
        assertThat(logs).isEmpty();
        assertThat(stored.getSpec().enabled()).isFalse();
    }

    @Test void initialParticipationMustMatchTheAddressExplicitlyConfirmedByTheAdministrator() {
        for (String address : new String[] {null, "", "https://stale.example"}) {
            assertThatThrownBy(() -> service.participate(admin, new TelemetryModels.ParticipationInput(
                0L, true, true, address, 2L)).block()).hasMessageContaining("明确确认当前网址");
        }
        assertThat(stored).isNull();
        assertThat(secrets).isEmpty();
        assertThat(receiver.requests).isEmpty();
    }

    @Test void changeBetweenConfirmationAndDispatchKeepsOnlyTheConfirmedAddressAndPreventsTraffic() throws Exception {
        when(urls.getRaw()).thenReturn(URI.create(SITE).toURL(), URI.create("https://moved.example").toURL());
        var saved = service.participate(admin, new TelemetryModels.ParticipationInput(
            0L, true, true, SITE, 2L)).block();
        assertThat(saved.siteUrl()).isEqualTo(SITE);
        assertThat(saved.urlChanged()).isTrue();
        assertThat(saved.lastResult().outcome()).isEqualTo(TelemetryModels.Outcome.PAUSED);
        assertThat(receiver.requests).isEmpty();
    }

    @Test void oldConsentBlocksSamplingRetryAndTrafficUntilRenewedButAllowsExit() {
        join();
        stored.setConsentProtocolVersion(null);
        stored.setParticipationPending(true);
        receiver.requests.clear();
        assertThat(startup().nextScheduledAt()).isNull();
        midnight();
        assertThatThrownBy(() -> service.retry(admin, version()).block()).hasMessageContaining("重新同意");
        assertThatThrownBy(() -> service.participate(admin, new TelemetryModels.ParticipationInput(
            version().version(), true, true, SITE, null)).block()).hasMessageContaining("明确同意");
        assertThat(receiver.requests).isEmpty();
        assertThat(logs).isEmpty();
        verify(counts, org.mockito.Mockito.never()).collect(anyString());
        assertThat(service.participate(admin, new TelemetryModels.ParticipationInput(
            version().version(), false, false, null, null)).block().enabled()).isFalse();
        assertThat(stored.getConsentProtocolVersion()).isNull();
        assertThat(receiver.requests).isNotEmpty();
    }

    @Test void explicitRenewalKeepsIdentityAndOnlySendsNewlySampledVersionedReports() {
        join();
        String site = stored.getSpec().siteId();
        stored.setConsentProtocolVersion(null);
        startup();
        join();
        assertThat(stored.getSpec().siteId()).isEqualTo(site);
        assertThat(stored.getConsentProtocolVersion()).isEqualTo(2);
        assertThat(receiver.reports).isEmpty();
        midnight();
        assertThat(receiver.reports).singleElement().satisfies(report -> {
            assertThat(report.protocolVersion()).isEqualTo(2);
            assertThat(report.pluginVersion()).isEqualTo("3.0.47");
        });
    }

    @Test void firstEnableRegistersButWaitsForNextServerMidnightToSample() {
        join(); service.automatic().block(); assertThat(receiver.reports).isEmpty();
        assertThat(stored.getNextScheduledAt()).isEqualTo(Instant.parse("2026-12-08T00:00:00Z"));
        clock.now = stored.getNextScheduledAt().minusSeconds(1); service.automatic().block(); assertThat(receiver.reports).isEmpty();
        clock.advance(3); service.automatic().block();
        assertThat(receiver.reports).hasSize(1); assertThat(stored.getLastScheduledDate()).isEqualTo("2026-12-08");
        assertThat(logs.values()).singleElement().satisfies(log -> assertThat(log.getSpec().trigger()).isEqualTo(TelemetryReportLog.Trigger.AUTOMATIC));
        service.automatic().block(); assertThat(receiver.reports).hasSize(1);
    }

    @Test void missedDailyMidnightIsSkippedButStartupStillAddsOneExtraReport() {
        join(); clock.now = Instant.parse("2026-12-10T12:00:00Z"); startup();
        assertThat(receiver.reports).hasSize(1);
        assertThat(logs.values()).singleElement().satisfies(log -> assertThat(log.getSpec().trigger()).isEqualTo(TelemetryReportLog.Trigger.STARTUP));
        assertThat(stored.getLastScheduledDate()).isNull();
        assertThat(stored.getNextScheduledAt()).isEqualTo(Instant.parse("2026-12-11T00:00:00Z"));
        service.automatic().block(); assertThat(receiver.reports).hasSize(1);
    }

    @Test void startBeforeMidnightDoesNotSkipDailyTickWhichArrivesSecondsLater() {
        join(); clock.now = stored.getNextScheduledAt().minusSeconds(2); service.schedulingStarted();
        clock.advance(5); service.automatic().block(); service.automatic().block();
        assertThat(logs.values()).extracting(log -> log.getSpec().trigger())
            .containsExactlyInAnyOrder(TelemetryReportLog.Trigger.STARTUP, TelemetryReportLog.Trigger.AUTOMATIC);
    }

    @Test void maintenanceAcrossMidnightSkipsDailySample() {
        join(); clock.now = stored.getNextScheduledAt().minusSeconds(5);
        maintenance.begin("test").block(); service.automatic().block(); clock.advance(15);
        maintenance.finish("test"); service.automatic().block();
        assertThat(receiver.reports).isEmpty(); assertThat(stored.getLastScheduledDate()).isNull();
        assertThat(stored.getNextScheduledAt()).isEqualTo(Instant.parse("2026-12-09T00:00:00Z"));
    }

    @Test void timezoneChangeRecomputesFutureMidnightWithoutBackfill() {
        join(); zone.set(ZoneId.of("Asia/Shanghai")); service.automatic().block();
        assertThat(stored.getScheduleTimeZone()).isEqualTo("Asia/Shanghai");
        assertThat(stored.getNextScheduledAt()).isEqualTo(Instant.parse("2026-12-07T16:00:00Z"));
        assertThat(receiver.reports).isEmpty();
    }

    @Test void joiningBeforeTheFirstSchedulerTickDoesNotRetroactivelyTriggerStartup() {
        service.schedulingStarted(); join(); service.automatic().block();
        assertThat(receiver.reports).isEmpty(); assertThat(logs).isEmpty();
        startup(); assertThat(receiver.reports).hasSize(1);
    }

    @Test void switchingMajorVersionsKeepsTheOriginalVersionOnAnInFlightRetry() {
        join();
        var siteId = stored.getSpec().siteId();
        var original = new TelemetryModels.Preview(SITE, clock.instant(), clock.instant(),
            new TelemetryModels.Counts(5, 0, 3, 0, 0, 0, 0), "2.3.37");
        when(counts.collect(anyString())).thenReturn(Mono.just(original));
        receiver.loseReportReply = true;
        startup();
        var first = receiver.reports.getFirst();
        when(counts.collect(anyString())).thenReturn(Mono.just(new TelemetryModels.Preview(
            SITE, clock.instant(), clock.instant(), original.counts(), "3.0.47")));
        startup();
        clock.advance(60);
        service.automatic().block();
        service.automatic().block();
        assertThat(stored.getSpec().siteId()).isEqualTo(siteId);
        assertThat(receiver.reports).hasSize(3);
        assertThat(receiver.reports.get(1)).isEqualTo(first);
        assertThat(first.pluginVersion()).isEqualTo("2.3.37");
        assertThat(receiver.reports.getLast().pluginVersion()).isEqualTo("3.0.47");
    }

    @Test void eachPluginStartupCreatesExactlyOneExtraReportEvenAfterDailySucceeded() {
        join(); midnight(); startup(); service.automatic().block(); startup();
        assertThat(receiver.reports).hasSize(3); assertThat(logs).hasSize(3);
        assertThat(logs.values()).filteredOn(log -> log.getSpec().trigger() == TelemetryReportLog.Trigger.STARTUP).hasSize(2);
    }

    @Test void identityIsSavedBeforeRegistrationAndLostReplyUsesSameCredential() {
        receiver.loseParticipationReply = true; var joined = join();
        assertThat(joined.participationPending()).isTrue(); var identity = stored.getSpec();
        assertThat(service.retry(admin, version()).block().participationPending()).isFalse();
        assertThat(stored.getSpec().siteId()).isEqualTo(identity.siteId()); assertThat(secrets).hasSize(1);
        assertThat(receiver.requests).containsExactly("GET", "PUT", "GET");
    }

    @Test void failedLocalIdentitySaveNeverRegistersRemotely() {
        failStorage = true; assertThatThrownBy(this::join).isInstanceOf(ResponseStatusException.class);
        assertThat(receiver.requests).isEmpty();
    }

    @Test void retryUsesOneLogAndImmutablePayloadWithNoManualRetryBypass() {
        join(); receiver.loseReportReply = true; var failed = startup();
        assertThat(failed.lastResult().outcome()).isEqualTo(TelemetryModels.Outcome.FAILED);
        assertThat(failed.pendingReportNextRetryAt()).isEqualTo(NOW.plusSeconds(60));
        var report = stored.getPendingReport();
        assertThatThrownBy(() -> service.retry(admin, version()).block()).isInstanceOf(ResponseStatusException.class);
        clock.advance(59); service.automatic().block(); assertThat(receiver.reports).hasSize(1);
        clock.advance(1); service.automatic().block();
        assertThat(receiver.reports).containsExactly(report, report); assertThat(logs).hasSize(1);
        var detail = new TelemetryLogService(client, access, operations).get(admin, report.reportId()).block();
        assertThat(detail.requestBody()).isEqualTo(TelemetryReportBody.encode(receiver.reports.getFirst()))
            .isEqualTo(TelemetryReportBody.encode(receiver.reports.getLast()));
        var log = logs.get(report.reportId()); assertThat(log.getAttemptCount()).isEqualTo(2);
        assertThat(log.getOutcome()).isEqualTo(TelemetryModels.Outcome.SUCCEEDED); assertThat(log.getNextRetryAt()).isNull();
        assertThat(stored.getPendingReport()).isNull();
    }

    @Test void failuresUseSixtyThenOneEightyThenSixHundredSecondsAndNeverAFifthAttempt() {
        join(); receiver.alwaysFailReports = true; receiver.failureElapsedSeconds = 15; startup();
        var report = stored.getPendingReport(); assertThat(logs.get(report.reportId()).getNextRetryAt()).isEqualTo(NOW.plusSeconds(75));
        long[] delays = {60, 180, 600};
        for (int i = 0; i < delays.length; i++) {
            clock.advance(delays[i] - 1); service.automatic().block(); assertThat(receiver.reports).hasSize(i + 1);
            clock.advance(1); service.automatic().block(); assertThat(receiver.reports).hasSize(i + 2);
        }
        assertThat(receiver.reports).containsOnly(report); assertThat(logs).hasSize(1);
        var log = logs.get(report.reportId()); assertThat(log.getAttemptCount()).isEqualTo(4);
        assertThat(log.getOutcome()).isEqualTo(TelemetryModels.Outcome.FAILED); assertThat(log.getNextRetryAt()).isNull();
        assertThat(log.getFinishedAt()).isEqualTo(clock.instant()); assertThat(stored.getPendingReport()).isNull();
        clock.advance(3600); service.automatic().block(); assertThat(receiver.reports).hasSize(4);
    }

    @Test void startupDuringWaitingRetryQueuesItsOwnSnapshotWithoutResettingOldBudget() {
        join(); receiver.loseReportReply = true; startup(); var original = stored.getPendingReport();
        var due = logs.get(original.reportId()).getNextRetryAt();
        clock.advance(10); startup();
        assertThat(receiver.reports).hasSize(1); assertThat(logs).hasSize(2);
        assertThat(stored.getPendingReport()).isEqualTo(original); assertThat(logs.get(original.reportId()).getNextRetryAt()).isEqualTo(due);
        assertThat(queued()).hasSize(1); var queuedId = queued().getFirst().getSpec().report().reportId();
        clock.now = due; service.automatic().block(); service.automatic().block();
        assertThat(receiver.reports).hasSize(3);
        assertThat(receiver.reports.getLast().reportId()).isEqualTo(queuedId);
        assertThat(logs.get(original.reportId()).getAttemptCount()).isEqualTo(2);
        assertThat(logs.get(queuedId).getAttemptCount()).isEqualTo(1);
    }

    @Test void aRestartRetainsRetryDeadlineAndQueueWhileAddingOneExtraStartupReport() {
        join(); receiver.loseReportReply = true; startup(); var report = stored.getPendingReport();
        operations.indexesStopped(); operations.indexesReady(); clock.advance(59); startup();
        assertThat(receiver.reports).hasSize(1); clock.advance(1); service.automatic().block();
        assertThat(receiver.reports).containsExactly(report, report);
        assertThat(logs.get(report.reportId()).getAttemptCount()).isEqualTo(2); assertThat(queued()).hasSize(1);
    }

    @Test void fourthInFlightAttemptInterruptedByRestartCannotBecomeAFifth() {
        join(); receiver.alwaysFailReports = true; startup();
        clock.advance(60); service.automatic().block(); clock.advance(180); service.automatic().block();
        receiver.holdReport = Sinks.one(); clock.advance(600); var last = service.automatic().toFuture();
        var report = stored.getPendingReport(); assertThat(logs.get(report.reportId()).getAttemptCount()).isEqualTo(4);
        operations.indexesStopped(); operations.indexesReady(); receiver.holdReport.tryEmitError(new IllegalStateException("stopped"));
        assertThatThrownBy(last::join).isInstanceOf(RuntimeException.class); receiver.holdReport = null;
        service.automatic().block(); assertThat(receiver.reports).hasSize(4);
        assertThat(logs.get(report.reportId()).getOutcome()).isEqualTo(TelemetryModels.Outcome.FAILED);
        assertThat(stored.getPendingReport()).isNull();
    }

    @Test void stopCancelsActiveRetryAndQueuedStartupReports() {
        join(); receiver.loseReportReply = true; startup(); startup();
        assertThat(logs).hasSize(2); participation(false, false);
        assertThat(stored.getPendingReport()).isNull(); assertThat(queued()).isEmpty();
        assertThat(logs.values()).allSatisfy(log -> {
            assertThat(log.getOutcome()).isEqualTo(TelemetryModels.Outcome.CANCELLED); assertThat(log.getNextRetryAt()).isNull();
        });
        clock.advance(60); service.automatic().block(); assertThat(receiver.reports).hasSize(1);
        participation(true, true); startup(); assertThat(receiver.reports).hasSize(2);
    }

    @Test void failedCancellationWriteLeavesLocalStopAndDurableCleanupIntent() {
        join(); receiver.loseReportReply = true; startup(); var report = stored.getPendingReport(); failLog = true;
        assertThatThrownBy(() -> participation(false, false)).isInstanceOf(RuntimeException.class);
        assertThat(stored.getSpec().enabled()).isFalse(); assertThat(stored.getReportToCancel()).isEqualTo(report.reportId());
        assertThat(stored.getCancelQueuedReports()).isTrue();
        failLog = false; service.retryAudit(admin, version()).block();
        assertThat(stored.getReportToCancel()).isNull(); assertThat(stored.getCancelQueuedReports()).isFalse();
        assertThat(logs.get(report.reportId()).getOutcome()).isEqualTo(TelemetryModels.Outcome.CANCELLED);
    }

    @Test void invalidExternalUrlCannotRegisterOrDiscloseQueryParameters() throws Exception {
        when(urls.getRaw()).thenReturn(URI.create(SITE + "/?private=value").toURL());
        assertThat(service.get(admin).block().currentSiteUrl()).isEmpty();
        assertThatThrownBy(this::join).isInstanceOf(ResponseStatusException.class);
        assertThat(receiver.requests).isEmpty(); assertThat(secrets).isEmpty();
    }

    @Test void urlChangeCancelsRetryAndRequiresExplicitConfirmation() throws Exception {
        join(); receiver.loseReportReply = true; startup(); var report = stored.getPendingReport();
        when(urls.getRaw()).thenReturn(URI.create("https://moved.example").toURL()); service.automatic().block();
        assertThat(logs.get(report.reportId()).getOutcome()).isEqualTo(TelemetryModels.Outcome.CANCELLED);
        assertThat(service.get(admin).block().urlChanged()).isTrue();
        assertThatThrownBy(() -> service.participate(admin, new TelemetryModels.ParticipationInput(version().version(), true, true, null, 2L)).block())
            .isInstanceOf(ResponseStatusException.class);
        assertThat(service.participate(admin, new TelemetryModels.ParticipationInput(version().version(), true, true, "https://moved.example", 2L)).block().urlChanged()).isFalse();
    }

    @Test void lateSuccessCompletesHistoryButCannotUndoNewerLocalExit() {
        join(); receiver.holdReport = Sinks.one(); service.schedulingStarted(); var task = service.automatic().toFuture();
        var report = receiver.reports.getFirst(); participation(false, false);
        receiver.holdReport.tryEmitValue(new TelemetryModels.Receipt(stored.getSpec().siteId(), report.reportId(), report.revision(), true)); task.join();
        assertThat(stored.getSpec().enabled()).isFalse(); assertThat(stored.getPendingReport()).isNull();
        assertThat(logs.get(report.reportId()).getOutcome()).isEqualTo(TelemetryModels.Outcome.SUCCEEDED);
        assertThat(logs.get(report.reportId()).getNextRetryAt()).isNull();
    }

    @Test void lateFailureAfterExitCannotScheduleAnyRetry() {
        join(); receiver.holdReport = Sinks.one(); service.schedulingStarted(); var task = service.automatic().toFuture();
        var report = receiver.reports.getFirst(); participation(false, false);
        receiver.holdReport.tryEmitError(new IllegalStateException("late failure")); task.join();
        assertThat(logs.get(report.reportId()).getOutcome()).isEqualTo(TelemetryModels.Outcome.CANCELLED);
        assertThat(logs.get(report.reportId()).getNextRetryAt()).isNull();
    }

    @Test void oldEnabledBackupCannotQueueOrSendAStartupReportAfterRemoteExit() {
        join(); var backup = copy(stored); participation(false, false); stored = backup;
        startup(); assertThat(stored.getSpec().enabled()).isFalse(); assertThat(stored.getSpec().included()).isFalse();
        assertThat(logs).isEmpty(); assertThat(receiver.reports).isEmpty();
    }

    @Test void restoredPendingRegistrationCannotRecreateMissingRemoteWithoutExplicitConsent() {
        receiver.loseParticipationReply = true; join(); stored.setRestoredIdentity(true); receiver.remote = null;
        int before = receiver.requests.size(); service.retry(admin, version()).block();
        assertThat(receiver.requests.subList(before, receiver.requests.size())).containsExactly("GET"); assertThat(receiver.remote).isNull();
        assertThat(participation(true, true).remoteState()).isEqualTo(TelemetryModels.RemoteState.ENABLED);
    }

    @Test void remoteUrlChangeCannotMakeOldDeploymentSendUnderNewLocation() {
        join(); var old = receiver.remote;
        receiver.remote = new TelemetryModels.RemoteStatus(old.siteId(), old.registrationId(), old.revision() + 1, "https://moved.example", true, true);
        startup(); assertThat(service.get(admin).block().urlChanged()).isTrue(); assertThat(receiver.reports).isEmpty(); assertThat(logs).isEmpty();
    }

    @Test void retainedAndExcludedExitsRemainDifferentAndOnlyExplicitRejoinCanReinclude() {
        join(); startup(); assertThat(participation(false, true).remoteState()).isEqualTo(TelemetryModels.RemoteState.STOPPED);
        assertThat(participation(false, false).remoteState()).isEqualTo(TelemetryModels.RemoteState.EXCLUDED);
        assertThatThrownBy(() -> participation(false, true)).isInstanceOf(ResponseStatusException.class);
        assertThat(participation(true, true).remoteState()).isEqualTo(TelemetryModels.RemoteState.ENABLED);
    }

    @Test void newerStoppedButIncludedDecisionStillNeedsExplicitExclusionWithoutRejoining() {
        join();
        var old = stored.getSpec();
        receiver.remote = new TelemetryModels.RemoteStatus(old.siteId(), old.registrationId(), old.revision() + 2,
            old.siteUrl(), false, true);
        receiver.requests.clear();
        var paused = participation(false, false);
        assertThat(paused.enabled()).isFalse();
        assertThat(paused.included()).isFalse();
        assertThat(paused.participationPending()).isTrue();
        assertThat(paused.remoteState()).isEqualTo(TelemetryModels.RemoteState.STOPPED);
        assertThat(paused.lastResult().outcome()).isEqualTo(TelemetryModels.Outcome.PAUSED);
        assertThat(receiver.requests).containsExactly("GET");
        var excluded = participation(false, false);
        assertThat(excluded.remoteState()).isEqualTo(TelemetryModels.RemoteState.EXCLUDED);
        assertThat(excluded.participationPending()).isFalse();
        assertThat(receiver.requests).containsExactly("GET", "GET", "PUT");
        assertThat(receiver.remote.enabled()).isFalse();
        assertThat(receiver.remote.included()).isFalse();
    }

    @Test void staleStopStaysVisibleUntilAnExplicitNewDecision() {
        join(); var old = stored.getSpec();
        stored.setSpec(new TelemetrySettings.Spec(old.siteId(), old.registrationId(), old.credentialRef(), old.receiverUrl(), old.siteUrl(),
            false, false, old.revision() + 1, old.updatedBy(), NOW)); stored.setParticipationPending(true); stored.setNextScheduledAt(null);
        receiver.remote = new TelemetryModels.RemoteStatus(old.siteId(), old.registrationId(), old.revision() + 2, old.siteUrl(), true, true);
        var paused = service.retry(admin, version()).block(); assertThat(paused.enabled()).isFalse(); assertThat(paused.participationPending()).isTrue();
        assertThat(participation(false, false).remoteState()).isEqualTo(TelemetryModels.RemoteState.EXCLUDED);
    }

    @Test void authorityRevocationAndVersionConflictsRejectChanges() {
        join(); assertThatThrownBy(() -> service.participate(admin, new TelemetryModels.ParticipationInput(0L, false, false, null, null)).block())
            .isInstanceOf(ResponseStatusException.class);
        when(access.requireSuperuser(admin)).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)));
        assertThatThrownBy(() -> service.get(admin).block()).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> participation(false, false)).isInstanceOf(ResponseStatusException.class);
        assertThat(receiver.reports).isEmpty();
    }

    @Test void failedLogPersistenceNeverPermitsAReportToLeaveTheSite() {
        join(); failLog = true; service.schedulingStarted(); service.automatic().block();
        assertThat(service.get(admin).block().lastResult().outcome()).isEqualTo(TelemetryModels.Outcome.FAILED);
        assertThat(receiver.reports).isEmpty(); assertThat(logs).isEmpty();
    }

    @Test void queryFailureCannotFabricateZeroCounts() {
        join(); when(counts.collect(anyString())).thenReturn(Mono.error(new IllegalStateException("count failed")));
        assertThat(startup().lastResult().outcome()).isEqualTo(TelemetryModels.Outcome.FAILED);
        service.automatic().block();
        verify(counts).collect(anyString());
        assertThat(receiver.reports).isEmpty(); assertThat(logs).isEmpty();
    }

    @Test void stoppedAndRestartedLifecycleCannotApplyOldNetworkReceipt() {
        join(); receiver.holdReport = Sinks.one(); service.schedulingStarted(); var task = service.automatic().toFuture();
        var report = receiver.reports.getFirst(); operations.indexesStopped(); operations.indexesReady();
        receiver.holdReport.tryEmitValue(new TelemetryModels.Receipt(stored.getSpec().siteId(), report.reportId(), report.revision(), true));
        assertThatThrownBy(task::join).isInstanceOf(RuntimeException.class);
        assertThat(logs.get(report.reportId()).getOutcome()).isEqualTo(TelemetryModels.Outcome.UNKNOWN);
        assertThat(stored.getPendingReport()).isEqualTo(report);
    }

    private TelemetryModels.View join() { return participation(true, true); }
    private TelemetryModels.View participation(boolean enabled, boolean included) {
        return service.participate(admin, new TelemetryModels.ParticipationInput(version().version(), enabled, included, SITE, enabled ? 2L : null)).block();
    }
    private TelemetryModels.VersionInput version() {
        return new TelemetryModels.VersionInput(stored == null ? 0L : stored.getMetadata().getVersion());
    }
    private Mono<TelemetrySettings> persist(TelemetrySettings value) {
        return Mono.fromSupplier(() -> {
            if (failStorage) { throw new IllegalStateException("write failed"); }
            var next = copy(value); next.getMetadata().setVersion(stored == null ? 1L : stored.getMetadata().getVersion() + 1);
            stored = next; return copy(next);
        });
    }
    private static TelemetrySettings copy(TelemetrySettings value) {
        return JSON.readValue(JSON.writeValueAsBytes(value), TelemetrySettings.class);
    }
    private Mono<TelemetryReportLog> persistLog(TelemetryReportLog value) {
        return Mono.fromSupplier(() -> {
            if (failLog) { throw new IllegalStateException("log write failed"); }
            var copy = copyLog(value); copy.getMetadata().setVersion(1L);
            logs.put(copy.getMetadata().getName(), copy); return copyLog(copy);
        });
    }
    private static TelemetryReportLog copyLog(TelemetryReportLog value) {
        return JSON.readValue(JSON.writeValueAsBytes(value), TelemetryReportLog.class);
    }

    private static final class MutableClock extends Clock {
        private Instant now = NOW;
        void advance(long seconds) { now = now.plusSeconds(seconds); }
        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    private final class FakeReceiver extends TelemetryReceiver {
        final List<String> requests = new ArrayList<>();
        final List<TelemetryModels.Report> reports = new ArrayList<>();
        TelemetryModels.RemoteStatus remote;
        boolean loseParticipationReply;
        boolean loseReportReply;
        boolean alwaysFailReports;
        int failureElapsedSeconds;
        Sinks.One<TelemetryModels.Receipt> holdReport;
        FakeReceiver() { super("https://receiver.example", false, WebClient.builder().build()); }
        @Override public Mono<TelemetryModels.RemoteStatus> status(TelemetrySettings.Spec spec, TelemetryCredentials.Credential key) {
            return Mono.defer(() -> {
                requests.add("GET");
                return remote == null ? Mono.error(new RemoteFailure(404)) : Mono.just(remote);
            });
        }
        @Override public Mono<TelemetryModels.RemoteStatus> participate(TelemetrySettings.Spec spec, TelemetryCredentials.Credential key) {
            return Mono.defer(() -> {
                assertThat(stored.getSpec()).isEqualTo(spec);
                assertThat(secrets).containsKey(spec.credentialRef());
                requests.add("PUT");
                remote = new TelemetryModels.RemoteStatus(spec.siteId(), spec.registrationId(), spec.revision(), spec.siteUrl(), spec.enabled(), spec.included());
                if (loseParticipationReply) { loseParticipationReply = false; return Mono.error(new IllegalStateException("reply lost")); }
                return Mono.just(remote);
            });
        }
        @Override public Mono<TelemetryModels.Receipt> report(TelemetrySettings.Spec spec, TelemetryCredentials.Credential key, TelemetryModels.Report report) {
            return Mono.defer(() -> {
                requests.add("POST"); reports.add(report);
                assertThat(stored.getPendingReport()).isEqualTo(report);
                assertThat(logs.values()).anySatisfy(log -> {
                    assertThat(log.getSpec().report()).isEqualTo(report);
                    assertThat(log.getOutcome()).isEqualTo(TelemetryModels.Outcome.UNKNOWN);
                });
                if (holdReport != null) { return holdReport.asMono(); }
                if (loseReportReply || alwaysFailReports) { loseReportReply = false; clock.advance(failureElapsedSeconds); return Mono.error(new IllegalStateException("reply lost")); }
                return Mono.just(new TelemetryModels.Receipt(spec.siteId(), report.reportId(), spec.revision(), true));
            });
        }
    }
}
