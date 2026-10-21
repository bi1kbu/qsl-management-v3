package com.bi1kbu.qsl.parcel;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardReturns;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class ParcelService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final CardOperations operations;
    private final AuditWriter audit;
    private final CardPacking cards;
    private final CardReturns cardReturns;

    public ParcelService(ReactiveExtensionClient client, CallsignService callsigns,
                         CardOperations operations, AuditWriter audit, CardPacking cards) {
        this.client = client;
        this.callsigns = callsigns;
        this.operations = operations;
        this.audit = audit;
        this.cards = cards;
        this.cardReturns = new CardReturns(client, operations, audit);
    }

    public Mono<ParcelModels.ParcelView> create(Actor actor, String callsignId,
                                                ParcelModels.CreateParcel input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .flatMap(instance -> {
            String id = RequestIdentity.name("parcel", callsignId + ":" + actor.username(), input.requestId());
            String cardId = InputText.required(input.cardId(), "卡片编号", 128);
            requireVersion(input.cardVersion());
            String recipientCallsign = recipientCallsign(input.recipientCallsign());
            var contact = contact(input.recipient(), input.address(), input.postalCode(),
                input.country(), input.phone(), input.email());
            String digest = RequestIdentity.digest(cardId, input.cardVersion().toString(), recipientCallsign,
                contact.recipient(), contact.address(), contact.postalCode(), contact.country(),
                contact.phone(), contact.email());
            return client.fetch(Parcel.class, id).flatMap(parcel -> {
                requireNoReturn(parcel);
                if (!parcel.getSpec().callsignId().equals(callsignId)
                    || !parcel.getSpec().createdBy().equals(actor.username())
                    || !parcel.getSpec().creationDigest().equals(digest)) {
                    return Mono.error(conflict("此请求编号已用于其他打包内容，请重新发起"));
                }
                return completePending(parcel, "CREATE").flatMap(value -> read(actor, value, "READ_CONTACT"));
            }).switchIfEmpty(Mono.defer(() -> cards.requirePackable(callsignId, cardId, input.cardVersion())
                .then(currentParcelCount(cardId)).flatMap(count -> {
                    if (count != 0) {
                        return Mono.error(conflict("此卡片已加入当前包裹，不能重复打包"));
                    }
                    Instant now = Instant.now();
                    var parcel = new Parcel();
                    parcel.setMetadata(RequestIdentity.metadata(id));
                    parcel.setSpec(new Parcel.Spec(contact, digest,
                        List.of(new Parcel.ConfirmationGroup(UUID.randomUUID().toString(), callsignId,
                            instance.getSpec().callsign(), recipientCallsign, List.of(cardId), token(), null)),
                        null, actor.username(), now, actor.username(), now));
                    var changes = new ArrayList<>(List.of(
                        new AuditEvent.Change("cardIds", null, cardId),
                        new AuditEvent.Change("recipientCallsign", null, recipientCallsign),
                        new AuditEvent.Change("route", null, "DIRECT")));
                    changes.addAll(contactChanges(new Parcel.Contact(null, null, null, null, null, null), contact));
                    parcel.setPendingAudit(event(parcel, actor.username(), now, "CREATE", "create", changes));
                    return operations.write(client.create(parcel)).flatMap(this::savePendingAudit);
                }))).map(ParcelModels.ParcelView::from);
        }));
    }

    public Mono<ParcelModels.ParcelView> get(Actor actor, String callsignId, String parcelId) {
        return callsigns.requireAccessible(actor, callsignId).then(Mono.defer(() -> requireParcel(callsignId, parcelId)))
            .flatMap(parcel -> read(actor, parcel, "READ_CONTACT")).map(ParcelModels.ParcelView::from);
    }

    public Mono<ParcelModels.ParcelSummary> status(Actor actor, String callsignId, String parcelId) {
        return callsigns.requireAccessible(actor, callsignId).then(Mono.defer(() -> requireParcel(callsignId, parcelId)))
            .map(ParcelModels.ParcelSummary::from);
    }

    public Mono<ParcelModels.ParcelSummary> retryAudit(Actor actor, String callsignId, String parcelId) {
        return operations.run(() -> callsigns.requireAuditRecovery(actor, callsignId, PermissionNode.P03)
            .flatMap(instance ->
            requireParcel(callsignId, parcelId).flatMap(this::savePendingAudit)
                .map(ParcelModels.ParcelSummary::from)));
    }

    public Mono<ParcelModels.Parcels> list(Actor actor, String callsignId, int page, int size) {
        return listing(actor, callsignId, page, size, false);
    }

    public Mono<ParcelModels.Parcels> pending(Actor actor, String callsignId, int page, int size) {
        return listing(actor, callsignId, page, size, true);
    }

    private Mono<ParcelModels.Parcels> listing(Actor actor, String callsignId, int page, int size,
                                              boolean pendingOnly) {
        if (page < 1 || size < 1 || size > 100) {
            return Mono.error(InputText.invalid("页码须大于 0，每页条数须为 1–100"));
        }
        return operations.run(() -> callsigns.requireAccessible(actor, callsignId).flatMap(instance -> {
            var options = ListOptions.builder().andQuery(equal("spec.callsignId", callsignId));
            if (pendingOnly) {
                options.andQuery(equal("operationPending", "true"));
            }
            return client.listBy(Parcel.class, options.build(), PageRequestImpl.of(page, size,
                    Sort.by(Sort.Order.desc("metadata.creationTimestamp"), Sort.Order.asc("metadata.name"))))
                .map(result -> new ParcelModels.Parcels(result.getItems().stream()
                    .map(ParcelModels.ParcelSummary::from).toList(), page, size, result.getTotal()));
        }));
    }

    public Mono<ParcelModels.ParcelView> edit(Actor actor, String callsignId, String parcelId,
                                              ParcelModels.EditParcel input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .flatMap(instance ->
            requireParcel(callsignId, parcelId).flatMap(parcel -> {
                requireUsable(parcel);
                requireVersion(input.version());
                requireNoPending(parcel);
                if (parcel.getSpec().dispatch() != null) {
                    return Mono.error(conflict("包裹已投递，不能修改本次收件快照"));
                }
                matchVersion(parcel, input.version());
                var next = contact(input.recipient(), input.address(), input.postalCode(),
                    input.country(), input.phone(), input.email());
                var changes = contactChanges(parcel.getSpec().contact(), next);
                if (changes.isEmpty()) {
                    return read(actor, parcel, "READ_CONTACT");
                }
                Instant now = Instant.now();
                parcel.setSpec(parcel.getSpec().edited(next, actor.username(), now));
                parcel.setPendingAudit(event(parcel, actor.username(), now, "EDIT_CONTACT",
                    "edit:" + input.version(), changes));
                return operations.write(client.update(parcel)).flatMap(this::savePendingAudit);
            }).map(ParcelModels.ParcelView::from)));
    }

    public Mono<ParcelModels.ParcelView> dispatch(Actor actor, String callsignId, String parcelId,
                                                  ParcelModels.DispatchParcel input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .flatMap(instance ->
            requireParcel(callsignId, parcelId).flatMap(parcel -> {
                requireUsable(parcel);
                requireVersion(input.version());
                String method = InputText.required(input.method(), "投递方式", 100);
                String tracking = InputText.optional(input.trackingNumber(), "投递单号", 200);
                var old = parcel.getSpec().dispatch();
                if (old != null) {
                    if (!old.method().equals(method) || !Objects.equals(old.trackingNumber(), tracking)) {
                        return Mono.error(conflict("此包裹已按其他内容投递，不能覆盖原投递事实"));
                    }
                    return completePending(parcel, "DISPATCH").flatMap(value -> read(actor, value, "READ_CONTACT"));
                }
                requireNoPending(parcel);
                matchVersion(parcel, input.version());
                Instant now = Instant.now();
                parcel.setSpec(parcel.getSpec().dispatched(new Parcel.Dispatch(method, tracking, actor.username(), now)));
                parcel.setPendingAudit(event(parcel, actor.username(), now, "DISPATCH", "dispatch", List.of(
                    new AuditEvent.Change("dispatch.method", null, method),
                    new AuditEvent.Change("dispatch.trackingNumber", null, tracking),
                    new AuditEvent.Change("dispatch.actor", null, actor.username()),
                    new AuditEvent.Change("dispatch.at", null, now.toString()))));
                return operations.write(client.update(parcel)).flatMap(this::savePendingAudit);
            }).map(ParcelModels.ParcelView::from)));
    }

    public Mono<ParcelModels.ReceiptLink> link(Actor actor, String callsignId, String parcelId) {
        return callsigns.requireOperation(actor, callsignId, PermissionNode.P03).then(Mono.defer(() -> requireParcel(callsignId, parcelId)))
            .flatMap(parcel -> {
                requireUsable(parcel);
                requireNoPending(parcel);
                if (parcel.getSpec().dispatch() == null) {
                    return Mono.error(conflict("完成实际投递后才可取得确认链接"));
                }
                return read(actor, parcel, "READ_RECEIPT_LINK");
            }).map(parcel -> {
                var group = parcel.getSpec().groups().getFirst();
                return new ParcelModels.ReceiptLink("/apis/api.qsl.halo.run/v1alpha1/receipt#"
                    + parcelId + "/" + group.groupId() + "/" + group.token());
            });
    }

    public Mono<ParcelModels.DeliveryView> forCard(Actor actor, String callsignId, String cardId) {
        return operations.run(() -> callsigns.requireAccessible(actor, callsignId).flatMap(instance ->
            cards.requireOwned(callsignId, cardId)
                .flatMap(card -> card.getSpec().deleted()
                    ? callsigns.permissions(actor, instance).flatMap(permissions -> permissions.viewDeletedCards()
                        ? Mono.just(card) : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                            "无权查看已软删除卡片的寄送信息")))
                    : Mono.just(card))
                .then(client.listBy(Parcel.class,
                    ListOptions.builder().andQuery(equal("relatedCardIds", cardId)).build(),
                    PageRequestImpl.of(1, 2, Sort.by("metadata.name"))))
                .map(result -> {
                    if (result.getTotal() > 1) {
                        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                            "卡片包裹关系异常，请人工核对");
                    }
                    if (result.getItems().isEmpty()) {
                        return new ParcelModels.DeliveryView(null);
                    }
                    var parcel = result.getItems().getFirst();
                    if (!parcel.getSpec().callsignId().equals(callsignId)) {
                        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                            "卡片包裹归属异常，请人工核对");
                    }
                    return new ParcelModels.DeliveryView(ParcelModels.ParcelSummary.from(parcel));
                })));
    }

    public Mono<ParcelModels.PublicReceipt> publicView(ParcelModels.PublicAccess input) {
        return publicParcel(input).flatMap(parcel -> {
            if (parcel.getPendingAudit() != null) {
                return Mono.error(unavailableLink());
            }
            return publicResult(parcel, input.groupId());
        });
    }

    public Mono<ParcelModels.PublicReceipt> confirm(ParcelModels.PublicAccess input) {
        return operations.run(() -> publicParcel(input).flatMap(parcel -> {
            if (!"ALL_RECEIVED".equals(input.acknowledgement())) {
                return Mono.error(InputText.invalid("请主动确认已收到本次全部卡片"));
            }
            var group = group(parcel, input.groupId());
            if (group.receipt() != null) {
                return completePending(parcel, "CONFIRM_RECEIPT");
            }
            if (parcel.getPendingAudit() != null) {
                return Mono.error(unavailableLink());
            }
            Instant now = Instant.now();
            parcel.setSpec(parcel.getSpec().received(group.groupId(), now));
            parcel.setPendingAudit(event(parcel, "receipt-link:" + group.groupId(), now, "CONFIRM_RECEIPT",
                "confirm:" + group.groupId(), List.of(
                    new AuditEvent.Change("receipt.groupId", null, group.groupId()),
                    new AuditEvent.Change("receipt.method", null, "LINK"),
                    new AuditEvent.Change("receipt.at", null, now.toString()))));
            return operations.write(client.update(parcel)).flatMap(this::savePendingAudit);
        }).flatMap(parcel -> publicResult(parcel, input.groupId())));
    }

    private Mono<Parcel> publicParcel(ParcelModels.PublicAccess input) {
        if (input == null || input.parcelId() == null || input.groupId() == null || input.token() == null
            || input.parcelId().length() > 128 || input.groupId().length() > 128 || input.token().length() != 43) {
            return Mono.error(unavailableLink());
        }
        return client.fetch(Parcel.class, input.parcelId()).filter(parcel -> {
            var group = parcel.getSpec().groups().stream()
                .filter(value -> value.groupId().equals(input.groupId())).findFirst();
            return !parcel.returnPending() && !parcel.getSpec().terminated()
                && parcel.getSpec().dispatch() != null && group.isPresent()
                && MessageDigest.isEqual(group.get().token().getBytes(StandardCharsets.UTF_8),
                    input.token().getBytes(StandardCharsets.UTF_8));
        }).switchIfEmpty(Mono.error(unavailableLink())).flatMap(parcel ->
            client.fetch(CallsignInstance.class, group(parcel, input.groupId()).callsignId())
                .filter(instance -> instance.getSpec().ready() && !instance.getSpec().blocked())
                .switchIfEmpty(Mono.error(unavailableLink())).thenReturn(parcel));
    }

    private Mono<ParcelModels.PublicReceipt> publicResult(Parcel parcel, String groupId) {
        var group = group(parcel, groupId);
        return audit.append(event(parcel, "receipt-link:" + group.groupId(), Instant.now(), "READ_RECEIPT",
                "read:" + UUID.randomUUID(), List.of()))
            .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "读取审计保存失败，本次未返回确认摘要", error))
            .thenMany(Flux.fromIterable(group.cardIds()))
            .concatMap(cardId -> cards.publicCard(group.callsignId(), cardId)).collectList()
            .map(items -> new ParcelModels.PublicReceipt(group.senderCallsign(), group.recipientCallsign(),
                items, group.receipt() == null ? null : group.receipt().at()));
    }


    public Mono<ParcelModels.ParcelView> returnCard(Actor actor, String callsignId, String parcelId,
                                                    ParcelModels.ReturnCard input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .flatMap(instance -> {
            RequestIdentity.name("return", parcelId, input.requestId());
            requireVersion(input.version());
            requireVersion(input.cardVersion());
            String cardId = InputText.required(input.cardId(), "卡片编号", 128);
            return requireParcel(callsignId, parcelId).flatMap(parcel -> {
                var task = parcel.getReturnTask();
                if (task != null) {
                    if (!task.requestId().equals(input.requestId()) || !task.cardId().equals(cardId)
                        || !task.version().equals(input.version()) || !task.cardVersion().equals(input.cardVersion())) {
                        return Mono.error(conflict("此包裹已有其他退回请求，请继续原任务或核对历史"));
                    }
                    return continueReturn(parcel);
                }
                requireUsable(parcel);
                requireNoPending(parcel);
                matchVersion(parcel, input.version());
                if (parcel.getSpec().dispatch() != null) {
                    return Mono.error(conflict("包裹已投递，不能退回或更正卡片"));
                }
                if (!parcel.getSpec().currentCardIds().contains(cardId)) {
                    return Mono.error(conflict("指定卡片不在此包裹中"));
                }
                return cards.requireReturnable(callsignId, cardId, input.cardVersion()).flatMap(card -> {
                    parcel.setReturnTask(new Parcel.ReturnTask(input.requestId(), cardId,
                        input.version(), input.cardVersion(), actor.username(), Instant.now(), false,
                        card.getProduction()));
                    return operations.write(client.update(parcel)).flatMap(this::continueReturn);
                });
            }).flatMap(parcel -> read(actor, parcel, "READ_CONTACT")).map(ParcelModels.ParcelView::from);
        }));
    }

    public Mono<ParcelModels.ParcelView> resumeReturn(Actor actor, String callsignId, String parcelId) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .flatMap(instance ->
            requireParcel(callsignId, parcelId).flatMap(parcel -> {
                if (parcel.getReturnTask() == null) {
                    return Mono.error(conflict("此包裹没有退回任务"));
                }
                return continueReturn(parcel);
            }).flatMap(parcel -> read(actor, parcel, "READ_CONTACT")).map(ParcelModels.ParcelView::from)));
    }

    private Mono<Parcel> continueReturn(Parcel parcel) {
        var task = parcel.getReturnTask();
        if (task.completed()) { return Mono.just(parcel); }
        String parcelId = parcel.getMetadata().getName();
        String operationId = parcelId + ":" + task.requestId();
        return cardReturns.apply(parcel.getSpec().callsignId(), task.cardId(),
                new Card.ReturnRecord(operationId, Card.Stage.REWORK, task.cardVersion(), task.actor(),
                    task.at(), task.previousProduction(), parcelId))
            .then(Mono.defer(() -> {
                if (!parcel.getSpec().currentCardIds().contains(task.cardId())) { return Mono.just(parcel); }
                parcel.setSpec(parcel.getSpec().returned(task.cardId(), task.actor(), task.at()));
                parcel.setPendingAudit(event(parcel, task.actor(), task.at(), "RETURN_CARD", "return:" + task.requestId(),
                    List.of(new AuditEvent.Change("currentCardIds", task.cardId(), ""),
                        new AuditEvent.Change("terminated", "false", "true"))));
                return operations.write(client.update(parcel));
            })).flatMap(value -> {
                var pending = value.getPendingAudit();
                if (pending != null && !pending.id().equals(parcelId + ":return:" + task.requestId())) {
                    return Mono.error(conflict("包裹存在其他操作审计，不能完成退回任务"));
                }
                return (pending == null ? Mono.<Void>empty() : audit.append(pending))
                    .then(Mono.defer(() -> {
                        value.setPendingAudit(null);
                        value.setReturnTask(task.finished());
                        return operations.write(client.update(value));
                    }));
            }).onErrorMap(error -> error instanceof ResponseStatusException status
                && status.getStatusCode().value() == 409 ? error : new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "包裹退回尚未全部完成；请查询状态并手动继续原退回任务", error));
    }

    private Mono<Parcel> requireParcel(String callsignId, String id) {
        return client.fetch(Parcel.class, id).filter(parcel -> parcel.getSpec().callsignId().equals(callsignId))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本实例中不存在此包裹")));
    }

    private Mono<Long> currentParcelCount(String cardId) {
        return client.countBy(Parcel.class, ListOptions.builder()
                .andQuery(equal("spec.currentCardIds", cardId)).build())
            .switchIfEmpty(Mono.error(new IllegalStateException("卡片包裹关联计数未返回结果")))
            .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "卡片包裹关联索引不可用，不能打包", error));
    }

    private Mono<Parcel> completePending(Parcel parcel, String action) {
        if (parcel.getPendingAudit() != null && !parcel.getPendingAudit().action().equals(action)) {
            return Mono.error(conflict("包裹尚有其他操作审计待补记，请先补记后核对"));
        }
        return savePendingAudit(parcel);
    }

    private Mono<Parcel> savePendingAudit(Parcel parcel) {
        if (parcel.getPendingAudit() == null) {
            return Mono.just(parcel);
        }
        return audit.append(parcel.getPendingAudit()).then(Mono.defer(() -> {
            parcel.setPendingAudit(null);
            return operations.write(client.update(parcel));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "包裹业务已保存，审计追加或确认失败；请查询状态并补记，勿重新打包", error));
    }

    private Mono<Parcel> read(Actor actor, Parcel parcel, String action) {
        return audit.append(event(parcel, actor.username(), Instant.now(), action,
                "read:" + UUID.randomUUID(), List.of()))
            .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "读取审计保存失败，本次未返回寄送资料或确认入口；可通过状态接口核对包裹", error))
            .thenReturn(parcel);
    }

    private static AuditEvent event(Parcel parcel, String actor, Instant at, String action,
                                    String suffix, List<AuditEvent.Change> changes) {
        String id = parcel.getMetadata().getName();
        return new AuditEvent(id + ":" + suffix, at, actor, parcel.getSpec().callsignId(),
            "Parcel", id, action, changes);
    }

    static String recipientCallsign(String value) {
        String normalized = InputText.required(value, "最终接收主呼号", 64).toUpperCase(Locale.ROOT);
        if (normalized.indexOf('/') >= 0 || normalized.codePoints().anyMatch(Character::isWhitespace)
            || normalized.codePoints().anyMatch(Character::isSpaceChar)) {
            throw InputText.invalid("请人工核对不带斜杠或内部空白的最终接收主呼号");
        }
        return normalized;
    }

    static Parcel.Contact contact(String recipient, String address, String postalCode, String country,
                                  String phone, String email) {
        String checkedEmail = InputText.optional(email, "邮箱", 320);
        if (checkedEmail != null && !checkedEmail.matches("[^\\s@]+@[^\\s@]+")) {
            throw InputText.invalid("邮箱须包含完整的用户名和域名，且不能含空白");
        }
        return new Parcel.Contact(InputText.required(recipient, "收件人", 200),
            InputText.required(address, "通信地址", 2000), InputText.optional(postalCode, "邮编", 32),
            InputText.optional(country, "国家或地区", 200), InputText.optional(phone, "电话", 64), checkedEmail);
    }

    private static List<AuditEvent.Change> contactChanges(Parcel.Contact old, Parcel.Contact next) {
        String[] names = {"recipient", "address", "postalCode", "country", "phone", "email"};
        String[] before = {old.recipient(), old.address(), old.postalCode(), old.country(), old.phone(), old.email()};
        String[] after = {next.recipient(), next.address(), next.postalCode(), next.country(), next.phone(), next.email()};
        var changes = new ArrayList<AuditEvent.Change>();
        for (int i = 0; i < names.length; i++) {
            if (!Objects.equals(before[i], after[i])) {
                changes.add(new AuditEvent.Change(names[i], before[i], after[i]));
            }
        }
        return changes;
    }

    private static String token() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static Parcel.ConfirmationGroup group(Parcel parcel, String groupId) {
        return parcel.getSpec().groups().stream().filter(value -> value.groupId().equals(groupId))
            .findFirst().orElseThrow(ParcelService::unavailableLink);
    }

    private static void requireVersion(Long version) {
        if (version == null || version < 0) { throw InputText.invalid("须提供当前记录版本"); }
    }

    private static void matchVersion(Parcel parcel, Long version) {
        if (!version.equals(parcel.getMetadata().getVersion())) {
            throw conflict("包裹已被修改，请重新读取后操作");
        }
    }

    private static void requireNoPending(Parcel parcel) {
        if (parcel.getPendingAudit() != null) { throw conflict("包裹尚有操作审计待补记，请先补记后核对"); }
    }

    private static void requireNoReturn(Parcel parcel) {
        if (parcel.returnPending()) { throw conflict("包裹退回尚未完成，请继续原任务"); }
    }

    private static void requireUsable(Parcel parcel) {
        requireNoReturn(parcel);
        if (parcel.getSpec().terminated()) { throw conflict("包裹已因退空终结，不能复用或投递"); }
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    private static ResponseStatusException unavailableLink() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "确认入口不可用");
    }
}
