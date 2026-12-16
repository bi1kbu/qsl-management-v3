package com.bi1kbu.qsl.received;

import com.bi1kbu.qsl.api.TableOrder;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.papermail.PaperMailRecorder;
import com.bi1kbu.qsl.papermail.PaperMailSourceEvents;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.card.ReceivedCardLinks;
import com.bi1kbu.qsl.card.ReceivedCardMatching;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.exportcsv.CsvExports;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class ReceivedService {
    private static final Logger LOG = LoggerFactory.getLogger(ReceivedService.class);
    private final ReactiveExtensionClient client;
    private final PaperMailRecorder paperMail;
    private final CallsignService callsigns;
    private final ReceivedOperations operations;
    private final AuditWriter audit;
    private final ReceivedImages images;
    private final CardOperations cardOperations;
    private final ReceivedCardLinks cardLinks;
    private final ReceivedCardMatching matching;

    public ReceivedService(ReactiveExtensionClient client, CallsignService callsigns,
                           ReceivedOperations operations, AuditWriter audit, ReceivedImages images,
                           CardOperations cardOperations, ReceivedCardLinks cardLinks, PaperMailRecorder paperMail) {
        this.client = client;
        this.paperMail = paperMail;
        this.callsigns = callsigns;
        this.operations = operations;
        this.audit = audit;
        this.images = images;
        this.cardOperations = cardOperations;
        this.cardLinks = cardLinks;
        this.matching = new ReceivedCardMatching(client, cardOperations, operations, cardLinks, audit);
    }

    public Mono<ReceivedModels.Page> list(Actor actor, String callsignId, int page, int size,
                                         boolean deleted, ReceivedItem.Kind kind, String number,
                                         String call, String from, String to, String keyword) {
        return list(actor, callsignId, page, size, deleted, kind, number, call, from, to, keyword, null, null);
    }

    public Mono<ReceivedModels.Page> list(Actor actor, String callsignId, int page, int size,
                                         boolean deleted, ReceivedItem.Kind kind, String number,
                                         String call, String from, String to, String keyword, String sortBy, String direction) {
        var order = order(sortBy, direction);
        return operations.run(() -> (deleted ? requireHiddenRead(actor, callsignId)
            : callsigns.requireAccessible(actor, callsignId)).flatMap(instance -> {
                var query = ReceivedQuery.of(kind, number, call, from, to, keyword, page, size);
                return client.listBy(ReceivedItem.class, query.options(callsignId, deleted),
                        PageRequestImpl.of(page, size, order))
                    .map(result -> new ReceivedModels.Page(result.getItems().stream()
                        .map(ReceivedModels.Summary::from).toList(), page, size, result.getTotal()));
            }));
    }

    public Mono<List<ReceivedModels.Summary>> selectForExport(Actor actor, String callsignId,
            ReceivedQuery query, boolean deleted, String sortBy, String direction) {
        var order = order(sortBy, direction);
        return operations.run(() -> requireExportRead(actor, callsignId, deleted).then(Mono.defer(() ->
                client.listAll(ReceivedItem.class, query.options(callsignId, deleted), order)
                    .take(CsvExports.LIMIT + 1L).collectList().map(values -> {
                        CsvExports.requireCount(values.size());
                        return values.stream().map(value -> {
                            if (!callsignId.equals(value.getSpec().callsignId()) || value.isSoftDeleted() != deleted) {
                                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "收卡索引与实例或删除状态不一致，请重新核对");
                            }
                            return ReceivedModels.Summary.from(value);
                        }).toList();
                    }))));
    }

    public Mono<Void> requireExportRead(Actor actor, String callsignId, boolean deleted) {
        return (deleted ? requireHiddenRead(actor, callsignId) : callsigns.requireAccessible(actor, callsignId)).then();
    }

    private static Sort order(String sortBy, String direction) {
        String field = switch (sortBy == null ? "NUMBER" : sortBy) {
            case "NUMBER" -> "spec.sequence";
            case "DATE" -> "spec.fields.receivedDate";
            case "CALL" -> "callSubject";
            default -> throw InputText.invalid("未知的收卡排序列");
        };
        return sortBy == null && direction == null ? ReceivedQuery.sort() : TableOrder.by(field, TableOrder.direction(direction));
    }

    public Mono<ReceivedModels.View> get(Actor actor, String callsignId, String id) {
        return operations.run(() -> callsigns.requireAccessible(actor, callsignId)
            .then(Mono.defer(() -> fetch(callsignId, id))).flatMap(value -> visible(actor, value))
            .flatMap(value -> readContent(actor, value)).flatMap(this::view));
    }

    public Mono<ReceivedModels.Summary> status(Actor actor, String callsignId, String id) {
        // Direct reads still let the caller establish an uncertain write's persisted outcome.
        return callsigns.requireAccessible(actor, callsignId).then(Mono.defer(() -> fetch(callsignId, id)))
            .flatMap(value -> visible(actor, value)).map(ReceivedModels.Summary::from);
    }

    public Mono<ReceivedModels.View> create(Actor actor, String callsignId, ReceivedModels.Create input) {
        return cardOperations.run(() -> operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .flatMap(instance -> {
                var fields = ReceivedFields.validate(input.fields());
                String email = PaperMailSourceEvents.receivedEmail(fields, input.notificationEmail());
                var selected = ReceivedImages.normalize(input.images());
                String digest = digest(fields, selected);
                String id = RequestIdentity.name("received-item", callsignId + ":" + actor.username(), input.requestId());
                return client.fetch(ReceivedItem.class, id).flatMap(value -> {
                    if (!value.getSpec().callsignId().equals(callsignId)
                        || !value.getSpec().createdBy().equals(actor.username())
                        || !digest.equals(value.getCreationDigest())
                        || !Objects.equals(email, value.getPaperMailEvent() == null ? null : value.getPaperMailEvent().email())) {
                        return Mono.error(conflict("请求编号已用于其他收到实物内容，请重新发起"));
                    }
                    // Replays use original command identity, never current attachment availability or later edit audit.
                    return visible(actor, value).flatMap(current -> current.getPendingAudit() != null
                        && "CREATE".equals(current.getPendingAudit().action()) ? finishAudit(current) : Mono.just(current))
                        .flatMap(current -> readContent(actor, current));
                }).switchIfEmpty(Mono.defer(() -> images.select(actor, selected, List.of()).flatMap(references ->
                    nextSequence(callsignId, instance.getReceivedSequenceFloor()).flatMap(sequence -> {
                        Instant now = Instant.now();
                        var value = new ReceivedItem();
                        value.setMetadata(RequestIdentity.metadata(id));
                        value.setSpec(new ReceivedItem.Spec(callsignId, sequence, fields,
                            actor.username(), now, actor.username(), now));
                        value.setPaperMailEvent(PaperMailSourceEvents.received(value, instance.getSpec().callsign(), email));
                        value.setImages(references);
                        value.setCreationDigest(digest);
                        value.setMatchPending(ReceivedCardMatching.hasMatchKey(fields));
                        return save(value, null, actor, now, "CREATE", "create");
                    })))).delayUntil(value -> value.getPendingAudit() == null && value.getPaperMailEvent() != null
                        ? paperMail.recordEvent(actor, value.getPaperMailEvent()) : Mono.empty()).flatMap(this::createdView);
            })));
    }

    private Mono<ReceivedModels.View> createdView(ReceivedItem value) {
        return Mono.defer(() -> matching.afterReceivedCreatedWithinOperations(value))
            .map(current -> new CreationResult(current, null))
            .onErrorResume(error -> {
                LOG.warn("Automatic matching remains pending for received item {} ({})",
                    value.getMetadata().getName(), error.getClass().getSimpleName());
                String reason = error instanceof ResponseStatusException status && status.getReason() != null
                    ? status.getReason() : "自动匹配未能完成";
                return Mono.just(new CreationResult(value, reason));
            }).flatMap(result -> view(result.item()).map(detail -> result.matchFailure() == null
                ? detail : detail.withMatchFailure(result.matchFailure())));
    }

    private record CreationResult(ReceivedItem item, String matchFailure) { }

    public Mono<ReceivedModels.View> edit(Actor actor, String callsignId, String id, ReceivedModels.Edit input) {
        return cardOperations.run(() -> operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .then(Mono.defer(() -> fetch(callsignId, id))).flatMap(value -> visible(actor, value)).flatMap(value -> {
                version(value, input.version());
                ReceivedCardLinks.requireNoPendingMove(value);
                if (value.isSoftDeleted()) { throw conflict("已删除的收到实物不能更正"); }
                var fields = ReceivedFields.validate(input.fields());
                var selected = ReceivedImages.normalize(input.images());
                return cardLinks.requireReceivedEdit(value, fields)
                    .then(images.select(actor, selected, value.getImages())).flatMap(references -> {
                    var before = Data.from(value);
                    if (fields.equals(before.fields()) && references.equals(before.images())) {
                        return readContent(actor, value);
                    }
                    Instant now = Instant.now();
                    var s = value.getSpec();
                    value.setSpec(new ReceivedItem.Spec(callsignId, s.sequence(), fields,
                        s.createdBy(), s.createdAt(), actor.username(), now));
                    value.setImageHistory(ReceivedImages.history(value.getImages(), value.getImageHistory(), references));
                    value.setImages(references);
                    return save(value, before, actor, now, "UPDATE", "edit:" + UUID.randomUUID());
                });
            }).flatMap(this::view)));
    }

    public Mono<ReceivedModels.Summary> changeDate(Actor actor, String callsignId, String id, ReceivedModels.ChangeDate input) {
        return cardOperations.run(() -> operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .then(Mono.defer(() -> fetch(callsignId, id))).flatMap(value -> visible(actor, value)).flatMap(value -> {
                version(value, input.version());
                ReceivedCardLinks.requireNoPendingMove(value);
                if (value.isSoftDeleted()) { throw conflict("已删除的收到实物不能更正"); }
                var s = value.getSpec();
                var fields = s.fields();
                var validated = ReceivedFields.validate(new ReceivedFields(fields.kind(), fields.call(),
                    input.receivedDate(), fields.name(), fields.note(), fields.source()));
                if (Objects.equals(fields.receivedDate(), validated.receivedDate())) { return Mono.just(value); }
                var before = Data.from(value);
                Instant now = Instant.now();
                // A date-only correction keeps unrelated original text, associations and mail-event snapshots.
                var changed = new ReceivedFields(fields.kind(), fields.call(), validated.receivedDate(),
                    fields.name(), fields.note(), fields.source());
                value.setSpec(new ReceivedItem.Spec(callsignId, s.sequence(), changed,
                    s.createdBy(), s.createdAt(), actor.username(), now));
                return save(value, before, actor, now, "UPDATE", "received-date:" + UUID.randomUUID());
            }).map(ReceivedModels.Summary::from)));
    }

    public Mono<ReceivedModels.Summary> softDelete(Actor actor, String callsignId, String id, ReceivedModels.Delete input) {
        return operations.run(() -> callsigns.requireManagement(actor, callsignId, PermissionNode.P03)
            .then(Mono.defer(() -> fetch(callsignId, id))).flatMap(value -> {
                version(value, input.version());
                ReceivedCardLinks.requireNoPendingMove(value);
                if (value.isSoftDeleted()) { return Mono.just(value); }
                var before = Data.from(value);
                Instant now = Instant.now();
                var s = value.getSpec();
                value.setSpec(new ReceivedItem.Spec(callsignId, s.sequence(), s.fields(),
                    s.createdBy(), s.createdAt(), actor.username(), now));
                value.setSoftDeleted(true);
                return save(value, before, actor, now, "SOFT_DELETE", "delete:" + UUID.randomUUID());
            }).map(ReceivedModels.Summary::from));
    }

    public Mono<ReceivedModels.Summary> retryAudit(Actor actor, String callsignId, String id) {
        return operations.run(() -> callsigns.requireAuditRecovery(actor, callsignId, PermissionNode.P03)
            .then(Mono.defer(() -> fetch(callsignId, id))).flatMap(value -> visible(actor, value))
            .flatMap(this::finishAudit).delayUntil(value -> value.getPendingAudit() == null && value.getPaperMailEvent() != null
                ? paperMail.recordEvent(actor, value.getPaperMailEvent()) : Mono.empty()).map(ReceivedModels.Summary::from));
    }

    private Mono<Long> nextSequence(String callsignId, Long floor) {
        return client.listBy(ReceivedItem.class, ListOptions.builder()
                .andQuery(equal("spec.callsignId", callsignId)).build(),
                PageRequestImpl.of(1, 1, Sort.by(Sort.Order.desc("spec.sequence"))))
            .map(result -> {
                if (result.getItems().isEmpty()) {
                    if (result.getTotal() != 0) { throw unavailable("收到实物序号查询不完整，不能继续发号"); }
                    return 0L;
                }
                Long max = result.getItems().getFirst().getSpec().sequence();
                if (max == null || max < 1) { throw unavailable("收到实物现有序号无效，不能继续发号"); }
                return max;
            }).map(max -> {
                if (floor != null && floor < 0) { throw unavailable("收到实物已用编号上界无效，不能继续发号"); }
                long allocated = Math.max(max, floor == null ? 0 : floor);
                if (allocated == Long.MAX_VALUE) { throw conflict("收到实物编号已达支持上限，不能继续发号"); }
                return allocated + 1;
            });
    }

    private Mono<ReceivedItem> fetch(String callsignId, String id) {
        return client.fetch(ReceivedItem.class, id).filter(value -> value.getSpec().callsignId().equals(callsignId))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本实例中不存在此收到实物记录")));
    }

    private Mono<ReceivedItem> visible(Actor actor, ReceivedItem value) {
        return value.isSoftDeleted()
            ? requireHiddenRead(actor, value.getSpec().callsignId()).thenReturn(value)
            : Mono.just(value);
    }

    private Mono<CallsignInstance> requireHiddenRead(Actor actor, String callsignId) {
        return callsigns.requireAccessible(actor, callsignId).flatMap(instance -> callsigns.permissions(actor, instance)
            .flatMap(granted -> granted.p03Manage() || (instance.getSpec().blocked() && granted.readAudit())
                ? Mono.just(instance) : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "无权读取此实例已删除的收到实物记录"))));
    }

    private static void version(ReceivedItem value, Long version) {
        if (version == null || version < 0) { throw InputText.invalid("须提供当前收到实物版本"); }
        if (value.getPendingAudit() != null) { throw conflict("收到实物尚有审计待补记，请先补记"); }
        if (!version.equals(value.getMetadata().getVersion())) { throw conflict("收到实物已修改，请重新读取后操作"); }
    }

    private Mono<ReceivedModels.View> view(ReceivedItem value) {
        return images.view(value.getImages()).zipWith(images.view(value.getImageHistory()))
            .map(result -> ReceivedModels.View.from(value, result.getT1(), result.getT2()));
    }

    private Mono<ReceivedItem> save(ReceivedItem value, Data before, Actor actor, Instant now,
                                     String action, String command) {
        var changes = changes(before, Data.from(value));
        if (before == null) {
            changes.addFirst(new AuditEvent.Change("sequence", null, value.getSpec().sequence().toString()));
        }
        value.setPendingAudit(event(value, actor, now, action, command, changes));
        return operations.write(before == null ? client.create(value) : client.update(value)).flatMap(this::finishAudit);
    }

    private Mono<ReceivedItem> finishAudit(ReceivedItem value) {
        if (value.getPendingAudit() == null) { return Mono.just(value); }
        return audit.append(value.getPendingAudit()).then(Mono.defer(() -> {
            value.setPendingAudit(null);
            return operations.write(client.update(value));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "收到实物已保存，审计追加或确认失败；请查询记录状态并补记，勿重复新建", error));
    }

    private Mono<ReceivedItem> readContent(Actor actor, ReceivedItem value) {
        return audit.append(event(value, actor, Instant.now(), "READ_CONTENT", "read:" + UUID.randomUUID(), List.of()))
            .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "本次查看未能记入操作记录，暂时无法显示收卡详情。请稍后重新打开", error)).thenReturn(value);
    }

    private static AuditEvent event(ReceivedItem value, Actor actor, Instant now, String action,
                                      String command, List<AuditEvent.Change> changes) {
        String id = value.getMetadata().getName();
        return new AuditEvent(id + ":" + command, now, actor.username(), value.getSpec().callsignId(),
            "ReceivedItem", id, action, changes);
    }

    private static List<AuditEvent.Change> changes(Data before, Data after) {
        String[] names = {"fields.kind", "fields.call", "fields.receivedDate", "fields.name", "fields.note",
            "images", "imageHistory", "softDeleted", "fields.source"};
        var old = before == null ? new String[names.length] : before.values();
        var next = after.values();
        var result = new ArrayList<AuditEvent.Change>();
        for (int index = 0; index < names.length; index++) {
            if (!Objects.equals(old[index], next[index])) {
                result.add(new AuditEvent.Change(names[index], old[index], next[index]));
            }
        }
        return result;
    }

    private static String digest(ReceivedFields fields, List<ReceivedModels.ImageInput> selected) {
        var values = new ArrayList<String>();
        values.add(fields.kind().name());
        values.add(fields.call());
        values.add(fields.receivedDate());
        values.add(fields.name());
        values.add(fields.note());
        values.add(Integer.toString(selected.size()));
        for (var image : selected) {
            values.add(image.attachmentName());
            values.add(image.side().name());
            values.add(image.purpose());
        }
        // An absent source keeps the identity of existing requests; a known source is part of the command.
        if (fields.source() != null) { values.add("source"); values.add(fields.source()); }
        return RequestIdentity.digest(values.toArray(String[]::new));
    }

    private record Data(ReceivedFields fields, List<ReceivedImage> images, List<ReceivedImage> history, boolean deleted) {
        static Data from(ReceivedItem value) {
            return new Data(value.getSpec().fields(), value.getImages(), value.getImageHistory(), value.isSoftDeleted());
        }
        String[] values() {
            return new String[] {fields.kind().name(), fields.call(), fields.receivedDate(), fields.name(), fields.note(),
                images.toString(), history.toString(), Boolean.toString(deleted), fields.source()};
        }
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    private static ResponseStatusException unavailable(String message) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, message);
    }
}
