package com.bi1kbu.qsl.eqsl.send;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** One monotonic clock for the entire serial queue, including failed items and task boundaries. */
final class EqslSendPacing {
    interface Wait { void nanos(long duration) throws InterruptedException; }
    private final LongSupplier clock;
    private final Wait wait;
    private long next;
    private boolean hasCompleted;
    EqslSendPacing() { this(System::nanoTime, TimeUnit.NANOSECONDS::sleep); }
    EqslSendPacing(LongSupplier clock, Wait wait) { this.clock = clock; this.wait = wait; }
    void completed() { next = clock.getAsLong() + TimeUnit.SECONDS.toNanos(1); hasCompleted = true; }
    void awaitNext() throws InterruptedException {
        while (hasCompleted) {
            long remaining = next - clock.getAsLong();
            if (remaining <= 0) { return; }
            wait.nanos(remaining);
        }
    }
}
