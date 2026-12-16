package com.bi1kbu.qsl.application;

import java.time.Duration;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public final class ApplicationCooldownException extends ResponseStatusException {
    private final Instant retryAt;
    private final long retryAfterSeconds;

    public ApplicationCooldownException(Instant retryAt, Instant now) {
        super(HttpStatus.TOO_MANY_REQUESTS, "此呼号的同类申请仍在冷却期内，请稍后再试");
        this.retryAt = retryAt;
        Duration remaining = Duration.between(now, retryAt);
        this.retryAfterSeconds = Math.max(1L, remaining.getSeconds() + (remaining.getNano() == 0 ? 0 : 1));
    }

    public Instant retryAt() { return retryAt; }
    public long retryAfterSeconds() { return retryAfterSeconds; }
}
