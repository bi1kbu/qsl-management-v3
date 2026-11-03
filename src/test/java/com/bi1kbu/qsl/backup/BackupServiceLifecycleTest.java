package com.bi1kbu.qsl.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.security.AccessControl;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.Environment;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.mock.env.MockEnvironment;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class BackupServiceLifecycleTest {
    @TempDir Path temp;

    @Test
    @Timeout(5)
    void cancelledUploadDuringJobCreationPersistsFailureAndReleasesReservation() throws Exception {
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
        var service = new BackupService(client, access, audit, new QslMaintenance(),
            new BackupStore(environment), environment, mock(AttachmentService.class));
        service.start();
        try {
            var subscription = service.upload(actor, "local", Flux.<DataBuffer>never()).subscribe();
            assertThat(createStarted.await(2, TimeUnit.SECONDS)).isTrue();
            subscription.dispose();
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
        } finally {
            allowCreate.countDown();
            service.stop();
        }
    }
}
