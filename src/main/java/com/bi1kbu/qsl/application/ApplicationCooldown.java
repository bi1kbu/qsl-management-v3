package com.bi1kbu.qsl.application;

import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.greaterThan;

import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

/** A saved submission starts the cooldown; its later rejection or completion does not reset it. */
final class ApplicationCooldown {
    // Must match the existing spec.submittedAt index, including fixed-width fractional seconds.
    private static final DateTimeFormatter INDEX_TIME = new DateTimeFormatterBuilder().appendInstant(9).toFormatter();
    private final ReactiveExtensionClient client;
    private final Clock clock;

    ApplicationCooldown(ReactiveExtensionClient client, Clock clock) {
        this.client = client;
        this.clock = clock;
    }

    Mono<Void> requireReady(String scope, ApplicationSubmission input, int minutes) {
        return Mono.defer(() -> {
            if (minutes == 0) { return Mono.empty(); }
            String subject = input.kind() == CardApplication.Kind.EYEBALL
                ? input.requiredEyeballSubject() : ApplicationSubmission.requiredSubject(input.call());
            Instant now = clock.instant();
            var options = ListOptions.builder().andQuery(equal("spec.callsignId", scope))
                .andQuery(equal("spec.kind", input.kind().name())).andQuery(equal("callSubject", subject))
                .andQuery(greaterThan("spec.submittedAt", INDEX_TIME.format(now.minusSeconds(minutes * 60L))))
                .build();
            return client.listBy(CardApplication.class, options,
                    PageRequestImpl.of(1, 1, Sort.by(Sort.Direction.DESC, "spec.submittedAt")))
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "申请冷却时间查询未返回结果")))
                .flatMap(result -> {
                    if (result.getItems().isEmpty()) { return Mono.empty(); }
                    Instant submittedAt = result.getItems().getFirst().getSpec().submittedAt();
                    if (submittedAt == null) {
                        return Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                            "申请提交时间索引与记录不一致"));
                    }
                    Instant retryAt = submittedAt.plusSeconds(minutes * 60L);
                    return retryAt.isAfter(now) ? Mono.error(new ApplicationCooldownException(retryAt, now)) : Mono.empty();
                });
        });
    }
}
