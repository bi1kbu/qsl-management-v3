package com.bi1kbu.qsl.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.application.ApplicationNotificationService;
import com.bi1kbu.qsl.audit.AuditRetention;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.security.AccessControl;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.env.Environment;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class BackupServiceLifecycleTest {
    @TempDir Path temp;

    @Test
    @Timeout(5)
    void resumeRejectsAnotherMaintenanceOwnerBeforeChangingTheJob() throws Exception {
        var fixture = new RestoreFixture();
        fixture.maintenance.begin("migration").block();
        try {
            assertThatThrownBy(() -> fixture.service.resume(fixture.actor, fixture.id).block())
                .isInstanceOfSatisfying(ResponseStatusException.class,
                    error -> assertThat(error.getStatusCode().value()).isEqualTo(409));
            verify(fixture.client, never()).update(any(BackupJob.class));
            assertThat(fixture.job.getState()).isEqualTo(BackupJob.State.PAUSED);
            fixture.maintenance.owned("migration", () -> Mono.just("still held")).block();
        } finally {
            fixture.service.stop();
        }
    }

    @Test
    @Timeout(5)
    void restoreConfirmationReservesAdmissionBeforeTheWorkerTakesMaintenance() throws Exception {
        var fixture = new RestoreFixture();
        fixture.prepareArchive();
        when(fixture.client.update(any(BackupJob.class))).thenAnswer(call -> {
            BackupJob updated = call.getArgument(0);
            if (updated.getState() == BackupJob.State.RESTORING && !updated.isRestoreInitialized()) {
                assertThat(fixture.maintenance.isMaintaining()).isFalse();
                assertThatThrownBy(() -> fixture.maintenance.reserveTask("migration"))
                    .isInstanceOf(ResponseStatusException.class);
                assertThatThrownBy(() -> fixture.maintenance.begin("migration").block())
                    .isInstanceOf(ResponseStatusException.class);
            }
            return fixture.persist(updated);
        });
        try {
            fixture.service.restore(fixture.actor, fixture.id, new BackupService.RestoreInput(false, false)).block();
            assertThat(fixture.settled.await(2, TimeUnit.SECONDS)).isTrue();
            fixture.service.stop();
            assertThat(fixture.job.getState()).isEqualTo(BackupJob.State.COMPLETED);
            try (var ticket = fixture.maintenance.reserveTask("migration")) {
                assertThat(fixture.maintenance.isMaintaining()).isFalse();
            }
        } finally {
            fixture.service.stop();
        }
    }

    @Test
    @Timeout(5)
    void pausedRestoreCompletesUnderItsOwnHoldAndReopensBusiness() throws Exception {
        var fixture = new RestoreFixture();
        fixture.prepareArchive();
        fixture.job.setState(BackupJob.State.PAUSED);
        fixture.maintenance.restoreHold(fixture.id).block();
        try {
            fixture.service.resume(fixture.actor, fixture.id).block();
            assertThat(fixture.settled.await(2, TimeUnit.SECONDS)).isTrue();
            fixture.service.stop();
            assertThat(fixture.job.getState()).isEqualTo(BackupJob.State.COMPLETED);
            var order = org.mockito.Mockito.inOrder(fixture.notifications, fixture.client);
            order.verify(fixture.notifications).resetSession();
            order.verify(fixture.client).create(any(AuditRetention.class));
            assertThat(fixture.maintenance.run(() -> Mono.just("open")).block()).isEqualTo("open");
        } finally {
            fixture.service.stop();
        }
    }

    @Test
    @Timeout(5)
    void failedResumeStateSaveKeepsItsExistingHold() throws Exception {
        var fixture = new RestoreFixture();
        fixture.maintenance.restoreHold(fixture.id).block();
        when(fixture.client.update(any(BackupJob.class))).thenReturn(Mono.error(new IllegalStateException("save failed")));
        try {
            assertThatThrownBy(() -> fixture.service.resume(fixture.actor, fixture.id).block())
                .hasMessageContaining("save failed");
            fixture.maintenance.owned(fixture.id, () -> Mono.just("still held")).block();
            try (var ticket = fixture.maintenance.resumeTask(fixture.id)) {
                assertThat(fixture.maintenance.isMaintaining()).isTrue();
            }
            verify(fixture.client, never()).create(any(AuditRetention.class));
        } finally {
            fixture.service.stop();
        }
    }

    @Test
    @Timeout(5)
    void versionConflictInInitialConfirmationDoesNotAcquireMaintenance() throws Exception {
        var fixture = new RestoreFixture();
        fixture.prepareArchive();
        when(fixture.client.update(any(BackupJob.class)))
            .thenReturn(Mono.error(new OptimisticLockingFailureException("save failed")));
        try {
            assertThatThrownBy(() -> fixture.service.restore(fixture.actor, fixture.id,
                new BackupService.RestoreInput(false, false)).block()).hasMessageContaining("save failed");
            assertThat(fixture.maintenance.isMaintaining()).isFalse();
            verify(fixture.client, never()).create(any(AuditRetention.class));
            try (var ticket = fixture.maintenance.reserveTask("migration")) {
                assertThat(fixture.maintenance.isMaintaining()).isFalse();
            }
        } finally {
            fixture.service.stop();
        }
    }

    @Test
    @Timeout(5)
    void unknownInitialConfirmationSaveOutcomeKeepsBusinessClosed() throws Exception {
        var fixture = new RestoreFixture();
        fixture.prepareArchive();
        var persisted = JsonUtils.mapper().convertValue(fixture.job, BackupJob.class);
        when(fixture.client.get(BackupJob.class, fixture.id)).thenAnswer(call ->
            Mono.fromSupplier(() -> JsonUtils.mapper().convertValue(persisted, BackupJob.class)));
        when(fixture.client.update(any(BackupJob.class))).thenReturn(Mono.error(new IllegalStateException("unknown save")));
        try {
            assertThatThrownBy(() -> fixture.service.restore(fixture.actor, fixture.id,
                new BackupService.RestoreInput(false, false)).block())
                .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                    assertThat(error.getStatusCode().value()).isEqualTo(503);
                    assertThat(error.getReason()).contains("重启Halo", "仍待确认则重新确认");
                    assertThat(error.getCause()).hasMessage("unknown save");
                });
            assertThat(fixture.service.detail(fixture.actor, fixture.id).block().job().state())
                .isEqualTo(BackupJob.State.READY);
            fixture.maintenance.owned(fixture.id, () -> Mono.just("held")).block();
            verify(fixture.client, never()).create(any(AuditRetention.class));
        } finally {
            fixture.service.stop();
        }
    }

    @Test
    @Timeout(5)
    void rejectedWorkerPausesRestoreAndReleasesItsTicketWithoutEndingMaintenance() throws Exception {
        var fixture = new RestoreFixture();
        fixture.prepareArchive();
        when(fixture.client.update(any(BackupJob.class))).thenAnswer(call -> {
            BackupJob updated = call.getArgument(0);
            if (updated.getState() == BackupJob.State.RESTORING) {
                fixture.service.stop();
            }
            return fixture.persist(updated);
        });
        try {
            assertThatThrownBy(() -> fixture.service.restore(fixture.actor, fixture.id,
                new BackupService.RestoreInput(false, false)).block()).isInstanceOf(RejectedExecutionException.class);
            assertThat(fixture.job.getState()).isEqualTo(BackupJob.State.PAUSED);
            verify(fixture.client, never()).create(any(AuditRetention.class));
            fixture.maintenance.owned(fixture.id, () -> Mono.just("held")).block();
            try (var ticket = fixture.maintenance.resumeTask(fixture.id)) {
                assertThatThrownBy(() -> fixture.maintenance.resumeTask("migration"))
                    .isInstanceOf(ResponseStatusException.class);
            }
        } finally {
            fixture.service.stop();
        }
    }

    @Test
    @Timeout(5)
    void foreignTaskPreparationRejectsBackupCommandsWithoutConsumingAnUpload() throws Exception {
        var fixture = new RestoreFixture();
        var subscribed = new java.util.concurrent.atomic.AtomicBoolean();
        try (var ticket = fixture.maintenance.reserveTask("migration")) {
            var upload = Flux.<DataBuffer>defer(() -> {
                subscribed.set(true);
                return Flux.empty();
            });
            for (Runnable command : List.<Runnable>of(
                () -> fixture.service.create(fixture.actor).block(),
                () -> fixture.service.upload(fixture.actor, "local", upload).block(),
                () -> fixture.service.restore(fixture.actor, fixture.id, new BackupService.RestoreInput(false, false)).block(),
                () -> fixture.service.resume(fixture.actor, fixture.id).block(),
                () -> fixture.service.clean(fixture.actor, fixture.id).block())) {
                assertThatThrownBy(command::run).isInstanceOfSatisfying(ResponseStatusException.class,
                    error -> assertThat(error.getStatusCode().value()).isEqualTo(409));
            }
            assertThat(subscribed).isFalse();
            verify(fixture.client, never()).create(any(BackupJob.class));
            verify(fixture.client, never()).update(any(BackupJob.class));
            assertThat(fixture.maintenance.run(() -> Mono.just("open")).block()).isEqualTo("open");
        } finally {
            fixture.service.stop();
        }
    }

    @Test
    @Timeout(5)
    void failedBackupCreationAndUploadPreflightReleaseTheirTaskTickets() throws Exception {
        var fixture = new RestoreFixture();
        when(fixture.client.get(User.class, "admin")).thenReturn(Mono.error(new IllegalStateException("user read failed")));
        when(fixture.client.fetch(Policy.class, "local")).thenReturn(Mono.error(new IllegalStateException("policy read failed")));
        try {
            assertThatThrownBy(() -> fixture.service.create(fixture.actor).block()).hasMessageContaining("user read failed");
            try (var ticket = fixture.maintenance.reserveTask("migration")) {
                assertThat(fixture.maintenance.isMaintaining()).isFalse();
            }
            assertThatThrownBy(() -> fixture.service.upload(fixture.actor, "local", Flux.empty()).block())
                .hasMessageContaining("policy read failed");
            try (var ticket = fixture.maintenance.reserveTask("migration")) {
                assertThat(fixture.maintenance.isMaintaining()).isFalse();
            }
        } finally {
            fixture.service.stop();
        }
    }

    private final class RestoreFixture {
        private final String id = "backup-00000000-0000-0000-0000-000000000001";
        private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class, invocation -> {
            if (invocation.getMethod().getName().equals("listAll")) { return Flux.empty(); }
            return org.mockito.Answers.RETURNS_DEFAULTS.answer(invocation);
        });
        private final AccessControl.Actor actor = new AccessControl.Actor("admin", true, true, true);
        private final QslMaintenance maintenance = new QslMaintenance();
        private final BackupJob job = new BackupJob();
        private final ApplicationNotificationService notifications = mock(ApplicationNotificationService.class);
        private final CountDownLatch settled = new CountDownLatch(1);
        private final BackupStore store;
        private final BackupService service;

        private RestoreFixture() throws Exception {
            var metadata = new Metadata(); metadata.setName(id); job.setMetadata(metadata);
            job.setSpec(new BackupJob.Spec(BackupJob.Kind.RESTORE, "admin", Instant.EPOCH, Instant.EPOCH));
            job.setState(BackupJob.State.PAUSED);
            var user = new User();
            var userMetadata = new Metadata(); userMetadata.setName("admin");
            userMetadata.setCreationTimestamp(Instant.EPOCH); user.setMetadata(userMetadata);
            var access = mock(AccessControl.class);
            when(access.actorFor("admin")).thenReturn(Mono.just(actor));
            when(client.fetch(User.class, "admin")).thenReturn(Mono.just(user));
            when(client.get(BackupJob.class, id)).thenReturn(Mono.just(job));
            when(client.update(any(BackupJob.class))).thenAnswer(call -> persist(call.getArgument(0)));
            var policy = new Policy();
            var policySpec = new Policy.PolicySpec(); policySpec.setTemplateName("local"); policy.setSpec(policySpec);
            when(client.fetch(Policy.class, "local")).thenReturn(Mono.just(policy));
            when(client.fetch(AuditRetention.class, AuditRetention.NAME)).thenReturn(Mono.empty());
            when(client.create(any(AuditRetention.class))).thenAnswer(call -> Mono.just(call.getArgument(0)));
            job.setPolicyName("local");
            var audit = mock(AuditWriter.class);
            when(audit.append(any())).thenReturn(Mono.empty());
            Environment environment = new MockEnvironment().withProperty("halo.work-dir", temp.toString());
            store = new BackupStore(environment);
            service = new BackupService(client, access, audit, maintenance,
                store, environment, mock(AttachmentService.class), notifications);
            service.start();
        }

        private Mono<BackupJob> persist(BackupJob updated) {
            if (updated.getState() == BackupJob.State.PAUSED || updated.getState() == BackupJob.State.COMPLETED) {
                settled.countDown();
            }
            return Mono.just(updated);
        }

        private void prepareArchive() throws Exception {
            store.create(id);
            var stage = store.stage(id);
            Files.createDirectories(stage.resolve("data/AuditRetention"));
            var retention = new AuditRetention();
            var metadata = new Metadata(); metadata.setName(AuditRetention.NAME); retention.setMetadata(metadata);
            retention.setSpec(new AuditRetention.Spec(null, "admin", Instant.EPOCH));
            String relative = "data/AuditRetention/" + AuditRetention.NAME + ".json";
            var record = stage.resolve(relative);
            BackupJson.write(record, retention);
            var manifest = new BackupManifest(BackupManifest.FORMAT, Instant.EPOCH, "2.23.2",
                List.of(new BackupManifest.RecordFile("AuditRetention", AuditRetention.NAME, relative,
                    Files.size(record), BackupArchive.sha256(record))), List.of());
            BackupJson.write(stage.resolve("manifest.json"), manifest);
            new BackupArchive().create(stage, store.archive(id));
            job.setSha256(BackupArchive.sha256(store.archive(id)));
            job.setManifestSha256(BackupArchive.sha256(stage.resolve("manifest.json")));
            job.setState(BackupJob.State.READY);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(5)
    void cancelledOrFailedUploadPersistsFailureAndReleasesItsTaskTicket(boolean cancel) throws Exception {
        var client = mock(ReactiveExtensionClient.class, invocation -> {
            if (invocation.getMethod().getName().equals("listAll")) { return Flux.empty(); }
            return org.mockito.Answers.RETURNS_DEFAULTS.answer(invocation);
        });
        var audit = mock(AuditWriter.class);
        when(audit.append(any())).thenReturn(Mono.empty());
        var access = mock(AccessControl.class);
        var actor = new AccessControl.Actor("admin", true, true, true);
        var user = new User();
        var userMetadata = new Metadata();
        userMetadata.setName("admin");
        userMetadata.setCreationTimestamp(Instant.EPOCH);
        user.setMetadata(userMetadata);
        when(client.get(User.class, "admin")).thenReturn(Mono.just(user));
        var policy = new Policy();
        var policySpec = new Policy.PolicySpec();
        policySpec.setTemplateName("local");
        policy.setSpec(policySpec);
        when(client.fetch(Policy.class, "local")).thenReturn(Mono.just(policy));
        var created = new AtomicReference<BackupJob>();
        var createStarted = new CountDownLatch(1);
        var allowCreate = new CountDownLatch(1);
        var failed = new CountDownLatch(1);
        when(client.create(any(BackupJob.class))).thenAnswer(invocation -> {
            BackupJob job = invocation.getArgument(0);
            return Mono.fromCallable(() -> {
                createStarted.countDown();
                if (!allowCreate.await(2, TimeUnit.SECONDS)) { throw new IllegalStateException("creation timeout"); }
                created.set(job);
                return job;
            });
        });
        when(client.get(eq(BackupJob.class), anyString())).thenAnswer(invocation -> Mono.just(created.get()));
        when(client.update(any(BackupJob.class))).thenAnswer(invocation -> {
            BackupJob job = invocation.getArgument(0);
            if (job.getState() == BackupJob.State.FAILED) { failed.countDown(); }
            return Mono.just(job);
        });
        Environment environment = new MockEnvironment().withProperty("halo.work-dir", temp.toString());
        var maintenance = new QslMaintenance();
        var service = new BackupService(client, access, audit, maintenance,
            new BackupStore(environment), environment, mock(AttachmentService.class), mock(ApplicationNotificationService.class));
        service.start();
        try {
            var subscription = service.upload(actor, "local", cancel ? Flux.<DataBuffer>never()
                : Flux.error(new IllegalStateException("stream failed"))).subscribe(ignored -> { }, ignored -> { });
            assertThat(createStarted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(maintenance.isMaintaining()).isFalse();
            assertThatThrownBy(() -> maintenance.reserveTask("migration")).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> maintenance.begin("migration").block()).isInstanceOf(ResponseStatusException.class);
            if (cancel) { subscription.dispose(); }
            allowCreate.countDown();
            assertThat(failed.await(2, TimeUnit.SECONDS)).isTrue();
            BackupService.JobView result = null;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (result == null && System.nanoTime() < deadline) {
                try {
                    result = service.clean(actor, created.get().getMetadata().getName())
                        .block(java.time.Duration.ofSeconds(1));
                } catch (org.springframework.web.server.ResponseStatusException conflict) {
                    if (conflict.getStatusCode().value() != 409) { throw conflict; }
                    Thread.yield();
                }
            }
            assertThat(result).isNotNull();
            assertThat(result.state()).isEqualTo(BackupJob.State.CLEANED);
            try (var ticket = maintenance.reserveTask("migration")) {
                assertThat(maintenance.isMaintaining()).isFalse();
            }
        } finally {
            allowCreate.countDown();
            service.stop();
        }
    }
}
