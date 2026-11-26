package com.bi1kbu.qsl.backup;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.ApplicationNotificationService;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.core.env.Environment;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.User;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** A single bounded worker performs durable backup/restore jobs, independently of the browser. */
@Component
public class BackupService {
    private final ReactiveExtensionClient client;
    private final AccessControl access;
    private final AuditWriter audit;
    private final QslMaintenance maintenance;
    private final BackupStore store;
    private final BackupInventory inventory;
    private final BackupRestorer restorer;
    private final ApplicationNotificationService notifications;
    private final BackupArchive archive = new BackupArchive();
    private ExecutorService executor;
    private volatile boolean started;

    public BackupService(ReactiveExtensionClient client, AccessControl access, AuditWriter audit,
        QslMaintenance maintenance, BackupStore store, Environment environment,
        run.halo.app.core.extension.service.AttachmentService attachments, ApplicationNotificationService notifications) {
        this.client = client;
        this.access = access;
        this.audit = audit;
        this.maintenance = maintenance;
        this.store = store;
        this.notifications = notifications;
        var files = new BackupFiles(client, environment, attachments);
        inventory = new BackupInventory(client, files);
        restorer = new BackupRestorer(client, inventory, files);
    }

    public record JobView(String id, BackupJob.Kind kind, BackupJob.State state, String actor,
        Instant createdAt, Instant finishedAt, String reason, long size, String sha256,
        int completed, int total, Boolean detachAccounts, String policyName) { }
    public record PolicyView(String name, String displayName) { }
    public record Overview(boolean maintaining, List<JobView> jobs, List<PolicyView> policies) { }
    public record Detail(JobView job, BackupRestorer.Preview preview) { }
    public record RestoreInput(boolean detachAccounts, boolean confirmMissingFiles) { }

    public void start() {
        executor = Executors.newSingleThreadExecutor(task -> {
            var thread = new Thread(task, "qsl-backup"); thread.setDaemon(true); return thread;
        });
        for (var job : client.listAll(BackupJob.class, ListOptions.builder().build(), Sort.unsorted()).toIterable()) {
            if (job.getState() == BackupJob.State.RESTORING || job.getState() == BackupJob.State.PAUSED) {
                maintenance.restoreHold(job.getMetadata().getName()).block();
                job.setState(BackupJob.State.PAUSED);
                job.setReason("Halo重启，恢复保持维护状态；请核对后手动继续");
                client.update(job).block();
            } else if (job.getState() == BackupJob.State.PREPARING) {
                job.setState(BackupJob.State.FAILED);
                job.setReason("Halo重启，尚未完成的备份或上传预检已结束；可清理文件后重新发起");
                client.update(job).block();
            }
        }
        started = true;
    }

    public void stop() {
        started = false;
        if (executor != null) {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)) { executor.shutdownNow(); }
            } catch (InterruptedException error) { executor.shutdownNow(); Thread.currentThread().interrupt(); }
        }
    }

    public Mono<Overview> list(Actor actor) {
        return blocking(() -> {
            requireAdmin(actor);
            var jobs = client.listAll(BackupJob.class, ListOptions.builder().build(),
                Sort.by(Sort.Direction.DESC, "metadata.creationTimestamp")).map(BackupService::view).collectList().block();
            var policies = client.listAll(Policy.class, ListOptions.builder().build(), Sort.by("metadata.name"))
                .filter(policy -> policy.getSpec() != null && "local".equals(policy.getSpec().getTemplateName()))
                .map(policy -> new PolicyView(policy.getMetadata().getName(), policy.getSpec().getDisplayName()))
                .collectList().block();
            return new Overview(maintenance.isMaintaining(), jobs, policies);
        });
    }

    public Mono<Detail> detail(Actor actor, String id) {
        return blocking(() -> {
            requireAdmin(actor);
            var job = get(id);
            BackupRestorer.Preview preview = null;
            if (job.getSpec().kind() == BackupJob.Kind.RESTORE && job.getState() == BackupJob.State.READY) {
                preview = restorer.preview(inventory.validate(store.stage(id)), store.stage(id));
            }
            return new Detail(view(job), preview);
        });
    }

    public Mono<JobView> create(Actor actor) {
        return blocking(() -> {
            requireAdmin(actor);
            String id = "backup-" + UUID.randomUUID();
            var ticket = reserve(id);
            try {
                var job = newJob(id, actor, BackupJob.Kind.BACKUP, null);
                launch(job, this::export, ticket);
                return view(job);
            } catch (Exception error) { ticket.close(); throw error; }
        });
    }

    /** Raw-body streaming avoids the host's small multipart limit and any whole-file byte array. */
    public Mono<JobView> upload(Actor actor, String policy, Flux<DataBuffer> content) {
        return Mono.defer(() -> {
            requireAdmin(actor);
            String id = "backup-" + UUID.randomUUID();
            var upload = new Upload(id, actor, policy);
            return Mono.usingWhen(Mono.just(upload), resource -> resource.created.flatMap(job -> {
                var size = new AtomicLong();
                Flux<DataBuffer> bounded = content.handle((buffer, sink) -> {
                    if (size.addAndGet(buffer.readableByteCount()) > BackupArchive.DEFAULT_LIMIT) {
                        DataBufferUtils.release(buffer);
                        sink.error(new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "ZIP不能超过1 GiB"));
                    } else { sink.next(buffer); }
                });
                return Mono.fromCallable(() -> store.archive(job.getMetadata().getName()))
                    .flatMap(path -> DataBufferUtils.write(bounded, path,
                        StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))
                    .then(blocking(() -> {
                        resource.handoff(job);
                        return view(job);
                    }));
            }), resource -> Mono.empty(), (resource, error) -> resource.close(error),
                resource -> resource.close(new IllegalStateException("上传中断")));
        });
    }

    private final class Upload {
        private volatile QslMaintenance.TaskLease ticket;
        private final Mono<BackupJob> created;
        private boolean handedOff;
        private boolean closing;

        private Upload(String id, Actor actor, String policy) {
            // A cancelled upload still waits for its record creation before recording its final state.
            created = blocking(() -> {
                // Reserve inside cached creation: cancellation before resource acquisition owns no ticket.
                ticket = reserve(id);
                inventory.requireEmpty(); restorer.requirePolicy(policy);
                return newJob(id, actor, BackupJob.Kind.RESTORE, policy);
            }).cache();
        }

        private synchronized void handoff(BackupJob job) {
            if (closing) { throw new IllegalStateException("上传中断"); }
            handedOff = true;
            try { launch(job, BackupService.this::prepareRestore, ticket); }
            catch (RuntimeException error) { handedOff = false; throw error; }
        }

        private Mono<Void> close(Throwable error) {
            synchronized (this) {
                if (handedOff) { return Mono.empty(); }
                closing = true;
            }
            return created.materialize().flatMap(result -> blocking(() -> {
                try { if (result.hasValue()) { failure(result.get(), error); } }
                finally { if (ticket != null) { ticket.close(); } }
                return true;
            })).then();
        }
    }

    public Mono<JobView> restore(Actor actor, String id, RestoreInput input) {
        return blocking(() -> {
            requireAdmin(actor);
            var ticket = reserve(id);
            try {
                var job = get(id);
                if (job.getSpec().kind() != BackupJob.Kind.RESTORE || job.getState() != BackupJob.State.READY) {
                    throw conflict("该记录不是可确认的恢复预检");
                }
                requireRunner(job);
                var manifest = inventory.validate(store.stage(id));
                if (!BackupArchive.sha256(store.stage(id).resolve("manifest.json")).equals(job.getManifestSha256())) {
                    throw conflict("预检清单已变化，请重新上传归档");
                }
                var preview = restorer.preflight(manifest, store.stage(id), job.getPolicyName());
                if (preview.detachAccounts() != input.detachAccounts()) { throw conflict("账号匹配情况已变化，请刷新预检"); }
                if (!preview.missingAttachments().isEmpty() && !input.confirmMissingFiles()) {
                    throw conflict("请明确确认备份中原本缺失的附件文件");
                }
                job.setDetachAccounts(preview.detachAccounts());
                job.setTotal(manifest.records().size() + manifest.attachments().size());
                job.setState(BackupJob.State.RESTORING);
                BackupJob saved;
                try { saved = client.update(job).block(); }
                catch (RuntimeException error) {
                    // A version conflict is definitely unwritten; other save failures can be ambiguous.
                    if (error instanceof OptimisticLockingFailureException) { throw error; }
                    preserveRestoreHold(job, error);
                    throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        "恢复任务状态写入结果待核对，业务保持维护关闭；请重启Halo后刷新记录：已暂停则手动继续，仍待确认则重新确认", error);
                }
                launch(saved, this::restoreData, ticket);
                return view(saved);
            } catch (Exception error) { ticket.close(); throw error; }
        });
    }

    public Mono<JobView> resume(Actor actor, String id) {
        return blocking(() -> {
            requireAdmin(actor);
            if (!started) { throw conflict("插件已停止，任务需手动继续"); }
            var ticket = maintenance.resumeTask(id);
            try {
                var job = get(id);
                if (job.getState() != BackupJob.State.PAUSED || job.getSpec().kind() != BackupJob.Kind.RESTORE) {
                    throw conflict("只有中断的恢复可继续");
                }
                requireRunner(job);
                maintenance.restoreHold(id).block();
                job.setState(BackupJob.State.RESTORING); job.setReason(null);
                var saved = client.update(job).block();
                launch(saved, this::restoreData, ticket);
                return view(saved);
            } catch (Exception error) { ticket.close(); throw error; }
        });
    }

    public Mono<JobView> clean(Actor actor, String id) {
        return blocking(() -> {
            requireAdmin(actor);
            try (var ticket = reserve(id)) {
                var job = get(id);
                if (job.getState() == BackupJob.State.PREPARING || job.getState() == BackupJob.State.RESTORING
                    || job.getState() == BackupJob.State.PAUSED) { throw conflict("不能删除续办所需文件"); }
                append(job, "CLEAN_BACKUP_FILES", actor.username());
                store.clean(id);
                job.setState(BackupJob.State.CLEANED);
                return view(client.update(job).block());
            }
        });
    }

    public Mono<Path> download(Actor actor, String id) {
        return blocking(() -> {
            requireAdmin(actor);
            var job = get(id);
            if (job.getSpec().kind() != BackupJob.Kind.BACKUP || job.getState() != BackupJob.State.READY) {
                throw conflict("备份尚未完成或文件已清理");
            }
            var path = store.archive(id);
            if (!Files.isRegularFile(path) || Files.size(path) != job.getSize()
                || !BackupArchive.sha256(path).equals(job.getSha256())) { throw conflict("备份文件缺失或已变化"); }
            append(job, "DOWNLOAD_BACKUP", actor.username());
            return path;
        });
    }

    private void export(BackupJob original) throws Exception {
        var job = get(original.getMetadata().getName());
        String id = job.getMetadata().getName();
        requireRunner(job);
        append(job, "CREATE_BACKUP", job.getSpec().actor());
        maintenance.begin(id).block();
        try {
            var manifest = inventory.export(store.stage(id), () -> requireRunner(job));
            archive.create(store.stage(id), store.archive(id));
            job.setTotal(manifest.records().size() + manifest.attachments().size());
            job.setCompleted(job.getTotal());
            job.setSize(Files.size(store.archive(id)));
            job.setSha256(BackupArchive.sha256(store.archive(id)));
            job.setState(BackupJob.State.READY); job.setFinishedAt(Instant.now());
            client.update(job).block();
        } finally { maintenance.finish(id); }
    }

    private void prepareRestore(BackupJob original) throws Exception {
        var job = get(original.getMetadata().getName());
        String id = job.getMetadata().getName();
        requireRunner(job);
        Path stage = store.stage(id);
        Files.createDirectory(stage);
        archive.extract(store.archive(id), stage);
        var manifest = inventory.validate(stage);
        var preview = restorer.preflight(manifest, stage, job.getPolicyName());
        job.setDetachAccounts(preview.detachAccounts());
        job.setTotal(manifest.records().size() + manifest.attachments().size());
        job.setSize(Files.size(store.archive(id))); job.setSha256(BackupArchive.sha256(store.archive(id)));
        job.setManifestSha256(BackupArchive.sha256(stage.resolve("manifest.json")));
        job.setState(BackupJob.State.READY);
        client.update(job).block();
    }

    private void restoreData(BackupJob original) throws Exception {
        String id = original.getMetadata().getName();
        maintenance.restoreHold(id).block();
        var job = get(id);
        requireRunner(job);
        if (!BackupArchive.sha256(store.archive(id)).equals(job.getSha256())) { throw conflict("上传归档已变化，不能继续"); }
        if (!BackupArchive.sha256(store.stage(id).resolve("manifest.json")).equals(job.getManifestSha256())) {
            throw conflict("预检清单已变化，不能继续");
        }
        var manifest = inventory.validate(store.stage(id));
        // Restored pending business is historical even when this process created the backup.
        notifications.resetSession();
        if (!job.isRestoreInitialized()) {
            restorer.preflight(manifest, store.stage(id), job.getPolicyName());
            job.setRestoreInitialized(true);
            job = client.update(job).block();
        }
        if (!job.isDataRestored()) {
            var current = restorer.preview(manifest, store.stage(id));
            if (current.detachAccounts() && !Boolean.TRUE.equals(job.getDetachAccounts())) {
                job.setDetachAccounts(true);
                job = client.update(job).block();
            }
            final var restoring = job;
            restorer.restore(restoring, manifest, store.stage(id), done -> {
                if (done % 32 == 0) {
                    var progress = get(id); progress.setCompleted(done); client.update(progress).block();
                }
            }, () -> requireRunner(restoring));
            job = get(id); job.setCompleted(job.getTotal()); job.setDataRestored(true);
            job = client.update(job).block();
        }
        if (!Boolean.TRUE.equals(job.getDetachAccounts()) && restorer.preview(manifest, store.stage(id)).detachAccounts()) {
            job.setDetachAccounts(true);
            job = client.update(job).block();
        }
        if (Boolean.TRUE.equals(job.getDetachAccounts())) {
            final var detached = job;
            restorer.detachRestoredAccounts(detached, manifest, store.stage(id), () -> requireRunner(detached));
        }
        final var claimCheck = job;
        restorer.recheckRestoredProfileClaims(claimCheck, manifest, store.stage(id), () -> requireRunner(claimCheck));
        final var completed = job;
        String action = Boolean.TRUE.equals(completed.getDetachAccounts())
            ? "RESTORE_BACKUP_DETACHED" : "RESTORE_BACKUP";
        maintenance.owned(id, () -> audit.append(event(completed, action, completed.getSpec().actor()))).block();
        job = get(id); job.setState(BackupJob.State.COMPLETED); job.setReason(null); job.setFinishedAt(Instant.now());
        client.update(job).block();
        maintenance.finish(id);
    }

    private BackupJob newJob(String id, Actor actor, BackupJob.Kind kind, String policy) throws IOException {
        var user = client.get(User.class, actor.username()).block();
        var job = new BackupJob(); job.setMetadata(RequestIdentity.metadata(id));
        job.setSpec(new BackupJob.Spec(kind, actor.username(), user.getMetadata().getCreationTimestamp(), Instant.now()));
        job.setState(BackupJob.State.PREPARING); job.setPolicyName(policy);
        store.create(id);
        return client.create(job).block();
    }

    private void launch(BackupJob job, Work work, QslMaintenance.TaskLease ticket) {
        try {
            executor.execute(() -> {
                try { work.run(job); }
                catch (Exception error) { if (started) { failure(job, error); } }
                finally { ticket.close(); }
            });
        } catch (RuntimeException error) {
            if (job.getState() == BackupJob.State.RESTORING) { preserveRestoreHold(job, error); }
            failure(job, error);
            throw error;
        }
    }

    private void preserveRestoreHold(BackupJob job, RuntimeException error) {
        try { maintenance.restoreHold(job.getMetadata().getName()).block(); }
        catch (RuntimeException holdError) { error.addSuppressed(holdError); }
    }

    private void failure(BackupJob original, Throwable error) {
        var job = get(original.getMetadata().getName());
        if (job.getState() == BackupJob.State.COMPLETED || job.getState() == BackupJob.State.READY) {
            if (job.getSpec().kind() == BackupJob.Kind.RESTORE && job.getState() == BackupJob.State.COMPLETED) {
                maintenance.finishIfOwned(job.getMetadata().getName());
            }
            return;
        }
        job.setState(job.getState() == BackupJob.State.RESTORING ? BackupJob.State.PAUSED : BackupJob.State.FAILED);
        job.setReason(error instanceof ResponseStatusException status ? status.getReason()
            : "文件或数据处理未完成，请核对归档、目标存储空间及服务器记录；已恢复的数据不会重复创建");
        client.update(job).block();
    }

    private QslMaintenance.TaskLease reserve(String id) {
        if (!started) {
            throw conflict("已有维护或备份恢复任务，请先完成当前任务");
        }
        return maintenance.reserveTask(id);
    }

    private void requireRunner(BackupJob job) {
        if (!started || Thread.currentThread().isInterrupted()) { throw conflict("插件已停止，任务需手动继续"); }
        var actor = access.actorFor(job.getSpec().actor()).block();
        var user = client.fetch(User.class, job.getSpec().actor()).block();
        if (actor == null || !actor.superuser() || user == null
            || !job.getSpec().accountCreatedAt().equals(user.getMetadata().getCreationTimestamp())) {
            throw conflict("原执行超管的身份或权限已变化，恢复后再继续");
        }
    }

    private BackupJob get(String id) {
        try { store.directory(id); }
        catch (IOException | IllegalArgumentException error) { throw conflict("备份编号无效"); }
        return client.get(BackupJob.class, id).block();
    }

    private void append(BackupJob job, String action, String actor) {
        var value = event(job, action, actor);
        if (action.equals("DOWNLOAD_BACKUP") || action.equals("CLEAN_BACKUP_FILES")) {
            value = new AuditEvent(value.id() + ":" + UUID.randomUUID(), Instant.now(), actor,
                null, value.resource(), value.objectId(), action, value.changes());
        }
        audit.append(value).block();
    }
    private static AuditEvent event(BackupJob job, String action, String actor) {
        return new AuditEvent(job.getMetadata().getName() + ":" + action, job.getSpec().createdAt(), actor,
            null, "BackupJob", job.getMetadata().getName(), action,
            List.of(new AuditEvent.Change("archiveSha256", null, job.getSha256()),
                new AuditEvent.Change("detachAllAccounts", null, String.valueOf(job.getDetachAccounts()))));
    }

    private static void requireAdmin(Actor actor) {
        if (!actor.superuser()) { throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅超级管理员可备份和恢复QSL"); }
    }

    private static JobView view(BackupJob job) {
        var spec = job.getSpec();
        return new JobView(job.getMetadata().getName(), spec.kind(), job.getState(), spec.actor(),
            spec.createdAt(), job.getFinishedAt(), job.getReason(), job.getSize(), job.getSha256(),
            job.getCompleted(), job.getTotal(), job.getDetachAccounts(), job.getPolicyName());
    }

    private static <T> Mono<T> blocking(java.util.concurrent.Callable<T> action) {
        return Mono.fromCallable(action).subscribeOn(Schedulers.boundedElastic());
    }

    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
    @FunctionalInterface private interface Work { void run(BackupJob job) throws Exception; }
}
