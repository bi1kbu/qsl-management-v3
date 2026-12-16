package com.bi1kbu.qsl.telemetry;

import static com.bi1kbu.qsl.telemetry.TelemetryModels.Outcome.*;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.function.Supplier;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.ExternalUrlSupplier;

@Component
public class TelemetryService {
    private final ReactiveExtensionClient client;
    private final AccessControl access;
    private final TelemetryOperations operations;
    private final TelemetryCredentials credentials;
    private final TelemetryReceiver receiver;
    private final TelemetryCounts counts;
    private final AuditWriter audit;
    private final ExternalUrlSupplier urls;
    private final QslMaintenance maintenance;
    private final Clock clock;
    private final TelemetryLogService logs;
    private final Supplier<ZoneId> zones;
    private volatile Instant startedAt;
    private volatile Instant unavailableSince;
    private volatile boolean startupPending;
    private String startupReportId;
    private TelemetryModels.Report startupReport;
    private Long startupAuthorizedRevision;
    private int startupChecks;
    private Instant nextStartupCheckAt;
    private int startupSampleAttempts;
    private Instant nextStartupSampleAt;
    private final AtomicBoolean sending = new AtomicBoolean();

    @Autowired
    public TelemetryService(ReactiveExtensionClient client, AccessControl access, TelemetryOperations operations,
                            TelemetryCredentials credentials, TelemetryReceiver receiver, TelemetryCounts counts,
                            AuditWriter audit, ExternalUrlSupplier urls, QslMaintenance maintenance, TelemetryLogService logs) {
        this(client, access, operations, credentials, receiver, counts, audit, urls, maintenance, logs, Clock.systemUTC(), ZoneId::systemDefault);
    }

    TelemetryService(ReactiveExtensionClient client, AccessControl access, TelemetryOperations operations,
                     TelemetryCredentials credentials, TelemetryReceiver receiver, TelemetryCounts counts,
                     AuditWriter audit, ExternalUrlSupplier urls, QslMaintenance maintenance, TelemetryLogService logs, Clock clock, Supplier<ZoneId> zones) {
        this.client = client; this.access = access; this.operations = operations; this.credentials = credentials;
        this.receiver = receiver; this.counts = counts; this.audit = audit; this.urls = urls;
        this.maintenance = maintenance; this.logs = logs; this.clock = clock; this.zones = zones; this.startedAt = clock.instant();
    }

    public Mono<TelemetryModels.View> get(Actor actor) {
        return operations.run(() -> access.requireSuperuser(actor).then(current()).flatMap(this::view));
    }

    public Mono<TelemetryModels.PreviewView> preview(Actor actor) {
        return operations.run(() -> access.requireSuperuser(actor).then(current()).flatMap(settings ->
            counts.collect(siteUrl()).map(sample -> {
                var spec = settings.getSpec();
                boolean participating = spec.enabled() && !settings.requiresConsent()
                    && Objects.equals(spec.siteUrl(), sample.siteUrl());
                long revision = participating ? spec.revision() : Math.incrementExact(spec.revision());
                // 预览只生成本地示例，不创建参与身份、上报记录或发送任务。
                var report = sample.report(UUID.randomUUID().toString(), Math.max(1L, revision));
                return new TelemetryModels.PreviewView(sample.siteUrl(), sample.startedAt(), sample.completedAt(),
                    sample.counts(), sample.pluginVersion(), TelemetryReportBody.encode(report));
            })));
    }

    public Mono<TelemetryModels.View> participate(Actor actor, TelemetryModels.ParticipationInput input) {
        return operations.run(() -> access.requireSuperuser(actor).flatMap(authorized -> current().flatMap(value -> {
            requireVersion(value, input == null ? null : input.version());
            requireAudit(value);
            if (input.enabled() == null || input.included() == null || input.enabled() && !input.included()) {
                throw InputText.invalid("须选择参与，或停止并选择保留统计／不统计");
            }
            var before = value.getSpec();
            if (!input.enabled() && !before.included() && input.included()) {
                throw conflict("已排除的站点须明确重新参与后才能重新纳入统计");
            }
            String confirmedSiteUrl = input.enabled() ? siteUrl() : before.siteUrl();
            if (input.enabled()) {
                if (!Long.valueOf(TelemetryModels.PROTOCOL_VERSION).equals(input.consentProtocolVersion())) {
                    throw InputText.invalid("请明确同意 2.x 和 3.x 的统计范围，包含采样时运行的插件版本");
                }
                if (confirmedSiteUrl.isBlank()) { throw conflict("请先在 Halo 配置有效的站点外部网址"); }
                if (!receiver.configured()) { throw conflict("尚未配置统计接收方，暂不能参与"); }
                if (before.receiverUrl() != null && !receiver.configuredUrl().equals(before.receiverUrl())) {
                    throw conflict("接收方配置与原参与记录不一致，请联系维护者核对");
                }
                if (!confirmedSiteUrl.equals(input.confirmSiteUrl())) {
                    throw InputText.invalid("网址已变化，请明确确认当前网址后继续");
                }
            }
            if (before.siteId() == null && !input.enabled()) { throw conflict("本站尚未登记，无需退出"); }
            String siteId = before.siteId() == null ? UUID.randomUUID().toString() : before.siteId();
            String registrationId = before.registrationId() == null ? UUID.randomUUID().toString() : before.registrationId();
            Mono<String> reference = before.credentialRef() == null
                ? credentials.create(siteId, registrationId).map(TelemetryCredentials.Credential::reference)
                : Mono.just(before.credentialRef());
            return reference.flatMap(secret -> {
                Instant now = clock.instant();
                value.setSpec(new TelemetrySettings.Spec(siteId, registrationId, secret,
                    before.receiverUrl() == null ? receiver.configuredUrl() : before.receiverUrl(),
                    confirmedSiteUrl, input.enabled(), input.included(),
                    Math.incrementExact(before.revision()), authorized.username(), now));
                Integer previousConsent = value.getConsentProtocolVersion();
                if (input.enabled()) { value.setConsentProtocolVersion(TelemetryModels.PROTOCOL_VERSION); }
                value.setParticipationPending(true);
                value.setRestoredIdentity(false);
                value.setScheduleTimeZone(zones.get().getId());
                value.setNextScheduledAt(input.enabled() ? TelemetrySchedule.nextMidnight(now, zones.get()) : null);
                markReportCancellation(value);
                value.setLastResult(result("PARTICIPATION", UNKNOWN, "本站决定已保存，接收端尚未确认", null));
                value.setPendingAudit(new AuditEvent("telemetry:" + UUID.randomUUID(), now, authorized.username(),
                    null, "TelemetrySettings", TelemetrySettings.NAME, "UPDATE", List.of(
                        new AuditEvent.Change("consentProtocolVersion", Objects.toString(previousConsent, null),
                            Objects.toString(value.getConsentProtocolVersion(), null)),
                        new AuditEvent.Change("enabled", Boolean.toString(before.enabled()), input.enabled().toString()),
                        new AuditEvent.Change("included", Boolean.toString(before.included()), input.included().toString()),
                        new AuditEvent.Change("siteUrl", before.siteUrl(), value.getSpec().siteUrl()))));
                // A decision made after startup must not inherit that startup's unsampled report.
                return save(value).doOnNext(saved -> startupPending = false)
                    .flatMap(this::finishCancellation).flatMap(this::finishAudit);
            });
        }))).flatMap(value -> execute(value.getSpec().revision(), Mode.PARTICIPATION));
    }

    public Mono<TelemetryModels.View> retry(Actor actor, TelemetryModels.VersionInput input) {
        return authorizeAction(actor, input).flatMap(value -> {
            if (value.requiresConsent()) { throw conflict("上报范围已有变化，请重新同意后继续参与"); }
            if (!value.getParticipationPending()) { throw conflict("统计报告由系统按计划自动重试，不能手动续办；当前没有待确认的参与决定"); }
            return execute(value.getSpec().revision(), Mode.PARTICIPATION);
        });
    }

    public Mono<TelemetryModels.View> retryAudit(Actor actor, TelemetryModels.VersionInput input) {
        return operations.run(() -> access.requireSuperuser(actor).then(current()).flatMap(value -> {
            requireVersion(value, input == null ? null : input.version());
            return finishCancellation(value).flatMap(this::finishAudit).flatMap(this::view);
        }));
    }

    private Mono<TelemetrySettings> authorizeAction(Actor actor, TelemetryModels.VersionInput input) {
        return operations.run(() -> access.requireSuperuser(actor).then(current()).map(value -> {
            requireVersion(value, input == null ? null : input.version()); requireAudit(value); return value;
        }));
    }

    /** Retry deadlines, queued startup reports and daily calendar samples share one transmission slot. */
    public Mono<Void> automatic() {
        return Mono.defer(() -> {
            if (!operations.isReady()) {
                if (unavailableSince == null) { unavailableSince = clock.instant(); }
                return Mono.empty();
            }
            if (!sending.compareAndSet(false, true)) { return Mono.empty(); }
            long generation = operations.generation();
            return operations.run(() -> current().flatMap(this::finishCancellation).filter(value -> !value.requiresConsent()).flatMap(this::refreshSchedule))
                .flatMap(this::checkStartupAuthorization)
                .flatMap(ignored -> operations.run(() -> current().filter(value -> !value.requiresConsent()).flatMap(this::queueStartup).flatMap(this::queueDaily).flatMap(this::scheduledWork)))
                .flatMap(value -> executeLocked(value.getSpec().revision(), Mode.RETRY_REPORT))
                .then().doFinally(signal -> sending.set(false))
                .contextWrite(context -> context.put(TelemetryOperations.GENERATION, generation)).cache();
        });
    }

    private Mono<TelemetrySettings> scheduledWork(TelemetrySettings value) {
        if (value.getPendingAudit() != null || value.getSpec().siteId() == null) { return Mono.empty(); }
        if (value.getPendingReport() != null) {
            if (!TelemetryModels.sendable(value.getPendingReport()) || !value.getSpec().enabled() || value.getParticipationPending()
                || !Objects.equals(siteUrl(), value.getSpec().siteUrl())
                || value.getPendingReport().revision() != value.getSpec().revision()) {
                markReportCancellation(value);
                value.setLastResult(result("REPORT", PAUSED, "参与状态或站点网址变化，已停止原报告的自动重试", null));
                return save(value).flatMap(this::finishCancellation).then(Mono.empty());
            }
            return ensureReportLog(value).flatMap(log -> {
                if (TelemetryLogService.terminal(log) || log.getAttemptCount() >= TelemetryLogService.MAX_ATTEMPTS) {
                    return logs.exhaustedAfterInterruption(log, clock.instant())
                        .flatMap(done -> finishReportState(value.getPendingReport().reportId(), done)).then(Mono.empty());
                }
                if (log.getAttemptCount() > 0 && (log.getNextRetryAt() == null
                    || clock.instant().isBefore(log.getNextRetryAt()))) { return Mono.empty(); }
                return Mono.just(value);
            });
        }
        if (!value.getSpec().enabled()) { return Mono.empty(); }
        return logs.nextQueued().flatMap(log -> {
            if (!validQueued(value, log)) {
                return logs.cancel(log.getMetadata().getName(), "站点参与状态已经变化，排队报告不再发送", clock.instant())
                    .then(Mono.empty());
            }
            value.setPendingReport(log.getSpec().report()); value.setPendingReportTrigger(log.getSpec().trigger());
            return save(value);
        });
    }

    /** Persist the calendar admission once, then queue the actual midnight sample behind any older retry. */
    private Mono<TelemetrySettings> queueDaily(TelemetrySettings value) {
        if (!value.getSpec().enabled() || value.getPendingAudit() != null
            || !Objects.equals(siteUrl(), value.getSpec().siteUrl())
            || value.getNextScheduledAt() == null || clock.instant().isBefore(value.getNextScheduledAt())) { return Mono.just(value); }
        value.setLastScheduledDate(clock.instant().atZone(zones.get()).toLocalDate().toString());
        value.setNextScheduledAt(TelemetrySchedule.nextMidnight(clock.instant(), zones.get()));
        String reportId = UUID.randomUUID().toString();
        return save(value).flatMap(saved -> counts.collect(siteUrl())
            .flatMap(preview -> logs.create(saved.getSpec(), preview.report(reportId, saved.getSpec().revision()), TelemetryReportLog.Trigger.AUTOMATIC, preview.completedAt()))
            .thenReturn(saved).onErrorResume(error -> {
                saved.setLastResult(result("REPORT", FAILED, "定时采样或上报记录保存失败，本次未开始发送；未将失败计数替换为零", reportId));
                return save(saved);
            }));
    }

    private boolean validQueued(TelemetrySettings value, TelemetryReportLog log) {
        return TelemetryModels.sendable(log.getSpec().report()) && value.getSpec().enabled() && log.getSpec().siteId().equals(value.getSpec().siteId())
            && log.getSpec().report().revision() == value.getSpec().revision()
            && log.getSpec().siteUrl().equals(value.getSpec().siteUrl())
            && Objects.equals(siteUrl(), value.getSpec().siteUrl())
            && log.getSpec().receiverUrl().equals(value.getSpec().receiverUrl());
    }

    private Mono<TelemetrySettings> checkStartupAuthorization(TelemetrySettings value) {
        if (!startupPending || !value.getSpec().enabled() || value.getSpec().siteId() == null
            || value.getPendingAudit() != null || Objects.equals(startupAuthorizedRevision, value.getSpec().revision())
            || nextStartupCheckAt != null && clock.instant().isBefore(nextStartupCheckAt)) { return Mono.just(value); }
        startupChecks++;
        return credentials.find(value.getSpec().siteId(), value.getSpec().registrationId(), value.getSpec().credentialRef())
            .flatMap(key -> synchronize(value, key)).doOnNext(verified -> startupAuthorizedRevision = verified.getSpec().revision())
            .onErrorResume(error -> {
                if (startupChecks >= TelemetryLogService.MAX_ATTEMPTS) { startupPending = false; }
                else { nextStartupCheckAt = clock.instant().plusSeconds(TelemetryLogService.delaySeconds(startupChecks)); }
                return recordFailure(value.getSpec().revision(), Mode.PARTICIPATION, error);
            });
    }

    /** A successful plugin lifecycle contributes one extra fixed report without replacing older retries. */
    private Mono<TelemetrySettings> queueStartup(TelemetrySettings value) {
        if (!startupPending) { return Mono.just(value); }
        if (!value.getSpec().enabled() || value.getSpec().siteId() == null
            || !Objects.equals(siteUrl(), value.getSpec().siteUrl())) {
            startupPending = false; return Mono.just(value);
        }
        if (value.getPendingAudit() != null || !Objects.equals(startupAuthorizedRevision, value.getSpec().revision())
            || nextStartupSampleAt != null && clock.instant().isBefore(nextStartupSampleAt)) { return Mono.just(value); }
        if (startupReport != null && startupReport.revision() != value.getSpec().revision()) { startupPending = false; return Mono.just(value); }
        Mono<TelemetryModels.Report> sample = startupReport == null
            ? counts.collect(siteUrl()).map(preview -> preview.report(startupReportId, value.getSpec().revision()))
            : Mono.just(startupReport);
        startupSampleAttempts++;
        return sample.flatMap(report -> {
            startupReport = report;
            return logs.create(value.getSpec(), report, TelemetryReportLog.Trigger.STARTUP, report.completedAt())
                .doOnNext(saved -> { startupPending = false; startupReport = null; }).thenReturn(value);
        }).onErrorResume(error -> {
            if (startupSampleAttempts >= TelemetryLogService.MAX_ATTEMPTS) { startupPending = false; }
            else { nextStartupSampleAt = clock.instant().plusSeconds(TelemetryLogService.delaySeconds(startupSampleAttempts)); }
            value.setLastResult(result("STARTUP", FAILED, "启动采样或上报记录保存失败，本次未开始发送；未将失败计数替换为零", startupReportId));
            return save(value);
        });
    }

    public void schedulingStarted() {
        startedAt = clock.instant(); unavailableSince = null; startupPending = true;
        startupReportId = UUID.randomUUID().toString(); startupReport = null;
        startupAuthorizedRevision = null; startupChecks = 0; nextStartupCheckAt = null;
        startupSampleAttempts = 0; nextStartupSampleAt = null;
    }

    /** Startup and observed maintenance never backfill a missed local-midnight sample. */
    private Mono<TelemetrySettings> refreshSchedule(TelemetrySettings value) {
        if (value.getSpec().siteId() == null) { return Mono.just(value); }
        var zone = zones.get(); var now = clock.instant(); var next = value.getNextScheduledAt();
        boolean changedZone = !zone.getId().equals(value.getScheduleTimeZone());
        boolean missed = next != null && (!next.isAfter(startedAt)
            || unavailableSince != null && !next.isBefore(unavailableSince) && !now.isBefore(next));
        boolean refresh = changedZone || value.getSpec().enabled() && (next == null || missed)
            || !value.getSpec().enabled() && next != null;
        unavailableSince = null;
        if (!refresh) { return Mono.just(value); }
        value.setScheduleTimeZone(zone.getId());
        value.setNextScheduledAt(value.getSpec().enabled() ? TelemetrySchedule.nextMidnight(now, zone) : null);
        return save(value);
    }

    private enum Mode { PARTICIPATION, RETRY_REPORT }

    private Mono<TelemetryModels.View> execute(long revision, Mode mode) {
        return Mono.defer(() -> {
            if (!sending.compareAndSet(false, true)) {
                return operations.run(() -> current().flatMap(this::view));
            }
            return executeLocked(revision, mode).doFinally(signal -> sending.set(false)).cache();
        });
    }

    private Mono<TelemetryModels.View> executeLocked(long revision, Mode mode) {
        return operations.run(() -> current().map(value -> {
                requireCurrent(value, revision); requireAudit(value); return value;
            })).flatMap(value -> mode == Mode.RETRY_REPORT ? attempt(value)
                : credentials.find(value.getSpec().siteId(), value.getSpec().registrationId(), value.getSpec().credentialRef())
                    .flatMap(credential -> synchronize(value, credential)))
                .onErrorResume(error -> recordFailure(revision, mode, error))
                .flatMap(this::view)
                .contextWrite(context -> context.put(TelemetryOperations.GENERATION,
                    context.getOrDefault(TelemetryOperations.GENERATION, operations.generation()))).cache();
    }

    /** Every transmission checks receiver state, including after an in-process QSL restore. */
    private Mono<TelemetrySettings> synchronize(TelemetrySettings value, TelemetryCredentials.Credential credential) {
        var spec = value.getSpec();
        return guardNetwork(spec.revision()).then(Mono.defer(() -> receiver.status(spec, credential)))
            .flatMap(remote -> {
                validateIdentity(spec, remote);
                if (remote.revision() > spec.revision()
                    || remote.revision() == spec.revision() && !sameParticipation(spec, remote)) {
                    return reconcileNewer(spec.revision(), remote, value.getParticipationPending())
                        .flatMap(updated -> updated.getSpec().enabled() && !value.getParticipationPending()
                            ? Mono.just(updated) : Mono.error(conflict("接收端参与状态较新，已暂停；请核对后明确选择参与或退出")));
                }
                if (value.getParticipationPending()) {
                    return sameParticipation(spec, remote) && spec.revision() == remote.revision()
                        ? acknowledged(spec.revision(), remote)
                        : sendParticipation(spec, credential);
                }
                if (remote.revision() != spec.revision() || !sameParticipation(spec, remote)) {
                    return Mono.error(conflict("接收端状态与本站不一致，未自动重新登记，请联系维护者核对"));
                }
                return operations.run(() -> current().flatMap(current -> {
                    requireCurrent(current, spec.revision());
                    current.setRemoteState(remoteState(remote));
                    return save(current);
                }));
            }).onErrorResume(TelemetryReceiver.RemoteFailure.class, error -> error.status() == 404
                && value.getParticipationPending() && !value.getRestoredIdentity()
                ? sendParticipation(spec, credential) : Mono.error(error));
    }

    private Mono<TelemetrySettings> sendParticipation(TelemetrySettings.Spec spec,
                                                     TelemetryCredentials.Credential credential) {
        return guardNetwork(spec.revision()).then(Mono.defer(() -> receiver.participate(spec, credential)))
            .flatMap(remote -> {
                validateIdentity(spec, remote);
                if (remote.revision() != spec.revision() || !sameParticipation(spec, remote)) {
                    return Mono.error(new IllegalStateException("统计参与回执不匹配"));
                }
                return acknowledged(spec.revision(), remote);
            });
    }

    private Mono<TelemetrySettings> acknowledged(long revision, TelemetryModels.RemoteStatus remote) {
        return operations.run(() -> current().flatMap(value -> {
            requireCurrent(value, revision);
            value.setParticipationPending(false);
            value.setRemoteState(remoteState(remote));
            value.setLastResult(result("PARTICIPATION", SUCCEEDED,
                remote.enabled() ? "接收端已确认参与" : remote.included() ? "接收端已停止接收，历史继续计入统计" : "接收端已停止接收并排除统计，历史仍保留", null));
            return save(value);
        }));
    }

    private Mono<TelemetrySettings> reconcileNewer(long revision, TelemetryModels.RemoteStatus remote,
                                                   boolean hadPendingDecision) {
        return operations.run(() -> current().flatMap(value -> {
            requireCurrent(value, revision);
            var old = value.getSpec();
            // A newer remote exit wins over an enabled backup. A local stop remains stopped.
            boolean enabled = old.enabled() && remote.enabled() && !hadPendingDecision;
            boolean included = old.included() && remote.included();
            value.setSpec(new TelemetrySettings.Spec(old.siteId(), old.registrationId(), old.credentialRef(),
                old.receiverUrl(), remote.siteUrl(), enabled, included, remote.revision(), old.updatedBy(), old.updatedAt()));
            // 远端虽已停报但仍纳入统计时，保留本站未完成的排除决定，允许超管再次确认。
            value.setParticipationPending(hadPendingDecision && !old.enabled()
                && (remote.enabled() || !old.included() && remote.included()));
            if (!enabled) { value.setNextScheduledAt(null); }
            markReportCancellation(value);
            value.setRemoteState(remoteState(remote));
            value.setLastResult(result("STATE", PAUSED, "已核对接收端较新的参与状态；旧报告未重放", null));
            return save(value).flatMap(this::finishCancellation);
        }));
    }

    private Mono<TelemetryReportLog> ensureReportLog(TelemetrySettings value) {
        if (value.getPendingReportTrigger() == null) { return Mono.error(conflict("待发报告缺少来源标记，请核对恢复资料")); }
        return logs.create(value, value.getPendingReportTrigger(), value.getPendingReport().completedAt())
            .onErrorMap(BeforeTransmissionFailure::new);
    }

    private Mono<TelemetrySettings> attempt(TelemetrySettings value) {
        var report = value.getPendingReport();
        if (report == null) { return Mono.error(conflict("没有待发送的固定报告")); }
        return operations.run(() -> current().flatMap(current -> {
            requireCurrent(current, value.getSpec().revision()); requireAudit(current);
            if (!current.getSpec().enabled() || !Objects.equals(siteUrl(), current.getSpec().siteUrl())) { throw conflict("上报已暂停"); }
            if (!report.equals(current.getPendingReport())) { throw conflict("待发送报告已变化"); }
            return ensureReportLog(current).flatMap(log -> logs.begin(report.reportId(), clock.instant()));
        })).flatMap(log -> credentials.find(value.getSpec().siteId(), value.getSpec().registrationId(), value.getSpec().credentialRef())
            .flatMap(credential -> synchronize(value, credential).then(guardNetwork(value.getSpec().revision()))
                .then(Mono.defer(() -> receiver.report(value.getSpec(), credential, report))))
            .flatMap(receipt -> {
                if (!Boolean.TRUE.equals(receipt.accepted()) || !value.getSpec().siteId().equals(receipt.siteId())
                    || !report.reportId().equals(receipt.reportId()) || receipt.revision() == null
                    || receipt.revision() != value.getSpec().revision()) {
                    return Mono.error(new IllegalStateException("统计报告回执不匹配"));
                }
                return operations.run(() -> logs.complete(report.reportId(), log.getAttemptCount(), true,
                    "接收端已确认本报告", clock.instant()).flatMap(done -> finishReportState(report.reportId(), done)));
            }).onErrorResume(error -> operations.run(() -> current().flatMap(current -> {
                boolean cancelled = current.getPendingReport() == null
                    || !report.equals(current.getPendingReport()) || !current.getSpec().enabled()
                    || current.getSpec().revision() != report.revision()
                    || !Objects.equals(siteUrl(), current.getSpec().siteUrl());
                Mono<TelemetryReportLog> finished = cancelled
                    ? logs.cancel(report.reportId(), "参与状态或站点网址变化，已停止自动重试", clock.instant())
                    : logs.complete(report.reportId(), log.getAttemptCount(), false,
                        error instanceof TelemetryReceiver.RemoteFailure failure
                            ? "发送失败，接收端返回 HTTP " + failure.status()
                            : "发送失败，接收结果未确认", clock.instant());
                return finished.flatMap(done -> finishReportState(report.reportId(), done));
            }))));
    }

    /** Caller holds the local queue. A late receipt may finish history but cannot alter newer consent. */
    private Mono<TelemetrySettings> finishReportState(String reportId, TelemetryReportLog log) {
        return current().flatMap(value -> {
            if (value.getPendingReport() == null || !reportId.equals(value.getPendingReport().reportId())) { return Mono.just(value); }
            if (TelemetryLogService.terminal(log)) {
                value.setPendingReport(null); value.setPendingReportTrigger(null);
            }
            value.setLastResult(result("REPORT", log.getOutcome(), log.getMessage(), reportId));
            return save(value);
        });
    }

    private static void markReportCancellation(TelemetrySettings value) {
        if (value.getPendingReport() != null) { value.setReportToCancel(value.getPendingReport().reportId()); }
        value.setCancelQueuedReports(true);
        value.setPendingReport(null); value.setPendingReportTrigger(null);
    }

    private Mono<TelemetrySettings> finishCancellation(TelemetrySettings value) {
        if (value.getReportToCancel() == null && !value.getCancelQueuedReports()) { return Mono.just(value); }
        Mono<Void> active = value.getReportToCancel() == null ? Mono.empty()
            : logs.cancel(value.getReportToCancel(), "参与状态或站点网址变化，已停止自动重试", clock.instant()).then();
        return active.then(value.getCancelQueuedReports()
            ? logs.cancelQueued("参与状态或站点网址变化，已取消排队报告", clock.instant()) : Mono.empty())
            .then(Mono.defer(() -> { value.setReportToCancel(null); value.setCancelQueuedReports(false); return save(value); }));
    }

    private Mono<Void> guardNetwork(long revision) {
        return operations.run(() -> current().map(value -> {
            requireCurrent(value, revision); requireAudit(value);
            if (value.requiresConsent()) { throw conflict("上报范围已有变化，请重新同意后继续参与"); }
            if (value.getSpec().enabled() && !Objects.equals(siteUrl(), value.getSpec().siteUrl())) {
                throw conflict("站点网址已变化，上报已暂停，请确认当前网址");
            }
            return value;
        })).then(Mono.defer(() -> operations.isReady() && !maintenance.isMaintaining() ? Mono.empty()
            : Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "维护期间暂停统计网络请求"))));
    }

    private Mono<TelemetrySettings> recordFailure(long revision, Mode mode, Throwable error) {
        return operations.run(() -> current().flatMap(value -> {
            // An older reply cannot change a later consent decision, including the local exit result.
            if (value.getSpec().revision() != revision) { return Mono.just(value); }
            TelemetryModels.Outcome outcome = error instanceof BeforeTransmissionFailure ? FAILED
                : error instanceof TelemetryReceiver.RemoteFailure failure
                && failure.status() >= 400 && failure.status() < 500 ? FAILED
                : error instanceof ResponseStatusException ? PAUSED : UNKNOWN;
            String message = error instanceof BeforeTransmissionFailure
                ? "统计采集或上报记录保存失败，本次未发送；请核对后重试"
                : error instanceof TelemetryReceiver.RemoteFailure failure
                ? "接收端返回 HTTP " + failure.status() + "，请核对后重试"
                : error instanceof ResponseStatusException status ? status.getReason()
                : "本次执行未取得明确完成结果，请读取状态后续办；没有将计数失败视为零";
            value.setLastResult(result(mode == Mode.PARTICIPATION ? "PARTICIPATION" : "REPORT", outcome,
                message, value.getPendingReport() == null ? null : value.getPendingReport().reportId()));
            return save(value);
        }));
    }

    private Mono<TelemetrySettings> current() {
        return client.fetch(TelemetrySettings.class, TelemetrySettings.NAME).switchIfEmpty(Mono.fromSupplier(() -> {
            var value = new TelemetrySettings();
            value.setMetadata(RequestIdentity.metadata(TelemetrySettings.NAME));
            value.setSpec(new TelemetrySettings.Spec(null, null, null, null, null, false, false, 0, null, null));
            return value;
        }));
    }

    private Mono<TelemetrySettings> save(TelemetrySettings value) {
        return operations.checkGeneration().then(Mono.defer(() ->
            value.getMetadata().getVersion() == null ? client.create(value) : client.update(value)))
            .onErrorMap(error -> error instanceof OptimisticLockingFailureException || error instanceof DuplicateKeyException
                ? conflict("统计状态已变化，请重新读取")
                : new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "统计状态保存结果待确认，请重新读取后核对", error));
    }

    private Mono<TelemetrySettings> finishAudit(TelemetrySettings value) {
        if (value.getPendingAudit() == null) { return Mono.just(value); }
        return audit.append(value.getPendingAudit()).then(Mono.defer(() -> {
            value.setPendingAudit(null); return save(value);
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "参与决定已保存，审计待补记；完成前暂停统计上报", error));
    }

    private Mono<TelemetryModels.View> view(TelemetrySettings value) {
        return value.getPendingReport() == null ? Mono.just(view(value, null))
            : client.fetch(TelemetryReportLog.class, value.getPendingReport().reportId())
                .map(log -> view(value, log)).defaultIfEmpty(view(value, null));
    }

    private TelemetryModels.View view(TelemetrySettings value, TelemetryReportLog log) {
        var spec = value.getSpec();
        return new TelemetryModels.View(version(value), spec.receiverUrl() == null ? receiver.configuredUrl() : spec.receiverUrl(),
            receiver.configured() && (spec.receiverUrl() == null || receiver.configuredUrl().equals(spec.receiverUrl())),
            spec.siteUrl(), siteUrl(), spec.siteId(), spec.enabled(), spec.included(), spec.revision(),
            value.getParticipationPending(), spec.siteUrl() != null && !spec.siteUrl().equals(siteUrl()),
            value.getPendingAudit() != null || value.getReportToCancel() != null || value.getCancelQueuedReports(),
            value.getPendingReport() == null ? null : value.getPendingReport().reportId(),
            log == null ? 0 : log.getAttemptCount(), log == null ? null : log.getNextRetryAt(),
            value.getScheduleTimeZone() == null ? zones.get().getId() : value.getScheduleTimeZone(), value.requiresConsent() ? null : value.getNextScheduledAt(), value.getLastScheduledDate(), value.getLastResult(),
            value.getRemoteState(), value.getConsentProtocolVersion());
    }

    private String siteUrl() {
        // Halo's get() may be relative when permalink rendering uses relative paths.
        var raw = urls.getRaw();
        if (raw == null || raw.getHost().isBlank() || raw.getUserInfo() != null
            || raw.getQuery() != null || raw.getRef() != null
            || !("http".equals(raw.getProtocol()) || "https".equals(raw.getProtocol()))) { return ""; }
        try {
            var uri = raw.toURI();
            return uri.getHost() == null ? "" : uri.toASCIIString().replaceAll("/+$", "");
        } catch (java.net.URISyntaxException invalid) {
            return "";
        }
    }
    private TelemetryModels.Result result(String operation, TelemetryModels.Outcome outcome, String message, String reportId) {
        return new TelemetryModels.Result(operation, outcome, clock.instant(), message, reportId);
    }
    private static long version(TelemetrySettings value) { return value.getMetadata().getVersion() == null ? 0 : value.getMetadata().getVersion(); }
    private static void requireVersion(TelemetrySettings value, Long expected) {
        if (expected == null || expected < 0) { throw InputText.invalid("须提供当前统计设置版本"); }
        if (version(value) != expected) { throw conflict("统计状态已变化，请重新读取"); }
    }
    private static void requireCurrent(TelemetrySettings value, long revision) {
        if (value.getSpec().revision() != revision) { throw conflict("参与决定已变化，旧请求已停止"); }
    }
    private void requireEnabled(TelemetrySettings value) {
        if (!value.getSpec().enabled() || value.getParticipationPending()) { throw conflict("本站尚未完成参与登记或已停止上报"); }
        if (!Objects.equals(siteUrl(), value.getSpec().siteUrl())) { throw conflict("站点网址已变化，上报已暂停，请确认当前网址"); }
    }
    private static void requireAudit(TelemetrySettings value) {
        if (value.getPendingAudit() != null || value.getReportToCancel() != null) { throw conflict("参与决定审计或报告终止待补记，请先完成补记"); }
    }
    private static boolean sameParticipation(TelemetrySettings.Spec local, TelemetryModels.RemoteStatus remote) {
        return Objects.equals(local.siteUrl(), remote.siteUrl()) && local.enabled() == remote.enabled()
            && local.included() == remote.included();
    }
    private static void validateIdentity(TelemetrySettings.Spec local, TelemetryModels.RemoteStatus remote) {
        if (remote == null || !Objects.equals(local.siteId(), remote.siteId())
            || !Objects.equals(local.registrationId(), remote.registrationId()) || remote.revision() == null || remote.revision() < 1
            || remote.siteUrl() == null || remote.enabled() == null || remote.included() == null
            || remote.enabled() && !remote.included()) {
            throw new IllegalStateException("统计身份回执不匹配");
        }
    }
    private static TelemetryModels.RemoteState remoteState(TelemetryModels.RemoteStatus remote) {
        return remote.enabled() ? TelemetryModels.RemoteState.ENABLED
            : remote.included() ? TelemetryModels.RemoteState.STOPPED : TelemetryModels.RemoteState.EXCLUDED;
    }
    private static ResponseStatusException conflict(String reason) { return new ResponseStatusException(HttpStatus.CONFLICT, reason); }
    private static final class BeforeTransmissionFailure extends RuntimeException {
        private BeforeTransmissionFailure(Throwable cause) { super("统计报告发送前处理失败", cause); }
    }
}
