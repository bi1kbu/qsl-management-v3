package com.bi1kbu.qsl.card;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.eyeball.EyeballActivityService;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.parcel.ParcelCardRelations;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.received.ReceivedOperations;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

/** First binding is a distinct transition, never a relaxation of frozen card snapshots. */
@Component
public class PreissuedCardService {
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final CardOperations operations;
    private final StockService stock;
    private final CardService cards;
    private final AuditWriter audit;
    private final EyeballActivityService activities;
    private final ReceivedOperations received;
    private final ReceivedCardMatching matching;
    private final ParcelCardRelations parcels;
    private final Clock clock;

    @Autowired
    public PreissuedCardService(ReactiveExtensionClient client, CallsignService callsigns,
                                 CardOperations operations, StockService stock, CardService cards,
                                 AuditWriter audit, EyeballActivityService activities, ReceivedOperations received) {
        this(client, callsigns, operations, stock, cards, audit, activities, received, Clock.systemUTC());
    }

    PreissuedCardService(ReactiveExtensionClient client, CallsignService callsigns,
                         CardOperations operations, StockService stock, CardService cards,
                         AuditWriter audit, EyeballActivityService activities, ReceivedOperations received, Clock clock) {
        this.client = client;
        this.callsigns = callsigns;
        this.operations = operations;
        this.stock = stock;
        this.cards = cards;
        this.audit = audit;
        this.activities = activities;
        this.received = received;
        this.clock = clock;
        this.matching = new ReceivedCardMatching(client, operations, received,
            new ReceivedCardLinks(client, callsigns), audit);
        this.parcels = new ParcelCardRelations(client);
    }

    public Mono<PreissuedCardModels.Batch> create(Actor actor, String scope, PreissuedCardModels.Create input) {
        return operations.run(() -> callsigns.requireOperation(actor, scope, PermissionNode.P03).flatMap(instance -> {
            var command = batchCommand(input);
            String designId = command.designId();
            int quantity = command.quantity();
            String digest = command.digest();
            return Flux.range(1, quantity).concatMap(index -> {
                String id = cardId(scope, actor.username(), input.requestId(), index);
                return client.fetch(Card.class, id).map(card -> {
                    var source = card.getPreissue();
                    if (!scope.equals(card.getSpec().callsignId()) || source == null
                        || !digest.equals(source.digest()) || source.index() != index
                        || !actor.username().equals(card.getSpec().createdBy())) {
                        throw conflict("此预制请求编号已用于其他内容，请核对原批次");
                    }
                    if (card.getSpec().deleted()) { throw conflict("原批次含已删除卡片，请在卡片管理中核对原结果"); }
                    return new Entry(id, index, card);
                }).defaultIfEmpty(new Entry(id, index, null));
            }).collectList().flatMap(entries -> {
                int remaining = (int) entries.stream().filter(entry -> entry.card() == null).count();
                Mono<StockService.CardStock> availability = remaining == 0 ? Mono.empty()
                    : stock.forNewCards(scope, designId, input.designVersion(), Card.Type.EYEBALL_OFFLINE, remaining);
                // The complete remainder is checked before any new write; prior successes remain durable.
                return availability.map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())
                    .flatMap(available -> runBatch(actor, scope, input, digest, entries,
                        available.map(StockService.CardStock::design).orElse(null)));
            });
        }));
    }

    private record BatchCommand(String designId, int quantity, String digest) { }

    private static BatchCommand batchCommand(PreissuedCardModels.Create input) {
        String designId = InputText.required(input.cardDesignId(), "卡款编号", 128);
        requireVersion(input.designVersion());
        if (input.quantity() == null || input.quantity() < 1 || input.quantity() > 100) {
            throw InputText.invalid("每批预制数量须为 1–100 的整数");
        }
        int quantity = input.quantity().intValue();
        return new BatchCommand(designId, quantity,
            RequestIdentity.digest(designId, input.designVersion().toString(), Integer.toString(quantity)));
    }

    private record Entry(String id, int index, Card card) { }

    /** Reads only this actor's deterministic batch identities; no card content, writes or audit repair. */
    public Mono<PreissuedCardModels.Inspection> inspectBatch(Actor actor, String scope, PreissuedCardModels.Create input) {
        return operations.run(() -> callsigns.requireCardContinuation(actor, scope).flatMap(instance -> {
            var command = batchCommand(input);
            int quantity = command.quantity();
            String digest = command.digest();
            return Flux.range(1, quantity).concatMap(index -> {
                String id = cardId(scope, actor.username(), input.requestId(), index);
                return client.fetch(Card.class, id).map(card -> {
                    var source = card.getPreissue();
                    if (!scope.equals(card.getSpec().callsignId()) || source == null || source.index() != index
                        || !digest.equals(source.digest()) || !actor.username().equals(card.getSpec().createdBy())) {
                        throw conflict("原预制批次与核对请求不一致，请使用原请求内容");
                    }
                    return new PreissuedCardModels.InspectedCard(id, index, true, card.getSpec().stage(),
                        card.getSpec().released(), card.getSpec().deleted(), source.issue() != null, card.getPendingAudit() != null);
                }).defaultIfEmpty(new PreissuedCardModels.InspectedCard(id, index, false, null, false, false, false, false));
            }).collectList().map(items -> new PreissuedCardModels.Inspection(items, quantity,
                items.stream().allMatch(PreissuedCardModels.InspectedCard::exists)));
        }));
    }

    private Mono<PreissuedCardModels.Batch> runBatch(Actor actor, String scope, PreissuedCardModels.Create input,
                                                     String digest, List<Entry> entries, CardDesign design) {
        var results = new ArrayList<CardModels.CardView>();
        var stopped = new PreissuedCardModels.Failure[1];
        return Flux.fromIterable(entries).concatMap(entry -> {
            if (stopped[0] != null) { return Mono.empty(); }
            Mono<Card> saved = entry.card() == null
                ? Mono.defer(() -> createBlank(actor, scope, input, digest, entry, design))
                : finishBatchReplay(entry.card());
            return saved.delayUntil(card -> card.getPreissue().issue() == null ? Mono.empty() : readAudit(actor, card))
                .flatMap(cards::cardView).doOnNext(results::add).onErrorResume(error -> {
                int status = error instanceof ResponseStatusException failure ? failure.getStatusCode().value() : 503;
                String reason = error instanceof ResponseStatusException failure && failure.getReason() != null
                    ? failure.getReason() : "预制处理失败，结果待核对；请保留原请求编号并读取原卡片";
                stopped[0] = new PreissuedCardModels.Failure(entry.id(), entry.index(), status, reason);
                return Mono.empty();
            });
        }).then(Mono.fromSupplier(() -> new PreissuedCardModels.Batch(results, input.quantity().intValue(),
            stopped[0] == null, stopped[0])));
    }

    private Mono<Card> createBlank(Actor actor, String scope, PreissuedCardModels.Create input,
                                   String digest, Entry entry, CardDesign design) {
        Instant now = clock.instant();
        var card = new Card();
        card.setMetadata(RequestIdentity.metadata(entry.id()));
        card.setSpec(new Card.Spec(scope, design.getMetadata().getName(), design.getSpec().name(), List.of(),
            Card.Stage.CREATION, false, false, null, null, actor.username(), now, actor.username(), now));
        card.setPreissue(new Card.Preissue(input.requestId(), digest, input.quantity().intValue(), entry.index(), null));
        card.setEyeball(new Card.EyeballSnapshot(null,
            new EyeballFields(null, null, null, null, null, null), EyeballExchange.Kind.OFFLINE, null, null));
        card.setHandover(new Card.Handover(Card.HandoverStatus.NOT_HANDED_OVER, null, null, actor.username(), now));
        var changes = new ArrayList<>(List.of(
            new AuditEvent.Change("preissue.requestId", null, input.requestId()),
            new AuditEvent.Change("preissue.quantity", null, input.quantity().toString()),
            new AuditEvent.Change("preissue.index", null, Integer.toString(entry.index())),
            new AuditEvent.Change("cardDesignId", null, design.getMetadata().getName()),
            new AuditEvent.Change("type", null, Card.Type.EYEBALL_OFFLINE.name()),
            new AuditEvent.Change("stage", null, Card.Stage.CREATION.name()),
            new AuditEvent.Change("handover.status", null, Card.HandoverStatus.NOT_HANDED_OVER.name())));
        card.captureDesign(design, changes);
        card.setPendingAudit(event(card, actor, now, "PREISSUE", "preissue", changes));
        return operations.write(client.create(card)).flatMap(this::finishAudit);
    }

    private Mono<Card> finishBatchReplay(Card card) {
        if (card.getPendingAudit() != null && !"PREISSUE".equals(card.getPendingAudit().action())) {
            return Mono.error(conflict("原批次卡片已有后续操作待补记，请先在卡片详情处理"));
        }
        return finishAudit(card);
    }

    public Mono<PreissuedCardModels.Cards> list(Actor actor, String scope, int page, int size) {
        return operations.run(() -> callsigns.requireCardContinuation(actor, scope).flatMap(instance -> {
            if (page < 1 || size < 1 || size > 100) { throw InputText.invalid("页码须大于0，每页条数须为1–100"); }
            return client.listBy(Card.class, pendingOptions(scope), PageRequestImpl.of(page, size,
                    Sort.by(Sort.Order.desc("recordCreatedAt"), Sort.Order.asc("metadata.name"))))
                .flatMap(found -> Flux.fromIterable(found.getItems())
                    .filter(card -> scope.equals(card.getSpec().callsignId()))
                    .concatMap(cards::cardView).collectList()
                    .map(items -> new PreissuedCardModels.Cards(items, page, size, found.getTotal())));
        }));
    }

    Mono<List<CardModels.CardView>> exportPending(Actor actor, String scope) {
        return operations.run(() -> callsigns.requireCardContinuation(actor, scope)
            .flatMapMany(instance -> client.listAll(Card.class, pendingOptions(scope),
                Sort.by(Sort.Order.desc("recordCreatedAt"), Sort.Order.asc("metadata.name"))))
            .filter(card -> scope.equals(card.getSpec().callsignId()))
            .take(com.bi1kbu.qsl.exportcsv.CsvExports.LIMIT + 1L)
            .map(card -> CardModels.CardView.from(card, null)).collectList()
            .doOnNext(items -> com.bi1kbu.qsl.exportcsv.CsvExports.requireCount(items.size())));
    }

    private static ListOptions pendingOptions(String scope) {
        return ListOptions.builder().andQuery(equal("spec.callsignId", scope))
            .andQuery(equal("type", Card.Type.EYEBALL_OFFLINE.name()))
            .andQuery(equal("preissuedBlank", "true"))
            .andQuery(equal("spec.released", "false"))
            .andQuery(equal("spec.deleted", "false"))
            .andQuery(equal("voided", "false")).build();
    }

    public Mono<CardModels.CardView> get(Actor actor, String scope, String id) {
        return operations.run(() -> callsigns.requireCardContinuation(actor, scope).then(Mono.defer(() -> requireCard(scope, id)))
            .delayUntil(card -> readAudit(actor, card))
            .flatMap(cards::cardView));
    }

    public Mono<EyeballActivityService.DateMatch> activityMatch(Actor actor, String scope, String date) {
        return operations.run(() -> callsigns.requireCardContinuation(actor, scope).then(Mono.defer(() ->
            activities.matchDateWithinOperations(scope, date == null ? utcDate(clock.instant()) : date))));
    }

    public Mono<CardModels.CardView> issue(Actor actor, String scope, String id, PreissuedCardModels.Issue input) {
        return operations.run(() -> callsigns.requireCardContinuation(actor, scope).flatMap(instance ->
            requireCard(scope, id).flatMap(card -> {
                requireVersion(input.version());
                RequestIdentity.name("issue", scope + ":" + actor.username(), input.requestId());
                String call = InputText.required(input.call(), "对方呼号", 64).toUpperCase(java.util.Locale.ROOT);
                String subject = CallsignSubject.resolve(call, null);
                String date = InputText.optional(input.date(), "实际面交UTC日期", 10);
                String time = InputText.optional(input.time(), "实际面交UTC时间", 8);
                String activity = InputText.optional(input.activityId(), "换卡活动ID", 100);
                if (input.method() == null) { throw InputText.invalid("请选择手写或外部打印的制作方式"); }
                String location = InputText.optional(input.location(), "交换地点", 500);
                String city = InputText.optional(input.myCity(), "我方 QTH（中文）", 500);
                String cityIntl = InputText.optional(input.myCityIntl(), "我方 QTH（英文）", 500);
                String message = InputText.optional(input.message(), "留言", 2000);
                String digest = RequestIdentity.digest(actor.username(), call, activity, date, time, location,
                    city, cityIntl, message, input.method().name());
                var source = card.getPreissue();
                if (source.issue() != null) {
                    if (!source.issue().requestId().equals(input.requestId()) || !source.issue().digest().equals(digest)) {
                        throw conflict("此卡已完成绑定和面交，不能重复发卡或改绑对方");
                    }
                    return finishIssuance(card);
                }
                requireBlankReady(card, input.version());
                Instant now = clock.instant();
                var fields = EyeballFields.validate(new EyeballFields(instance.getSpec().callsign(), call,
                    date == null ? utcDate(now) : date, time == null ? utcTime(now) : time,
                    location, message, city, cityIntl, subject));
                return parcels.forCard(scope, id).doOnNext(relation -> {
                    relation.requireReady();
                    relation.requireUnpacked();
                    CardDelivery.requireInHand(card);
                }).then(activities.selectForIssuanceWithinOperations(scope, activity, fields.exchangeDate()))
                    .flatMap(selected -> {
                        var previousHandover = card.getHandover();
                        card.setEyeball(new Card.EyeballSnapshot(null, fields, EyeballExchange.Kind.OFFLINE,
                            selected.name(), selected));
                        card.setPreissue(new Card.Preissue(source.requestId(), source.digest(), source.quantity(), source.index(),
                            new Card.PreissueIssuance(input.requestId(), digest, actor.username(), now)));
                        card.setSpec(card.getSpec().completedBy(actor.username(), now));
                        card.setProduction(new Card.Production(input.method(), actor.username(), now));
                        card.setHandover(new Card.Handover(Card.HandoverStatus.HANDED_OVER,
                            fields.exchangeDate(), fields.exchangeTime(), actor.username(), now));
                        card.setReceivedMatchPending(true);
                        card.setPendingAudit(event(card, actor, now, "ISSUE_PREISSUED", "issue:" + input.requestId(),
                            issuanceChanges(card, previousHandover)));
                        return operations.write(client.update(card)).flatMap(this::finishIssuance);
                    });
            })).flatMap(cards::cardView));
    }

    private Mono<Card> finishIssuance(Card card) {
        if (card.getPendingAudit() != null && !"ISSUE_PREISSUED".equals(card.getPendingAudit().action())
            && !ReceivedCardMatching.AUDIT_ACTION.equals(card.getPendingAudit().action())) {
            return Mono.error(conflict("卡片已有其他操作待补记，请先在卡片详情处理"));
        }
        Mono<Card> ready = card.getPendingAudit() != null && ReceivedCardMatching.AUDIT_ACTION.equals(card.getPendingAudit().action())
            ? Mono.just(card) : finishAudit(card);
        return ready.flatMap(value -> received.run(() -> matching.resumeCard(value, value.getPreissue().issue().actor())));
    }

    private static List<AuditEvent.Change> issuanceChanges(Card card, Card.Handover previousHandover) {
        var fields = card.getEyeball().fields();
        return List.of(
            new AuditEvent.Change("preissue.issue.requestId", null, card.getPreissue().issue().requestId()),
            new AuditEvent.Change("stage", Card.Stage.CREATION.name(), Card.Stage.MADE.name()),
            new AuditEvent.Change("eyeball.stationCallsign", null, fields.stationCallsign()),
            new AuditEvent.Change("eyeball.call", null, fields.call()),
            new AuditEvent.Change("eyeball.callSubject", null, fields.callSubject()),
            new AuditEvent.Change("eyeball.exchangeDate", null, fields.exchangeDate()),
            new AuditEvent.Change("eyeball.exchangeTime", null, fields.exchangeTime()),
            new AuditEvent.Change("eyeball.location", null, fields.location()),
            new AuditEvent.Change("eyeball.myCity", null, fields.myCity()),
            new AuditEvent.Change("eyeball.myCityIntl", null, fields.myCityIntl()),
            new AuditEvent.Change("eyeball.message", null, fields.message()),
            new AuditEvent.Change("eyeball.activity.id", null, card.getEyeball().activity().id()),
            new AuditEvent.Change("eyeball.activity.name", null, card.getEyeball().activity().name()),
            new AuditEvent.Change("eyeball.occasion", null, card.getEyeball().occasion()),
            new AuditEvent.Change("production.method", null, card.getProduction().method().name()),
            new AuditEvent.Change("production.actor", null, card.getProduction().actor()),
            new AuditEvent.Change("production.at", null, card.getProduction().at().toString()),
            new AuditEvent.Change("handover.status", Card.HandoverStatus.NOT_HANDED_OVER.name(), Card.HandoverStatus.HANDED_OVER.name()),
            new AuditEvent.Change("handover.date", null, card.getHandover().date()),
            new AuditEvent.Change("handover.time", null, card.getHandover().time()),
            new AuditEvent.Change("handover.actor", previousHandover == null ? null : previousHandover.actor(), card.getHandover().actor()),
            new AuditEvent.Change("handover.at", previousHandover == null ? null : Objects.toString(previousHandover.at(), null),
                card.getHandover().at().toString()));
    }

    private Mono<Card> requireCard(String scope, String id) {
        return client.fetch(Card.class, InputText.required(id, "卡片编号", 128))
            .filter(card -> scope.equals(card.getSpec().callsignId()) && card.getPreissue() != null && !card.getSpec().deleted())
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本实例中不存在此预制卡")));
    }

    private static void requireBlankReady(Card card, Long version) {
        if (card.getSpec().released() || card.getSpec().deleted() || card.voided()) { throw conflict("已释放、删除或作废的卡片不能发卡"); }
        if (card.getPendingAudit() != null) { throw conflict("卡片还有审计待补记，请先在卡片详情完成补记"); }
        if (!Objects.equals(version, card.getMetadata().getVersion())) { throw conflict("卡片已被修改，请重新读取后发卡"); }
        if (card.getSpec().stage() != Card.Stage.CREATION || card.getProduction() != null || card.handoverLocksContent()
            || !card.getReceivedLinks().isEmpty() || card.getEyeball() == null || card.getEyeball().fields().call() != null) {
            throw conflict("此预制卡的状态不允许首次绑定，请核对卡片记录");
        }
    }

    private Mono<Card> finishAudit(Card card) {
        if (card.getPendingAudit() == null) { return Mono.just(card); }
        return audit.append(card.getPendingAudit()).then(Mono.defer(() -> {
            card.setPendingAudit(null);
            return operations.write(client.update(card));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "卡片业务已保存，审计追加或确认失败；请保留原请求并核对卡片后重试或补记", error));
    }

    private Mono<Void> readAudit(Actor actor, Card card) {
        return audit.append(event(card, actor, clock.instant(), "READ_CONTENT", "read:" + UUID.randomUUID(), List.of()))
            .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "本次查看未能记入操作记录，暂时无法显示卡片内容。请稍后重新读取", error));
    }

    private static String cardId(String scope, String actor, String requestId, int index) {
        return RequestIdentity.name("eye-blank", scope + ":" + actor + ":" + index, requestId);
    }

    private static String utcDate(Instant now) { return now.atOffset(ZoneOffset.UTC).toLocalDate().toString(); }
    private static String utcTime(Instant now) { return DateTimeFormatter.ofPattern("HH:mm:ss").format(now.atOffset(ZoneOffset.UTC)); }

    private static void requireVersion(Long version) {
        if (version == null || version < 0) { throw InputText.invalid("须提供当前记录版本"); }
    }

    private static AuditEvent event(Card card, Actor actor, Instant at, String action, String suffix, List<AuditEvent.Change> changes) {
        return new AuditEvent(card.getMetadata().getName() + ":" + suffix, at, actor.username(), card.getSpec().callsignId(),
            "Card", card.getMetadata().getName(), action, changes);
    }

    private static ResponseStatusException conflict(String reason) { return new ResponseStatusException(HttpStatus.CONFLICT, reason); }
}
