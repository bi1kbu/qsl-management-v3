package com.bi1kbu.qsl.application;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;

/** Confirmed execution identity and per-physical-card outcomes; stock remains derived. */
public final class ApplicationFulfilment {
    private ApplicationFulfilment() { }

    public enum State { RUNNING, PAUSED, COMPLETED }
    public enum ItemState { CREATED, ENDED }

    public record Design(String cardDesignId, String businessRevision) { }
    public record Run(String runner, Instant runnerIdentity, Instant startedAt, List<Design> designs,
                      State state, String session, String reason) {
        public Run { designs = List.copyOf(designs); }
        public Run status(State next, String currentSession, String explanation) {
            return new Run(runner, runnerIdentity, startedAt, designs, next, currentSession, explanation);
        }
        public Run resume(List<Design> adopted, String currentSession) {
            return new Run(runner, runnerIdentity, startedAt, adopted, State.RUNNING, currentSession, null);
        }
    }

    public record Result(int number, ItemState state, String cardId, String reason,
                          @Schema(nullable = true) String actor, @Schema(nullable = true) Instant at) { }
    public record PendingEnd(int number, String reason, String actor, Instant at) { }
    public record ReservedCard(String applicationId, int item, String designBusinessRevision) { }
}
