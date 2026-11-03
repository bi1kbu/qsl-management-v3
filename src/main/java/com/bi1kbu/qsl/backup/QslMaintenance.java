package com.bi1kbu.qsl.backup;

import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/** Coordinates QSL work and maintenance inside a single Halo process. */
@Component
public class QslMaintenance {
    private final Object contextKey = new Object();
    private String owner;
    private int active;
    private Sinks.One<Void> drained;
    private Sinks.One<Void> resumed;

    public <T> Mono<T> run(Supplier<Mono<T>> operation) {
        return acquire(operation, false);
    }

    public <T> Mono<T> background(Supplier<Mono<T>> operation) {
        return acquire(operation, true);
    }

    private <T> Mono<T> acquire(Supplier<Mono<T>> operation, boolean waitForMaintenance) {
        return Mono.deferContextual(context -> {
            Lease lease;
            synchronized (this) {
                var inherited = context.<Lease>getOrEmpty(contextKey).orElse(null);
                if (inherited != null && inherited.references > 0) {
                    lease = inherited;
                } else {
                    if (owner != null) {
                        if (waitForMaintenance) {
                            return resumed.asMono().then(Mono.defer(() -> background(operation)));
                        }
                        return Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                            "QSL 正在维护，请稍后重试"));
                    }
                    lease = new Lease();
                }
                lease.references++;
                active++;
            }
            // An HTTP disconnect must not release the lease before the write actually finishes.
            return Mono.defer(operation)
                .contextWrite(contextValue -> contextValue.put(contextKey, lease))
                .doFinally(signal -> release(lease))
                .cache();
        });
    }

    public Mono<Void> begin(String ownerId) {
        return Mono.defer(() -> {
            requireOwner(ownerId);
            Sinks.One<Void> wait;
            synchronized (this) {
                if (owner != null) {
                    return Mono.error(new IllegalStateException("QSL maintenance is already held"));
                }
                owner = ownerId;
                drained = Sinks.one();
                resumed = Sinks.one();
                wait = drained;
                if (active == 0) {
                    return Mono.empty();
                }
            }
            return wait.asMono();
        });
    }

    public Mono<Void> restoreHold(String ownerId) {
        return begin(ownerId);
    }

    public void finish(String ownerId) {
        requireOwner(ownerId);
        Sinks.One<Void> wait;
        Sinks.One<Void> resume;
        synchronized (this) {
            if (!ownerId.equals(owner)) {
                throw new IllegalStateException("QSL maintenance owner does not match");
            }
            owner = null;
            wait = drained;
            resume = resumed;
            drained = null;
            resumed = null;
        }
        // A cancelled or abandoned drain must never be mistaken for a completed drain.
        wait.tryEmitError(new IllegalStateException("QSL maintenance ended before drain completed"));
        resume.tryEmitEmpty();
    }

    public synchronized boolean isMaintaining() {
        return owner != null;
    }

    /** Only the holder may finish its maintenance audit while normal business remains closed. */
    public <T> Mono<T> owned(String ownerId, Supplier<Mono<T>> operation) {
        return Mono.defer(() -> {
            Lease lease = new Lease();
            synchronized (this) {
                if (!ownerId.equals(owner) || active != 0) {
                    return Mono.error(new IllegalStateException("Maintenance has not drained or owner differs"));
                }
                lease.references = 1;
                active++;
            }
            return Mono.defer(operation).contextWrite(context -> context.put(contextKey, lease))
                .doFinally(signal -> release(lease)).cache();
        });
    }

    private void release(Lease lease) {
        Sinks.One<Void> wait = null;
        synchronized (this) {
            lease.references--;
            active--;
            if (active == 0 && owner != null) {
                wait = drained;
            }
        }
        if (wait != null) {
            wait.tryEmitEmpty();
        }
    }

    private static void requireOwner(String ownerId) {
        if (ownerId == null || ownerId.isBlank()) {
            throw new IllegalArgumentException("Maintenance owner is required");
        }
    }

    private static final class Lease {
        private int references;
    }
}
