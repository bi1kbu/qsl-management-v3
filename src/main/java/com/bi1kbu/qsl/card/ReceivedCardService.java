package com.bi1kbu.qsl.card;

import static com.bi1kbu.qsl.card.ReceivedCardLinks.conflict;
import static com.bi1kbu.qsl.card.ReceivedCardLinks.forbidden;
import static com.bi1kbu.qsl.card.ReceivedCardWrites.eventId;
import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.in;
import static run.halo.app.extension.index.query.Queries.not;
import static run.halo.app.extension.index.query.Queries.or;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.received.ReceivedCardMove;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.received.ReceivedOperations;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

/** Card is the only persisted owner of current and historical receipt associations. */
@Component
public class ReceivedCardService {
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final CardOperations cards;
    private final ReceivedOperations received;
    private final AuditWriter audit;
    private final ReceivedCardLinks links;
    private final ReceivedCardWrites writes;
    private final ReceivedCardMoves moves;
    private final ReceivedCardMatching matching;

    public ReceivedCardService(ReactiveExtensionClient client, CallsignService callsigns, CardOperations cards,
                                ReceivedOperations received, AuditWriter audit, ReceivedCardLinks links) {
        this.client = client;
        this.callsigns = callsigns;
        this.cards = cards;
        this.received = received;
        this.audit = audit;
        this.links = links;
        this.writes = new ReceivedCardWrites(client, cards, audit);
        this.moves = new ReceivedCardMoves(client, received, links, writes);
        this.matching = new ReceivedCardMatching(client, cards, received, links, audit);
    }

    public Mono<ReceivedCardModels.Mutation> link(Actor actor, String scope, String receivedId,
                                                 ReceivedCardModels.Link input) {
        return cards.run(() -> received.run(() -> writable(actor, scope, false).flatMap(access -> {
            String cardId = InputText.required(input.cardId(), "卡片ID", 128);
            RequestIdentity.name("received-link", cardId, input.requestId());
            version(input.cardVersion());
            version(input.receivedVersion());
            String reason = InputText.optional(input.reason(), "关联原因", 2000);
            return card(scope, cardId).flatMap(card -> readableCard(access, card).then(links.received(scope, receivedId))
                .flatMap(item -> readableReceived(access, item).thenReturn(card))).flatMap(card -> {
                var old = card.getReceivedLinks().stream().filter(link -> link.requestId().equals(input.requestId())).findFirst();
                if (old.isPresent()) {
                    var command = old.get();
                    if (!receivedId.equals(command.receivedItemId()) || !Objects.equals(input.cardVersion(), command.cardVersion())
                        || !Objects.equals(input.receivedVersion(), command.receivedVersion()) || !Objects.equals(reason, command.reason())) {
                        throw conflict("关联请求编号已用于其他内容");
                    }
                    return writes.acknowledge(card, eventId(cardId, "link", input.requestId()));
                }
                if (card.getReceivedLinks().stream().anyMatch(link -> link.unlink() != null
                    && link.unlink().requestId().equals(input.requestId()))) { throw conflict("请求编号已用于解除关联"); }
                matchVersion(card, input.cardVersion());
                Instant now = Instant.now();
                return writes.requireParcelReady(card)
                    .then(links.prepare(actor, scope, card, receivedId, input.receivedVersion(), input.requestId(), reason,
                        input.cardVersion(), now))
                    .flatMap(prepared -> writes.attach(card, prepared.link(), "LINK_RECEIVED",
                        eventId(cardId, "link", input.requestId()), prepared.differences(), List.of()));
            }).map(card -> ReceivedCardModels.Mutation.from(card, receivedId));
        })));
    }

    public Mono<ReceivedCardModels.Mutation> unlink(Actor actor, String scope, String receivedId, String cardId,
                                                   ReceivedCardModels.Unlink input) {
        return cards.run(() -> received.run(() -> writable(actor, scope, true).flatMap(access -> {
            RequestIdentity.name("received-unlink", cardId, input.requestId());
            version(input.cardVersion());
            String reason = InputText.required(input.reason(), "解除关联原因", 2000);
            return card(scope, cardId).flatMap(card -> readableCard(access, card).then(links.received(scope, receivedId))
                .flatMap(item -> readableReceived(access, item).thenReturn(card))).flatMap(card -> {
                var replay = card.getReceivedLinks().stream().filter(link -> link.unlink() != null
                    && link.unlink().requestId().equals(input.requestId())).findFirst();
                if (replay.isPresent()) {
                    var old = replay.get();
                    if (!receivedId.equals(old.receivedItemId()) || !input.cardVersion().equals(old.unlink().cardVersion())
                        || !reason.equals(old.unlink().reason())) { throw conflict("解除关联请求编号已用于其他内容"); }
                    return writes.acknowledge(card, eventId(cardId, "unlink", input.requestId()));
                }
                if (card.getReceivedLinks().stream().anyMatch(link -> link.requestId().equals(input.requestId()))) {
                    throw conflict("请求编号已用于建立关联");
                }
                return links.received(scope, receivedId).doOnNext(ReceivedCardLinks::requireNoPendingMove)
                    .then(links.requireUnusedRequest(scope, receivedId, input.requestId()))
                    .then(writes.requireParcelReady(card)).then(Mono.defer(() -> {
                        matchVersion(card, input.cardVersion());
                        if (card.getPendingAudit() != null) { throw conflict("卡片尚有审计待补记，请先补记"); }
                        if (!card.currentReceivedIds().contains(receivedId)) { throw conflict("此卡片与来物没有当前关联"); }
                        var command = new Card.ReceivedUnlink(input.requestId(), input.cardVersion(), reason,
                            actor.username(), Instant.now());
                        return writes.detach(card, receivedId, command, "UNLINK_RECEIVED",
                            eventId(cardId, "unlink", input.requestId()), List.of());
                    }));
            }).map(card -> ReceivedCardModels.Mutation.from(card, receivedId));
        })));
    }

    public Mono<ReceivedCardModels.Candidates> candidates(Actor actor, String scope, String receivedId,
                                                          int page, int size, Card.Type type, String call,
                                                          String cardId, String keyword) {
        return cards.run(() -> received.run(() -> access(actor, scope).flatMap(access -> links.received(scope, receivedId)
            .flatMap(item -> readableReceived(access, item).then(Mono.defer(() -> {
                if (item.isSoftDeleted()) { throw conflict("已删除的来物不能建立新关联"); }
                if (item.getPendingAudit() != null) { throw conflict("收到实物尚有审计待补记，请先补记"); }
                if (page < 1 || size < 1 || size > 100) { throw InputText.invalid("页码或每页数量无效"); }
                var query = ListOptions.builder().andQuery(equal("spec.callsignId", scope))
                    .andQuery(equal("voided", "false")).andQuery(equal("spec.released", "false")).andQuery(equal("spec.deleted", "false"))
                    .andQuery(equal("auditPending", "false")).andQuery(equal("preissuedBlank", "false"));
                if (type != null) { query.andQuery(equal("type", type.name())); }
                String subject = CallsignSubject.query(call);
                if (subject != null) { query.andQuery(equal("snapshotCallSubjects", subject)); }
                String id = InputText.optional(cardId, "卡片ID", 128);
                if (id != null) { query.andQuery(equal("metadata.name", id)); }
                String search = CardQuery.searchKeyword(keyword);
                if (search != null) {
                    query.andQuery(or(contains("metadata.name", search.toLowerCase(Locale.ROOT)),
                        contains("counterpartCallSubjectSearch", CallsignSubject.searchTerm(search))));
                }
                return links.forReceived(scope, receivedId, false).flatMap(history -> {
                    var alreadyLinked = history.stream().filter(card -> card.currentReceivedIds().contains(receivedId))
                        .map(card -> card.getMetadata().getName()).collect(Collectors.toSet());
                    if (!alreadyLinked.isEmpty()) { query.andQuery(not(in("metadata.name", alreadyLinked))); }
                    boolean management = ReceivedCardLinks.requiresManagement(history, receivedId);
                    return client.listBy(Card.class, query.build(), PageRequestImpl.of(page, size,
                        Sort.by(Sort.Order.desc("metadata.creationTimestamp"), Sort.Order.asc("metadata.name"))))
                        .switchIfEmpty(Mono.error(ReceivedCardLinks.unavailable("候选卡片查询未返回结果")))
                        .flatMap(result -> {
                            if (result.getTotal() < 0 || result.getTotal() < result.getItems().size()) {
                                throw ReceivedCardLinks.unavailable("候选卡片查询计数存在矛盾");
                            }
                            return Flux.fromIterable(result.getItems()).concatMap(card -> readAudit(actor, scope, "Card",
                                card.getMetadata().getName()).thenReturn(candidate(item, card, management))).collectList()
                                .flatMap(items -> readAudit(actor, scope, "ReceivedItem", receivedId).thenReturn(
                                    new ReceivedCardModels.Candidates(items, page, size, result.getTotal())));
                        });
                });
            }))))));
    }

    public Mono<ReceivedCardModels.ReceivedHistory> forReceived(Actor actor, String scope, String receivedId) {
        return cards.run(() -> received.run(() -> access(actor, scope).flatMap(access -> links.received(scope, receivedId)
            .flatMap(item -> readableReceived(access, item).then(links.forReceived(scope, receivedId, false))
                .flatMapMany(Flux::fromIterable).concatMap(card -> {
                    boolean visible = canReadCard(access, card);
                    return (visible ? readAudit(actor, scope, "Card", card.getMetadata().getName()) : Mono.<Void>empty())
                        .thenMany(Flux.fromIterable(card.getReceivedLinks()).filter(link -> receivedId.equals(link.receivedItemId()))
                            .map(link -> visible ? view(card, item, link) : ReceivedCardModels.LinkView.hidden(current(card, link))));
                }).collectList().flatMap(history -> readAudit(actor, scope, "ReceivedItem", receivedId).thenReturn(
                    new ReceivedCardModels.ReceivedHistory(receivedId, item.getMetadata().getVersion(), history,
                        pendingMove(item, access))))))));
    }

    public Mono<ReceivedCardModels.CardHistory> forCard(Actor actor, String scope, String cardId) {
        return cards.run(() -> received.run(() -> access(actor, scope).flatMap(access -> card(scope, cardId)
            .flatMap(card -> readableCard(access, card).thenMany(Flux.fromIterable(card.getReceivedLinks()))
                .concatMap(link -> links.received(scope, link.receivedItemId()).flatMap(item -> {
                    if (!canReadReceived(access, item)) { return Mono.just(ReceivedCardModels.LinkView.hidden(current(card, link))); }
                    return readAudit(actor, scope, "ReceivedItem", item.getMetadata().getName()).thenReturn(view(card, item, link));
                })).collectList().flatMap(history -> source(actor, scope, card, access)
                    .map(source -> new ReceivedCardModels.CardHistory(cardId, card.getMetadata().getVersion(), history, source,
                        card.isReceivedMatchPending()))
                    .defaultIfEmpty(new ReceivedCardModels.CardHistory(cardId, card.getMetadata().getVersion(), history, null,
                        card.isReceivedMatchPending())))
                .flatMap(history -> readAudit(actor, scope, "Card", cardId).thenReturn(history))))));
    }

    public Mono<ReceivedCardModels.Matching> matching(Actor actor, String scope, String receivedId) {
        return cards.run(() -> received.run(() -> access(actor, scope).flatMap(access ->
            links.received(scope, receivedId).flatMap(item -> readableReceived(access, item)
                .then(Mono.defer(() -> matchingResult(actor, scope, item)))))));
    }

    public Mono<ReceivedCardModels.Matching> rematch(Actor actor, String scope, String receivedId,
                                                     ReceivedCardModels.MatchRequest input) {
        return cards.run(() -> received.run(() -> writable(actor, scope, false).flatMap(access ->
            links.received(scope, receivedId).flatMap(item -> {
                ReceivedCardLinks.requireReceivedVersion(item, input.receivedVersion());
                return matching.rematch(item, actor.username()).flatMap(value -> matchingResult(actor, scope, value));
            }))));
    }

    private Mono<ReceivedCardModels.Matching> matchingResult(Actor actor, String scope, ReceivedItem item) {
        String id = item.getMetadata().getName();
        return matching.inspect(item).flatMap(inspection -> links.managementRequired(scope, id).flatMap(management ->
            Flux.fromIterable(inspection.candidates()).concatMap(card -> readAudit(actor, scope, "Card", card.getMetadata().getName())
                .thenReturn(candidate(item, card, management))).collectList()
                .flatMap(candidates -> readAudit(actor, scope, "ReceivedItem", id).thenReturn(
                    new ReceivedCardModels.Matching(inspection.status(), item.getMetadata().getVersion(), candidates)))));
    }

    public Mono<Void> resumeCardMatching(Actor actor, String scope, String cardId) {
        return cards.run(() -> received.run(() -> writable(actor, scope, false).flatMap(access -> card(scope, cardId)
            .flatMap(card -> readableCard(access, card).then(Mono.defer(() -> matching.resumeCard(card, actor.username()))))))).then();
    }

    public Mono<ReceivedCardModels.MoveResult> move(Actor actor, String scope, String receivedId, String sourceId,
                                                    ReceivedCardModels.Move input) {
        return cards.run(() -> received.run(() -> writable(actor, scope, true).flatMap(access -> {
            RequestIdentity.name("received-move", receivedId, input.requestId());
            String targetId = InputText.required(input.targetCardId(), "目标卡片ID", 128);
            if (sourceId.equals(targetId)) { throw InputText.invalid("目标卡片须与原卡片不同"); }
            version(input.sourceCardVersion());
            version(input.targetCardVersion());
            version(input.receivedVersion());
            String reason = InputText.required(input.reason(), "移动关联原因", 2000);
            var move = new ReceivedCardMove(input.requestId(), sourceId, input.sourceCardVersion(), targetId,
                input.targetCardVersion(), input.receivedVersion(), reason, actor.username(), Instant.now(), null);
            return links.received(scope, receivedId).flatMap(item -> readableReceived(access, item).then(Mono.defer(() -> {
                var existing = item.getCardMoves().stream().filter(value -> value.requestId().equals(move.requestId())).findFirst();
                if (existing.isPresent()) {
                    if (!existing.get().sameCommand(move)) { throw conflict("请求编号已用于其他关联移动"); }
                    return finishMove(access, item, existing.get());
                }
                return card(scope, sourceId).flatMap(source -> readableCard(access, source).then(card(scope, targetId))
                    .flatMap(target -> readableCard(access, target).then(Mono.defer(() -> moves.start(item, source, target, move)))));
            })));
        })));
    }

    public Mono<ReceivedCardModels.MoveResult> resumeMove(Actor actor, String scope, String receivedId,
                                                          ReceivedCardModels.ResumeMove input) {
        return cards.run(() -> received.run(() -> writable(actor, scope, true).flatMap(access -> {
            RequestIdentity.name("received-move", receivedId, input.requestId());
            return links.received(scope, receivedId).flatMap(item -> readableReceived(access, item).then(Mono.defer(() -> {
                var move = item.getCardMoves().stream().filter(value -> value.requestId().equals(input.requestId()))
                    .findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "没有此关联移动请求"));
                return finishMove(access, item, move);
            })));
        })));
    }

    private Mono<ReceivedCardModels.MoveResult> finishMove(Access access, ReceivedItem item, ReceivedCardMove move) {
        String scope = item.getSpec().callsignId();
        return card(scope, move.sourceCardId()).flatMap(source -> readableCard(access, source).then(card(scope, move.targetCardId()))
            .flatMap(target -> readableCard(access, target).then(Mono.defer(() -> moves.finish(item, source, target, move)))));
    }

    private static ReceivedCardModels.PendingMove pendingMove(ReceivedItem item, Access access) {
        var move = item.pendingMove();
        return move == null || !access.permissions().p03Manage() ? null : new ReceivedCardModels.PendingMove(move.requestId());
    }

    private Mono<ReceivedCardModels.ReplySource> source(Actor actor, String scope, Card card, Access access) {
        var origin = card.getReceivedReply();
        if (origin == null) { return Mono.empty(); }
        return links.received(scope, origin.receivedItemId()).flatMap(item -> canReadReceived(access, item)
            ? readAudit(actor, scope, "ReceivedItem", item.getMetadata().getName()).thenReturn(
                new ReceivedCardModels.ReplySource(true, origin.receivedItemId(), origin.receivedNumber(),
                    item.getSpec().fields().kind(), item.getSpec().fields().call(), item.isSoftDeleted()))
            : Mono.just(new ReceivedCardModels.ReplySource(false, null, null, null, null, null)));
    }

    private ReceivedCardModels.Candidate candidate(ReceivedItem item, Card card, boolean management) {
        var differences = ReceivedCardLinks.differences(item.getSpec().fields(), card);
        return new ReceivedCardModels.Candidate(card.getMetadata().getName(), card.getMetadata().getVersion(),
            item.getMetadata().getVersion(), card.type(), card.getSpec().designName(), card.getSpec().stage(),
            ReceivedCardLinks.calls(card), differences, management || !differences.isEmpty(), management);
    }

    private static ReceivedCardModels.LinkView view(Card card, ReceivedItem item, Card.ReceivedLink link) {
        return new ReceivedCardModels.LinkView(true, current(card, link), card.getMetadata().getName(), card.getMetadata().getVersion(),
            card.type(), card.getSpec().designName(), card.getSpec().released(), card.getSpec().deleted(),
            link.receivedItemId(), link.receivedNumber(), item.getSpec().fields().kind(), item.getSpec().fields().call(),
            item.isSoftDeleted(), link.reason(), link.actor(), link.at(), link.unlink(), card.voided());
    }

    private static boolean current(Card card, Card.ReceivedLink link) { return card.ownsCurrentRelations() && link.unlink() == null; }

    private Mono<Access> writable(Actor actor, String scope, boolean management) {
        return (management ? callsigns.requireManagement(actor, scope, PermissionNode.P03)
            : callsigns.requireOperation(actor, scope, PermissionNode.P03)).flatMap(instance -> {
                if (instance.getSpec().blocked()) { throw forbidden("封锁实例不能办理关联业务"); }
                return callsigns.permissions(actor, instance).map(permissions -> new Access(instance, permissions));
            });
    }

    private Mono<Access> access(Actor actor, String scope) {
        return callsigns.requireAccessible(actor, scope).flatMap(instance -> callsigns.permissions(actor, instance)
            .map(permissions -> new Access(instance, permissions)));
    }

    private record Access(CallsignInstance instance, ApiModels.InstancePermissions permissions) { }
    private static boolean canReadCard(Access access, Card card) { return !card.getSpec().deleted() || access.permissions().viewDeletedCards(); }
    private static boolean canReadReceived(Access access, ReceivedItem item) {
        return !item.isSoftDeleted() || access.permissions().p03Manage()
            || (access.instance().getSpec().blocked() && access.permissions().readAudit());
    }
    private static Mono<Void> readableCard(Access access, Card card) {
        return canReadCard(access, card) ? Mono.empty() : Mono.error(forbidden("无权查看已删除的卡片"));
    }
    private static Mono<Void> readableReceived(Access access, ReceivedItem item) {
        return canReadReceived(access, item) ? Mono.empty() : Mono.error(forbidden("无权读取已删除的收到实物记录"));
    }
    private Mono<Card> card(String scope, String id) {
        return client.fetch(Card.class, id).filter(card -> scope.equals(card.getSpec().callsignId()))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本实例中不存在此卡片")));
    }
    private static void version(Long value) { if (value == null || value < 0) { throw InputText.invalid("须提供当前对象版本"); } }
    private static void matchVersion(Card card, Long version) {
        if (!version.equals(card.getMetadata().getVersion())) { throw conflict("卡片已修改，请重新读取后操作"); }
    }
    private Mono<Void> readAudit(Actor actor, String scope, String resource, String id) {
        return audit.append(new AuditEvent(id + ":read-received-links:" + UUID.randomUUID(), Instant.now(),
            actor.username(), scope, resource, id, "READ_CONTENT", List.of()))
            .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "读取审计失败，未返回关联内容", error));
    }
}
