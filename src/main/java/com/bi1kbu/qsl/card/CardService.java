package com.bi1kbu.qsl.card;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.QsoInput;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.parcel.ParcelCardRelations;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.qso.QsoChanges;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class CardService {
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final StockService stock;
    private final CardOperations operations;
    private final AuditWriter audit;
    private final CardImageService images;
    private final ParcelCardRelations parcels;
    private final CardReturns returns;
    private final QsoOperations qsoOperations;

    public CardService(ReactiveExtensionClient client, CallsignService callsigns,
                       StockService stock, CardOperations operations, AuditWriter audit,
                       CardImageService images, QsoOperations qsoOperations) {
        this.client = client;
        this.callsigns = callsigns;
        this.stock = stock;
        this.operations = operations;
        this.audit = audit;
        this.images = images;
        this.qsoOperations = qsoOperations;
        this.parcels = new ParcelCardRelations(client);
        this.returns = new CardReturns(client, operations, audit);
    }

    public Mono<CardModels.CardView> create(Actor actor, String callsignId, CardModels.CreateCard input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .flatMap(instance -> {
            String id = RequestIdentity.name("card", callsignId + ":" + actor.username(), input.requestId());
            String batchId = InputText.required(input.batchId(), "批次编号", 128);
            if (input.qsoIds() == null || input.qsoIds().size() != 1) {
                return Mono.error(InputText.invalid("每张卡须选择一条 QSO"));
            }
            String qsoId = InputText.required(input.qsoIds().getFirst(), "QSO 编号", 128);
            return client.fetch(Card.class, id)
                .flatMap(card -> {
                    var spec = card.getSpec();
                    // Compare the command, not today's QSO/design content with yesterday's snapshot.
                    if (!spec.callsignId().equals(callsignId) || !spec.createdBy().equals(actor.username())
                        || !spec.batchId().equals(batchId)
                        || !spec.qsoSnapshots().stream().map(Card.QsoSnapshot::qsoId).toList().equals(List.of(qsoId))) {
                        return Mono.error(conflict("此请求编号已用于其他建卡内容，请重新发起"));
                    }
                    return parcels.forCard(callsignId, id).doOnNext(ParcelCardRelations.Relation::requireNoReturn)
                        .then(completePending(card, "CREATE")).flatMap(current -> readContent(actor, current));
                })
                .switchIfEmpty(Mono.defer(() -> qsoOperations.run(() -> newCard(actor, callsignId, id, batchId, qsoId))))
                .flatMap(this::cardView);
        }));
    }

    private Mono<Card> newCard(Actor actor, String callsignId, String id, String batchId, String qsoId) {
        return stock.requireBatch(callsignId, batchId).flatMap(batch -> stock.inventory(batch)
            .flatMap(inventory -> {
                if (batch.getPendingAudit() != null) {
                    return Mono.error(conflict("批次创建审计尚待补记，请先在库存管理中完成补记"));
                }
                if (inventory.anomaly()) {
                    return Mono.error(conflict("批次库存出现负数，已暂停建卡，请人工核对"));
                }
                if (inventory.available() == 0) {
                    return Mono.error(conflict("批次可用库存不足"));
                }
                return stock.requireDesign(callsignId, batch.getSpec().cardDesignId());
            })
            .flatMap(design -> {
                if (design.getPendingAudit() != null) {
                    return Mono.error(conflict("卡款创建审计尚待补记，请先在库存管理中完成补记"));
                }
                return client.fetch(Qso.class, qsoId)
                .filter(qso -> qso.getSpec().callsignId().equals(callsignId))
                .switchIfEmpty(Mono.error(notFound("本实例中不存在此 QSO")))
                .flatMap(qso -> {
                    if (qso.getDeleted()) { return Mono.error(conflict("此 QSO 已软删除，不能用于新建卡片")); }
                    return currentCardCount(qsoId).flatMap(count -> {
                    if (count != 0) {
                        return Mono.error(conflict("此 QSO 已关联未释放卡片，软删除不会解除关联"));
                    }
                    var card = new Card();
                    Instant now = Instant.now();
                    card.setMetadata(RequestIdentity.metadata(id));
                    card.setSpec(new Card.Spec(callsignId, design.getMetadata().getName(), batchId,
                        design.getSpec().name(), List.of(new Card.QsoSnapshot(qsoId,
                            qso.getSpec().activityId(), qso.getSpec().fields(), qso.getActivityName())), Card.Stage.CREATION,
                        false, false, null, null, actor.username(), now, actor.username(), now));
                    card.setImage(design.getImage());
                    var changes = new ArrayList<>(List.of(
                        new AuditEvent.Change("cardDesignId", null, design.getMetadata().getName()),
                        new AuditEvent.Change("batchId", null, batchId),
                        new AuditEvent.Change("qsoIds", null, qsoId),
                        new AuditEvent.Change("stage", null, Card.Stage.CREATION.name()),
                        new AuditEvent.Change("released", null, "false"),
                        new AuditEvent.Change("deleted", null, "false")));
                    if (card.getImage() != null) {
                        changes.add(new AuditEvent.Change("imageAttachmentName", null, card.getImage().attachmentName()));
                        changes.add(new AuditEvent.Change("imagePath", null, card.getImage().path()));
                    }
                    card.setPendingAudit(event(card, actor, now, "CREATE", "create", changes));
                    return operations.write(client.create(card)).flatMap(this::savePendingAudit);
                    });
                });
            }));
    }

    public Mono<CardModels.CardView> get(Actor actor, String callsignId, String cardId) {
        return callsigns.requireAccessible(actor, callsignId)
            .flatMap(instance -> requireReadableCard(actor, callsignId, cardId))
            .flatMap(card -> readContent(actor, card)).flatMap(this::cardView);
    }

    public Mono<CardModels.CardSummary> status(Actor actor, String callsignId, String cardId) {
        // A direct summary remains readable when an index or audit write failed.
        return callsigns.requireAccessible(actor, callsignId)
            .flatMap(instance -> requireReadableCard(actor, callsignId, cardId))
            .map(CardModels.CardSummary::from);
    }

    public Mono<CardModels.CardSummary> retryAudit(Actor actor, String callsignId, String cardId) {
        return operations.run(() -> callsigns.requireAuditRecovery(actor, callsignId, PermissionNode.P03)
            .flatMap(instance ->
            requireCard(callsignId, cardId).flatMap(this::savePendingAudit)
                .map(CardModels.CardSummary::from)));
    }

    public Mono<CardModels.Cards> list(Actor actor, String callsignId, int page, int size) {
        return listing(actor, callsignId, page, size, false);
    }

    public Mono<CardModels.Cards> deleted(Actor actor, String callsignId, int page, int size) {
        return listing(actor, callsignId, page, size, true);
    }

    private Mono<CardModels.Cards> listing(Actor actor, String callsignId, int page, int size, boolean deleted) {
        if (page < 1 || size < 1 || size > 100) {
            return Mono.error(InputText.invalid("页码须大于 0，每页条数须为 1–100"));
        }
        return operations.run(() -> (deleted
            ? requireDeletedCardAccess(actor, callsignId)
            : callsigns.requireAccessible(actor, callsignId)).flatMap(instance ->
            client.listBy(Card.class, ListOptions.builder()
                    .andQuery(equal("spec.callsignId", callsignId))
                    .andQuery(equal("spec.deleted", Boolean.toString(deleted))).build(),
                PageRequestImpl.of(page, size, Sort.by(Sort.Order.desc("metadata.creationTimestamp"),
                    Sort.Order.asc("metadata.name"))))
                .map(result -> new CardModels.Cards(result.getItems().stream()
                    .map(CardModels.CardSummary::from).toList(), page, size, result.getTotal()))));
    }

    public Mono<CardModels.Cards> pending(Actor actor, String callsignId, int page, int size) {
        if (page < 1 || size < 1 || size > 100) {
            return Mono.error(InputText.invalid("页码须大于 0，每页条数须为 1–100"));
        }
        return operations.run(() -> callsigns.requireAccessible(actor, callsignId).flatMap(instance ->
            callsigns.permissions(actor, instance).flatMap(permissions -> {
                var options = ListOptions.builder().andQuery(equal("spec.callsignId", callsignId))
                    .andQuery(equal("auditPending", "true"));
                if (!permissions.viewDeletedCards()) {
                    options.andQuery(equal("spec.deleted", "false"));
                }
                return client.listBy(Card.class, options.build(),
                    PageRequestImpl.of(page, size, Sort.by(Sort.Order.desc("metadata.creationTimestamp"),
                        Sort.Order.asc("metadata.name"))))
                    .map(result -> new CardModels.Cards(result.getItems().stream()
                        .map(CardModels.CardSummary::from).toList(), page, size, result.getTotal()));
            })));
    }

    public Mono<CardModels.CardView> edit(Actor actor, String callsignId, String cardId,
                                        CardModels.EditCard input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .flatMap(instance ->
            requireCard(callsignId, cardId).flatMap(card -> parcels.forCard(callsignId, cardId).flatMap(relation -> {
                relation.requireNoReturn();
                requireVersion(input.version());
                requireNoPending(card);
                requireActive(card);
                if (card.getSpec().stage() != Card.Stage.MADE) { relation.requireUnpacked(); }
                var spec = card.getSpec();
                if (spec.stage() != Card.Stage.CREATION && spec.stage() != Card.Stage.REWORK) {
                    return Mono.error(conflict("已完成制卡的内容不能直接编辑，须按退回流程处理"));
                }
                matchVersion(card, input.version());
                if (spec.qsoSnapshots().size() != 1) {
                    return Mono.error(conflict("当前编辑入口仅支持单条 QSO 卡片"));
                }
                var snapshot = spec.qsoSnapshots().getFirst();
                var fields = QsoInput.validateEdit(input, snapshot.fields());
                QsoInput.requireIncompleteConfirmation(fields, input.confirmIncomplete());
                QsoInput.requireFrequencyConfirmation(fields, input.confirmFrequencyConflict());
                var changes = QsoChanges.between(snapshot.fields(), fields).stream()
                    .map(change -> new AuditEvent.Change("qsoSnapshots[" + snapshot.qsoId() + "]." + change.field(),
                        change.before(), change.after())).toList();
                if (changes.isEmpty()) {
                    return readContent(actor, card);
                }
                Instant now = Instant.now();
                card.setSpec(spec.editedContentBy(fields, actor.username(), now));
                card.setPendingAudit(event(card, actor, now, "MANUAL_UPDATE", "edit:" + input.version(), changes));
                return operations.write(client.update(card)).flatMap(this::savePendingAudit);
            })).flatMap(this::cardView)));
    }

    public Mono<CardModels.CardView> complete(Actor actor, String callsignId, String cardId,
                                            CardModels.CompleteCard input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .flatMap(instance ->
            requireCard(callsignId, cardId).flatMap(card -> parcels.forCard(callsignId, cardId).flatMap(relation -> {
                relation.requireNoReturn();
                requireVersion(input.version());
                if (input.method() == null) {
                    return Mono.error(InputText.invalid("请选择手写或外部打印的制作方式"));
                }
                requireActive(card);
                if (card.getSpec().stage() != Card.Stage.MADE) { relation.requireUnpacked(); }
                if (card.getSpec().stage() == Card.Stage.MADE) {
                    if (card.getProduction().method() != input.method()) {
                        return Mono.error(conflict("此卡已按其他方式完成制卡，不能覆盖既有完成事实"));
                    }
                    return completePending(card, "COMPLETE").flatMap(current -> readContent(actor, current));
                }
                requireNoPending(card);
                if (card.getSpec().stage() != Card.Stage.CREATION && card.getSpec().stage() != Card.Stage.REWORK) {
                    return Mono.error(conflict("只有待制卡状态可以确认完成制卡"));
                }
                matchVersion(card, input.version());
                var previousStage = card.getSpec().stage();
                var previousProduction = card.getProduction();
                Instant now = Instant.now();
                card.setSpec(card.getSpec().completedBy(actor.username(), now));
                card.setProduction(new Card.Production(input.method(), actor.username(), now));
                card.setPendingAudit(event(card, actor, now, "COMPLETE", "complete:" + input.version(), List.of(
                    new AuditEvent.Change("stage", previousStage.name(), Card.Stage.MADE.name()),
                    new AuditEvent.Change("production.method", previousProduction == null ? null : previousProduction.method().name(), input.method().name()),
                    new AuditEvent.Change("production.actor", previousProduction == null ? null : previousProduction.actor(), actor.username()),
                    new AuditEvent.Change("production.at", previousProduction == null ? null : previousProduction.at().toString(), now.toString()))));
                return operations.write(client.update(card)).flatMap(this::savePendingAudit);
            })).flatMap(this::cardView)));
    }

    public Mono<CardModels.CardView> release(Actor actor, String callsignId, String cardId,
                                           CardModels.ChangeCard input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .flatMap(instance ->
            requireCard(callsignId, cardId).flatMap(card -> parcels.forCard(callsignId, cardId).flatMap(relation -> {
                relation.requireNoReturn();
                requireVersion(input.version());
                if (card.getSpec().released()) {
                    return completePending(card, "RELEASE").flatMap(current -> readContent(actor, current));
                }
                relation.requireUnpacked();
                requireNoPending(card);
                if (card.getSpec().stage() != Card.Stage.CREATION) {
                    return Mono.error(conflict("只有创建阶段的卡片可以释放"));
                }
                matchVersion(card, input.version());
                Instant now = Instant.now();
                String currentQsoIds = String.join(",", card.getSpec().currentQsoIds().stream().sorted().toList());
                card.setSpec(card.getSpec().releasedBy(actor.username(), now));
                card.setPendingAudit(event(card, actor, now, "RELEASE", "release", List.of(
                    new AuditEvent.Change("released", "false", "true"),
                    new AuditEvent.Change("currentQsoIds", currentQsoIds, ""))));
                return operations.write(client.update(card)).flatMap(this::savePendingAudit);
            })).flatMap(this::cardView)));
    }

    public Mono<CardModels.CardView> softDelete(Actor actor, String callsignId, String cardId,
                                              CardModels.ChangeCard input) {
        return operations.run(() -> callsigns.requireManagement(actor, callsignId, PermissionNode.P03)
            .flatMap(instance ->
            requireCard(callsignId, cardId).flatMap(card -> parcels.forCard(callsignId, cardId).flatMap(relation -> {
                relation.requireNoReturn();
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
            })).flatMap(this::cardView)));
    }

    public Mono<CardModels.CardActions> actions(Actor actor, String callsignId, String cardId) {
        return operations.run(() -> callsigns.requireAccessible(actor, callsignId).flatMap(instance ->
            callsigns.permissions(actor, instance).flatMap(permissions ->
            requireReadableCard(actor, callsignId, cardId).flatMap(card -> parcels.forCard(callsignId, cardId)
                .map(relation -> {
                    var allowed = new java.util.LinkedHashSet<String>();
                    String blocking = null;
                    var spec = card.getSpec();
                    if (relation.returnPending()) {
                        allowed.add("RESUME_RETURN");
                        blocking = "卡片退回尚未完成，请继续原包裹退回任务";
                    } else if (card.getPendingAudit() != null) {
                        blocking = "卡片尚有操作审计待补记";
                    } else {
                        if (!spec.deleted()) { allowed.add("SOFT_DELETE"); }
                        if (relation.dispatched()) {
                            blocking = "卡片已投递，不能退回、更正或释放";
                        } else if (!spec.released()) {
                            if (spec.stage() == Card.Stage.MADE) { allowed.add("RETURN_TO_PRODUCTION"); }
                            if (relation.parcelId() == null) {
                                if (spec.stage() == Card.Stage.REWORK) { allowed.add("RETURN_TO_CREATION"); }
                                if (spec.stage() == Card.Stage.CREATION) { allowed.add("RELEASE"); }
                                if (!spec.deleted()) {
                                    if (spec.stage() == Card.Stage.CREATION || spec.stage() == Card.Stage.REWORK) {
                                        allowed.add("EDIT");
                                        allowed.add("COMPLETE");
                                    } else if (card.getProduction() != null) { allowed.add("PACK"); }
                                }
                            } else { blocking = "卡片仍在包裹中，须从原包裹退回制卡"; }
                        }
                    }
                    if (!permissions.p03Operate()) {
                        allowed.clear();
                        blocking = "当前仅有卡片业务只读权限";
                    } else if (!permissions.p03Manage()) { allowed.remove("SOFT_DELETE"); }
                    return new CardModels.CardActions(cardId, card.getMetadata().getVersion(),
                        java.util.Set.copyOf(allowed), blocking, relation.parcelId(), relation.returnPending());
                })))));
    }

    public Mono<CardModels.CardView> returnToProduction(Actor actor, String callsignId, String cardId,
                                                       CardModels.ReturnCard input) {
        return returnTo(actor, callsignId, cardId, input, Card.Stage.REWORK);
    }

    public Mono<CardModels.CardView> returnToCreation(Actor actor, String callsignId, String cardId,
                                                     CardModels.ReturnCard input) {
        return returnTo(actor, callsignId, cardId, input, Card.Stage.CREATION);
    }

    private Mono<CardModels.CardView> returnTo(Actor actor, String callsignId, String cardId,
                                              CardModels.ReturnCard input, Card.Stage target) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .flatMap(instance -> {
            RequestIdentity.name("return", cardId, input.requestId());
            requireVersion(input.version());
            return requireCard(callsignId, cardId).flatMap(card -> {
                var existing = card.getReturnHistory().stream()
                    .filter(item -> item.requestId().equals(input.requestId())).findFirst();
                if (existing.isPresent()) {
                    var old = existing.get();
                    if (old.target() != target || !old.version().equals(input.version()) || old.parcelId() != null) {
                        return Mono.error(conflict("退回请求编号已用于其他内容"));
                    }
                    // A completed request is a receipt, never a fresh command against today's stage.
                    if (card.getPendingAudit() == null
                        || !card.getPendingAudit().id().equals(cardId + ":return:" + old.requestId())) {
                        return parcels.forCard(callsignId, cardId)
                            .doOnNext(ParcelCardRelations.Relation::requireNoReturn)
                            .then(readContent(actor, card));
                    }
                    return parcels.forCard(callsignId, cardId)
                        .doOnNext(ParcelCardRelations.Relation::requireNoReturn)
                        .then(returns.apply(callsignId, cardId, old));
                }
                return parcels.forCard(callsignId, cardId)
                    .doOnNext(ParcelCardRelations.Relation::requireUnpacked)
                    .then(Mono.defer(() -> returns.apply(callsignId, cardId,
                        new Card.ReturnRecord(input.requestId(), target, input.version(), actor.username(),
                            Instant.now(), card.getProduction(), null))));
            }).flatMap(this::cardView);
        }));
    }

    private Mono<Card> requireReadableCard(Actor actor, String callsignId, String cardId) {
        return requireCard(callsignId, cardId).flatMap(card -> card.getSpec().deleted()
            ? requireDeletedCardAccess(actor, callsignId).thenReturn(card)
            : Mono.just(card));
    }

    private Mono<CallsignInstance> requireDeletedCardAccess(Actor actor, String callsignId) {
        return callsigns.requireAccessible(actor, callsignId).flatMap(instance ->
            callsigns.permissions(actor, instance).flatMap(permissions -> permissions.viewDeletedCards()
                ? Mono.just(instance) : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "无权查看已软删除的卡片"))));
    }

    private Mono<CardModels.CardView> cardView(Card card) {
        return images.view(card.getImage()).map(image -> CardModels.CardView.from(card, image))
            .defaultIfEmpty(CardModels.CardView.from(card, null));
    }


    private Mono<Card> completePending(Card card, String action) {
        if (card.getPendingAudit() != null && !card.getPendingAudit().action().equals(action)) {
            return Mono.error(conflict("卡片尚有其他操作审计待补记，请先通过审计补记接口完成核对"));
        }
        return savePendingAudit(card);
    }

    private static void requireActive(Card card) {
        if (card.getSpec().released() || card.getSpec().deleted()) {
            throw conflict("已释放或已软删除的卡片不能编辑或确认完成制卡");
        }
    }

    private static void requireNoPending(Card card) {
        if (card.getPendingAudit() != null) {
            throw conflict("卡片尚有操作审计待补记，请先通过审计补记接口完成核对");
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
                "读取审计保存失败，本次未返回制卡内容；可通过状态接口核对卡片", error))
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
}
