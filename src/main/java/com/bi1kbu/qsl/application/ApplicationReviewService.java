package com.bi1kbu.qsl.application;

import static com.bi1kbu.qsl.reference.ReferenceAudit.conflict;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.IntegerInput;
import com.bi1kbu.qsl.application.CardApplication.State;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.reference.Bureau;
import com.bi1kbu.qsl.reference.ReferenceAudit;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.annotation.JsonDeserialize;

/** Approval records a review decision; physical cards and stock remain a later operation. */
@Component
public class ApplicationReviewService {
    private final ReactiveExtensionClient client;
    private final ApplicationOperations operations;
    private final CallsignService callsigns;
    private final ApplicationSubmissionService submissions;
    private final BureauProposalService proposals;
    private final ApplicationCardRelations cards;
    private final ApplicationSourceChanges sources;
    private final Clock clock;
    private final ApplicationNotificationService notifications;

    @Autowired
    public ApplicationReviewService(ReactiveExtensionClient client, ApplicationOperations operations,
                                    CallsignService callsigns, ApplicationSubmissionService submissions,
                                    BureauProposalService proposals, ApplicationSourceChanges sources,
                                    ApplicationNotificationService notifications) {
        this(client, operations, callsigns, submissions, proposals, sources, notifications, Clock.systemUTC());
    }

    ApplicationReviewService(ReactiveExtensionClient client, ApplicationOperations operations,
                             CallsignService callsigns, ApplicationSubmissionService submissions,
                             BureauProposalService proposals, ApplicationSourceChanges sources,
                             ApplicationNotificationService notifications, Clock clock) {
        this.client = client;
        this.operations = operations;
        this.callsigns = callsigns;
        this.submissions = submissions;
        this.proposals = proposals;
        this.sources = sources;
        this.cards = new ApplicationCardRelations(client);
        this.clock = clock;
        this.notifications = notifications;
    }

    public record Approve(@JsonDeserialize(using = IntegerInput.class) Long version) { }

    public Mono<ApplicationReadModels.Summary> approve(Actor actor, String callsignId, String applicationId,
                                                      Approve input) {
        return notifications.complete(attempt -> operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .then(Mono.defer(() -> client.fetch(CardApplication.class,
                InputText.required(applicationId, "申请编号", 128))))
            .filter(value -> callsignId.equals(value.getSpec().callsignId()))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本实例中不存在此申请")))
            .flatMap(value -> {
                if (input == null) { throw InputText.invalid("须提供当前申请版本"); }
                ReferenceAudit.editable(input.version(), value.getMetadata().getVersion(), value.getPendingAudit());
                if (value.getPreparationPending()) { throw conflict("申请受理尚未完成，请先继续受理"); }
                if (value.getState() != State.PENDING) { throw conflict("仅待审核申请可以批准"); }
                return cards.requireUnstarted(value).flatMap(saved -> sources.rejectChangedInOperation(saved, attempt)).flatMap(checked -> {
                    if (checked.getState() == State.REJECTED) { return Mono.error(conflict(ApplicationSourceChanges.REASON)); }
                    return requireDeliveryReady(checked);
                }).flatMap(ready -> {
                    var now = clock.instant();
                    ready.decide(new CardApplication.Decision(State.APPROVED, actor.username(), now, null));
                    ready.setPendingAudit(new AuditEvent(ready.getMetadata().getName() + ":approve:" + UUID.randomUUID(),
                        now, actor.username(), callsignId, "CardApplication", ready.getMetadata().getName(), "APPROVE",
                        List.of(new AuditEvent.Change("state", State.PENDING.name(), State.APPROVED.name()))));
                    notifications.plan(ready);
                    return operations.write(client.update(ready)).flatMap(saved -> submissions.completeSaved(saved, attempt));
                });
            }))).map(ApplicationReadModels.Summary::from);
    }

    private Mono<CardApplication> requireDeliveryReady(CardApplication value) {
        var delivery = value.currentDelivery();
        if (delivery.route() == CardApplication.Route.DIRECT) { return Mono.just(value); }
        if (delivery.route() == CardApplication.Route.BUREAU) {
            return requireBureau(delivery.bureauId()).thenReturn(value);
        }
        return proposals.readStatus(value.currentBureauProposalId())
            .onErrorMap(ResponseStatusException.class, error -> error.getStatusCode() == HttpStatus.NOT_FOUND
                ? conflict("新卡片局候选不可用，不能批准申请") : error)
            .switchIfEmpty(Mono.error(conflict("新卡片局候选不可用，不能批准申请")))
            .flatMap(status -> {
                if (!value.getSpec().callsignId().equals(status.callsignId())
                    || !value.getMetadata().getName().equals(status.applicationId())
                    || status.state() != BureauProposal.State.APPROVED || status.auditPending()) {
                    return Mono.error(conflict("本申请的新卡片局须先通过审核并完成审计"));
                }
                return requireBureau(status.bureauId()).thenReturn(value);
            });
    }

    private Mono<Void> requireBureau(String id) {
        if (id == null || id.isBlank()) { return Mono.error(conflict("正式卡片局当前不可用，不能批准申请")); }
        return client.fetch(Bureau.class, id)
            .filter(value -> value.getSpec().enabled() && !value.getSpec().deleted() && value.getPendingAudit() == null)
            .switchIfEmpty(Mono.error(conflict("正式卡片局当前不可用，不能批准申请"))).then();
    }
}
