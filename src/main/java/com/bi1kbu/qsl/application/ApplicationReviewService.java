package com.bi1kbu.qsl.application;

import static com.bi1kbu.qsl.reference.ReferenceAudit.conflict;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.IntegerInput;
import com.bi1kbu.qsl.application.CardApplication.State;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.StockService;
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
import reactor.core.publisher.Flux;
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
    private final ApplicationSettingsService settings;
    private final ApplicationStationNotificationService stationNotifications;
    private final StockService stock;

    @Autowired
    public ApplicationReviewService(ReactiveExtensionClient client, ApplicationOperations operations,
                                    CallsignService callsigns, ApplicationSubmissionService submissions,
                                    BureauProposalService proposals, ApplicationSourceChanges sources,
                                    ApplicationNotificationService notifications, ApplicationSettingsService settings,
                                    ApplicationStationNotificationService stationNotifications, StockService stock) {
        this(client, operations, callsigns, submissions, proposals, sources, notifications, settings,
            stationNotifications, stock, Clock.systemUTC());
    }

    ApplicationReviewService(ReactiveExtensionClient client, ApplicationOperations operations,
                             CallsignService callsigns, ApplicationSubmissionService submissions,
                             BureauProposalService proposals, ApplicationSourceChanges sources,
                             ApplicationNotificationService notifications, ApplicationSettingsService settings,
                             ApplicationStationNotificationService stationNotifications, StockService stock, Clock clock) {
        this.client = client;
        this.operations = operations;
        this.callsigns = callsigns;
        this.submissions = submissions;
        this.proposals = proposals;
        this.sources = sources;
        this.cards = new ApplicationCardRelations(client);
        this.clock = clock;
        this.notifications = notifications;
        this.settings = settings;
        this.stationNotifications = stationNotifications;
        this.stock = stock;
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
                    return deliveryReadiness(checked).map(readiness -> {
                        if (!readiness.ready()) { throw conflict(readiness.reason()); }
                        return checked;
                    });
                }).flatMap(ready -> {
                    decideApproval(ready, actor.username(), "APPROVE");
                    notifications.plan(ready);
                    return operations.write(client.update(ready)).flatMap(saved -> submissions.completeSaved(saved, attempt));
                });
            }))).map(ApplicationReadModels.Summary::from);
    }

    /** Only ApplicationIntakeService can supply a request created in this invocation. Replays never enter here. */
    Mono<CardApplication> autoApproveNew(String scope, String id) {
        return stationNotifications.complete(stationAttempt -> notifications.complete(attempt -> operations.run(() ->
            client.fetch(CardApplication.class, id).filter(value -> scope.equals(value.getSpec().callsignId()))
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本实例中不存在此申请")))
                .flatMap(value -> {
                    if (value.getState() != State.PENDING || value.getPreparationPending() || value.getPendingAudit() != null
                        || !value.getCorrections().isEmpty() || !value.getDecisions().isEmpty() || value.getFulfilment() != null) {
                        return Mono.just(value);
                    }
                    return settings.automaticWithinOperation(scope, value.getSpec().kind()).flatMap(policy ->
                        cards.requireUnstarted(value).flatMap(saved -> sources.rejectChangedInOperation(saved, attempt))
                            .flatMap(checked -> {
                                if (checked.getState() == State.REJECTED) { return Mono.just(checked); }
                                return deliveryReadiness(checked).flatMap(readiness -> {
                                    if (!readiness.ready()) { return Mono.just(checked); }
                                    return automaticStockReady(checked).flatMap(usable -> {
                                        if (!usable) { return Mono.just(checked); }
                                        decideApproval(checked, "system:qsl-applications", "AUTO_APPROVE");
                                        notifications.plan(checked);
                                        var profile = policy.instance().getProfile();
                                        stationNotifications.plan(checked, policy.notifyStationOnAutoApproval(),
                                            profile == null ? null : profile.email(), stationAttempt);
                                        return operations.write(client.update(checked))
                                            .flatMap(saved -> submissions.completeSaved(saved, attempt));
                                    });
                                });
                            })).switchIfEmpty(Mono.just(value));
                }))));
    }

    private void decideApproval(CardApplication value, String actor, String action) {
        var now = clock.instant();
        value.decide(new CardApplication.Decision(State.APPROVED, actor, now, null));
        String command = "AUTO_APPROVE".equals(action) ? "auto-approve" : "approve:" + UUID.randomUUID();
        value.setPendingAudit(new AuditEvent(value.getMetadata().getName() + ":" + command,
            now, actor, value.getSpec().callsignId(), "CardApplication", value.getMetadata().getName(), action,
            List.of(new AuditEvent.Change("state", State.PENDING.name(), State.APPROVED.name()))));
    }

    private Mono<Boolean> automaticStockReady(CardApplication application) {
        if (application.getAllocations().isEmpty()) { return Mono.error(conflict("申请预占计划缺失，请人工核对")); }
        var usage = application.getSpec().kind() == CardApplication.Kind.QSL ? Card.Type.QSL : Card.Type.EYEBALL_ONLINE;
        return Flux.fromIterable(application.getAllocations().stream().map(ApplicationAllocation::cardDesignId).distinct().toList())
            .concatMap(id -> client.fetch(CardDesign.class, id)
                .filter(design -> application.getSpec().callsignId().equals(design.getSpec().callsignId())
                    && design.getSpec().isEnabled() && !design.getSpec().isDeleted() && design.getPendingAudit() == null
                    && design.getSpec().usages().allows(usage))
                .flatMap(design -> stock.inventory(design).map(inventory -> !inventory.anomaly()
                    && inventory.reserved() > 0 && inventory.totalQuantity() > inventory.occupied()))
                .defaultIfEmpty(false)).all(Boolean::booleanValue);
    }

    private record DeliveryReadiness(boolean ready, String reason) { }

    private Mono<DeliveryReadiness> deliveryReadiness(CardApplication value) {
        var delivery = value.currentDelivery();
        if (delivery.route() == CardApplication.Route.DIRECT) { return Mono.just(new DeliveryReadiness(true, null)); }
        if (delivery.route() == CardApplication.Route.BUREAU) { return bureauReadiness(delivery.bureauId()); }
        var unavailable = new DeliveryReadiness(false, "新卡片局候选不可用，不能批准申请");
        return proposals.readStatus(value.currentBureauProposalId())
            .flatMap(status -> {
                if (!value.getSpec().callsignId().equals(status.callsignId())
                    || !value.getMetadata().getName().equals(status.applicationId())
                    || status.state() != BureauProposal.State.APPROVED || status.auditPending()) {
                    return Mono.just(new DeliveryReadiness(false, "本申请的新卡片局须先通过审核并完成审计"));
                }
                return bureauReadiness(status.bureauId());
            }).defaultIfEmpty(unavailable)
            .onErrorResume(ResponseStatusException.class, error -> error.getStatusCode() == HttpStatus.NOT_FOUND
                ? Mono.just(unavailable) : Mono.error(error));
    }

    private Mono<DeliveryReadiness> bureauReadiness(String id) {
        var unavailable = new DeliveryReadiness(false, "正式卡片局当前不可用，不能批准申请");
        if (id == null || id.isBlank()) { return Mono.just(unavailable); }
        return client.fetch(Bureau.class, id)
            .filter(value -> value.getSpec().enabled() && !value.getSpec().deleted() && value.getPendingAudit() == null)
            .map(value -> new DeliveryReadiness(true, null)).defaultIfEmpty(unavailable);
    }
}
