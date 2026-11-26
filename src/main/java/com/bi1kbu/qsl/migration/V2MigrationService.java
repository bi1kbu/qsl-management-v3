package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.BackupFiles;
import com.bi1kbu.qsl.backup.BackupInventory;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.User;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.SchemeManager;
import run.halo.app.extension.Unstructured;

/** A single worker owns the complete reviewed plan; resumed work never adopts a new owner or clock. */
@Component
public class V2MigrationService {
    static final String MAINTENANCE_OWNER = "qsl-v2-migration";
    private static final Logger LOG = LoggerFactory.getLogger(V2MigrationService.class);
    private final ReactiveExtensionClient client;
    private final AccessControl access;
    private final AuditWriter audit;
    private final QslMaintenance maintenance;
    private final V2SourceReader reader;
    private final V2MigrationSources sources;
    private final V2MigrationWriter writer;
    private final V2MigrationAttachments attachments;
    private final BackupInventory inventory;
    private volatile boolean started;
    private ExecutorService executor;

    @Autowired
    public V2MigrationService(ReactiveExtensionClient client, AccessControl access, AuditWriter audit,
        QslMaintenance maintenance, SchemeManager schemes, Environment environment, AttachmentService attachmentService) {
        this(client, access, audit, maintenance, new V2SourceReader(client, schemes),
            new V2MigrationSources(client), new V2MigrationWriter(client),
            new V2MigrationAttachments(client, environment),
            new BackupInventory(client, new BackupFiles(client, environment, attachmentService)));
    }

    V2MigrationService(ReactiveExtensionClient client, AccessControl access, AuditWriter audit,
        QslMaintenance maintenance, V2SourceReader reader, V2MigrationSources sources,
        V2MigrationWriter writer, V2MigrationAttachments attachments, BackupInventory inventory) {
        this.client = client;
        this.access = access;
        this.audit = audit;
        this.maintenance = maintenance;
        this.reader = reader;
        this.sources = sources;
        this.writer = writer;
        this.attachments = attachments;
        this.inventory = inventory;
    }

    public record PreviewInput(String browserTimeZone, String serverTimeZone) { }
    public record DraftInput(Long version, V2MigrationReview.Step step, V2MigrationReview.Values values) { }
    public record ConfirmInput(Long version, String callsign, String confirmedQsoStationCallsign,
                               Map<String, V2MigrationTargets.DesignChoice> designs,
                               Map<String, V2ReceivedLinkPlanning.Choice> receivedLinks,
                               boolean confirmSnapshots) { }
    public record JobView(String id, Long version, V2MigrationJob.State state, V2MigrationJob.Stage stage,
                          String actor, Instant createdAt, String reason, int completed, int total,
                          String callsignId) { }
    public record Overview(boolean maintaining, List<JobView> jobs, List<String> timeZoneIds) { }
    public record ReceivedInfo(String number, String call, String receivedDate) { }
    public record CardInfo(String call, String date, String time) { }
    public record Detail(JobView job, V2MigrationPreview.Preview preview,
                         Map<String, ReceivedInfo> receivedInfo, Map<String, CardInfo> cardInfo,
                         V2MigrationReview.Draft draft,
                         Map<String, V2StockReconciliation.Result> reviewedStock) { }

    /** Must run before normal business workers; an unfinished confirmed task never opens the gate. */
    public void start() {
        var jobs = allJobs();
        boolean unfinished = jobs.stream().anyMatch(job -> job.getState() == V2MigrationJob.State.RUNNING
            || job.getState() == V2MigrationJob.State.PAUSED);
        boolean completed = jobs.stream().anyMatch(job -> job.getState() == V2MigrationJob.State.COMPLETED);
        if (unfinished || !completed && Boolean.TRUE.equals(reader.readAll().hasElements().block())) {
            // The frozen old group is itself the durable evidence of a pending migration, even
            // before a preview exists. READY and failed previews must not reopen normal writes.
            maintenance.restoreHold(MAINTENANCE_OWNER).block();
        }
        for (var job : jobs) {
            if (job.getState() == V2MigrationJob.State.RUNNING || job.getState() == V2MigrationJob.State.PAUSED) {
                job.setState(V2MigrationJob.State.PAUSED);
                job.setReason("Halo重启，迁移保持维护状态；请核对后手动继续");
                save(job);
            } else if (job.getState() == V2MigrationJob.State.PREVIEWING) {
                job.setState(V2MigrationJob.State.FAILED);
                job.setReason("Halo重启，未确认的预览已结束；请重新预览，尚未写入业务");
                save(job);
            }
        }
        executor = Executors.newSingleThreadExecutor(work -> {
            var thread = new Thread(work, "qsl-v2-migration");
            thread.setDaemon(true);
            return thread;
        });
        started = true;
    }

    public void stop() {
        started = false;
        if (executor != null) {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(10, TimeUnit.SECONDS)) { executor.shutdownNow(); }
            } catch (InterruptedException error) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    public Mono<Overview> list(Actor actor) {
        return blocking(() -> {
            requireAdmin(actor);
            return new Overview(maintenance.isMaintaining(), allJobs().stream().map(this::view).toList(),
                ZoneId.getAvailableZoneIds().stream().sorted().toList());
        });
    }

    public Mono<Detail> detail(Actor actor, String id) {
        return blocking(() -> {
            requireAdmin(actor);
            return detail(get(id));
        });
    }

    private Detail detail(V2MigrationJob job) {
        if (job.getAttachments() == null) {
            return new Detail(view(job), null, Map.of(), Map.of(), job.getDraft(), Map.of());
        }
        var raw = archived(job);
        var preview = V2MigrationPreview.plan(raw, job.getSpec().browserTimeZone(), job.getSpec().serverTimeZone());
        var numbers = new LinkedHashMap<String, String>();
        if (preview.numbering() != null) {
            preview.numbering().entries().forEach(value -> numbers.put(value.sourceName(), value.number()));
        }
        var received = new LinkedHashMap<String, ReceivedInfo>();
        var cards = new LinkedHashMap<String, CardInfo>();
        for (var value : raw) {
            String name = value.getMetadata().getName();
            if ("ReceiveRecord".equals(value.getKind())) {
                received.put(name, new ReceivedInfo(numbers.get(name), text(value, "callSign"), text(value, "receivedDate")));
            } else if ("CardRecord".equals(value.getKind())) {
                cards.put(name, new CardInfo(text(value, "callSign"), text(value, "cardDate"), text(value, "cardTime")));
            }
        }
        return new Detail(view(job), preview, Map.copyOf(received), Map.copyOf(cards), job.getDraft(),
            V2MigrationReview.stocks(preview, job.getDraft()));
    }

    public Mono<Detail> saveDraft(Actor actor, String id, DraftInput input) {
        return blocking(() -> {
            requireAdmin(actor);
            try (var ticket = reserve(id)) {
                var job = get(id);
                if (job.getState() != V2MigrationJob.State.READY || input == null) { throw conflict("该迁移尚不可保存核对草稿"); }
                requireVersion(job, input.version());
                if (!actor.username().equals(job.getSpec().actor())) { throw conflict("请由创建预览的原超级管理员保存核对草稿"); }
                requireRunner(job);
                var raw = archived(job);
                var preview = V2MigrationPreview.plan(raw, job.getSpec().browserTimeZone(), job.getSpec().serverTimeZone());
                var draft = V2MigrationReview.save(job.getDraft(), input.step(), input.values(), preview);
                if (input.step() == V2MigrationReview.Step.FINAL) {
                    var values = draft.values();
                    // Pure assembly verifies the final review; no target or confirmed plan is written here.
                    assemble(job, new V2MigrationTargets.Choices(id, values.callsign(), job.getSpec().actor(),
                        job.getSpec().accountCreatedAt(), job.getSpec().createdAt(), values.confirmedQsoStationCallsign(),
                        values.designs(), values.receivedLinks(), true), raw);
                }
                job.setDraft(draft);
                return detail(save(job));
            }
        }).cache();
    }

    public Mono<JobView> preview(Actor actor, PreviewInput input) {
        return blocking(() -> {
            requireAdmin(actor);
            if (input == null) { throw conflict("请明确浏览器时区及旧服务器时区"); }
            requireZone(input.browserTimeZone());
            requireZone(input.serverTimeZone());
            String id = "v2-migration-" + UUID.randomUUID();
            var ticket = reserve(id);
            try {
                inventory.requireEmptyBusiness();
                var user = requireAccount(actor.username(), null);
                var job = new V2MigrationJob();
                job.setMetadata(RequestIdentity.metadata(id));
                job.setSpec(new V2MigrationJob.Spec(actor.username(), user.getMetadata().getCreationTimestamp(),
                    Instant.now(), input.browserTimeZone(), input.serverTimeZone()));
                job.setState(V2MigrationJob.State.PREVIEWING);
                job.setStage(V2MigrationJob.Stage.SOURCE);
                job = Objects.requireNonNull(client.create(job).block(), "Migration job creation returned no result");
                var result = view(job);
                launch(job, ticket, this::preparePreview);
                return result;
            } catch (RuntimeException error) { ticket.close(); throw error; }
        }).cache();
    }

    public Mono<JobView> confirm(Actor actor, String id, ConfirmInput input) {
        return blocking(() -> {
            requireAdmin(actor);
            var ticket = reserve(id);
            try {
                var job = get(id);
                if (job.getState() != V2MigrationJob.State.READY || input == null) { throw conflict("该迁移尚不可确认"); }
                requireVersion(job, input.version());
                if (!actor.username().equals(job.getSpec().actor())) { throw conflict("请由创建预览的原超级管理员确认"); }
                requireRunner(job);
                var raw = verifyForConfirmation(job);
                if (!input.confirmSnapshots()) { throw conflict("请确认使用当前QSO生成独立卡面快照"); }
                V2MigrationReview.requireConfirmed(job.getDraft(), new V2MigrationReview.Values(input.callsign(),
                    input.confirmedQsoStationCallsign(), input.designs(), input.receivedLinks(), input.confirmSnapshots(), false));
                if (input.designs() == null || input.receivedLinks() == null
                    || input.designs().values().stream().anyMatch(Objects::isNull)
                    || input.receivedLinks().values().stream().anyMatch(Objects::isNull)) {
                    throw conflict("请完成卡款及收到实物关联核对");
                }
                var stations = raw.stream().filter(source -> "StationProfile".equals(source.getKind()))
                    .map(V2StationProfileConversion::convert).toList();
                // Freeze the actual field before any target intent is saved, including for an old READY draft.
                String qsoCall = V2MigrationReview.resolveQsoStationCallsign(
                    V2StationProfileConversion.mainCallsign(stations), input.confirmedQsoStationCallsign());
                var choices = new V2MigrationTargets.Choices(id, input.callsign(), job.getSpec().actor(),
                    job.getSpec().accountCreatedAt(), Instant.now(), qsoCall,
                    Map.copyOf(input.designs()), Map.copyOf(input.receivedLinks()), true);
                var plan = assemble(job, choices, raw);
                job.setChoices(choices);
                job.setTotal(plan.records().size());
                job.setState(V2MigrationJob.State.RUNNING);
                job.setStage(V2MigrationJob.Stage.PREFLIGHT);
                job.setReason(null);
                try { job = save(job); }
                catch (RuntimeException error) {
                    if (error instanceof OptimisticLockingFailureException) { throw error; }
                    maintenance.restoreHold(MAINTENANCE_OWNER).block();
                    throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        "迁移确认写入结果待核对，业务保持维护；请重启Halo后刷新，已暂停则手动继续，仍待确认则重新确认");
                }
                var result = view(job);
                launch(job, ticket, this::execute);
                return result;
            } catch (RuntimeException error) { ticket.close(); throw error; }
        }).cache();
    }

    public Mono<JobView> resume(Actor actor, String id, Long version) {
        return blocking(() -> {
            requireAdmin(actor);
            requireStarted();
            var ticket = reserve(id);
            try {
                var job = get(id);
                requireVersion(job, version);
                if (job.getState() != V2MigrationJob.State.PAUSED) { throw conflict("只有暂停的迁移可继续"); }
                requireRunner(job);
                maintenance.restoreHold(MAINTENANCE_OWNER).block();
                job.setState(V2MigrationJob.State.RUNNING);
                job.setReason(null);
                job = save(job);
                var result = view(job);
                launch(job, ticket, this::execute);
                return result;
            } catch (RuntimeException error) { ticket.close(); throw error; }
        }).cache();
    }

    private void preparePreview(V2MigrationJob original) {
        String id = original.getMetadata().getName();
        var job = get(id);
        requireRunner(job);
        var raw = reader.readAll().collectList().block();
        var snapshot = V2SourceSnapshot.capture(raw);
        job.setSource(new V2MigrationSources.Descriptor(id, snapshot.sources().size(), snapshot.sha256()));
        job = save(job);
        sources.prepare(id, snapshot).block();
        job = stage(job, V2MigrationJob.Stage.ATTACHMENTS);
        requireRunner(job);
        job.setAttachments(attachments.capture(raw));
        V2SourceSnapshot.requireUnchanged(snapshot, reader.readAll().collectList().block());
        V2MigrationPreview.plan(raw, job.getSpec().browserTimeZone(), job.getSpec().serverTimeZone());
        job.setStage(V2MigrationJob.Stage.REVIEW);
        job.setState(V2MigrationJob.State.READY);
        save(job);
    }

    private void execute(V2MigrationJob original) {
        String id = original.getMetadata().getName();
        maintenance.restoreHold(MAINTENANCE_OWNER).block();
        var job = stage(get(id), V2MigrationJob.Stage.PREFLIGHT);
        requireRunner(job);
        requireConfirmed(job);
        var snapshot = sources.read(job.getSource()).block();
        V2SourceSnapshot.requireUnchanged(snapshot, reader.readAll().collectList().block());
        attachments.verify(job.getAttachments());
        if (!job.isInitialized()) {
            inventory.requireEmptyBusiness();
            job.setInitialized(true);
            job = save(job);
        }
        if (job.getTargets() == null) {
            job = stage(job, V2MigrationJob.Stage.PREPARE);
            // A previously confirmed run keeps its original choice, even if the preview now has a default.
            var plan = assemble(job, job.getChoices(), snapshot.sources().stream().map(V2SourceSnapshot.Source::read).toList());
            requireRunner(job);
            job.setTargets(writer.prepare(id, plan));
            job = save(job);
        }
        job = stage(job, V2MigrationJob.Stage.WRITE);
        final var running = job;
        writer.execute(job.getTargets(), () -> requireRunner(running));
        job = stage(get(id), V2MigrationJob.Stage.VERIFY);
        attachments.verify(job.getAttachments());
        V2SourceSnapshot.requireUnchanged(snapshot, reader.readAll().collectList().block());
        requireRunner(job);
        job.setCompleted(job.getTotal());
        job = stage(job, V2MigrationJob.Stage.AUDIT);
        final var completed = job;
        maintenance.owned(MAINTENANCE_OWNER, () -> audit.append(event(completed))).block();
        job.setState(V2MigrationJob.State.COMPLETED);
        job.setStage(V2MigrationJob.Stage.COMPLETE);
        job.setReason(null);
        job.setFinishedAt(Instant.now());
        save(job);
        maintenance.finish(MAINTENANCE_OWNER);
    }

    private V2MigrationTargets.Plan assemble(V2MigrationJob job, V2MigrationTargets.Choices choices,
                                             List<Unstructured> raw) {
        if (job.getAttachments() == null) { throw conflict("图片预检尚未完成"); }
        return V2MigrationTargets.assemble(raw, job.getSpec().browserTimeZone(),
            job.getSpec().serverTimeZone(), choices, job.getAttachments().imagesByDesign());
    }

    private List<Unstructured> verifyForConfirmation(V2MigrationJob job) {
        try {
            var snapshot = archivedSnapshot(job);
            V2SourceSnapshot.requireUnchanged(snapshot, reader.readAll().collectList().block());
            attachments.verify(job.getAttachments());
            return snapshot.sources().stream().map(V2SourceSnapshot.Source::read).toList();
        } catch (RuntimeException error) {
            throw conflict("来源或图片预检已失效，请重新核对并预览（" + safeErrorCode(error) + "）");
        }
    }

    private List<Unstructured> archived(V2MigrationJob job) {
        return archivedSnapshot(job).sources().stream().map(V2SourceSnapshot.Source::read).toList();
    }

    private V2SourceSnapshot.Snapshot archivedSnapshot(V2MigrationJob job) {
        if (job.getSource() == null || !job.getMetadata().getName().equals(job.getSource().taskId())) {
            throw conflict("迁移源清单不完整或归属不一致");
        }
        return Objects.requireNonNull(sources.read(job.getSource()).block());
    }

    private void launch(V2MigrationJob job, QslMaintenance.TaskLease ticket, Work work) {
        try {
            executor.execute(() -> {
                try { work.run(job); }
                catch (RuntimeException error) { failure(job, error); }
                finally { ticket.close(); }
            });
        } catch (RuntimeException error) {
            failure(job, error);
            throw error;
        }
    }

    /** Never exposes exception messages: source values, paths and old credentials can occur in them. */
    private void failure(V2MigrationJob original, RuntimeException error) {
        String id = original.getMetadata().getName();
        if (original.getState() == V2MigrationJob.State.RUNNING) { maintenance.restoreHold(MAINTENANCE_OWNER).block(); }
        try {
            var job = get(id);
            if (job.getState() == V2MigrationJob.State.COMPLETED) {
                maintenance.finishIfOwned(MAINTENANCE_OWNER);
                return;
            }
            if (job.getState() == V2MigrationJob.State.READY) { return; }
            LOG.warn("Migration task {} stopped at {} ({})", id, job.getStage(), safeErrorCode(error));
            boolean confirmed = job.getChoices() != null;
            job.setState(confirmed ? V2MigrationJob.State.PAUSED : V2MigrationJob.State.FAILED);
            job.setReason("迁移在" + stageLabel(job.getStage()) + "阶段未完成（" + safeErrorCode(error) + "）；"
                + (confirmed ? "业务保持维护，请核对后手动继续，已写对象不会重复创建" : "尚未写入业务，请核对后重新预览"));
            save(job);
        } catch (RuntimeException statusError) {
            LOG.error("Migration task {} could not persist its interruption status; restart requires manual recovery", id);
        }
    }

    private static String safeErrorCode(RuntimeException error) {
        if (error instanceof V2MigrationAttachments.InvalidAttachments value) { return value.code(); }
        if (error instanceof V2MigrationSources.InvalidArchive value) { return value.code(); }
        if (error instanceof V2SourceSnapshot.InvalidSnapshot value) { return value.code(); }
        // The writer has a fixed code/ordinal vocabulary; arbitrary storage messages are excluded.
        if (error instanceof IllegalStateException && error.getMessage() != null
            && error.getMessage().matches("[A-Z_]+ \\(ordinal [0-9]+\\)")) {
            return error.getMessage();
        }
        return error.getClass().getSimpleName();
    }

    private void requireConfirmed(V2MigrationJob job) {
        var choices = job.getChoices();
        if (choices == null || !job.getMetadata().getName().equals(choices.planId())
            || !job.getSpec().actor().equals(choices.owner())
            || !job.getSpec().accountCreatedAt().equals(choices.ownerAccountCreatedAt())
            || choices.confirmedAt() == null || job.getAttachments() == null
            || job.getSource() == null || !job.getMetadata().getName().equals(job.getSource().taskId())
            || job.getTargets() != null && !job.getMetadata().getName().equals(job.getTargets().taskId())) {
            throw conflict("固定迁移计划不完整或归属不一致");
        }
    }

    private void requireRunner(V2MigrationJob job) {
        requireStarted();
        requireAccount(job.getSpec().actor(), job.getSpec().accountCreatedAt());
    }

    private User requireAccount(String username, Instant identity) {
        var actor = access.actorFor(username).block();
        var user = client.fetch(User.class, username).block();
        if (actor == null || !actor.superuser() || user == null || user.getSpec() == null
            || Boolean.TRUE.equals(user.getSpec().getDisabled()) || user.getMetadata().getDeletionTimestamp() != null
            || user.getMetadata().getCreationTimestamp() == null
            || identity != null && !identity.equals(user.getMetadata().getCreationTimestamp())) {
            throw conflict("原执行超管的身份或权限已变化，恢复后再继续");
        }
        return user;
    }

    private QslMaintenance.TaskLease reserve(String id) {
        requireStarted();
        var ticket = maintenance.resumeTask(MAINTENANCE_OWNER);
        try {
            if (allJobs().stream().anyMatch(job -> !job.getMetadata().getName().equals(id)
                && (job.getState() == V2MigrationJob.State.RUNNING || job.getState() == V2MigrationJob.State.PAUSED))) {
                throw conflict("已有确认的迁移任务，请先手动继续并完成当前任务");
            }
            return ticket;
        } catch (RuntimeException error) { ticket.close(); throw error; }
    }

    private void requireStarted() {
        if (!started || Thread.currentThread().isInterrupted()) { throw conflict("插件已停止，迁移需手动继续"); }
    }

    private List<V2MigrationJob> allJobs() {
        return Objects.requireNonNull(client.listAll(V2MigrationJob.class, ListOptions.builder().build(),
            Sort.by(Sort.Direction.DESC, "metadata.creationTimestamp")).collectList().block());
    }

    private V2MigrationJob get(String id) {
        if (id == null || !id.matches("v2-migration-[a-f0-9-]{36}")) { throw conflict("迁移任务编号无效"); }
        return client.fetch(V2MigrationJob.class, id)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "迁移任务不存在"))).block();
    }

    private V2MigrationJob save(V2MigrationJob job) {
        return Objects.requireNonNull(client.update(job).block(), "Migration state write returned no result");
    }

    private V2MigrationJob stage(V2MigrationJob job, V2MigrationJob.Stage value) {
        job.setStage(value);
        return save(job);
    }

    private JobView view(V2MigrationJob job) {
        int completed = job.getCompleted();
        if (job.getTargets() != null && job.getState() != V2MigrationJob.State.COMPLETED) {
            completed = Math.toIntExact(Objects.requireNonNull(client.listAll(V2MigrationItem.class,
                ListOptions.builder().build(), Sort.unsorted())
                .filter(item -> item.getSpec() != null && job.getMetadata().getName().equals(item.getSpec().taskId())
                    && item.getState() == V2MigrationItem.State.WRITTEN).count().block()));
        }
        return new JobView(job.getMetadata().getName(), job.getMetadata().getVersion(), job.getState(),
            job.getStage(), job.getSpec().actor(), job.getSpec().createdAt(), job.getReason(), completed, job.getTotal(),
            job.getTargets() == null ? null : job.getTargets().callsignId());
    }

    private static AuditEvent event(V2MigrationJob job) {
        String id = job.getMetadata().getName();
        return new AuditEvent(id + ":COMPLETE_V2_MIGRATION", job.getChoices().confirmedAt(), job.getSpec().actor(),
            job.getTargets().callsignId(), "V2MigrationJob", id, "COMPLETE_V2_MIGRATION",
            List.of(new AuditEvent.Change("sourceSha256", null, job.getSource().snapshotSha256()),
                new AuditEvent.Change("targetSha256", null, job.getTargets().manifestHash()),
                new AuditEvent.Change("browserTimeZone", null, job.getSpec().browserTimeZone()),
                new AuditEvent.Change("serverTimeZone", null, job.getSpec().serverTimeZone()),
                new AuditEvent.Change("targetCount", null, Integer.toString(job.getTotal()))));
    }

    private static String text(Unstructured source, String field) {
        Object spec = source.getData().get("spec");
        if (!(spec instanceof Map<?, ?> fields)) { return null; }
        Object value = fields.get(field);
        return value instanceof String string ? string : null;
    }

    private static void requireAdmin(Actor actor) {
        if (actor == null || !actor.superuser()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅超级管理员可迁移2.x数据");
        }
    }

    private static void requireVersion(V2MigrationJob job, Long version) {
        if (version == null || !version.equals(job.getMetadata().getVersion())) { throw conflict("迁移任务已变化，请刷新后核对"); }
    }

    private static void requireZone(String value) {
        try {
            if (value == null || value.isBlank()) { throw conflict("请明确浏览器时区及旧服务器时区"); }
            ZoneId.of(value);
        } catch (DateTimeException error) { throw conflict("时区名称无效，请重新核对"); }
    }

    private static String stageLabel(V2MigrationJob.Stage stage) {
        if (stage == null) { return "任务读取"; }
        return switch (stage) {
            case SOURCE -> "来源归档";
            case ATTACHMENTS -> "图片核验";
            case REVIEW -> "预览核对";
            case PREFLIGHT -> "执行前校验";
            case PREPARE -> "目标清单保存";
            case WRITE -> "业务写入";
            case VERIFY -> "最终核验";
            case AUDIT -> "完成审计";
            case COMPLETE -> "完成状态保存";
        };
    }

    private static <T> Mono<T> blocking(java.util.concurrent.Callable<T> action) {
        return Mono.fromCallable(action).subscribeOn(Schedulers.boundedElastic());
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    @FunctionalInterface private interface Work { void run(V2MigrationJob job); }
}
