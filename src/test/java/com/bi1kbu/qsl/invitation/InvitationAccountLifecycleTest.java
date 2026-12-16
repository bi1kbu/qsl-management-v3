package com.bi1kbu.qsl.invitation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Watcher;

class InvitationAccountLifecycleTest {
    private static final Instant CREATED = Instant.parse("2026-11-24T00:00:00Z");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final InvitationRevocationCommands commands = mock(InvitationRevocationCommands.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final InvitationAccountLifecycle lifecycle = new InvitationAccountLifecycle(client, commands, maintenance);
    private final List<RegistrationInvitation> invitations = new ArrayList<>();
    private final Map<String, User> users = new HashMap<>();
    private final List<Capture> captured = new CopyOnWriteArrayList<>();
    private final List<Watcher> watchers = new CopyOnWriteArrayList<>();
    private final AtomicInteger disposed = new AtomicInteger();

    @BeforeEach void setUp() {
        when(client.listAll(eq(RegistrationInvitation.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.defer(() -> Flux.fromIterable(invitations)
                .filter(value -> InvitationQueryFixture.matches(call.getArgument(1), value))));
        when(client.fetch(eq(User.class), anyString())).thenAnswer(call -> Mono.defer(() -> Mono.justOrEmpty(users.get(call.getArgument(1)))));
        when(commands.captureAccountEvent(any(Account.class), any(InvitationRevocationCommand.Source.class), anyString(), any(Instant.class)))
            .thenAnswer(call -> Mono.fromRunnable(() -> captured.add(new Capture(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3)))));
        when(commands.pendingNames()).thenReturn(Flux.empty());
        when(commands.process(anyString())).thenReturn(Mono.empty());
        doAnswer(call -> {
            Watcher watcher = call.getArgument(0); watchers.add(watcher); watcher.registerDisposeHook(disposed::incrementAndGet); return null;
        }).when(client).watch(any(Watcher.class));
    }

    @AfterEach void cleanUp() { lifecycle.stop(); maintenance.finishIfOwned("backup"); }

    @Test void startupCapturesOnlyProvenInvalidOriginalIdentitiesAndDeduplicatesSponsors() {
        invite("normal"); invite("disabled"); invite("deleted"); invite("missing"); invite("recreated"); invite("disabled");
        users.put("normal", user("normal", false, 1)); users.put("disabled", user("disabled", true, 2));
        var deleted = user("deleted", false, 3); deleted.getMetadata().setDeletionTimestamp(Instant.now()); users.put("deleted", deleted);
        var recreated = user("recreated", false, 1); recreated.getMetadata().setCreationTimestamp(CREATED.plusSeconds(1)); users.put("recreated", recreated);
        var expired = invite("expired"); var s = expired.getSpec(); expired.setSpec(new RegistrationInvitation.Spec(s.sponsor(), s.tokenDigest(), s.issueRequestId(), CREATED.minusSeconds(100), CREATED));
        var used = invite("used"); used.setUsedAt(CREATED); used.setUsedBy("someone");
        lifecycle.scanInvalidSponsors().block();
        assertThat(captured).extracting(value -> value.account().username()).containsExactlyInAnyOrder("disabled", "deleted", "missing", "recreated");
        assertThat(captured).allSatisfy(value -> assertThat(value.account().createdAt()).isEqualTo(CREATED));
        assertThat(captured).filteredOn(value -> value.account().username().equals("disabled")).singleElement()
            .satisfies(value -> assertThat(value.source()).isEqualTo(InvitationRevocationCommand.Source.ACCOUNT_DISABLED));
        assertThat(captured).filteredOn(value -> !value.account().username().equals("disabled"))
            .allSatisfy(value -> assertThat(value.source()).isEqualTo(InvitationRevocationCommand.Source.ACCOUNT_DELETED));
        verify(commands, never()).process(anyString());
    }

    @Test void maintenanceAllowsDurableCaptureButDoesNotConsumeAndReenableRetainsOriginalDisableEvidence() {
        maintenance.begin("backup").block(); lifecycle.start(); var watcher = watchers.getFirst();
        var enabled = user("owner", false, 1); var disabled = user("owner", true, 2); var reenabled = user("owner", false, 3);
        watcher.onUpdate(enabled, reenabled); assertThat(captured).isEmpty();
        watcher.onUpdate(enabled, disabled); watcher.onUpdate(disabled, reenabled);
        assertThat(captured).hasSize(2); assertThat(captured.get(1).key()).isNotEqualTo(captured.getFirst().key());
        assertThat(captured.get(1).account()).isEqualTo(captured.getFirst().account());
        assertThat(captured.get(1).source()).isEqualTo(InvitationRevocationCommand.Source.ACCOUNT_DISABLED);
        var deleted = user("owner", false, 4); deleted.getMetadata().setDeletionTimestamp(Instant.now()); watcher.onDelete(deleted);
        assertThat(captured.getLast().source()).isEqualTo(InvitationRevocationCommand.Source.ACCOUNT_DELETED);
        lifecycle.drain().block(); verify(commands, never()).process(anyString());
        lifecycle.stop(); assertThat(watcher.isDisposed()).isTrue(); assertThat(disposed.get()).isPositive();
        int before = captured.size(); watcher.onUpdate(enabled, disabled); assertThat(captured).hasSize(before);
    }

    @Test void stoppingDoesNotDiscardDurablePendingNamesAndRestartDrainsThemAfterMaintenance() {
        Set<String> pending = ConcurrentHashMap.newKeySet(); pending.add("durable-command");
        List<String> processed = new CopyOnWriteArrayList<>();
        when(commands.pendingNames()).thenAnswer(call -> Flux.defer(() -> Flux.fromIterable(Set.copyOf(pending))));
        when(commands.process(anyString())).thenAnswer(call -> Mono.defer(() -> {
            String id = call.getArgument(0); if (pending.remove(id)) { processed.add(id); } return Mono.empty();
        }));
        maintenance.begin("backup").block(); lifecycle.start(); lifecycle.stop();
        assertThat(pending).containsExactly("durable-command");
        lifecycle.start(); assertThat(watchers).hasSize(2); assertThat(watchers.getFirst().isDisposed()).isTrue();
        maintenance.finish("backup"); lifecycle.drain().block(); lifecycle.stop();
        assertThat(processed).containsExactly("durable-command"); assertThat(pending).isEmpty();
    }

    @Test void stopWaitsForAdmittedCaptureAndStartCannotCreateAnotherSessionWhileItDrains() throws Exception {
        var entered = new CountDownLatch(1); var writing = Sinks.<Void>one();
        when(commands.captureAccountEvent(any(), any(), anyString(), any())).thenReturn(writing.asMono().doOnSubscribe(subscription -> entered.countDown()));
        lifecycle.start(); var watcher = watchers.getFirst();
        try (var executor = Executors.newFixedThreadPool(2)) {
            try {
                var callback = executor.submit(() -> watcher.onDelete(user("owner", false, 2)));
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                var stopped = new CountDownLatch(1);
                var stopping = executor.submit(() -> { stopped.countDown(); lifecycle.stop(); });
                assertThat(stopped.await(2, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> stopping.get(100, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                assertThatThrownBy(lifecycle::start).isInstanceOf(IllegalStateException.class).hasMessageContaining("has not drained");
                writing.tryEmitEmpty(); callback.get(2, TimeUnit.SECONDS); stopping.get(2, TimeUnit.SECONDS);
            } finally { writing.tryEmitEmpty(); }
        }
    }

    @Test void captureAdmissionAndStopCannotPassEachOtherBeforeTheInflightCounterIsVisible() throws Exception {
        lifecycle.start(); var watcher = watchers.getFirst(); var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var changed = spy(user("owner", true, 2)); var metadata = changed.getMetadata(); var reads = new AtomicInteger();
        doAnswer(call -> {
            // onUpdate reads metadata once; the next read occurs while admitting the actual capture.
            if (reads.incrementAndGet() == 2) { entered.countDown(); if (!release.await(2, TimeUnit.SECONDS)) { throw new AssertionError("Admission was not released"); } }
            return metadata;
        }).when(changed).getMetadata();
        try (var executor = Executors.newFixedThreadPool(2)) {
            try {
                var callback = executor.submit(() -> watcher.onUpdate(user("owner", false, 1), changed));
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                var stopping = executor.submit(lifecycle::stop);
                assertThatThrownBy(() -> stopping.get(100, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                release.countDown(); callback.get(2, TimeUnit.SECONDS); stopping.get(2, TimeUnit.SECONDS);
                assertThat(captured).hasSize(1);
            } finally { release.countDown(); }
        }
    }

    @Test void interruptedStartupStillTracksItsAdmittedPersistentCaptureUntilCompletion() throws Exception {
        invite("missing"); var entered = new CountDownLatch(1); var writing = Sinks.<Void>one();
        when(commands.captureAccountEvent(any(), any(), anyString(), any())).thenReturn(writing.asMono().doOnSubscribe(subscription -> entered.countDown()).cache());
        var failure = new AtomicReference<Throwable>();
        var starter = new Thread(() -> { try { lifecycle.start(); } catch (Throwable error) { failure.set(error); } });
        starter.start(); assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue(); starter.interrupt(); starter.join(2000);
        assertThat(starter.isAlive()).isFalse(); assertThat(failure.get()).isNotNull();
        try (var executor = Executors.newSingleThreadExecutor()) {
            try {
                var stopping = executor.submit(lifecycle::stop);
                assertThatThrownBy(() -> stopping.get(100, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                assertThatThrownBy(lifecycle::start).isInstanceOf(IllegalStateException.class);
                writing.tryEmitEmpty(); stopping.get(2, TimeUnit.SECONDS);
            } finally { writing.tryEmitEmpty(); }
        }
    }

    private RegistrationInvitation invite(String name) {
        var value = new RegistrationInvitation(); value.setMetadata(RequestIdentity.metadata("invite-" + invitations.size()));
        value.setSpec(new RegistrationInvitation.Spec(new Account(name, CREATED), "digest", "request", CREATED, Instant.now().plusSeconds(3600)));
        invitations.add(value); return value;
    }
    private static User user(String name, boolean disabled, long version) {
        var user = new User(); user.setMetadata(RequestIdentity.metadata(name)); user.getMetadata().setVersion(version); user.getMetadata().setCreationTimestamp(CREATED);
        user.setSpec(new User.UserSpec()); user.getSpec().setDisabled(disabled); return user;
    }
    private record Capture(Account account, InvitationRevocationCommand.Source source, String key, Instant cutoff) { }
}
