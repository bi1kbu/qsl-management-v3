package com.bi1kbu.qsl.application;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;

/** A saved correction round, including its immutable request and optional accepted submission. */
public record ApplicationCorrection(String id, String commandDigest, @Schema(nullable = true) String token, String requestedBy,
                                    Instant requestedAt, Instant deadline, String instructions,
                                    Submission submission) {
    public record Submission(String requestId, String digest, String actor, Instant submittedAt,
                             CardApplication.Delivery delivery, String explanation) { }

    public ApplicationCorrection submitted(Submission value) {
        return new ApplicationCorrection(id, commandDigest, token, requestedBy, requestedAt, deadline,
            instructions, value);
    }

    public boolean overdue(Instant now) { return !now.isBefore(deadline); }
}
