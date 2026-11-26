package com.bi1kbu.qsl.invitation;

import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.greaterThan;

import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.Extension;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Watcher;

/** Captures committed native transitions, then drains durable commands without bypassing the business maintenance gate. */
@Component
public class InvitationAccountLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(InvitationAccountLifecycle.class);
    private final ReactiveExtensionClient client;
    private final InvitationRevocationCommands commands;
    private final QslMaintenance maintenance;
    private final AtomicInteger captures = new AtomicInteger();
    private volatile boolean started;
    private AccountWatcher watcher;
    private ScheduledExecutorService worker;

    public InvitationAccountLifecycle(ReactiveExtensionClient client, InvitationRevocationCommands commands, QslMaintenance maintenance) {
        this.client = client; this.commands = commands; this.maintenance = maintenance;
    }
    public void start() {
        synchronized (this) {
            if (started) { return; }
            if (captures.get() > 0 || worker != null && !worker.isTerminated()) {
                throw new IllegalStateException("Previous invitation lifecycle has not drained");
            }
            started = true; watcher = new AccountWatcher(); client.watch(watcher);
            captures.incrementAndGet();
        }
        // A startup timeout cannot cancel admitted persistent event captures and make stop see a false zero.
        try { Mono.defer(this::scanInvalidSponsors).doFinally(signal -> captures.decrementAndGet()).cache().block(Duration.ofSeconds(60)); }
        catch (RuntimeException error) { synchronized (this) { watcher.dispose(); started = false; } throw error; }
        synchronized (this) {
            if (!started) { return; }
            worker = Executors.newSingleThreadScheduledExecutor(task -> {
                var thread = new Thread(task, "qsl-invitation-revocations"); thread.setDaemon(true); return thread;
            });
            worker.scheduleWithFixedDelay(() -> {
                try { drain().block(); }
                catch (RuntimeException error) { LOG.warn("Invitation revocation worker requires checking (type={})", error.getClass().getSimpleName()); }
            }, 0, 2, TimeUnit.SECONDS);
        }
    }
    public void stop() {
        ScheduledExecutorService current;
        synchronized (this) {
            started = false;
            if (watcher != null) { watcher.dispose(); }
            current = worker;
            if (current != null) { current.shutdown(); }
        }
        try {
            if (current != null && !current.awaitTermination(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Invitation revocation processing has not drained");
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (captures.get() > 0 && System.nanoTime() < deadline) { TimeUnit.MILLISECONDS.sleep(20); }
            if (captures.get() > 0) { throw new IllegalStateException("Invitation event capture has not drained"); }
        } catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IllegalStateException("Invitation lifecycle stop interrupted", error); }
    }
    Mono<Void> drain() {
        if (!started || maintenance.isMaintaining()) { return Mono.empty(); }
        return commands.pendingNames().concatMap(id -> !started || maintenance.isMaintaining() ? Mono.empty() : commands.process(id)).then();
    }
    Mono<Void> scanInvalidSponsors() {
        return client.listAll(RegistrationInvitation.class, ListOptions.builder().andQuery(equal("unused", "true"))
                .andQuery(greaterThan("expiresAtEpochMilli", Instant.now().toEpochMilli())).build(), Sort.unsorted())
            .filter(value -> value.getRevokedAt() == null && value.getUsedAt() == null)
            .map(value -> value.getSpec().sponsor()).distinct().concatMap(account -> client.fetch(User.class, account.username())
                .map(Optional::of).defaultIfEmpty(Optional.empty()).flatMap(found -> {
                    if (found.isEmpty()) { return commands.captureAccountEvent(account, InvitationRevocationCommand.Source.ACCOUNT_DELETED,
                        "startup:" + UUID.randomUUID(), Instant.now()); }
                    var user = found.get();
                    if (normal(user) && Objects.equals(account.createdAt(), user.getMetadata().getCreationTimestamp())) { return Mono.<Void>empty(); }
                    var source = sameIdentity(user, account) && user.getMetadata().getDeletionTimestamp() == null
                        ? InvitationRevocationCommand.Source.ACCOUNT_DISABLED : InvitationRevocationCommand.Source.ACCOUNT_DELETED;
                    return commands.captureAccountEvent(account, source, "startup:" + UUID.randomUUID(), Instant.now());
                }))
            .then();
    }
    private void capture(User user, InvitationRevocationCommand.Source source, String prefix) {
        Account account; String eventKey; Instant cutoff;
        synchronized (this) {
            if (!started || user.getMetadata() == null || user.getMetadata().getCreationTimestamp() == null) { return; }
            account = new Account(user.getMetadata().getName(), user.getMetadata().getCreationTimestamp());
            // Native versions can reset after restore; one observed transition gets its own stable capture key.
            eventKey = prefix + ":" + UUID.randomUUID(); cutoff = Instant.now(); captures.incrementAndGet();
        }
        Mono.defer(() -> commands.captureAccountEvent(account, source, eventKey, cutoff))
            .doFinally(signal -> captures.decrementAndGet()).cache().block(Duration.ofSeconds(30));
    }
    private static boolean sameIdentity(User user, Account account) {
        return user.getMetadata() != null && Objects.equals(account.createdAt(), user.getMetadata().getCreationTimestamp());
    }
    private static boolean normal(User user) {
        return user.getMetadata() != null && user.getMetadata().getDeletionTimestamp() == null && user.getSpec() != null
            && !Boolean.TRUE.equals(user.getSpec().getDisabled());
    }
    private final class AccountWatcher implements Watcher {
        private volatile boolean disposed;
        private Runnable disposeHook;
        @Override public void onUpdate(Extension oldValue, Extension newValue) {
            if (disposed || !(oldValue instanceof User oldUser) || !(newValue instanceof User newUser)) { return; }
            if (oldUser.getMetadata().getDeletionTimestamp() == null && newUser.getMetadata().getDeletionTimestamp() != null) {
                capture(newUser, InvitationRevocationCommand.Source.ACCOUNT_DELETED, "deleted");
            } else if (oldUser.getSpec() != null && newUser.getSpec() != null && !Boolean.TRUE.equals(oldUser.getSpec().getDisabled())
                && Boolean.TRUE.equals(newUser.getSpec().getDisabled())) {
                capture(newUser, InvitationRevocationCommand.Source.ACCOUNT_DISABLED, "disabled");
            } else if (oldUser.getSpec() != null && newUser.getSpec() != null && Boolean.TRUE.equals(oldUser.getSpec().getDisabled())
                && !Boolean.TRUE.equals(newUser.getSpec().getDisabled())) {
                // The old object proves a runtime disable event even if its previous capture failed.
                capture(oldUser, InvitationRevocationCommand.Source.ACCOUNT_DISABLED, "disabled");
            }
        }
        @Override public void onDelete(Extension value) {
            if (!disposed && value instanceof User user) { capture(user, InvitationRevocationCommand.Source.ACCOUNT_DELETED, "deleted"); }
        }
        @Override public void registerDisposeHook(Runnable hook) { disposeHook = hook; }
        @Override public void dispose() { disposed = true; if (disposeHook != null) { disposeHook.run(); } }
        @Override public boolean isDisposed() { return disposed; }
    }
}
