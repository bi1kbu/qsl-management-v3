package com.bi1kbu.qsl.application;

import static run.halo.app.extension.index.query.Queries.in;

import com.bi1kbu.qsl.backup.QslMaintenance;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** One sweep checks changed QSO sources and correction deadlines; decisions recheck inside their queue. */
@Component
public class ApplicationDeadlineService {
    private static final Logger LOG = LoggerFactory.getLogger(ApplicationDeadlineService.class);
    private final ReactiveExtensionClient client;
    private final ApplicationCorrectionService corrections;
    private final ApplicationSourceChanges sources;
    private final QslMaintenance maintenance;
    private final Clock clock;
    private ScheduledExecutorService scheduler;
    private boolean started;
    private boolean checking;
    private long generation;
    private volatile Snapshot latest = new Snapshot(null, 0, 0, 0, Outcome.NOT_CHECKED);

    public enum Outcome { NOT_CHECKED, COMPLETED, FAILED, SKIPPED_MAINTENANCE, STOPPED }

    /** Process-local check diagnostics; the actual decisions and their audits are durable application facts. */
    public record Snapshot(Instant checkedAt, long expired, long sourcesRejected, long failures, Outcome outcome) { }

    @Autowired
    public ApplicationDeadlineService(ReactiveExtensionClient client, ApplicationCorrectionService corrections,
                                      ApplicationSourceChanges sources, QslMaintenance maintenance) {
        this(client, corrections, sources, maintenance, Clock.systemUTC());
    }

    ApplicationDeadlineService(ReactiveExtensionClient client, ApplicationCorrectionService corrections,
                               ApplicationSourceChanges sources, QslMaintenance maintenance, Clock clock) {
        this.client = client;
        this.corrections = corrections;
        this.sources = sources;
        this.maintenance = maintenance;
        this.clock = clock;
    }

    public synchronized void start() {
        if (started) { return; }
        started = true;
        generation++;
        scheduler = Executors.newSingleThreadScheduledExecutor(task -> {
            var thread = new Thread(task, "qsl-application-deadlines");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleWithFixedDelay(() -> check().block(), 10, 60, TimeUnit.SECONDS);
    }

    public void stop() {
        ScheduledExecutorService current;
        synchronized (this) {
            started = false;
            generation++;
            current = scheduler;
        }
        if (current != null) {
            // Do not interrupt an admitted expiry or cancel its in-flight persistence/audit.
            current.shutdown();
            try { current.awaitTermination(10, TimeUnit.SECONDS); }
            catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        }
    }

    public Snapshot snapshot() { return latest; }

    Mono<Snapshot> check() {
        return Mono.defer(() -> {
            Check current;
            synchronized (this) {
                if (!started || checking) { return Mono.just(latest); }
                checking = true;
                current = new Check(generation, clock.instant());
            }
            return candidates(current).flatMapMany(Flux::fromIterable)
                .concatMap(candidate -> checkOne(current, candidate), 1)
                .then(Mono.fromSupplier(() -> finish(current)))
                .onErrorResume(error -> {
                    failed(current, error);
                    return Mono.just(finish(current));
                })
                .doFinally(signal -> { synchronized (this) { checking = false; } })
                .cache();
        });
    }

    private Mono<List<Candidate>> candidates(Check current) {
        return Mono.defer(() -> {
            if (!admit(current)) { return Mono.just(List.<Candidate>of()); }
            return maintenance.run(() -> Mono.defer(() -> {
                if (!admit(current)) { return Mono.just(List.<Candidate>of()); }
                current.queryStarted = true;
                return client.listAll(CardApplication.class, ListOptions.builder()
                        .andQuery(in("state", List.of("PENDING", "WAITING_CORRECTION", "APPROVED", "REJECTED"))).build(),
                        Sort.by("metadata.name"))
                    .filter(ApplicationSourceChanges::needsCheck)
                    .map(value -> new Candidate(value.getMetadata().getName(),
                        value.getState() == CardApplication.State.WAITING_CORRECTION
                            && value.lastCorrection() != null && value.lastCorrection().overdue(clock.instant())))
                    .collectList();
            })).onErrorResume(error -> {
                if (!current.queryStarted && maintenance.isMaintaining()) {
                    current.outcome = Outcome.SKIPPED_MAINTENANCE;
                    return Mono.just(List.<Candidate>of());
                }
                return Mono.error(error);
            });
        });
    }

    private Mono<Void> checkOne(Check current, Candidate candidate) {
        return Mono.defer(() -> {
            if (!admit(current)) { return Mono.empty(); }
            // Source checks enter the non-reentrant application/card queue themselves.
            return Mono.defer(() -> sources.rejectChanged(candidate.id()))
                .switchIfEmpty(Mono.error(new IllegalStateException("Source check returned no result")))
                .flatMap(rejected -> {
                    if (rejected) { current.sourcesRejected++; }
                    return !rejected && candidate.due() ? expire(current, candidate.id()) : Mono.empty();
                }).onErrorResume(error -> {
                    failed(current, error);
                    return Mono.empty();
                });
        });
    }

    private Mono<Void> expire(Check current, String id) {
        return Mono.defer(() -> {
            if (!admit(current)) { return Mono.empty(); }
            // No ApplicationOperations lease here: expire enters that non-reentrant queue itself.
            return Mono.defer(() -> corrections.expire(id))
                .switchIfEmpty(Mono.error(new IllegalStateException("Expiry returned no result")))
                .doOnNext(expired -> { if (expired) { current.expired++; } })
                .onErrorResume(error -> {
                    failed(current, error);
                    return Mono.empty();
                }).then();
        });
    }

    private synchronized boolean admit(Check current) {
        if (!started || generation != current.generation) {
            current.outcome = Outcome.STOPPED;
            return false;
        }
        if (maintenance.isMaintaining()) {
            current.outcome = Outcome.SKIPPED_MAINTENANCE;
            return false;
        }
        return true;
    }

    private Snapshot finish(Check current) {
        synchronized (this) {
            if (!started || generation != current.generation) { current.outcome = Outcome.STOPPED; }
        }
        var result = new Snapshot(current.checkedAt, current.expired, current.sourcesRejected, current.failures,
            current.failures > 0 ? Outcome.FAILED : current.outcome);
        latest = result;
        return result;
    }

    private static void failed(Check current, Throwable error) {
        current.failures++;
        // Exception messages/causes may contain submission fields; diagnostics expose only the failure type.
        LOG.warn("Application deadline check encountered a failure (type={})", error.getClass().getSimpleName());
    }

    private record Candidate(String id, boolean due) { }

    private static final class Check {
        private final long generation;
        private final Instant checkedAt;
        private long expired;
        private long sourcesRejected;
        private long failures;
        private boolean queryStarted;
        private Outcome outcome = Outcome.COMPLETED;

        private Check(long generation, Instant checkedAt) {
            this.generation = generation;
            this.checkedAt = checkedAt;
        }
    }
}
