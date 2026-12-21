package com.bi1kbu.qsl.card;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.papermail.PaperMailRecorder;
import com.bi1kbu.qsl.papermail.PaperMailSourceEvents;
import com.bi1kbu.qsl.api.QsoInput;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.ApplicationAllocation;
import com.bi1kbu.qsl.application.ApplicationFulfilment;
import com.bi1kbu.qsl.application.CardApplication;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.eyeball.EyeballActivity;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.eyeball.EyeballSources;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.parcel.ParcelCardRelations;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoFields;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.qso.QsoChanges;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import com.bi1kbu.qsl.received.ReceivedOperations;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Flux;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class CardService {
    private static final Sort CARD_ORDER = Sort.by(Sort.Order.desc("metadata.creationTimestamp"),
        Sort.Order.asc("metadata.name"));
    private static final Sort RECORD_ORDER = Sort.by(Sort.Order.desc("recordCreatedAt"),
        Sort.Order.asc("metadata.name"));
    private final ReactiveExtensionClient client;
    private final PaperMailRecorder paperMail;
    private final CallsignService callsigns;
    private final StockService stock;
    private final CardOperations operations;
    private final AuditWriter audit;
    private final CardImageService images;
    private final ParcelCardRelations parcels;
    private final QsoOperations qsoOperations;
    private final EyeballSources eyeballSources;
    private final ReceivedOperations receivedOperations;
    private final ReceivedCardLinks receivedLinks;
    private final ReceivedCardMatching receivedMatching;

    public CardService(ReactiveExtensionClient client, CallsignService callsigns,
                       StockService stock, CardOperations operations, AuditWriter audit,
                       CardImageService images, QsoOperations qsoOperations, ReceivedOperations receivedOperations,
                       PaperMailRecorder paperMail) {
        this.client = client;
        this.paperMail = paperMail;
        this.callsigns = callsigns;
        this.stock = stock;
        this.operations = operations;
        this.audit = audit;
        this.images = images;
        this.qsoOperations = qsoOperations;
        this.parcels = new ParcelCardRelations(client);
        this.eyeballSources = new EyeballSources(client);
        this.receivedOperations = receivedOperations;
        this.receivedLinks = new ReceivedCardLinks(client, callsigns);
        this.receivedMatching = new ReceivedCardMatching(client, operations, receivedOperations, receivedLinks, audit);
    }

    public Mono<CardModels.CardView> create(Actor actor, String callsignId, CardModels.CreateCard input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .flatMap(instance -> {
            String id = RequestIdentity.name("card", callsignId + ":" + actor.username(), input.requestId());
            String designId = InputText.required(input.cardDesignId(), "卡款编号", 128);
            List<String> qsoIds = requestedQsoIds(input.qsoIds());
            Map<String, Long> qsoVersions = requestedVersions(input.qsoVersions(), qsoIds);
            requirePreviewVersion(input.designVersion());
            return client.fetch(Card.class, id)
                .flatMap(card -> {
                    var spec = card.getSpec();
                    // Compare the command, not today's QSO/design content with yesterday's snapshot.
                    if (!spec.callsignId().equals(callsignId) || !spec.createdBy().equals(actor.username())
                        || !spec.cardDesignId().equals(designId)
                        || !spec.qsoSnapshots().stream().map(Card.QsoSnapshot::qsoId).toList().equals(qsoIds)) {
                        return Mono.error(conflict("此请求编号已用于其他建卡内容，请重新发起"));
                    }
                    return parcels.forCard(callsignId, id).doOnNext(ParcelCardRelations.Relation::requireReady)
                        .then(completeCreation(card)).flatMap(receivedMatching::afterCardCreated)
                        .flatMap(current -> readContent(actor, current));
                })
                .switchIfEmpty(Mono.defer(() -> qsoOperations.run(() -> newCard(actor, callsignId, id,
                    designId, qsoIds, qsoVersions, input.designVersion()))))
                .flatMap(this::cardView);
        }));
    }

    /** Recovery plans compare durable business revisions; existing cards still win before any source check. */
    public Mono<CardModels.CardView> createPlanned(Actor actor, String callsignId, CardModels.PlannedCard input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .flatMap(instance -> {
                String id = RequestIdentity.name("card", callsignId + ":" + actor.username(), input.requestId());
                String designId = InputText.required(input.cardDesignId(), "卡款编号", 128);
                var qsoIds = requestedQsoIds(input.qsoIds());
                return client.fetch(Card.class, id).flatMap(card -> {
                    var spec = card.getSpec();
                    if (!spec.callsignId().equals(callsignId) || !spec.createdBy().equals(actor.username())
                        || !spec.cardDesignId().equals(designId)
                        || !spec.qsoSnapshots().stream().map(Card.QsoSnapshot::qsoId).toList().equals(qsoIds)) {
                        return Mono.error(conflict("此请求编号已用于其他建卡内容，请重新发起"));
                    }
                    return parcels.forCard(callsignId, id).doOnNext(ParcelCardRelations.Relation::requireReady)
                        .then(completeCreation(card)).flatMap(receivedMatching::afterCardCreated)
                        .flatMap(current -> readContent(actor, current));
                }).switchIfEmpty(Mono.defer(() -> {
                    var revisions = input.qsoBusinessRevisions();
                    if (revisions == null || !revisions.keySet().equals(new HashSet<>(qsoIds))
                        || revisions.values().stream().anyMatch(value -> value == null || value.isBlank())) {
                        return Mono.error(conflict("无法核对建卡计划中的通联内容，请重新预览"));
                    }
                    return qsoOperations.run(() -> draftQslCard(actor, callsignId, id, qsoIds,
                        Map.of(), revisions, stock.forNewCardRevisions(callsignId, designId,
                            input.designBusinessRevision(), Card.Type.QSL))
                        .flatMap(this::saveNewCard));
                })).flatMap(this::cardView);
            }));
    }

    /** The fulfilment caller holds ApplicationOperations and CardOperations and verifies account identity. */
    public Mono<CardModels.CardView> createReservedWithinOperation(Actor actor, String callsignId,
                                                                  ApplicationFulfilment.ReservedCard input) {
        return callsigns.requireOperation(actor, callsignId, PermissionNode.P03).then(Mono.defer(() -> {
            if (input == null) { throw InputText.invalid("须提供申请建卡计划"); }
            String applicationId = InputText.required(input.applicationId(), "申请编号", 128);
            return client.fetch(CardApplication.class, applicationId)
                .filter(value -> callsignId.equals(value.getSpec().callsignId()))
                .switchIfEmpty(Mono.error(notFound("本实例中不存在此申请")))
                .flatMap(application -> {
                    var allocation = reservedAllocation(application, actor, input);
                    String commandId = allocation.commandId(applicationId);
                    String id = RequestIdentity.name("application-card", callsignId, commandId);
                    var source = new Card.ApplicationSource(applicationId, commandId, allocation.number());
                    return client.fetch(Card.class, id).flatMap(card -> {
                        requireApplicationCard(card, application, allocation, source, actor);
                        return parcels.forCard(callsignId, id).doOnNext(ParcelCardRelations.Relation::requireReady)
                            .then(completeCreation(card)).flatMap(receivedMatching::afterCardCreated)
                        .flatMap(current -> readContent(actor, current));
                    }).switchIfEmpty(Mono.defer(() -> {
                        if (application.getItemResults().stream().anyMatch(result -> result.number() == allocation.number())) {
                            throw conflict("此申请项已有办理结果，但真实卡片缺失，不能重新建卡");
                        }
                        // A source relation is permanent even when a historical card is no longer active.
                        return client.listAll(Card.class, ListOptions.builder()
                                .andQuery(equal("spec.callsignId", callsignId))
                                .andQuery(equal("applicationId", applicationId)).build(), Sort.unsorted())
                            .filter(card -> card.getApplicationSource().item() == allocation.number()).hasElements()
                            .flatMap(converted -> converted
                                ? Mono.error(conflict("申请项已由其他卡片转换，请核对原卡片来源"))
                                : createReservedCard(actor, application, allocation, input, id, source));
                    })).flatMap(this::cardView);
                });
        }));
    }

    private static ApplicationAllocation reservedAllocation(CardApplication application, Actor actor,
                                                             ApplicationFulfilment.ReservedCard input) {
        var run = application.getFulfilment();
        if (application.getState() != CardApplication.State.APPROVED || application.getPendingAudit() != null
            || application.getPreparationPending() || application.getPendingEnd() != null
            || run == null || run.state() != ApplicationFulfilment.State.RUNNING) {
            throw conflict("申请未处于可执行的已批准办理状态");
        }
        if (!actor.username().equals(run.runner())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "须由原执行账号继续申请建卡");
        }
        if (application.getItemResults().stream().anyMatch(result -> result.number() == input.item()
            && result.state() == ApplicationFulfilment.ItemState.ENDED)) {
            throw conflict("此申请项已结束，不能创建或恢复卡片");
        }
        var matches = application.getAllocations().stream().filter(value -> value.number() == input.item()).toList();
        if (matches.size() != 1) { throw conflict("申请项不属于已保存的预占计划"); }
        var allocation = matches.getFirst();
        var designs = run.designs().stream().filter(value -> value.cardDesignId().equals(allocation.cardDesignId())).toList();
        if (designs.size() != 1 || !Objects.equals(designs.getFirst().businessRevision(), input.designBusinessRevision())) {
            throw conflict("申请卡款修订与已确认的办理计划不一致");
        }
        return allocation;
    }

    private Mono<Card> createReservedCard(Actor actor, CardApplication application, ApplicationAllocation allocation,
                                          ApplicationFulfilment.ReservedCard input, String id, Card.ApplicationSource source) {
        var spec = application.getSpec();
        if (spec.kind() == CardApplication.Kind.EYEBALL) {
            if (!allocation.qsos().isEmpty()) { throw conflict("眼球申请项不能包含QSO关联"); }
            var fields = EyeballFields.fromApplication(spec.stationCallsign(), spec.call(), spec.submittedAt(),
                spec.message(), application.getConfirmedCallSubject());
            return draftEyeballCard(actor, spec.callsignId(), id,
                new Card.EyeballSnapshot(null, fields, EyeballExchange.Kind.ONLINE, null,
                    EyeballActivity.onlineSnapshot(spec.callsignId())),
                stock.forReservedCard(spec.callsignId(), allocation.cardDesignId(), input.designBusinessRevision(),
                    Card.Type.EYEBALL_ONLINE)).flatMap(card -> saveApplicationCard(card, source));
        }
        var ids = requestedQsoIds(allocation.qsos().stream().map(value -> value.qsoId()).toList());
        var revisions = new LinkedHashMap<String, String>();
        for (var hint : allocation.qsos()) {
            if (hint.businessRevision() == null || hint.businessRevision().isBlank()) {
                throw creationConflict(CardCreationConflict.Reason.QSO_CHANGED, "无法核对申请中的通联内容，请重新查看待制卡资料");
            }
            revisions.put(hint.qsoId(), hint.businessRevision());
        }
        return qsoOperations.run(() -> draftQslCard(actor, spec.callsignId(), id, ids, Map.of(), revisions,
            stock.forReservedCard(spec.callsignId(), allocation.cardDesignId(), input.designBusinessRevision(), Card.Type.QSL))
            .flatMap(card -> saveApplicationCard(card, source)));
    }

    private static void requireApplicationCard(Card card, CardApplication application, ApplicationAllocation allocation,
                                                Card.ApplicationSource source, Actor actor) {
        var spec = card.getSpec();
        boolean qsl = application.getSpec().kind() == CardApplication.Kind.QSL;
        if (!application.getSpec().callsignId().equals(spec.callsignId())
            || !allocation.cardDesignId().equals(spec.cardDesignId()) || !actor.username().equals(spec.createdBy())
            || !source.equals(card.getApplicationSource())
            || (qsl ? card.type() != Card.Type.QSL || !spec.qsoSnapshots().stream().map(Card.QsoSnapshot::qsoId).toList()
                    .equals(allocation.qsos().stream().map(value -> value.qsoId()).toList())
                : card.type() != Card.Type.EYEBALL_ONLINE || card.getEyeball().exchangeId() != null
                    || !spec.qsoSnapshots().isEmpty())) {
            throw conflict("已建卡的类型、申请来源或关联与原计划不一致，请人工核对");
        }
    }

    private Mono<Card> saveApplicationCard(Card card, Card.ApplicationSource source) {
        card.setApplicationSource(source);
        var original = card.getPendingAudit();
        var changes = new ArrayList<>(original.changes());
        changes.add(new AuditEvent.Change("applicationSource.applicationId", null, source.applicationId()));
        changes.add(new AuditEvent.Change("applicationSource.commandId", null, source.commandId()));
        changes.add(new AuditEvent.Change("applicationSource.item", null, Integer.toString(source.item())));
        card.setPendingAudit(new AuditEvent(original.id(), original.occurredAt(), original.actor(), original.callsignId(),
            original.resource(), original.objectId(), original.action(), changes));
        return saveNewCard(card);
    }

    private Mono<Card> newCard(Actor actor, String callsignId, String id, String designId,
                               List<String> qsoIds, Map<String, Long> qsoVersions,
                               Long designVersion) {
        return draftQslCard(actor, callsignId, id, designId, qsoIds, qsoVersions, designVersion)
            .flatMap(this::saveNewCard);
    }

    /** Caller holds Card and Qso operations through this draft's eventual create. */
    Mono<Card> draftQslCard(Actor actor, String callsignId, String id, CardModels.CreateCard input) {
        if (input == null) { throw InputText.invalid("须提供回卡内容"); }
        String designId = InputText.required(input.cardDesignId(), "卡款编号", 128);
        var ids = requestedQsoIds(input.qsoIds());
        var versions = requestedVersions(input.qsoVersions(), ids);
        requirePreviewVersion(input.designVersion());
        return draftQslCard(actor, callsignId, id, designId, ids, versions,
            input.designVersion());
    }

    private Mono<Card> draftQslCard(Actor actor, String callsignId, String id, String designId,
                                   List<String> qsoIds, Map<String, Long> qsoVersions,
                                   Long designVersion) {
        return draftQslCard(actor, callsignId, id, qsoIds, qsoVersions, Map.of(),
            stock.forNewCard(callsignId, designId, designVersion, Card.Type.QSL));
    }

    private Mono<Card> draftQslCard(Actor actor, String callsignId, String id,
                                   List<String> qsoIds, Map<String, Long> qsoVersions,
                                   Map<String, String> qsoBusinessRevisions,
                                   Mono<StockService.CardStock> availableStock) {
        return availableStock
            .flatMap(available -> {
                var design = available.design();
                if (qsoIds.size() > design.getSpec().effectiveQsoCapacity()) {
                    return Mono.error(creationConflict(CardCreationConflict.Reason.STOCK_UNAVAILABLE,
                        "所选 QSO 数量超过卡款通联容量"));
                }
                return Flux.fromIterable(qsoIds)
                    .concatMap(qsoId -> snapshot(callsignId, qsoId, qsoVersions.get(qsoId),
                        qsoBusinessRevisions.get(qsoId)))
                    .collectList().flatMap(snapshots -> {
                    requireMatchingCallsigns(snapshots);
                    var card = new Card();
                    Instant now = Instant.now();
                    card.setMetadata(RequestIdentity.metadata(id));
                    card.setSpec(new Card.Spec(callsignId, design.getMetadata().getName(),
                        design.getSpec().name(), snapshots, Card.Stage.CREATION,
                        false, false, null, null, actor.username(), now, actor.username(), now));
                    card.setImage(design.getImage());
                    var changes = new ArrayList<>(List.of(
                        new AuditEvent.Change("cardDesignId", null, design.getMetadata().getName()),
                        new AuditEvent.Change("qsoIds", null, String.join(",", qsoIds)),
                        new AuditEvent.Change("stage", null, Card.Stage.CREATION.name()),
                        new AuditEvent.Change("released", null, "false"),
                        new AuditEvent.Change("deleted", null, "false")));
                    if (card.getImage() != null) {
                        changes.add(new AuditEvent.Change("imageAttachmentName", null, card.getImage().attachmentName()));
                        changes.add(new AuditEvent.Change("imagePath", null, card.getImage().path()));
                    }
                    card.setPendingAudit(event(card, actor, now, "CREATE", "create", changes));
                    return Mono.just(card);
                });
            });
    }

    public Mono<CardModels.CardView> createEyeball(Actor actor, String callsignId,
                                                   CardModels.CreateEyeball input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .flatMap(instance -> {
                String id = RequestIdentity.name("eye-card", callsignId + ":" + actor.username(), input.requestId());
                String designId = InputText.required(input.cardDesignId(), "卡款编号", 128);
                String exchangeId = InputText.required(input.exchangeId(), "交换登记编号", 128);
                requireVersion(input.exchangeVersion());
                requireVersion(input.designVersion());
                return client.fetch(Card.class, id).flatMap(card -> {
                    var spec = card.getSpec();
                    if (card.type() == Card.Type.QSL || !spec.callsignId().equals(callsignId)
                        || !spec.createdBy().equals(actor.username()) || !spec.cardDesignId().equals(designId)
                        || !Objects.equals(card.getEyeball().exchangeId(), exchangeId)) {
                        return Mono.error(conflict("此请求编号已用于其他眼球建卡内容，请重新发起"));
                    }
                    return parcels.forCard(callsignId, id).doOnNext(ParcelCardRelations.Relation::requireReady)
                        .then(completeCreation(card)).flatMap(receivedMatching::afterCardCreated)
                        .flatMap(current -> readContent(actor, current));
                }).switchIfEmpty(Mono.defer(() -> eyeballSources.requireForCard(callsignId, exchangeId,
                        input.exchangeVersion())
                    .flatMap(exchange -> draftEyeballCard(actor, callsignId, id, designId,
                        input.designVersion(), new Card.EyeballSnapshot(exchangeId,
                            exchange.getSpec().fields(), exchange.kind(),
                            exchange.getOffline() == null ? null : exchange.getOffline().occasion(), exchange.getActivity()))
                        .flatMap(this::saveNewCard)))).flatMap(this::cardView);
            }));
    }

    /** A received-item reply supplies no exchange ID; delivery kind remains explicit. */
    Mono<Card> draftEyeballCard(Actor actor, String callsignId, String id, String designId,
                               Long designVersion, Card.EyeballSnapshot source) {
        requireVersion(designVersion);
        return draftEyeballCard(actor, callsignId, id, source,
            stock.forNewCard(callsignId, designId, designVersion,
                source.kind() == EyeballExchange.Kind.OFFLINE ? Card.Type.EYEBALL_OFFLINE : Card.Type.EYEBALL_ONLINE));
    }

    private Mono<Card> draftEyeballCard(Actor actor, String callsignId, String id, Card.EyeballSnapshot source,
                                       Mono<StockService.CardStock> availableStock) {
        var fields = EyeballFields.validate(source.fields());
        String occasion = source.kind() == EyeballExchange.Kind.OFFLINE
            ? InputText.required(source.occasion(), "交换场合名称", 500)
            : InputText.optional(source.occasion(), "交换场合名称", 500);
        if (source.kind() == EyeballExchange.Kind.ONLINE && occasion != null) {
            throw InputText.invalid("线上眼球卡不保存线下交换场合");
        }
        return availableStock.map(available -> {
                var card = new Card();
                Instant now = Instant.now();
                var design = available.design();
                card.setMetadata(RequestIdentity.metadata(id));
                card.setSpec(new Card.Spec(callsignId, design.getMetadata().getName(),
                    design.getSpec().name(), List.of(), Card.Stage.CREATION, false, false,
                    null, null, actor.username(), now, actor.username(), now));
                card.setEyeball(new Card.EyeballSnapshot(source.exchangeId(), fields, source.kind(), occasion, source.activity()));
                card.setHandover(new Card.Handover(Card.HandoverStatus.NOT_HANDED_OVER,
                    null, null, actor.username(), now));
                card.setImage(design.getImage());
                var changes = new ArrayList<>(List.of(
                    new AuditEvent.Change("type", null, card.type().name()),
                    new AuditEvent.Change("cardDesignId", null, card.getSpec().cardDesignId()),
                    new AuditEvent.Change("stage", null, Card.Stage.CREATION.name()),
                    new AuditEvent.Change("released", null, "false"),
                    new AuditEvent.Change("deleted", null, "false")));
                if (source.exchangeId() != null) {
                    changes.add(new AuditEvent.Change("exchangeId", null, source.exchangeId()));
                }
                changes.addAll(eyeballChanges(null, fields));
                if (card.type() == Card.Type.EYEBALL_OFFLINE) {
                    changes.add(new AuditEvent.Change("eyeball.occasion", null, occasion));
                }
                changes.add(new AuditEvent.Change("handover.status", null, "NOT_HANDED_OVER"));
                if (source.activity() != null) {
                    changes.add(new AuditEvent.Change("eyeball.activity.id", null, source.activity().id()));
                    changes.add(new AuditEvent.Change("eyeball.activity.name", null, source.activity().name()));
                }
                if (card.getImage() != null) {
                    changes.add(new AuditEvent.Change("imageAttachmentName", null, card.getImage().attachmentName()));
                    changes.add(new AuditEvent.Change("imagePath", null, card.getImage().path()));
                }
                card.setPendingAudit(event(card, actor, now, "CREATE", "create", changes));
                return card;
            });
    }

    Mono<Card> saveNewCard(Card card) {
        card.setReceivedMatchPending(true);
        return operations.write(client.create(card)).flatMap(this::savePendingAudit)
            .flatMap(receivedMatching::afterCardCreated);
    }

    /** Reply creation already owns Card and Received operations. */
    Mono<Card> saveNewCardWithinReceivedOperation(Card card) {
        card.setReceivedMatchPending(true);
        return operations.write(client.create(card)).flatMap(this::savePendingAudit)
            .flatMap(receivedMatching::afterCardCreatedWithinOperations);
    }

    Mono<Card> replayCreation(Actor actor, Card card) {
        return replayCreatedCard(actor, card).flatMap(receivedMatching::afterCardCreated);
    }

    Mono<Card> replayCreationWithinReceivedOperation(Actor actor, Card card) {
        return replayCreatedCard(actor, card).flatMap(receivedMatching::afterCardCreatedWithinOperations);
    }

    private Mono<Card> replayCreatedCard(Actor actor, Card card) {
        return requireReadableCard(actor, card.getSpec().callsignId(), card.getMetadata().getName())
            .flatMap(current -> parcels.forCard(current.getSpec().callsignId(), current.getMetadata().getName())
                .doOnNext(ParcelCardRelations.Relation::requireReady)
                .then(current.getPendingAudit() != null && "CREATE".equals(current.getPendingAudit().action())
                    ? savePendingAudit(current) : Mono.just(current)))
            .flatMap(current -> readContent(actor, current));
    }

    public Mono<CardModels.CardView> editEyeball(Actor actor, String callsignId, String cardId,
                                                CardModels.EditEyeball input) {
        return operations.run(() -> receivedOperations.run(() -> callsigns.requireCardContinuation(actor, callsignId)
            .flatMap(instance -> requireCard(callsignId, cardId)
                .delayUntil(card -> receivedLinks.requireNoPendingMove(callsignId, cardId)).flatMap(card ->
                parcels.forCard(callsignId, cardId).flatMap(relation -> {
                    relation.requireReady();
                    requireVersion(input.version());
                    requireNoPending(card);
                    requireActive(card);
                    requireBoundPreissue(card);
                    if (card.type() == Card.Type.QSL) {
                        return Mono.error(conflict("此入口仅用于眼球卡内容"));
                    }
                    requireUnhanded(card);
                    if (card.getSpec().stage() == Card.Stage.MADE) {
                        return Mono.error(conflict("已完成制卡的内容冻结；需要更正实物时须作废后重新建卡"));
                    }
                    relation.requireUnpacked();
                    matchVersion(card, input.version());
                    var previous = card.getEyeball().fields();
                    var fields = EyeballFields.validate(input.fields()).preserveSubjectFrom(previous);
                    requireSameRecipient(previous.call(), previous.counterpartSubject(), fields.call(), fields.counterpartSubject());
                    String occasion = card.type() == Card.Type.EYEBALL_OFFLINE
                        ? InputText.required(input.occasion(), "交换场合名称", 500)
                        : InputText.optional(input.occasion(), "交换场合名称", 500);
                    if (card.type() == Card.Type.EYEBALL_ONLINE && occasion != null) {
                        throw InputText.invalid("线上眼球卡不保存线下交换场合");
                    }
                    var changes = new ArrayList<>(eyeballChanges(card.getEyeball().fields(), fields));
                    if (!Objects.equals(card.getEyeball().occasion(), occasion)) {
                        changes.add(new AuditEvent.Change("eyeball.occasion", card.getEyeball().occasion(), occasion));
                    }
                    if (changes.isEmpty()) { return readContent(actor, card); }
                    Instant now = Instant.now();
                    var proposed = new Card();
                    proposed.setSpec(card.getSpec().editedBy(actor.username(), now));
                    proposed.setEyeball(new Card.EyeballSnapshot(card.getEyeball().exchangeId(), fields,
                        card.getEyeball().kind(), occasion, card.getEyeball().activity()));
                    return receivedLinks.requireCardEdit(card, proposed).then(Mono.defer(() -> {
                        card.setEyeball(proposed.getEyeball());
                        card.setSpec(proposed.getSpec());
                        card.setPendingAudit(event(card, actor, now, "MANUAL_UPDATE", "edit:" + UUID.randomUUID(), changes));
                        return operations.write(client.update(card)).flatMap(this::savePendingAudit);
                    }));
                })).flatMap(this::cardView))));
    }

    private static List<AuditEvent.Change> eyeballChanges(EyeballFields before, EyeballFields after) {
        return java.util.stream.Stream.of(
            new AuditEvent.Change("eyeball.stationCallsign", before == null ? null : before.stationCallsign(), after.stationCallsign()),
            new AuditEvent.Change("eyeball.call", before == null ? null : before.call(), after.call()),
            new AuditEvent.Change("eyeball.callSubject", before == null ? null : before.callSubject(), after.callSubject()),
            new AuditEvent.Change("eyeball.exchangeDate", before == null ? null : before.exchangeDate(), after.exchangeDate()),
            new AuditEvent.Change("eyeball.exchangeTime", before == null ? null : before.exchangeTime(), after.exchangeTime()),
            new AuditEvent.Change("eyeball.location", before == null ? null : before.location(), after.location()),
            new AuditEvent.Change("eyeball.message", before == null ? null : before.message(), after.message()),
            new AuditEvent.Change("eyeball.myCity", before == null ? null : before.myCity(), after.myCity()),
            new AuditEvent.Change("eyeball.myCityIntl", before == null ? null : before.myCityIntl(), after.myCityIntl()))
            .filter(change -> !Objects.equals(change.before(), change.after())).toList();
    }

    public Mono<CardModels.CardView> recordHandover(Actor actor, String callsignId, String cardId,
                                                    CardModels.ChangeHandover input) {
        return operations.run(() -> callsigns.requireCardContinuation(actor, callsignId)
            .then(Mono.defer(() -> requireCard(callsignId, cardId))).flatMap(card ->
                parcels.forCard(callsignId, cardId).flatMap(relation -> {
                    relation.requireReady();
                    requireVersion(input.version());
                    requireBoundPreissue(card);
                    if (card.getEyeball() == null) { throw conflict("只有眼球卡可以记录面交"); }
                    if (card.getSpec().released() || card.voided()) { throw conflict("已释放或作废卡片不能记录面交"); }
                    if (input.status() == null) { throw InputText.invalid("请选择面交状态"); }
                    String date = InputText.optional(input.date(), "实际面交UTC日期", 10);
                    String time = InputText.optional(input.time(), "实际面交UTC时间", 8);
                    if (input.status() == Card.HandoverStatus.HANDED_OVER) {
                        if (card.getSpec().stage() != Card.Stage.MADE || card.getProduction() == null) {
                            throw conflict("须先确认实际完成制卡，才能记录已面交");
                        }
                        var facts = card.getEyeball().fields();
                        var normalized = EyeballFields.validate(new EyeballFields(facts.stationCallsign(),
                            facts.call(), date, time, null, null));
                        date = normalized.exchangeDate();
                        time = normalized.exchangeTime();
                    } else if (date != null || time != null) {
                        throw InputText.invalid("未面交或未知不能填写实际面交日期时间");
                    }
                    var before = card.getHandover();
                    if (before != null && before.status() == input.status() && Objects.equals(before.date(), date)
                        && Objects.equals(before.time(), time)) {
                        return completePending(card, "RECORD_HANDOVER").flatMap(current -> readContent(actor, current));
                    }
                    requireActive(card);
                    if (before != null && before.status() == Card.HandoverStatus.HANDED_OVER) {
                        throw conflict("已面交事实不能撤销或改写；可补充独立说明");
                    }
                    relation.requireUnpacked();
                    CardDelivery.requirePostalInHand(card);
                    requireNoPending(card);
                    matchVersion(card, input.version());
                    Instant now = Instant.now();
                    card.setHandover(new Card.Handover(input.status(), date, time, actor.username(), now));
                    card.setSpec(card.getSpec().editedBy(actor.username(), now));
                    card.setPendingAudit(event(card, actor, now, "RECORD_HANDOVER", "handover:" + UUID.randomUUID(),
                        java.util.stream.Stream.of(
                            new AuditEvent.Change("handover.status", before == null ? null : before.status().name(), input.status().name()),
                            new AuditEvent.Change("handover.date", before == null ? null : before.date(), date),
                            new AuditEvent.Change("handover.time", before == null ? null : before.time(), time),
                            new AuditEvent.Change("handover.actor", before == null ? null : before.actor(), actor.username()),
                            new AuditEvent.Change("handover.at", before == null ? null : Objects.toString(before.at(), null), now.toString()))
                            .filter(change -> !Objects.equals(change.before(), change.after())).toList()));
                    return operations.write(client.update(card)).flatMap(this::savePendingAudit);
                })).flatMap(this::cardView));
    }

    public Mono<CardModels.EyeballCardSummary> eyeballSummary(Actor actor, String callsignId, String exchangeId) {
        return operations.run(() -> callsigns.requireCardAccessible(actor, callsignId)
            .then(Mono.defer(() -> eyeballSources.requireExisting(callsignId, exchangeId))).flatMap(exchange -> {
                if (exchange.kind() != EyeballExchange.Kind.OFFLINE) {
                    throw InputText.invalid("面交汇总只适用于线下交换登记");
                }
                String id = exchange.getMetadata().getName();
                return exchangeCount(callsignId, id, false, null, null).flatMap(total ->
                    exchangeCount(callsignId, id, false, false, Card.HandoverStatus.NOT_HANDED_OVER).flatMap(waiting ->
                    exchangeCount(callsignId, id, false, false, Card.HandoverStatus.HANDED_OVER).flatMap(handed ->
                    exchangeCount(callsignId, id, false, false, Card.HandoverStatus.UNKNOWN).flatMap(unknown ->
                    exchangeCount(callsignId, id, false, true, null).flatMap(voided ->
                    exchangeCount(callsignId, id, true, null, null).map(released -> {
                        if (waiting > total || handed > total - waiting || unknown > total - waiting - handed
                            || voided != total - waiting - handed - unknown) {
                            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "面交分类计数不一致，请核对数据和索引");
                        }
                        return new CardModels.EyeballCardSummary(id, total, waiting, handed, unknown, released, voided);
                    }))))));
            }));
    }

    private Mono<Long> exchangeCount(String callsignId, String id, boolean released, Boolean voided, Card.HandoverStatus status) {
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", callsignId))
            .andQuery(equal("exchangeId", id)).andQuery(equal("type", Card.Type.EYEBALL_OFFLINE.name()))
            .andQuery(equal("spec.released", Boolean.toString(released)));
        if (voided != null) { options.andQuery(equal("voided", voided.toString())); }
        if (status != null) { options.andQuery(equal("handoverStatus", status.name())); }
        return client.countBy(Card.class, options.build())
            .filter(count -> count >= 0)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "面交计数未返回有效结果")))
            .onErrorMap(error -> error instanceof ResponseStatusException ? error
                : new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "面交计数失败", error));
    }

    private Mono<Card.QsoSnapshot> snapshot(String callsignId, String qsoId, Long expectedVersion,
                                             String expectedBusinessRevision) {
        return client.fetch(Qso.class, qsoId)
            .filter(qso -> qso.getSpec().callsignId().equals(callsignId))
            .switchIfEmpty(Mono.error(new CardCreationConflict(HttpStatus.NOT_FOUND,
                CardCreationConflict.Reason.QSO_UNAVAILABLE, "本实例中不存在此 QSO")))
            .flatMap(qso -> {
                if (expectedVersion != null && !expectedVersion.equals(qso.getMetadata().getVersion())) {
                    return Mono.error(creationConflict(CardCreationConflict.Reason.QSO_CHANGED,
                        "QSO 已变化，请刷新预览"));
                }
                if (expectedBusinessRevision != null && !expectedBusinessRevision.equals(qso.getBusinessRevision())) {
                    return Mono.error(creationConflict(CardCreationConflict.Reason.QSO_CHANGED,
                        "QSO 已变化，请刷新预览"));
                }
                if (qso.getCardSuppressed()) {
                    return Mono.error(creationConflict(CardCreationConflict.Reason.QSO_UNAVAILABLE,
                        "此通联暂不发纸质卡，须由P03管理人员明确恢复后才能建纸质卡"));
                }
                if (qso.getDeleted() || qso.getPendingAudit() != null || qso.getPendingReference() != null) {
                    return Mono.error(creationConflict(CardCreationConflict.Reason.QSO_UNAVAILABLE,
                        "QSO 已删除或有待完成操作，不能用于新建卡片"));
                }
                if (callsignKey(qso.getSpec().fields().stationCallsign()) == null
                    || callsignKey(qso.getSpec().fields().call()) == null) {
                    return Mono.error(creationConflict(CardCreationConflict.Reason.QSO_UNAVAILABLE,
                        "QSO 双方实际完整呼号须已填写才能新建卡片"));
                }
                return currentCardCount(qsoId).flatMap(count -> count != 0
                    ? Mono.error(creationConflict(CardCreationConflict.Reason.QSO_UNAVAILABLE,
                        "此 QSO 已关联未释放卡片，删除不会解除关联"))
                    : Mono.just(new Card.QsoSnapshot(qsoId, qso.getSpec().activityId(),
                        qso.getSpec().fields(), qso.getActivityName())));
            });
    }

    private static List<String> requestedQsoIds(List<String> input) {
        if (input == null || input.isEmpty()) { throw InputText.invalid("每张卡须选择至少一条 QSO"); }
        var ids = input.stream().map(id -> InputText.required(id, "QSO 编号", 128)).toList();
        if (new HashSet<>(ids).size() != ids.size()) { throw InputText.invalid("同一 QSO 不得重复选择"); }
        return ids;
    }

    private static Map<String, Long> requestedVersions(Map<String, Long> input, List<String> ids) {
        if (input == null) { return Map.of(); }
        if (!input.keySet().equals(new HashSet<>(ids)) || input.values().stream().anyMatch(v -> v == null || v < 0)) {
            throw InputText.invalid("QSO 预览版本须对应全部已选 QSO 且为非负整数");
        }
        return input;
    }

    private static void requirePreviewVersion(Long version) {
        if (version != null && version < 0) { throw InputText.invalid("预览版本须为非负整数"); }
    }

    private static void requireMatchingCallsigns(List<Card.QsoSnapshot> snapshots) {
        if (snapshots.size() < 2) { return; }
        var first = snapshots.getFirst().fields();
        String station = callsignKey(first.stationCallsign());
        String call = callsignKey(first.call());
        if (station == null || call == null || snapshots.stream().skip(1).anyMatch(snapshot ->
            !station.equals(callsignKey(snapshot.fields().stationCallsign()))
                || !call.equals(callsignKey(snapshot.fields().call())))) {
            throw creationConflict(CardCreationConflict.Reason.QSO_UNAVAILABLE,
                "合卡 QSO 的双方实际完整呼号须一致且均已填写");
        }
    }

    private static String callsignKey(String value) {
        return value == null || value.isBlank() ? null : value.strip().toUpperCase(Locale.ROOT);
    }

    private static CardCreationConflict creationConflict(CardCreationConflict.Reason reason, String message) {
        return new CardCreationConflict(reason, message);
    }

    public Mono<CardModels.CardView> get(Actor actor, String callsignId, String cardId) {
        return callsigns.requireCardAccessible(actor, callsignId)
            .flatMap(instance -> requireReadableCard(actor, callsignId, cardId))
            .flatMap(card -> readContent(actor, card)).flatMap(this::cardView);
    }

    Mono<PrintCards.Page<PrintCards.Summary>> printCandidates(Actor actor, String callsignId, PrintCardQuery query) {
        return operations.run(() -> callsigns.requireCardAccessible(actor, callsignId).flatMap(instance ->
            client.listBy(Card.class, query.options(callsignId),
                    PageRequestImpl.of(query.page(), query.size(), query.order()))
                .onErrorMap(CardService::unavailableCardList)
                .map(result -> new PrintCards.Page<>(result.getItems().stream()
                    .filter(card -> callsignId.equals(card.getSpec().callsignId()) && PrintCards.eligible(card))
                    .map(PrintCards.Summary::from).toList(), query.page(), query.size(), result.getTotal()))));
    }

    Mono<PrintCards.Content> printContent(Actor actor, String callsignId, String cardId) {
        return callsigns.requireCardAccessible(actor, callsignId)
            .flatMap(instance -> requireCard(callsignId, cardId)
                .filter(PrintCards::eligible)
                .switchIfEmpty(Mono.error(notFound("本实例中不存在此卡片"))))
            .flatMap(card -> readContent(actor, card))
            .flatMap(card -> images.view(card.getImage())
                .map(image -> PrintCards.Content.from(card, image))
                .switchIfEmpty(Mono.fromSupplier(() -> PrintCards.Content.from(card, null))));
    }

    public Mono<CardModels.CardSummary> status(Actor actor, String callsignId, String cardId) {
        // A direct summary remains readable when an index or audit write failed.
        return callsigns.requireCardAccessible(actor, callsignId)
            .flatMap(instance -> requireReadableCard(actor, callsignId, cardId))
            .map(CardModels.CardSummary::from);
    }

    public Mono<CardModels.CardSummary> retryAudit(Actor actor, String callsignId, String cardId) {
        return operations.run(() -> callsigns.requireCardAuditRecovery(actor, callsignId)
            .flatMap(instance ->
            requireCard(callsignId, cardId).flatMap(this::savePendingAudit)
                .delayUntil(card -> card.getPendingAudit() == null && card.getPaperMailEvent() != null
                    ? paperMail.recordEvent(actor, card.getPaperMailEvent()) : Mono.empty())
                .map(CardModels.CardSummary::from)));
    }

    public Mono<CardModels.Cards> list(Actor actor, String callsignId, int page, int size) {
        return list(actor, callsignId, CardQuery.page(page, size));
    }

    public Mono<CardModels.Cards> list(Actor actor, String callsignId, CardQuery query) {
        return listing(actor, callsignId, query, false);
    }

    /** Leading business-time window for merging independent card sources; total is the full indexed count. */
    public Mono<CardModels.Cards> recordWindow(Actor actor, String callsignId, CardQuery query, int limit) {
        if (limit < 1 || query.delivery() != null) {
            return Mono.error(new IllegalArgumentException("卡片窗口须有正数大小且不含动态寄送筛选"));
        }
        int batchSize = Math.min(limit, 1000);
        var options = query.options(callsignId, false, false);
        var sort = query.sort(RECORD_ORDER);
        return operations.run(() -> callsigns.requireCardAccessible(actor, callsignId).then(Mono.defer(() ->
            client.listBy(Card.class, options, PageRequestImpl.of(1, batchSize, sort))
                .flatMap(first -> parcels.deliveries(callsignId).flatMap(deliveries -> {
                    int batches = (int) ((Math.min((long) limit, first.getTotal()) + batchSize - 1) / batchSize);
                    // Halo caps page size at 1000. Keep the same size on later pages so offsets remain correct.
                    return Flux.concat(Flux.fromIterable(first.getItems()), Flux.range(2, Math.max(0, batches - 1))
                            .concatMap(page -> client.listBy(Card.class, options, PageRequestImpl.of(page, batchSize, sort))
                                .flatMapMany(result -> Flux.fromIterable(result.getItems()))))
                        .take(limit).filter(card -> callsignId.equals(card.getSpec().callsignId()))
                        .map(card -> CardModels.CardListItem.from(card, cardDelivery(card, deliveries)))
                        .collectList().map(items -> new CardModels.Cards(items, 1, limit, first.getTotal()));
                })).onErrorMap(CardService::unavailableCardList))));
    }

    /** Read projection used by the combined paper/electronic list; physical delivery rules stay here. */
    public Mono<List<CardModels.CardListItem>> recordProjection(Actor actor, String callsignId, CardQuery query,
                                                               boolean deleted, boolean pendingOnly) {
        return recordExportProjection(actor, callsignId, query, deleted, pendingOnly, Long.MAX_VALUE)
            .map(records -> records.stream().map(CardExportRecord.Paper::summary).toList());
    }

    Mono<List<CardExportRecord.Paper>> recordExportProjection(Actor actor, String callsignId, CardQuery query,
                                                              boolean deleted, boolean pendingOnly, long limit) {
        return operations.run(() -> (deleted ? requireDeletedCardAccess(actor, callsignId)
            : callsigns.requireCardAccessible(actor, callsignId)).flatMap(instance ->
            callsigns.cardPermissions(actor, instance).flatMap(permissions -> {
                Boolean deletedFilter = pendingOnly && permissions.viewDeletedCards() ? null : deleted;
                return parcels.deliveries(callsignId).flatMap(deliveries ->
                    client.listAll(Card.class, query.options(callsignId, deletedFilter, pendingOnly), query.sort(CARD_ORDER))
                        .filter(card -> callsignId.equals(card.getSpec().callsignId()))
                        .map(card -> CardExportRecord.Paper.from(card, cardDelivery(card, deliveries)))
                        .filter(card -> query.delivery() == null || card.summary().delivery() == query.delivery())
                        .take(limit).collectList().onErrorMap(CardService::unavailableCardList));
            })));
    }

    Mono<Void> requireExportRead(Actor actor, String callsignId, boolean deleted) {
        return (deleted ? requireDeletedCardAccess(actor, callsignId)
            : callsigns.requireCardAccessible(actor, callsignId)).then();
    }

    public Mono<CardModels.Cards> deleted(Actor actor, String callsignId, int page, int size) {
        return deleted(actor, callsignId, CardQuery.page(page, size));
    }

    public Mono<CardModels.Cards> deleted(Actor actor, String callsignId, CardQuery query) {
        return listing(actor, callsignId, query, true);
    }

    private Mono<CardModels.Cards> listing(Actor actor, String callsignId, CardQuery query, boolean deleted) {
        return operations.run(() -> (deleted
            ? requireDeletedCardAccess(actor, callsignId)
            : callsigns.requireCardAccessible(actor, callsignId)).flatMap(instance ->
            listCards(callsignId, query, deleted, false)));
    }

    public Mono<CardModels.Cards> pending(Actor actor, String callsignId, int page, int size) {
        return pending(actor, callsignId, CardQuery.page(page, size));
    }

    public Mono<CardModels.Cards> pending(Actor actor, String callsignId, CardQuery query) {
        return operations.run(() -> callsigns.requireCardAccessible(actor, callsignId).flatMap(instance ->
            callsigns.cardPermissions(actor, instance).flatMap(permissions -> {
                var options = query.options(callsignId,
                    permissions.viewDeletedCards() ? null : false, true);
                return listCards(callsignId, query, options);
            })));
    }

    private Mono<CardModels.Cards> listCards(String callsignId, CardQuery query,
                                             boolean deleted, boolean pendingOnly) {
        return listCards(callsignId, query, query.options(callsignId, deleted, pendingOnly));
    }

    private Mono<CardModels.Cards> listCards(String callsignId, CardQuery query, ListOptions options) {
        if (query.delivery() == null) {
            return client.listBy(Card.class, options,
                    PageRequestImpl.of(query.page(), query.size(), query.sort(CARD_ORDER)))
                .onErrorMap(error -> unavailableCardList(error))
                .flatMap(result -> parcels.deliveries(callsignId).map(deliveries ->
                    new CardModels.Cards(result.getItems().stream()
                        .map(card -> CardModels.CardListItem.from(card,
                            cardDelivery(card, deliveries)))
                        .toList(), query.page(), query.size(), result.getTotal())));
        }
        return client.listAll(Card.class, options, query.sort(CARD_ORDER))
            .collectList().onErrorMap(error -> unavailableCardList(error))
            .flatMap(cards -> parcels.deliveries(callsignId).map(deliveries -> {
                var matched = cards.stream().filter(card -> query.delivery() ==
                    cardDelivery(card, deliveries)).toList();
                int from = (int) Math.min((long) (query.page() - 1) * query.size(), matched.size());
                int to = (int) Math.min((long) from + query.size(), matched.size());
                return new CardModels.Cards(matched.subList(from, to).stream()
                    .map(card -> CardModels.CardListItem.from(card, query.delivery())).toList(),
                    query.page(), query.size(), matched.size());
            }));
    }

    private static Throwable unavailableCardList(Throwable error) {
        return error instanceof ResponseStatusException ? error
            : new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "卡片索引不可用，无法查询卡片列表", error);
    }

    private static CardQuery.Delivery cardDelivery(Card card, Map<String, CardQuery.Delivery> parcels) {
        return CardDelivery.current(card, parcels.get(card.getMetadata().getName()));
    }

    public Mono<CardModels.CardView> edit(Actor actor, String callsignId, String cardId,
                                        CardModels.EditCard input) {
        return editSnapshot(actor, callsignId, cardId, null, input);
    }

    public Mono<CardModels.CardView> editSnapshot(Actor actor, String callsignId, String cardId,
                                                 String qsoId, CardModels.EditCard input) {
        return operations.run(() -> receivedOperations.run(() -> callsigns.requireCardContinuation(actor, callsignId)
            .flatMap(instance ->
            requireCard(callsignId, cardId)
                .delayUntil(card -> receivedLinks.requireNoPendingMove(callsignId, cardId)).flatMap(card -> parcels.forCard(callsignId, cardId).flatMap(relation -> {
                relation.requireReady();
                requireVersion(input.version());
                requireNoPending(card);
                requireActive(card);
                if (card.getSpec().stage() != Card.Stage.MADE) { relation.requireUnpacked(); }
                var spec = card.getSpec();
                if (spec.stage() != Card.Stage.CREATION) {
                    return Mono.error(conflict("已完成制卡的内容冻结；需要更正实物时须作废后重新建卡"));
                }
                matchVersion(card, input.version());
                if (card.type() != Card.Type.QSL) {
                    return Mono.error(conflict("眼球卡请使用眼球内容编辑入口"));
                }
                if (qsoId == null && spec.qsoSnapshots().size() != 1) {
                    return Mono.error(conflict("当前编辑入口仅支持单条 QSO 卡片"));
                }
                String selectedId = qsoId == null ? spec.qsoSnapshots().getFirst().qsoId()
                    : InputText.required(qsoId, "QSO 编号", 128);
                var snapshot = spec.qsoSnapshots().stream()
                    .filter(item -> item.qsoId().equals(selectedId)).findFirst()
                    .orElseThrow(() -> notFound("卡片中不存在此 QSO 快照"));
                var previous = snapshot.fields();
                var fields = preserveRecipientSubject(previous, QsoInput.validateEdit(input, previous));
                requireSameRecipient(previous.call(), CallsignSubject.recorded(previous),
                    fields.call(), CallsignSubject.recorded(fields));
                QsoInput.requireIncompleteConfirmation(fields, input.confirmIncomplete());
                QsoInput.requireFrequencyConfirmation(fields, input.confirmFrequencyConflict());
                var changes = QsoChanges.between(snapshot.fields(), fields).stream()
                    .map(change -> new AuditEvent.Change("qsoSnapshots[" + snapshot.qsoId() + "]." + change.field(),
                        change.before(), change.after())).toList();
                if (changes.isEmpty()) {
                    return readContent(actor, card);
                }
                Instant now = Instant.now();
                var proposed = new Card();
                proposed.setSpec(spec.editedContentBy(selectedId, fields, actor.username(), now));
                return receivedLinks.requireCardEdit(card, proposed).then(Mono.defer(() -> {
                    card.setSpec(proposed.getSpec());
                    card.setPendingAudit(event(card, actor, now, "MANUAL_UPDATE", "edit:" + UUID.randomUUID(), changes));
                    return operations.write(client.update(card)).flatMap(this::savePendingAudit);
                }));
            })).flatMap(this::cardView))));
    }

    public Mono<CardModels.CardView> complete(Actor actor, String callsignId, String cardId,
                                            CardModels.CompleteCard input) {
        return operations.run(() -> callsigns.requireCardContinuation(actor, callsignId)
            .flatMap(instance ->
            requireCard(callsignId, cardId).flatMap(card -> parcels.forCard(callsignId, cardId).flatMap(relation -> {
                relation.requireReady();
                requireVersion(input.version());
                if (input.method() == null) {
                    return Mono.error(InputText.invalid("请选择手写或外部打印的制作方式"));
                }
                requireActive(card);
                requireBoundPreissue(card);
                String email = PaperMailSourceEvents.productionEmail(card, input.notificationEmail());
                if (card.getSpec().stage() != Card.Stage.MADE) { relation.requireUnpacked(); }
                if (card.getSpec().stage() == Card.Stage.MADE) {
                    if (!Objects.equals(email, card.getPaperMailEvent() == null ? null : card.getPaperMailEvent().email())) {
                        return Mono.error(conflict("此卡已完成制卡，不能更改当次通知邮箱"));
                    }
                    if (card.getProduction().method() != input.method()) {
                        return Mono.error(conflict("此卡已按其他方式完成制卡，不能覆盖既有完成事实"));
                    }
                    return completePending(card, "COMPLETE").flatMap(current -> readContent(actor, current));
                }
                requireNoPending(card);
                if (card.getSpec().stage() != Card.Stage.CREATION) {
                    return Mono.error(conflict("只有待制卡状态可以确认完成制卡"));
                }
                matchVersion(card, input.version());
                var previousStage = card.getSpec().stage();
                var previousProduction = card.getProduction();
                Instant now = Instant.now();
                card.setSpec(card.getSpec().completedBy(actor.username(), now));
                card.setProduction(new Card.Production(input.method(), actor.username(), now));
                card.setPaperMailEvent(PaperMailSourceEvents.produced(card, instance.getSpec().callsign(), email));
                card.setPendingAudit(event(card, actor, now, "COMPLETE", "complete:" + UUID.randomUUID(), List.of(
                    new AuditEvent.Change("stage", previousStage.name(), Card.Stage.MADE.name()),
                    new AuditEvent.Change("production.method", previousProduction == null ? null : previousProduction.method().name(), input.method().name()),
                    new AuditEvent.Change("production.actor", previousProduction == null ? null : previousProduction.actor(), actor.username()),
                    new AuditEvent.Change("production.at", previousProduction == null ? null : previousProduction.at().toString(), now.toString()))));
                return operations.write(client.update(card)).flatMap(this::savePendingAudit);
            })).delayUntil(card -> card.getPendingAudit() == null && card.getPaperMailEvent() != null
                ? paperMail.recordEvent(actor, card.getPaperMailEvent()) : Mono.empty()).flatMap(this::cardView)));
    }

    public Mono<CardModels.NoteView> note(Actor actor, String callsignId, String cardId) {
        return operations.run(() -> callsigns.requireCardAccessible(actor, callsignId)
            .then(requireReadableCard(actor, callsignId, cardId))
            .flatMap(card -> readNote(actor, card)).map(CardModels.NoteView::from));
    }

    public Mono<CardModels.NoteView> editNote(Actor actor, String callsignId, String cardId,
                                            CardModels.EditNote input) {
        return operations.run(() -> callsigns.requireCardContinuation(actor, callsignId)
            .then(requireCard(callsignId, cardId))
            .flatMap(card -> parcels.forCard(callsignId, cardId).flatMap(relation -> {
                // The return task captured this Card version; a note cannot invalidate its recovery.
                relation.requireReady();
                requireVersion(input.version());
                requireNoPending(card);
                matchVersion(card, input.version());
                String text = InputText.optional(input.text(), "独立说明", 2000);
                String previous = card.getNote() == null ? null : card.getNote().text();
                if (java.util.Objects.equals(text, previous)) { return readNote(actor, card); }
                Instant now = Instant.now();
                // Keep production content and its business timestamps frozen even after delivery.
                card.setNote(new Card.Note(text, actor.username(), now));
                card.setPendingAudit(event(card, actor, now, "MANUAL_NOTE", "note:" + UUID.randomUUID(),
                    List.of(new AuditEvent.Change("note.text", previous, text))));
                return operations.write(client.update(card)).flatMap(this::savePendingAudit);
            })).map(CardModels.NoteView::from));
    }

    private Mono<Card> readNote(Actor actor, Card card) {
        return audit.append(event(card, actor, Instant.now(), "READ_NOTE", "note-read:" + UUID.randomUUID(),
                List.of()))
            .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "读取审计保存失败，本次未返回独立说明", error))
            .thenReturn(card);
    }

    public Mono<CardModels.CardView> release(Actor actor, String callsignId, String cardId,
                                           CardModels.ChangeCard input) {
        return operations.run(() -> receivedOperations.run(() -> callsigns.requireCardContinuation(actor, callsignId)
            .flatMap(instance ->
            requireCard(callsignId, cardId)
                .delayUntil(card -> receivedLinks.requireNoPendingMove(callsignId, cardId)).flatMap(card -> parcels.forCard(callsignId, cardId).flatMap(relation -> {
                relation.requireReady();
                requireVersion(input.version());
                if (card.getSpec().released()) {
                    return completePending(card, "RELEASE").flatMap(current -> readContent(actor, current));
                }
                requireUnhanded(card);
                relation.requireUnpacked();
                requireNoPending(card);
                CardDelivery.requireInHand(card);
                if (card.getSpec().stage() != Card.Stage.CREATION || card.voided()) {
                    return Mono.error(conflict("只有尚未制卡的创建阶段卡片可以释放；已制卡须作废"));
                }
                matchVersion(card, input.version());
                Instant now = Instant.now();
                String currentQsoIds = String.join(",", card.currentQsoIds().stream().sorted().toList());
                String exchangeId = card.currentExchangeId();
                card.setSpec(card.getSpec().releasedBy(actor.username(), now));
                var changes = new ArrayList<>(List.of(
                    new AuditEvent.Change("released", "false", "true"),
                    new AuditEvent.Change("currentQsoIds", currentQsoIds, "")));
                if (exchangeId != null) {
                    changes.add(new AuditEvent.Change("currentExchangeId", exchangeId, null));
                }
                card.setPendingAudit(event(card, actor, now, "RELEASE", "release", changes));
                return operations.write(client.update(card)).flatMap(this::savePendingAudit);
            })).flatMap(this::cardView))));
    }

    public Mono<CardModels.CardView> softDelete(Actor actor, String callsignId, String cardId,
                                              CardModels.ChangeCard input) {
        return operations.run(() -> receivedOperations.run(() -> callsigns.requireCardManagement(actor, callsignId)
            .flatMap(instance ->
            requireCard(callsignId, cardId)
                .delayUntil(card -> receivedLinks.requireNoPendingMove(callsignId, cardId)).flatMap(card -> parcels.forCard(callsignId, cardId).flatMap(relation -> {
                relation.requireReady();
                requireVersion(input.version());
                if (card.getSpec().deleted()) {
                    return completePending(card, "SOFT_DELETE").flatMap(current -> readContent(actor, current));
                }
                requireNoPending(card);
                matchVersion(card, input.version());
                Instant now = Instant.now();
                card.setSpec(card.getSpec().deletedBy(actor.username(), now));
                card.setPendingAudit(event(card, actor, now, "SOFT_DELETE", "soft-delete", List.of(
                    new AuditEvent.Change("deleted", "false", "true"))));
                return operations.write(client.update(card)).flatMap(this::savePendingAudit);
            })).flatMap(this::cardView))));
    }

    public Mono<CardModels.CardView> confirmPostalReceipt(Actor actor, String callsignId, String cardId,
                                                          CardModels.ConfirmPostalReceipt input) {
        return operations.run(() -> callsigns.requireCardManagement(actor, callsignId)
            .then(requireCard(callsignId, cardId)).flatMap(card -> parcels.forCard(callsignId, cardId)
                .flatMap(relation -> {
                    relation.requireReady();
                    var delivery = requirePostalDelivery(card, input.requestId(), input.version());
                    var receipt = delivery.receipt();
                    if (receipt != null) {
                        if (!input.requestId().equals(receipt.requestId()) || !input.version().equals(receipt.version())
                            || !actor.username().equals(receipt.actor())) { throw conflict("原次寄送已经确认收到，请核对已有记录"); }
                        return completePostalPending(card, "CONFIRM_POSTAL_RECEIPT", input.requestId())
                            .flatMap(current -> readContent(actor, current));
                    }
                    requireNoPending(card); matchVersion(card, input.version());
                    requireUnusedPostalRequest(delivery, input.requestId());
                    Instant now = Instant.now();
                    card.setPostalDelivery(new Card.PostalDelivery(delivery.dispatchedAt(),
                        new Card.PostalReceipt(input.requestId(), input.version(), actor.username(), now), delivery.recalls()));
                    // A late confirmation concerns only the original shipment, even after a later repacking.
                    return savePostalChange(card, actor, now, "CONFIRM_POSTAL_RECEIPT", input.requestId(), List.of(
                        new AuditEvent.Change("postalDelivery.receipt.actor", null, actor.username()),
                        new AuditEvent.Change("postalDelivery.receipt.at", null, now.toString())));
                })).flatMap(this::cardView));
    }

    public Mono<CardModels.CardView> recallPostalDelivery(Actor actor, String callsignId, String cardId,
                                                          CardModels.RecallPostalDelivery input) {
        return operations.run(() -> callsigns.requireCardContinuation(actor, callsignId)
            .then(requireCard(callsignId, cardId)).flatMap(card -> parcels.forCard(callsignId, cardId)
                .flatMap(relation -> {
                    relation.requireReady();
                    var delivery = requirePostalDelivery(card, input.requestId(), input.version());
                    String note = InputText.optional(input.note(), "取回备注", 2000);
                    var previous = delivery.recalls().stream().filter(item -> input.requestId().equals(item.requestId())).findFirst();
                    if (previous.isPresent()) {
                        var old = previous.get();
                        if (!input.version().equals(old.version()) || !actor.username().equals(old.actor())
                            || !Objects.equals(note, old.note())) { throw conflict("此取回请求编号已用于其他操作内容"); }
                        return completePostalPending(card, "RECALL_POSTAL_DELIVERY", input.requestId())
                            .flatMap(current -> readContent(actor, current));
                    }
                    requireNoPending(card); matchVersion(card, input.version());
                    requirePostalPhysical(card); relation.requireUnpacked();
                    requireUnusedPostalRequest(delivery, input.requestId());
                    if (delivery.receipt() != null) { throw conflict("原次寄送已经确认收到，不能登记原卡取回"); }
                    if (delivery.activeRecall() != null) { throw conflict("原次寄送已经登记取回"); }
                    Instant now = Instant.now();
                    var recalls = new ArrayList<>(delivery.recalls());
                    recalls.add(new Card.PostalRecall(input.requestId(), input.version(), actor.username(), now, note, null));
                    card.setPostalDelivery(new Card.PostalDelivery(delivery.dispatchedAt(), delivery.receipt(), recalls));
                    return savePostalChange(card, actor, now, "RECALL_POSTAL_DELIVERY", input.requestId(), List.of(
                        new AuditEvent.Change("postalDelivery.recall.requestId", null, input.requestId()),
                        new AuditEvent.Change("postalDelivery.recall.note", null, note)));
                })).flatMap(this::cardView));
    }

    public Mono<CardModels.CardView> cancelPostalRecall(Actor actor, String callsignId, String cardId,
                                                        CardModels.CancelPostalRecall input) {
        return operations.run(() -> callsigns.requireCardManagement(actor, callsignId)
            .then(requireCard(callsignId, cardId)).flatMap(card -> parcels.forCard(callsignId, cardId)
                .flatMap(relation -> {
                    relation.requireReady();
                    var delivery = requirePostalDelivery(card, input.requestId(), input.version());
                    String reason = InputText.required(input.reason(), "撤销取回原因", 2000);
                    var recall = delivery.recalls().stream().filter(item -> item.requestId().equals(input.recallId()))
                        .findFirst().orElseThrow(() -> InputText.invalid("须指定原次寄送的取回登记"));
                    if (recall.cancellation() != null) {
                        var old = recall.cancellation();
                        if (!input.requestId().equals(old.requestId()) || !input.version().equals(old.version())
                            || !actor.username().equals(old.actor()) || !reason.equals(old.reason())) {
                            throw conflict("该取回登记已经撤销，请核对原操作");
                        }
                        return completePostalPending(card, "CANCEL_POSTAL_RECALL", input.requestId())
                            .flatMap(current -> readContent(actor, current));
                    }
                    requireNoPending(card); matchVersion(card, input.version());
                    requirePostalPhysical(card); relation.requireUnpacked();
                    if (CardDelivery.handedOver(card) || card.handoverLocksContent()) {
                        throw conflict("已面交或面交情况未知，不能撤销取回登记");
                    }
                    requireUnusedPostalRequest(delivery, input.requestId());
                    return parcels.wasEverPacked(callsignId, cardId).flatMap(packed -> {
                        if (packed) { throw conflict("原卡曾再次入包，不能撤销取回登记；即使随后移出也须保留取回历史"); }
                        Instant now = Instant.now();
                        var cancellation = new Card.PostalRecallCancellation(input.requestId(), input.version(), reason, actor.username(), now);
                        card.setPostalDelivery(new Card.PostalDelivery(delivery.dispatchedAt(), delivery.receipt(),
                            delivery.recalls().stream().map(item -> item.requestId().equals(input.recallId())
                                ? item.cancelled(cancellation) : item).toList()));
                        return savePostalChange(card, actor, now, "CANCEL_POSTAL_RECALL", input.requestId(), List.of(
                            new AuditEvent.Change("postalDelivery.recall.requestId", recall.requestId(), recall.requestId()),
                            new AuditEvent.Change("postalDelivery.recall.cancellation.reason", null, reason)));
                    });
                })).flatMap(this::cardView));
    }

    private static Card.PostalDelivery requirePostalDelivery(Card card, String requestId, Long version) {
        RequestIdentity.name("postal", card.getMetadata().getName(), requestId);
        requireVersion(version);
        if (card.getPostalDelivery() == null) {
            throw conflict("此卡没有独立保存的原次邮寄记录，请在实际包裹中办理");
        }
        return card.getPostalDelivery();
    }

    private static void requirePostalPhysical(Card card) {
        if (card.getSpec().stage() != Card.Stage.MADE || card.getProduction() == null
            || card.getSpec().released() || card.voided()) { throw conflict("原卡须已制卡、未作废或释放"); }
    }

    private static void requireUnusedPostalRequest(Card.PostalDelivery delivery, String requestId) {
        if (delivery.receipt() != null && requestId.equals(delivery.receipt().requestId())
            || delivery.recalls().stream().anyMatch(recall -> requestId.equals(recall.requestId())
                || recall.cancellation() != null && requestId.equals(recall.cancellation().requestId()))) {
            throw conflict("此请求编号已用于其他原次寄送操作");
        }
    }

    private Mono<Card> completePostalPending(Card card, String action, String requestId) {
        var pending = card.getPendingAudit();
        if (pending != null && (!action.equals(pending.action()) || pending.changes().stream().noneMatch(
            change -> change.field().equals("postalRequestId") && requestId.equals(change.after())))) {
            return Mono.error(conflict("卡片尚有其他操作审计待补记，请先恢复该操作"));
        }
        return savePendingAudit(card);
    }

    private Mono<Card> savePostalChange(Card card, Actor actor, Instant at, String action, String requestId,
                                        List<AuditEvent.Change> details) {
        var changes = new ArrayList<>(details);
        changes.addFirst(new AuditEvent.Change("postalRequestId", null, requestId));
        // Card content, production, stock consumption and original dispatch details stay frozen.
        card.setPendingAudit(event(card, actor, at, action, "postal:" + requestId, changes));
        return operations.write(client.update(card)).flatMap(this::savePendingAudit);
    }

    public Mono<CardModels.CardActions> actions(Actor actor, String callsignId, String cardId) {
        return operations.run(() -> callsigns.requireCardAccessible(actor, callsignId).flatMap(instance ->
            callsigns.cardPermissions(actor, instance).flatMap(permissions ->
            requireReadableCard(actor, callsignId, cardId).flatMap(card -> parcels.forCard(callsignId, cardId)
                .flatMap(relation -> (card.getPostalDelivery() != null && card.getPostalDelivery().activeRecall() != null
                    ? parcels.wasEverPacked(callsignId, cardId) : Mono.just(false)).map(wasPacked -> {
                    var allowed = new java.util.LinkedHashSet<String>();
                    String blocking = null;
                    var spec = card.getSpec();
                    if (relation.operationPending() || card.getPendingAudit() != null) {
                        blocking = "卡片或所在包裹尚有操作审计待补记";
                    } else {
                        allowed.add("EDIT_NOTE");
                        if (!spec.deleted()) { allowed.add("SOFT_DELETE"); }
                        if (!spec.released() && !card.voided()) {
                            if (relation.parcelId() == null) {
                                if (spec.stage() == Card.Stage.CREATION) {
                                    allowed.add("RELEASE");
                                    if (!spec.deleted()) { allowed.add("EDIT"); allowed.add("COMPLETE"); }
                                } else if (spec.stage() == Card.Stage.MADE && card.getProduction() != null) {
                                    allowed.add("VOID");
                                    if (!spec.deleted()) { allowed.add("PACK"); }
                                }
                            } else {
                                blocking = relation.dispatched() ? (relation.receiptConfirmed() ? "原寄送已确认；可作废旧卡后另制新卡补寄，原确认保留" : "原卡须先登记实际取回，才能重寄或作废")
                                    : "卡片仍在包裹中；移出待寄后可换包或办理眼球卡面交，卡面保持冻结";
                                if (spec.stage() == Card.Stage.MADE && card.getProduction() != null) {
                                    if (!relation.dispatched()) { allowed.add("REMOVE_FROM_PARCEL"); }
                                    else if (!relation.receiptConfirmed()) { allowed.add("RECALL_CARD"); }
                                    else { allowed.add("VOID"); }
                                }
                            }
                        }
                    }
                    if (!relation.operationPending() && card.getPendingAudit() == null
                        && card.getPostalDelivery() != null) {
                        var postal = card.getPostalDelivery();
                        if (postal.receipt() == null) { allowed.add("CONFIRM_POSTAL_RECEIPT"); }
                        if (postal.activeRecall() == null) {
                            allowed.removeAll(java.util.Set.of("PACK", "RELEASE"));
                            if (postal.receipt() == null) {
                                allowed.remove("VOID");
                                blocking = "原次寄送尚未确认收到；核实收到可由管理者人工确认，原卡实际取回后可重寄";
                                if (relation.parcelId() == null && !spec.released() && !card.voided()
                                    && spec.stage() == Card.Stage.MADE && card.getProduction() != null) {
                                    allowed.add("RECALL_POSTAL_DELIVERY");
                                }
                            } else if (relation.parcelId() == null) {
                                blocking = "原次寄送已确认收到；可作废旧卡后另制新卡补寄，原确认保留";
                            }
                        } else if (!wasPacked && relation.parcelId() == null && !spec.released() && !card.voided()
                            && spec.stage() == Card.Stage.MADE && card.getProduction() != null) {
                            allowed.add("CANCEL_POSTAL_RECALL");
                        }
                    }
                    if (!relation.operationPending() && card.getPendingAudit() == null
                        && card.getEyeball() != null && !spec.released() && !card.voided()) {
                        if (!CardDelivery.canPack(card)) { allowed.remove("PACK"); }
                        var handover = card.getHandover() == null ? null : card.getHandover().status();
                        if (card.handoverLocksContent()) {
                            allowed.removeAll(java.util.Set.of("EDIT", "RELEASE", "VOID", "CANCEL_POSTAL_RECALL"));
                        }
                        if (handover == Card.HandoverStatus.HANDED_OVER) {
                            allowed.remove("COMPLETE");
                            blocking = "卡片已面交，内容和实际面交时间冻结，可补独立说明";
                        } else if (!spec.deleted() && relation.parcelId() == null && CardDelivery.postalInHand(card)) {
                            if (handover == Card.HandoverStatus.UNKNOWN
                                || handover == null && card.type() == Card.Type.EYEBALL_OFFLINE) {
                                allowed.add("VERIFY_NOT_HANDED_OVER");
                                blocking = "面交情况未知，须先核实才能继续办理";
                            } else { allowed.add("MARK_HANDOVER_UNKNOWN"); }
                            if (spec.stage() == Card.Stage.MADE && card.getProduction() != null) {
                                allowed.add("CONFIRM_HANDOVER");
                            }
                        }
                    }
                    if (!permissions.canContinueCards()) {
                        allowed.clear();
                        blocking = "当前仅有卡片业务只读权限";
                    } else if (!permissions.canManageExistingCards()) {
                        allowed.removeAll(java.util.Set.of("SOFT_DELETE", "VOID", "CONFIRM_POSTAL_RECEIPT", "CANCEL_POSTAL_RECALL"));
                    }
                    return new CardModels.CardActions(cardId, card.getMetadata().getVersion(),
                        java.util.Set.copyOf(allowed), blocking, relation.parcelId(), relation.operationPending());
                }))))));
    }

    public Mono<CardModels.CardView> voidCard(Actor actor, String callsignId, String cardId,
                                              CardModels.VoidCard input) {
        return operations.run(() -> receivedOperations.run(() -> callsigns.requireCardManagement(actor, callsignId)
            .then(requireCard(callsignId, cardId))
            .delayUntil(card -> receivedLinks.requireNoPendingMove(callsignId, cardId)).flatMap(card -> {
                requireVersion(input.version());
                String reason = InputText.required(input.reason(), "作废原因", 2000);
                if (card.voided()) {
                    var previous = card.getVoiding();
                    if (!previous.version().equals(input.version()) || !previous.actor().equals(actor.username())
                        || !previous.reason().equals(reason)) { throw conflict("此卡片已作废，请核对原操作"); }
                    return completePending(card, "VOID");
                }
                requireNoPending(card); requireUnhanded(card); matchVersion(card, input.version());
                CardDelivery.requireVoidable(card);
                if (card.getSpec().released() || card.getSpec().stage() != Card.Stage.MADE || card.getProduction() == null) {
                    throw conflict("只有已实际完成制卡、尚未释放或作废的卡片可作废");
                }
                return parcels.forCard(callsignId, cardId).doOnNext(ParcelCardRelations.Relation::requireVoidable)
                    .then(Mono.defer(() -> {
                        Instant now = Instant.now();
                        var changes = new ArrayList<>(List.of(
                            new AuditEvent.Change("voided", "false", "true"),
                            new AuditEvent.Change("voiding.reason", null, reason),
                            new AuditEvent.Change("currentQsoIds", String.join(",", card.currentQsoIds().stream().sorted().toList()), ""),
                            new AuditEvent.Change("currentReceivedIds", String.join(",", card.currentReceivedIds().stream().sorted().toList()), ""),
                            new AuditEvent.Change("currentExchangeId", card.currentExchangeId(), null)));
                        card.setVoiding(new Card.Voiding(input.version(), reason, actor.username(), now));
                        card.setSpec(card.getSpec().editedBy(actor.username(), now));
                        card.setPendingAudit(event(card, actor, now, "VOID", "void", changes));
                        return operations.write(client.update(card)).flatMap(this::savePendingAudit);
                    }));
            }).flatMap(this::cardView)));
    }

    private Mono<Card> requireReadableCard(Actor actor, String callsignId, String cardId) {
        return requireCard(callsignId, cardId).flatMap(card -> card.getSpec().deleted()
            ? requireDeletedCardAccess(actor, callsignId).thenReturn(card)
            : Mono.just(card));
    }

    private Mono<CallsignInstance> requireDeletedCardAccess(Actor actor, String callsignId) {
        return callsigns.requireCardAccessible(actor, callsignId).flatMap(instance ->
            callsigns.cardPermissions(actor, instance).flatMap(permissions -> permissions.viewDeletedCards()
                ? Mono.just(instance) : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "无权查看已删除的卡片"))));
    }

    Mono<CardModels.CardView> cardView(Card card) {
        return images.view(card.getImage()).map(image -> CardModels.CardView.from(card, image))
            .defaultIfEmpty(CardModels.CardView.from(card, null));
    }


    private Mono<Card> completeCreation(Card card) {
        var pending = card.getPendingAudit();
        if (card.isReceivedMatchPending() && pending != null
            && ReceivedCardMatching.AUDIT_ACTION.equals(pending.action())) {
            return Mono.just(card);
        }
        return completePending(card, "CREATE");
    }

    private Mono<Card> completePending(Card card, String action) {
        if (card.getPendingAudit() != null && !card.getPendingAudit().action().equals(action)) {
            return Mono.error(conflict("卡片还有其他操作待补记。请在卡片详情完成补记后再继续"));
        }
        return savePendingAudit(card);
    }

    private static void requireActive(Card card) {
        if (card.getSpec().released() || card.getSpec().deleted() || card.voided()) {
            throw conflict("已释放、作废或删除的卡片不能编辑或确认完成制卡");
        }
    }

    private static void requireBoundPreissue(Card card) {
        if (card.isPreissuedBlank()) {
            throw conflict("预制空白卡请通过扫码发卡入口填写资料并确认实际发卡");
        }
    }

    private static void requireNoPending(Card card) {
        if (card.getPendingAudit() != null) {
            throw conflict("卡片还有操作待补记。请在卡片详情完成补记后再继续");
        }
    }

    private static void requireUnhanded(Card card) {
        if (card.handoverLocksContent()) {
            throw conflict("已面交或面交未知的卡片不能更正内容、退回或释放");
        }
    }

    private Mono<Card> savePendingAudit(Card card) {
        if (card.getPendingAudit() == null) {
            return Mono.just(card);
        }
        return audit.append(card.getPendingAudit())
            .then(Mono.defer(() -> {
                // Acknowledging delivery must not change business actor/time or its snapshots.
                card.setPendingAudit(null);
                return operations.write(client.update(card));
            }))
            .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "卡片业务已保存，审计追加或确认失败；请查询卡片状态并补记，勿重新建卡", error));
    }

    private Mono<Card> readContent(Actor actor, Card card) {
        return audit.append(event(card, actor, Instant.now(), "READ_CONTENT",
                "read:" + UUID.randomUUID(), List.of()))
            .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "本次查看未能记入操作记录，暂时无法显示制卡内容。请稍后重新打开卡片", error))
            .thenReturn(card);
    }

    private static AuditEvent event(Card card, Actor actor, Instant at, String action,
                                    String suffix, List<AuditEvent.Change> changes) {
        String cardId = card.getMetadata().getName();
        return new AuditEvent(cardId + ":" + suffix, at, actor.username(), card.getSpec().callsignId(),
            "Card", cardId, action, changes);
    }

    private Mono<Card> requireCard(String callsignId, String cardId) {
        return client.fetch(Card.class, cardId).filter(card -> card.getSpec().callsignId().equals(callsignId))
            .switchIfEmpty(Mono.error(notFound("本实例中不存在此卡片")));
    }

    private Mono<Long> currentCardCount(String qsoId) {
        return client.countBy(Card.class, ListOptions.builder()
                .andQuery(equal("spec.currentQsoIds", qsoId)).build())
            .switchIfEmpty(Mono.error(new IllegalStateException("QSO 关联计数未返回结果")))
            .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "QSO 关联索引不可用，不能创建卡片", error));
    }

    private static void requireVersion(Long version) {
        if (version == null || version < 0) {
            throw InputText.invalid("须提供当前卡片版本");
        }
    }

    private static void matchVersion(Card card, Long version) {
        if (!version.equals(card.getMetadata().getVersion())) {
            throw conflict("卡片已被修改，请重新读取后操作");
        }
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    private static ResponseStatusException notFound(String message) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, message);
    }
    private static void requireSameRecipient(String previousCall, String previousSubject,
                                             String proposedCall, String proposedSubject) {
        boolean same = previousSubject != null ? previousSubject.equals(proposedSubject)
            : Objects.equals(callsignKey(previousCall), callsignKey(proposedCall));
        if (!same) {
            throw conflict("不能更换对方呼号，请按原卡状态释放原卡或作废，再修正来源并重新建卡");
        }
    }

    private static QsoFields preserveRecipientSubject(QsoFields previous, QsoFields edited) {
        if (edited.callSubject() != null || previous.callSubject() == null || !Objects.equals(previous.call(), edited.call())) {
            return edited;
        }
        return new QsoFields(edited.qsoDate(), edited.timeOn(), edited.stationCallsign(), edited.call(), edited.mode(),
            edited.band(), edited.freq(), edited.myCity(), edited.myGridsquare(), edited.qth(), edited.address(),
            edited.gridsquare(), previous.callSubject(), edited.myRig(), edited.myAntenna(), edited.myFeedline(),
            edited.txPwr(), edited.rig(), edited.antenna(), edited.feedline(), edited.rxPwr(), edited.details(), edited.txLevel(), edited.rxLevel());
    }

}
