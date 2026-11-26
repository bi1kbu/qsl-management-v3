package com.bi1kbu.qsl.eqsl.send;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class EqslSendPacingTest {
    @Test void waitsOneSecondAfterCompletionAcrossTaskBoundariesAndShortWakeups() throws Exception {
        var now = new AtomicLong(40); var waits = new ArrayList<Long>();
        var pacing = new EqslSendPacing(now::get, duration -> { waits.add(duration); now.addAndGet(Math.min(duration, 600_000_000)); });
        pacing.awaitNext(); assertThat(waits).isEmpty();
        pacing.completed(); now.addAndGet(100_000_000); pacing.awaitNext();
        assertThat(waits).containsExactly(900_000_000L, 300_000_000L);
        assertThat(now.get()).isEqualTo(1_000_000_040L);
        pacing.completed(); now.addAndGet(2_000_000_000L); pacing.awaitNext();
        assertThat(waits).hasSize(2);
    }
}
