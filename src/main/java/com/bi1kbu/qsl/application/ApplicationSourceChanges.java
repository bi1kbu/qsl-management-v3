package com.bi1kbu.qsl.application;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.application.CardApplication.State;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoOperations;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Rejects unstarted requests whose selected QSO facts can no longer be used. */
@Component
public class ApplicationSourceChanges {
    public static final String REASON = "数据发生变化系统自动拒绝，需重新发起申请";
    static final String ACTOR = "system:qsl-applications";
    static final String ACTION = "SOURCE_CHANGED";
    private final ReactiveExtensionClient client;
    private final ApplicationOperations operations;
    private final ApplicationSubmissionService submissions;
    private final QsoOperations qsos;
    private final Clock clock;
    private final ApplicationNotificationService notifications;

    @Autowired
    public ApplicationSourceChanges(ReactiveExtensionClient client, ApplicationOperations operations,
                                    ApplicationSubmissionService submissions, QsoOperations qsos,
                                    ApplicationNotificationService notifications) {
        this(client, operations, submissions, qsos, notifications, Clock.systemUTC());
    }

    ApplicationSourceChanges(ReactiveExtensionClient client, ApplicationOperations operations,
                             ApplicationSubmissionService submissions, QsoOperations qsos,
                             ApplicationNotificationService notifications, Clock clock) {
        this.client = client;
        this.operations = operations;
        this.submissions = submissions;
        this.qsos = qsos;
        this.clock = clock;
        this.notifications = notifications;
    }

    /** The sweep re-fetches under the application/card gate, including pending rejection audits. */
    public Mono<Boolean> rejectChanged(String applicationId) {
        return notifications.complete(attempt -> operations.run(() -> client.fetch(CardApplication.class, applicationId)
            .filter(ApplicationSourceChanges::needsCheck)
            .flatMap(value -> rejectChangedInOperation(value, attempt))))
            .map(value -> value.getState() == State.REJECTED).defaultIfEmpty(false);
    }

    /** Caller holds ApplicationOperations (and its card gate), but must not hold QsoOperations. */
    Mono<CardApplication> rejectChangedInOperation(CardApplication value, ApplicationNotificationService.Attempt attempt) {
        if (pendingRejection(value)) { return submissions.completeSaved(value, attempt); }
        if (!active(value) || value.getFulfilment() != null || value.getSpec().kind() != CardApplication.Kind.QSL) {
            return Mono.just(value);
        }
        return client.listAll(Card.class, ListOptions.builder()
                .andQuery(equal("spec.callsignId", value.getSpec().callsignId()))
                .andQuery(equal("applicationId", value.getMetadata().getName())).build(), Sort.unsorted())
            .hasElements().flatMap(started -> started ? Mono.just(value)
                : qsos.run(() -> changed(value).flatMap(changed -> changed
                    ? submissions.finishAudit(value).flatMap(saved -> reject(saved, attempt))
                    : Mono.just(value))));
    }

    static boolean needsCheck(CardApplication value) { return active(value) || pendingRejection(value); }

    private static boolean active(CardApplication value) {
        return value.getState() == State.PENDING || value.getState() == State.WAITING_CORRECTION
            || value.getState() == State.APPROVED;
    }

    private static boolean pendingRejection(CardApplication value) {
        return value.getState() == State.REJECTED && value.getPendingAudit() != null
            && ACTION.equals(value.getPendingAudit().action()) && ACTOR.equals(value.getPendingAudit().actor());
    }

    private Mono<Boolean> changed(CardApplication value) {
        return Flux.fromIterable(value.getSpec().selections())
            .concatMap(selection -> client.fetch(Qso.class, selection.qsoId()).flatMap(qso -> {
                if (!value.getSpec().callsignId().equals(qso.getSpec().callsignId()) || qso.getDeleted() || qso.getCardSuppressed()
                    || !Objects.equals(selection.qsoRevision(), qso.getBusinessRevision())) {
                    return Mono.just(true);
                }
                return client.listAll(Card.class, ListOptions.builder()
                        .andQuery(equal("spec.callsignId", value.getSpec().callsignId()))
                        .andQuery(equal("spec.currentQsoIds", selection.qsoId())).build(), Sort.unsorted())
                    .hasElements();
            }).defaultIfEmpty(true), 1).any(Boolean::booleanValue);
    }

    private Mono<CardApplication> reject(CardApplication value, ApplicationNotificationService.Attempt attempt) {
        var previous = value.getState();
        var now = clock.instant();
        var changes = new ArrayList<AuditEvent.Change>();
        changes.add(new AuditEvent.Change("state", previous.name(), State.REJECTED.name()));
        changes.add(new AuditEvent.Change("reason", null, REASON));
        // A rejected request needs no new bureau preparation; any existing proposal remains intact.
        if (value.getPreparationPending()) {
            value.setPreparationPending(false);
            changes.add(new AuditEvent.Change("preparationPending", "true", "false"));
        }
        value.decide(new CardApplication.Decision(State.REJECTED, ACTOR, now, REASON));
        value.setPendingAudit(new AuditEvent(value.getMetadata().getName() + ":source-changed:" + UUID.randomUUID(),
            now, ACTOR, value.getSpec().callsignId(), "CardApplication", value.getMetadata().getName(), ACTION, changes));
        notifications.plan(value);
        return operations.write(client.update(value)).flatMap(saved -> submissions.completeSaved(saved, attempt));
    }
}
