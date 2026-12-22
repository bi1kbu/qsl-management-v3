package com.bi1kbu.qsl.parcel;

import com.bi1kbu.qsl.api.TableOrder;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.PostalAddress;
import com.bi1kbu.qsl.papermail.PaperMailRecorder;
import com.bi1kbu.qsl.papermail.PaperMailSourceEvents;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.qso.CallsignSubject;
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
import java.util.stream.Collectors;
import org.apache.commons.lang3.Strings;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class ParcelService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final ReactiveExtensionClient client;
    private final PaperMailRecorder paperMail;
    private final CallsignService callsigns;
    private final CardOperations operations;
    private final AuditWriter audit;
    private final CardPacking cards;
    private final ParcelPacking packing;
    private final ParcelAudits audits;
    private final ParcelAccess authorization;
    private final ParcelAssignments assignments;
    private final ParcelResending resending;
    private final ParcelMovements movements;

    public ParcelService(ReactiveExtensionClient client, CallsignService callsigns,
                         CardOperations operations, AuditWriter audit, CardPacking cards, PaperMailRecorder paperMail) {
        this.client = client;
        this.paperMail = paperMail;
        this.callsigns = callsigns;
        this.operations = operations;
        this.audit = audit;
        this.cards = cards;
        this.packing = new ParcelPacking(client);
        this.audits = new ParcelAudits(client, operations, audit);
        this.authorization = new ParcelAccess(callsigns);
        this.assignments = new ParcelAssignments(client);
        this.resending = new ParcelResending(client);
        this.movements = new ParcelMovements(client, operations, cards, authorization, audits, resending);
    }

    public Mono<ParcelModels.ParcelView> create(Actor actor, String scope,
                                               ParcelModels.CreateParcel input) {
        return operations.run(() -> Mono.defer(() -> {
            var selections = packing.selections(scope, input.groups());
            if (input.route() == null) { throw InputText.invalid("须选择DIRECT或BUREAU路线"); }
            String id = RequestIdentity.name("parcel", (scope == null ? "site" : scope) + ":" + actor.username(), input.requestId());
            var contact = contact(input.recipient(), input.addressLine1(), input.addressLine2(),
                input.postalCode(), input.country(), input.phone(), null);
            String digest = RequestIdentity.digest(input.route().name(), input.bureauId(),
                input.bureauVersion() == null ? null : input.bureauVersion().toString(),
                contact.recipient(), contact.addressLine1(), contact.addressLine2(), contact.postalCode(),
                contact.country(), contact.phone(), ParcelPacking.digest(selections));
            return requireSelections(actor, scope, selections).then(client.fetch(Parcel.class, id))
                .flatMap(parcel -> {
                    if (!parcel.getSpec().createdBy().equals(actor.username())
                        || !parcel.getSpec().creationDigest().equals(digest)) {
                        return Mono.error(conflict("此请求编号已用于其他打包内容，请重新发起"));
                    }
                    return audits.completePending(parcel, "CREATE");
                }).switchIfEmpty(Mono.defer(() -> checkedGroups(actor, selections)
                    .zipWith(packing.bureau(input.route(), input.bureauId(), input.bureauVersion(), null)
                        .map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty()))
                    .flatMap(tuple -> {
                        Instant now = Instant.now();
                        var parcel = new Parcel();
                        parcel.setMetadata(RequestIdentity.metadata(id));
                        parcel.setRoute(input.route());
                        parcel.setBureau(tuple.getT2().orElse(null));
                        parcel.setSpec(new Parcel.Spec(contact, digest, tuple.getT1(), null,
                            actor.username(), now, actor.username(), now));
                        parcel.setAssignments(ParcelAssignments.capture(parcel));
                        parcel.setGroupContacts(tuple.getT1().stream().map(group -> new Parcel.GroupContact(
                            group.groupId(), selections.stream().filter(selection -> selection.callsignId().equals(group.callsignId())
                                && selection.recipientCallsign().equals(group.recipientCallsign())).findFirst().orElseThrow().email())).toList());
                        return resending.origins(tuple.getT1()).flatMap(origins -> {
                            parcel.setResendOrigins(origins);
                            audits.queueAudit(parcel, actor.username(), now, "CREATE", "create", List.of());
                            return operations.write(client.create(parcel)).flatMap(audits::savePendingAudit);
                        });
                    }))).flatMap(parcel -> audits.read(actor, parcel, "READ_CONTACT", scope))
                .flatMap(parcel -> authorization.view(actor, scope, parcel));
        }));
    }

    public Mono<ParcelModels.ParcelView> get(Actor actor, String scope, String parcelId) {
        return requireParcel(scope, parcelId).flatMap(parcel -> authorization.requireRead(actor, scope, parcel)
            .then(audits.read(actor, parcel, "READ_CONTACT", scope)).flatMap(value -> authorization.view(actor, scope, value)));
    }

    public Mono<ParcelModels.ParcelSummary> status(Actor actor, String scope, String parcelId) {
        return requireParcel(scope, parcelId).flatMap(parcel -> authorization.requireRead(actor, scope, parcel)
            .then(authorization.summary(actor, scope, parcel)));
    }

    public Mono<ParcelModels.ParcelSummary> retryAudit(Actor actor, String scope, String parcelId) {
        return operations.run(() -> requireParcel(scope, parcelId).flatMap(parcel ->
            authorization.requireRecovery(actor, scope, parcel).then(audits.savePendingAudit(parcel))
                .delayUntil(value -> value.auditPending() ? Mono.empty()
                    : Flux.fromIterable(value.getPaperMailEvents()).concatMap(event -> paperMail.recordEvent(actor, event)).then())
                .flatMap(value -> authorization.summary(actor, scope, value))));
    }

    public Mono<ParcelModels.Parcels> list(Actor actor, String scope, int page, int size) {
        return list(actor, scope, page, size, null, null, null, null, null, null, null, null, false);
    }
    public Mono<ParcelModels.Parcels> pending(Actor actor, String scope, int page, int size) {
        return list(actor, scope, page, size, null, null, null, null, null, null, null, null, true);
    }
    public Mono<ParcelModels.Parcels> list(Actor actor, String scope, int page, int size,
                                          String senderId, String recipientCallsign, String route,
                                          Boolean dispatched, String received, String from, String to,
                                          String keyword, boolean pendingOnly) {
        return list(actor, scope, page, size, senderId, recipientCallsign, route, dispatched, received, from, to,
            keyword, pendingOnly, null);
    }

    public Mono<ParcelModels.Parcels> list(Actor actor, String scope, int page, int size,
                                          String senderId, String recipientCallsign, String route,
                                          Boolean dispatched, String received, String from, String to,
                                          String keyword, boolean pendingOnly, String idOrder) {
        return list(actor, scope, page, size, senderId, recipientCallsign, route, dispatched, received, from, to,
            keyword, pendingOnly, idOrder, false);
    }

    public Mono<ParcelModels.Parcels> list(Actor actor, String scope, int page, int size,
                                          String senderId, String recipientCallsign, String route,
                                          Boolean dispatched, String received, String from, String to,
                                          String keyword, boolean pendingOnly, String idOrder, boolean eyeballOnly) {
        var sort = idOrder == null ? TableOrder.by("metadata.creationTimestamp", Sort.Direction.DESC)
            : TableOrder.by("metadata.name", TableOrder.direction(idOrder));
        if (page < 1 || size < 1 || size > 100) { return Mono.error(InputText.invalid("页码须大于0，每页条数须为1–100")); }
        return operations.run(() -> Mono.defer(() -> {
            if (scope != null && senderId != null && !scope.equals(senderId)) { throw ParcelPacking.forbidden(); }
            String sender = scope == null ? InputText.optional(senderId, "发起实例", 253) : scope;
            String recipient = CallsignSubject.query(InputText.optional(recipientCallsign, "最终接收呼号", 64));
            String search = CallsignSubject.searchTerm(InputText.optional(keyword, "搜索关键词", 253));
            Parcel.Route selectedRoute = route == null ? null : route(route);
            if (received != null && !List.of("NONE", "PARTIAL", "ALL").contains(received)) {
                throw InputText.invalid("收件筛选须为NONE、PARTIAL或ALL");
            }
            var start = from == null ? null : com.bi1kbu.qsl.audit.AuditQuery.of(from, from, null, null, null, null, null, 1, 1).from();
            var end = to == null ? null : com.bi1kbu.qsl.audit.AuditQuery.of(to, to, null, null, null, null, null, 1, 1).to();
            if (start != null && end != null && start.isAfter(end)) { throw InputText.invalid("起始日期不能晚于结束日期"); }
            var options = ListOptions.builder();
            if (sender != null) { options.andQuery(equal("callsignIds", sender)); }
            if (pendingOnly) { options.andQuery(equal("operationPending", "true")); }
            Mono<?> permission = scope == null ? callsigns.requireParcelAdministrator(actor) : callsigns.requireCardAccessible(actor, scope);
            return permission.thenMany(client.listAll(Parcel.class, options.build(), sort))
                .filter(parcel -> selectedRoute == null || parcel.route() == selectedRoute)
                .filter(parcel -> dispatched == null || dispatched == (parcel.getSpec().dispatch() != null))
                .filter(parcel -> {
                    var groups = parcel.getSpec().groups().stream()
                        .filter(group -> scope == null || scope.equals(group.callsignId()))
                        .filter(group -> sender == null || sender.equals(group.callsignId()))
                        .filter(group -> !group.cardIds().isEmpty()).toList();
                    if ((recipient != null || search != null) && groups.stream().noneMatch(group ->
                        (recipient == null || recipient.equals(group.recipientCallsign()))
                            && (search == null || Strings.CI.contains(group.recipientCallsign(), search)))) { return false; }
                    long confirmed = groups.stream().filter(group -> group.receipt() != null).count();
                    String state = confirmed == 0 ? "NONE" : confirmed == groups.size() ? "ALL" : "PARTIAL";
                    var date = parcel.getSpec().createdAt().atOffset(java.time.ZoneOffset.UTC).toLocalDate();
                    return (received == null || received.equals(state)) && (start == null || !date.isBefore(start))
                        && (end == null || !date.isAfter(end));
                }).collectList().flatMap(items -> eyeballOnly ? eyeballParcels(items, sender) : Mono.just(items))
                .flatMap(items -> {
                    int first = (int) Math.min((long) (page - 1) * size, items.size());
                    int last = Math.min(first + size, items.size());
                    return Flux.fromIterable(items.subList(first, last)).concatMap(parcel -> authorization.summary(actor, scope, parcel))
                        .collectList().map(values -> new ParcelModels.Parcels(values, page, size, items.size()));
                });
        }));
    }

    private Mono<List<Parcel>> eyeballParcels(List<Parcel> parcels, String sender) {
        var cardIds = parcels.stream().flatMap(parcel -> parcel.allCardIds().stream()
            .filter(id -> sender == null || sender.equals(parcel.cardScope(id)))).collect(Collectors.toSet());
        return cards.eyeballOwners(cardIds).map(owners -> parcels.stream().filter(parcel ->
            parcel.allCardIds().stream().anyMatch(id -> {
                String owner = owners.get(id);
                return owner != null && (sender == null || sender.equals(owner)) && owner.equals(parcel.cardScope(id));
            })).toList());
    }

    public Mono<ParcelModels.ParcelView> edit(Actor actor, String scope, String parcelId,
                                             ParcelModels.EditParcel input) {
        return operations.run(() -> requireParcel(scope, parcelId).flatMap(parcel ->
            authorization.requireWrite(actor, scope, parcel).then(Mono.defer(() -> {
                requireUsable(parcel); requireVersion(input.version()); requireNoPending(parcel);
                if (parcel.getSpec().dispatch() != null) { throw conflict("包裹已投递，不能修改本次收件快照"); }
                matchVersion(parcel, input.version());
                var next = contact(input.recipient(), input.addressLine1(), input.addressLine2(),
                    input.postalCode(), input.country(), input.phone(), null);
                var nextRoute = input.route() == null ? parcel.route() : input.route();
                var bureauId = input.route() == null && parcel.getBureau() != null ? parcel.getBureau().id() : input.bureauId();
                var bureauVersion = input.route() == null && parcel.getBureau() != null ? parcel.getBureau().version() : input.bureauVersion();
                var contacts = checkedEmails(parcel, input.groupEmails());
                return packing.bureau(nextRoute, bureauId, bureauVersion, parcel.getBureau())
                    .map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty()).flatMap(bureau -> {
                        var changes = new ArrayList<>(contactChanges(parcel.getSpec().contact(), next));
                        if (parcel.route() != nextRoute) { changes.add(new AuditEvent.Change("route", parcel.route().name(), nextRoute.name())); }
                        if (!Objects.equals(parcel.getBureau(), bureau.orElse(null))) { changes.add(new AuditEvent.Change("bureauId",
                            parcel.getBureau() == null ? null : parcel.getBureau().id(), bureauId)); }
                        boolean emailChanged = contacts.stream().anyMatch(value -> !Objects.equals(value.email(), parcel.groupEmail(value.groupId())));
                        if (changes.isEmpty() && !emailChanged) { return Mono.just(parcel); }
                        Instant now = Instant.now();
                        var beforeEmails = parcel.getSpec().groups().stream().collect(java.util.stream.Collectors.toMap(
                            Parcel.ConfirmationGroup::groupId, group -> java.util.Optional.ofNullable(parcel.groupEmail(group.groupId()))));
                        parcel.setSpec(parcel.getSpec().edited(next, actor.username(), now));
                        parcel.setRoute(nextRoute); parcel.setBureau(bureau.orElse(null)); parcel.setGroupContacts(contacts);
                        audits.queueAudit(parcel, actor.username(), now, "EDIT_CONTACT", "edit:" + UUID.randomUUID(), changes,
                            owner -> parcel.getSpec().groups().stream().filter(group -> owner.equals(group.callsignId()))
                                .filter(group -> !Objects.equals(beforeEmails.get(group.groupId()).orElse(null), parcel.groupEmail(group.groupId())))
                                .map(group -> new AuditEvent.Change("groups." + group.groupId() + ".email",
                                    beforeEmails.get(group.groupId()).orElse(null), parcel.groupEmail(group.groupId()))).toList());
                        return operations.write(client.update(parcel)).flatMap(audits::savePendingAudit);
                    });
            }))).flatMap(parcel -> audits.read(actor, parcel, "READ_CONTACT", scope))
                .flatMap(parcel -> authorization.view(actor, scope, parcel)));
    }

    public Mono<ParcelModels.ParcelView> addCards(Actor actor, String scope, String parcelId,
                                                  ParcelModels.AddCards input) {
        return operations.run(() -> requireParcel(scope, parcelId).flatMap(parcel ->
            authorization.requireWrite(actor, scope, parcel).then(Mono.defer(() -> {
                RequestIdentity.name("parcel-add", parcelId + ":" + actor.username(), input.requestId());
                requireVersion(input.version());
                var selections = packing.selections(scope, input.groups());
                String digest = RequestIdentity.digest(input.version().toString(), ParcelPacking.digest(selections));
                var prior = parcel.getAdditions().stream().filter(value -> value.requestId().equals(input.requestId())
                    && value.actor().equals(actor.username())).findFirst();
                if (prior.isPresent()) {
                    if (!prior.get().digest().equals(digest)) {
                        throw conflict("此请求编号已用于其他加卡内容");
                    }
                    return audits.completeAddition(parcel, actor.username(), input.requestId());
                }
                requireUsable(parcel); requireNoPending(parcel); matchVersion(parcel, input.version());
                if (parcel.getSpec().dispatch() != null) { throw conflict("包裹已投递，不能追加卡片"); }
                return requireSelections(actor, scope, selections).then(checkedGroups(actor, selections)).flatMap(newGroups -> {
                    var groups = new ArrayList<>(parcel.getSpec().groups());
                    var contacts = new ArrayList<>(parcel.getSpec().groups().stream()
                        .map(group -> new Parcel.GroupContact(group.groupId(), parcel.groupEmail(group.groupId()))).toList());
                    for (int i = 0; i < selections.size(); i++) {
                        var selection = selections.get(i); var incoming = newGroups.get(i);
                        var target = groups.stream().filter(group -> !group.cardIds().isEmpty()
                            && group.callsignId().equals(selection.callsignId())
                            && group.recipientCallsign().equals(selection.recipientCallsign())).findFirst();
                        if (target.isPresent()) {
                            var old = target.get();
                            if (!Objects.equals(parcel.groupEmail(old.groupId()), selection.email())) {
                                throw conflict("目标确认组邮箱不一致，请先人工核对并编辑本次组邮箱");
                            }
                            var ids = new ArrayList<>(old.cardIds()); ids.addAll(incoming.cardIds());
                            groups.set(groups.indexOf(old), new Parcel.ConfirmationGroup(old.groupId(), old.callsignId(),
                                old.senderCallsign(), old.recipientCallsign(), ids, old.token(), old.receipt()));
                        } else { groups.add(incoming); contacts.add(new Parcel.GroupContact(incoming.groupId(), selection.email())); }
                    }
                    Instant now = Instant.now(); var before = parcel.getSpec();
                    // Published single-card parcels stored their only group email in the physical contact.
                    // Materialize that exact group before adding another, then remove the legacy copy.
                    var previousContact = before.contact();
                    var physical = new Parcel.Contact(previousContact.recipient(), previousContact.addressLine1(),
                        previousContact.addressLine2(), previousContact.postalCode(), previousContact.country(),
                        previousContact.phone(), null);
                    var legacyGroup = parcel.getRoute() == null && before.groups().size() == 1
                        && previousContact.email() != null ? before.groups().getFirst() : null;
                    boolean materialized = legacyGroup != null && parcel.getGroupContacts().stream()
                        .noneMatch(value -> value.groupId().equals(legacyGroup.groupId()));
                    parcel.setSpec(new Parcel.Spec(physical, before.creationDigest(), groups, before.dispatch(),
                        before.createdBy(), before.createdAt(), actor.username(), now));
                    parcel.setGroupContacts(contacts);
                    parcel.setAssignments(ParcelAssignments.capture(parcel));
                    var history = new ArrayList<>(parcel.getAdditions());
                    history.add(new Parcel.Addition(input.requestId(), actor.username(), digest, now));
                    parcel.setAdditions(history);
                    audits.queueAudit(parcel, actor.username(), now, "ADD_CARDS", "add:" + actor.username() + ":" + input.requestId(), List.of(),
                        owner -> {
                            var changes = new ArrayList<AuditEvent.Change>();
                            selections.stream().filter(selection -> owner.equals(selection.callsignId())).forEach(selection -> {
                                selection.cards().forEach(card -> changes.add(new AuditEvent.Change("cardIds", null, card.cardId())));
                                var target = groups.stream().filter(group -> !group.cardIds().isEmpty()
                                    && group.callsignId().equals(owner) && group.recipientCallsign().equals(selection.recipientCallsign())).findFirst().orElseThrow();
                                if (before.groups().stream().noneMatch(group -> group.groupId().equals(target.groupId()))) {
                                    changes.add(new AuditEvent.Change("groups." + target.groupId() + ".recipientCallsign", null, target.recipientCallsign()));
                                    if (selection.email() != null) { changes.add(new AuditEvent.Change("groups." + target.groupId() + ".email", null, selection.email())); }
                                }
                            });
                            if (legacyGroup != null && legacyGroup.callsignId().equals(owner)) {
                                changes.add(new AuditEvent.Change("contact.email", previousContact.email(), null));
                                if (materialized) { changes.add(new AuditEvent.Change("groups." + legacyGroup.groupId() + ".email", null, previousContact.email())); }
                            }
                            return changes;
                        });
                    return resending.origins(newGroups).flatMap(origins -> {
                        var combined = new ArrayList<>(parcel.getResendOrigins());
                        origins.stream().filter(origin -> !combined.contains(origin)).forEach(combined::add);
                        parcel.setResendOrigins(combined);
                        return operations.write(client.update(parcel)).flatMap(audits::savePendingAudit);
                    });
                });
            }))).flatMap(parcel -> audits.read(actor, parcel, "READ_CONTACT", scope))
                .flatMap(parcel -> authorization.view(actor, scope, parcel)));
    }

    public Mono<ParcelModels.ParcelView> dispatch(Actor actor, String scope, String parcelId,
                                                  ParcelModels.DispatchParcel input) {
        return operations.run(() -> requireParcel(scope, parcelId).flatMap(parcel ->
            authorization.requireWrite(actor, scope, parcel).then(Mono.defer(() -> {
                requireUsable(parcel); requireVersion(input.version());
                String method = InputText.required(input.method(), "投递方式", 100);
                String tracking = InputText.optional(input.trackingNumber(), "投递单号", 200);
                var old = parcel.getSpec().dispatch();
                if (old != null) {
                    if (!old.method().equals(method) || !Objects.equals(old.trackingNumber(), tracking)) {
                        throw conflict("此包裹已按其他内容投递，不能覆盖原投递事实");
                    }
                    return audits.completePending(parcel, "DISPATCH");
                }
                requireNoPending(parcel); matchVersion(parcel, input.version());
                Instant now = Instant.now();
                parcel.setSpec(parcel.getSpec().dispatched(new Parcel.Dispatch(method, tracking, actor.username(), now)));
                parcel.setPaperMailEvents(PaperMailSourceEvents.dispatched(parcel));
                audits.queueAudit(parcel, actor.username(), now, "DISPATCH", "dispatch", List.of(
                    new AuditEvent.Change("dispatch.method", null, method),
                    new AuditEvent.Change("dispatch.trackingNumber", null, tracking),
                    new AuditEvent.Change("dispatch.actor", null, actor.username()),
                    new AuditEvent.Change("dispatch.at", null, now.toString())));
                return operations.write(client.update(parcel)).flatMap(audits::savePendingAudit);
            }))).delayUntil(parcel -> parcel.auditPending() ? Mono.empty()
                : Flux.fromIterable(parcel.getPaperMailEvents()).concatMap(event -> paperMail.recordEvent(actor, event)).then())
                .flatMap(parcel -> audits.read(actor, parcel, "READ_CONTACT", scope))
                .flatMap(parcel -> authorization.view(actor, scope, parcel)));
    }

    public Mono<ParcelModels.ReceiptLink> link(Actor actor, String scope, String parcelId) {
        return link(actor, scope, parcelId, null);
    }
    public Mono<ParcelModels.ReceiptLink> link(Actor actor, String scope, String parcelId, String groupId) {
        return requireParcel(scope, parcelId).flatMap(parcel -> authorization.requireRead(actor, scope, parcel).then(Mono.defer(() -> {
            requireUsable(parcel); requireNoPending(parcel);
            if (parcel.getSpec().dispatch() == null) { throw conflict("完成实际投递后才可取得确认链接"); }
            var selected = groupId == null && parcel.getSpec().groups().size() == 1
                ? parcel.getSpec().groups().getFirst() : group(parcel, groupId);
            if (selected.cardIds().isEmpty() || (scope != null && !scope.equals(selected.callsignId()))) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "本实例中不存在此确认组");
            }
            return callsigns.requireCardContinuation(actor, selected.callsignId())
                .then(audits.read(actor, parcel, "READ_RECEIPT_LINK", selected.callsignId()))
                .map(value -> new ParcelModels.ReceiptLink("/apis/api.qsl.halo.run/v1alpha1/receipt#"
                    + parcelId + "/" + selected.groupId() + "/" + selected.token()));
        })));
    }

    public Mono<ParcelModels.DeliveryView> forCard(Actor actor, String scope, String cardId) {
        return operations.run(() -> callsigns.requireCardAccessible(actor, scope).flatMap(instance ->
            cards.requireOwned(scope, cardId).flatMap(card -> card.getSpec().deleted()
                ? callsigns.cardPermissions(actor, instance).flatMap(permissions -> permissions.viewDeletedCards()
                    ? Mono.just(card) : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "无权查看已删除卡片的寄送信息"))) : Mono.just(card))
                .flatMap(card -> resending.history(scope, cardId).flatMap(items -> {
                    var current = items.stream().filter(parcel -> parcel.relatedCardIds().contains(cardId)).toList();
                    if (current.size() > 1) { return Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "卡片包裹关系异常，请人工核对")); }
                    String previous = ParcelAssignments.recipient(scope, cardId, items);
                    String recipient = previous == null ? CardPacking.recipientCallsign(card) : previous;
                    return Flux.fromIterable(items).concatMap(parcel -> authorization.summary(actor, scope, parcel)).collectList()
                        .map(history -> new ParcelModels.DeliveryView(current.isEmpty() ? null : history.stream()
                            .filter(item -> item.parcelId().equals(current.getFirst().getMetadata().getName())).findFirst().orElseThrow(),
                            history, recipient));
                }))));
    }

    public Mono<ParcelModels.PublicReceipt> publicView(ParcelModels.PublicAccess input) {
        return publicParcel(input).flatMap(parcel -> publicView(parcel, input.groupId(), "LINK"));
    }

    public Mono<ParcelModels.PublicReceipt> confirm(ParcelModels.PublicAccess input) {
        return operations.run(() -> publicParcel(input)
            .flatMap(parcel -> confirm(parcel, input.groupId(), input.acknowledgement(), "LINK"))
            .flatMap(parcel -> publicResult(parcel, input.groupId(), "LINK")));
    }

    public Mono<ParcelModels.PublicReceipt> lookup(ParcelModels.PublicNumberAccess input) {
        return operations.run(() -> {
            var checked = numberAccess(input);
            return numberParcel(checked).flatMap(parcel -> publicView(parcel, checked.groupId(), "NUMBER"));
        });
    }

    public Mono<ParcelModels.PublicReceipt> confirmByNumber(ParcelModels.PublicNumberAccess input) {
        return operations.run(() -> {
            var checked = numberAccess(input);
            return numberParcel(checked)
                .flatMap(parcel -> confirm(parcel, checked.groupId(), checked.acknowledgement(), "NUMBER"))
                .flatMap(parcel -> publicResult(parcel, checked.groupId(), "NUMBER"));
        });
    }

    private Mono<ParcelModels.PublicReceipt> publicView(Parcel parcel, String groupId, String method) {
        return parcel.auditPending() ? Mono.error(unavailableLink()) : publicResult(parcel, groupId, method);
    }

    private Mono<Parcel> confirm(Parcel parcel, String groupId, String acknowledgement, String method) {
        if (!"ALL_RECEIVED".equals(acknowledgement)) {
            return Mono.error(InputText.invalid("请主动确认已收到本次全部卡片"));
        }
        var group = publicGroup(parcel, groupId);
        if (group.receipt() != null) { return audits.completeConfirmation(parcel, group); }
        if (parcel.auditPending()) { return Mono.error(unavailableLink()); }
        // Validate historical membership before writing, including when the form was opened earlier.
        return Flux.fromIterable(group.cardIds()).concatMap(id -> cards.requireOwned(group.callsignId(), id))
            .then(Mono.defer(() -> {
                Instant now = Instant.now();
                parcel.setSpec(parcel.getSpec().received(group.groupId(), method, now));
                parcel.setPendingAudit(ParcelAudits.event(parcel, group.callsignId(), receiptActor(method, groupId), now, "CONFIRM_RECEIPT",
                    "confirm:" + group.groupId(), List.of(
                        new AuditEvent.Change("receipt.groupId", null, group.groupId()),
                        new AuditEvent.Change("receipt.method", null, method),
                        new AuditEvent.Change("receipt.at", null, now.toString()))));
                return operations.write(client.update(parcel)).flatMap(audits::savePendingAudit);
            }));
    }

    private Mono<Parcel> publicParcel(ParcelModels.PublicAccess input) {
        if (input == null || input.parcelId() == null || input.groupId() == null || input.token() == null
            || input.parcelId().length() > 128 || input.groupId().length() > 128 || input.token().length() != 43) {
            return Mono.error(unavailableLink());
        }
        return client.fetch(Parcel.class, input.parcelId()).filter(parcel -> MessageDigest.isEqual(
                publicGroup(parcel, input.groupId()).token().getBytes(StandardCharsets.UTF_8),
                input.token().getBytes(StandardCharsets.UTF_8)))
            .switchIfEmpty(Mono.error(unavailableLink()))
            .flatMap(parcel -> publicInstance(parcel, input.groupId()));
    }

    private static ParcelModels.PublicNumberAccess numberAccess(ParcelModels.PublicNumberAccess input) {
        if (input == null) { throw InputText.invalid("请求内容不能为空"); }
        String scope = InputText.required(input.callsignId(), "发卡呼号实例编号", 128);
        String recipient = CallsignSubject.query(InputText.required(input.recipientCallsign(), "收件呼号", 64));
        String number = InputText.required(input.groupId(), "虚拟包裹编号", 36);
        if (!number.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
            throw InputText.invalid("虚拟包裹编号格式无效");
        }
        return new ParcelModels.PublicNumberAccess(scope, recipient, number.toLowerCase(Locale.ROOT), input.acknowledgement());
    }

    private Mono<Parcel> numberParcel(ParcelModels.PublicNumberAccess input) {
        return client.listAll(Parcel.class, ListOptions.builder()
                .andQuery(equal("confirmationGroupIds", input.groupId())).build(), Sort.unsorted())
            .take(2).collectList().flatMap(matches -> matches.size() == 1
                ? client.fetch(Parcel.class, matches.getFirst().getMetadata().getName())
                : Mono.error(unavailableLink()))
            .switchIfEmpty(Mono.error(unavailableLink()))
            .filter(parcel -> {
                var group = publicGroup(parcel, input.groupId());
                return input.callsignId().equals(group.callsignId())
                    && input.recipientCallsign().equals(CallsignSubject.query(group.recipientCallsign()));
            }).switchIfEmpty(Mono.error(unavailableLink()))
            .flatMap(parcel -> publicInstance(parcel, input.groupId()));
    }

    private static Parcel.ConfirmationGroup publicGroup(Parcel parcel, String groupId) {
        var groups = parcel.getSpec().groups().stream().filter(group -> group.groupId().equals(groupId)).toList();
        if (parcel.getMetadata().getDeletionTimestamp() != null || parcel.getSpec().terminated()
            || parcel.getSpec().dispatch() == null || groups.size() != 1 || groups.getFirst().cardIds().isEmpty()) {
            throw unavailableLink();
        }
        return groups.getFirst();
    }

    private Mono<Parcel> publicInstance(Parcel parcel, String groupId) {
        return client.fetch(CallsignInstance.class, publicGroup(parcel, groupId).callsignId())
            .filter(ReceiptEntryService::available).switchIfEmpty(Mono.error(unavailableLink())).thenReturn(parcel);
    }

    private static String receiptActor(String method, String groupId) {
        return "receipt-" + method.toLowerCase(Locale.ROOT) + ":" + groupId;
    }

    private Mono<ParcelModels.PublicReceipt> publicResult(Parcel parcel, String groupId, String method) {
        var group = group(parcel, groupId);
        return audit.append(ParcelAudits.event(parcel, group.callsignId(), receiptActor(method, groupId), Instant.now(), "READ_RECEIPT",
                "read:" + UUID.randomUUID(), List.of()))
            .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "读取审计保存失败，本次未返回确认摘要", error))
            .thenMany(Flux.fromIterable(group.cardIds()))
            .concatMap(cardId -> cards.publicCard(group.callsignId(), cardId)).collectList()
            .flatMap(items -> Flux.fromIterable(group.cardIds()).filter(id -> parcel.activeRecall(id) != null)
                .concatMap(id -> resending.history(group.callsignId(), id).map(history -> ParcelResending.repacked(
                    history, parcel.getMetadata().getName(), parcel.activeRecall(id).requestId())))
                .any(Boolean::booleanValue).map(subsequent -> new ParcelModels.PublicReceipt(
                    group.senderCallsign(), group.recipientCallsign(), items,
                    group.receipt() == null ? null : group.receipt().at(), subsequent)));
    }


    public Mono<ParcelModels.ParcelView> removeCard(Actor actor, String scope, String parcelId, ParcelModels.MoveCard input) {
        return operations.run(() -> requireParcel(scope, parcelId).flatMap(parcel -> movements.remove(actor, scope, parcel, input))
            .flatMap(parcel -> authorization.view(actor, scope, parcel)));
    }

    public Mono<ParcelModels.ParcelView> recallCard(Actor actor, String scope, String parcelId, ParcelModels.RecallCard input) {
        return operations.run(() -> requireParcel(scope, parcelId).flatMap(parcel -> movements.recall(actor, scope, parcel, input))
            .flatMap(parcel -> authorization.view(actor, scope, parcel)));
    }

    public Mono<ParcelModels.ParcelView> cancelRecall(Actor actor, String scope, String parcelId, ParcelModels.CancelRecall input) {
        return operations.run(() -> requireParcel(scope, parcelId).flatMap(parcel -> movements.cancelRecall(actor, scope, parcel, input))
            .flatMap(parcel -> authorization.view(actor, scope, parcel)));
    }

    private Mono<Parcel> requireParcel(String scope, String id) {
        return client.fetch(Parcel.class, id).filter(parcel -> scope == null || parcel.callsignIds().contains(scope))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本实例中不存在此包裹")));
    }

    private Mono<Long> currentParcelCount(String cardId) {
        return client.countBy(Parcel.class, ListOptions.builder()
                .andQuery(equal("relatedCardIds", cardId)).build())
            .switchIfEmpty(Mono.error(new IllegalStateException("卡片包裹关联计数未返回结果")))
            .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "卡片包裹关联索引不可用，不能打包", error));
    }

    private Mono<Void> requireSelections(Actor actor, String scope, List<ParcelPacking.Selection> selections) {
        var owners = selections.stream().map(ParcelPacking.Selection::callsignId).distinct().toList();
        Mono<?> administrator = scope == null || owners.size() > 1 ? callsigns.requireParcelAdministrator(actor) : Mono.empty();
        return administrator.thenMany(Flux.fromIterable(owners).concatMap(owner -> callsigns.requireCardContinuation(actor, owner))).then();
    }
    private Mono<List<Parcel.ConfirmationGroup>> checkedGroups(Actor actor, List<ParcelPacking.Selection> selections) {
        return Flux.fromIterable(selections).concatMap(selection ->
            callsigns.requireCardContinuation(actor, selection.callsignId()).flatMap(instance ->
                Flux.fromIterable(selection.cards()).concatMap(reference ->
                    cards.packableCard(selection.callsignId(), reference.cardId(), reference.cardVersion())
                        .flatMap(card -> assignments.recipient(selection.callsignId(), reference.cardId())
                            .doOnNext(previous -> ParcelAssignments.requireSameRecipient(previous, selection.recipientCallsign()))
                            .switchIfEmpty(Mono.fromRunnable(() -> CardPacking.requireRecipient(card, selection.recipientCallsign()))))
                        .then(currentParcelCount(reference.cardId())).doOnNext(count -> {
                        if (count != 0) { throw conflict("此卡片已加入当前包裹，不能重复打包"); }
                    })).then(Mono.fromSupplier(() -> new Parcel.ConfirmationGroup(UUID.randomUUID().toString(), selection.callsignId(),
                        instance.getSpec().callsign(), selection.recipientCallsign(), selection.cards().stream()
                            .map(ParcelModels.CardReference::cardId).toList(), token(), null))))).collectList();
    }
    private static List<Parcel.GroupContact> checkedEmails(Parcel parcel, List<ParcelModels.GroupEmail> inputs) {
        var contacts = new java.util.LinkedHashMap<String, Parcel.GroupContact>();
        for (var group : parcel.getSpec().groups()) { contacts.put(group.groupId(), new Parcel.GroupContact(group.groupId(), parcel.groupEmail(group.groupId()))); }
        if (inputs == null) { throw InputText.invalid("须提供本次确认组邮箱清单，可明确留空"); }
        var seen = new java.util.HashSet<String>();
        for (var input : inputs) {
            if (input == null) { throw InputText.invalid("组邮箱项不能为空"); }
            String id = input.groupId() == null && parcel.getSpec().groups().size() == 1 ? parcel.getSpec().groups().getFirst().groupId() : input.groupId();
            var group = parcel.getSpec().groups().stream().filter(value -> value.groupId().equals(id)).findFirst()
                .orElseThrow(() -> InputText.invalid("邮箱项须指定本包裹确认组"));
            if (group.cardIds().isEmpty()) { throw conflict("历史空组不能更改邮箱"); }
            if (!seen.add(id)) { throw InputText.invalid("确认组邮箱不能重复指定"); }
            contacts.put(id, new Parcel.GroupContact(id, ParcelPacking.email(input.email())));
        }
        return List.copyOf(contacts.values());
    }
    private static String cardScope(Parcel parcel, String cardId) { return parcel.cardScope(cardId); }
    static Parcel.Route route(String input) {
        try { return Parcel.Route.valueOf(input); }
        catch (IllegalArgumentException error) { throw InputText.invalid("路线须为DIRECT或BUREAU"); }
    }

    static String recipientCallsign(String value) {
        String normalized = InputText.required(value, "最终接收主呼号", 64).toUpperCase(Locale.ROOT);
        if (normalized.indexOf('/') >= 0 || normalized.codePoints().anyMatch(Character::isWhitespace)
            || normalized.codePoints().anyMatch(Character::isSpaceChar)) {
            throw InputText.invalid("请人工核对不带斜杠或内部空白的最终接收主呼号");
        }
        return normalized;
    }

    static Parcel.Contact contact(String recipient, String addressLine1, String addressLine2,
                                  String postalCode, String country, String phone, String email) {
        String checkedEmail = InputText.optional(email, "邮箱", 320);
        if (checkedEmail != null && !checkedEmail.matches("[^\\s@]+@[^\\s@]+")) {
            throw InputText.invalid("邮箱须包含完整的用户名和域名，且不能含空白");
        }
        var address = PostalAddress.required(addressLine1, addressLine2);
        return new Parcel.Contact(InputText.required(recipient, "收件人", 200),
            address.addressLine1(), address.addressLine2(), InputText.optional(postalCode, "邮编", 32),
            PostalAddress.country(country), InputText.optional(phone, "电话", 64), checkedEmail);
    }

    static List<AuditEvent.Change> contactChanges(Parcel.Contact old, Parcel.Contact next) {
        String[] names = {"recipient", "addressLine1", "addressLine2", "postalCode", "country", "phone", "email"};
        String[] before = {old.recipient(), old.addressLine1(), old.addressLine2(), old.postalCode(),
            old.country(), old.phone(), old.email()};
        String[] after = {next.recipient(), next.addressLine1(), next.addressLine2(), next.postalCode(),
            next.country(), next.phone(), next.email()};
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
        if (parcel.auditPending()) { throw conflict("包裹尚有操作审计待补记，请先补记后核对"); }
    }

    private static void requireUsable(Parcel parcel) {
        if (parcel.getSpec().terminated()) { throw conflict("包裹已因退空终结，不能复用或投递"); }
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    private static ResponseStatusException unavailableLink() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "确认入口不可用");
    }
}
