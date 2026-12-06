package com.bi1kbu.qsl.received;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.Objects;

/** The original move command remains replayable after either association changes again. */
public record ReceivedCardMove(String requestId, String sourceCardId, Long sourceCardVersion,
                               String targetCardId, Long targetCardVersion, Long receivedVersion,
                               String reason, String actor, Instant startedAt,
                               @Schema(nullable = true) Instant completedAt) {
    public boolean pending() { return completedAt == null; }

    public boolean sameCommand(ReceivedCardMove other) {
        return requestId.equals(other.requestId) && sourceCardId.equals(other.sourceCardId)
            && targetCardId.equals(other.targetCardId) && Objects.equals(sourceCardVersion, other.sourceCardVersion)
            && Objects.equals(targetCardVersion, other.targetCardVersion)
            && Objects.equals(receivedVersion, other.receivedVersion) && reason.equals(other.reason);
    }

    public ReceivedCardMove completed(Instant at) {
        return new ReceivedCardMove(requestId, sourceCardId, sourceCardVersion, targetCardId, targetCardVersion,
            receivedVersion, reason, actor, startedAt, at);
    }
}
