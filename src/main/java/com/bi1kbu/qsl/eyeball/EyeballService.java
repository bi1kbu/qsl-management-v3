package com.bi1kbu.qsl.eyeball;

import com.bi1kbu.qsl.api.TableOrder;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.exportcsv.CsvExports;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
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
public class EyeballService {
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final CardOperations operations;
    private final AuditWriter audit;
    private final EyeballActivityService activities;

    public EyeballService(ReactiveExtensionClient client, CallsignService callsigns,
                          CardOperations operations, AuditWriter audit, EyeballActivityService activities) {
        this.client = client;
        this.callsigns = callsigns;
        this.operations = operations;
        this.audit = audit;
        this.activities = activities;
    }

    public Mono<EyeballModels.Page> list(Actor actor, String callsignId, int page, int size) {
        return list(actor, callsignId, page, size, null);
    }

    public Mono<EyeballModels.Page> list(Actor actor, String callsignId, int page, int size,
                                        EyeballExchange.Kind kind) {
        return list(actor, callsignId, page, size, kind, null);
    }

    public Mono<EyeballModels.Page> list(Actor actor, String callsignId, int page, int size,
                                        EyeballExchange.Kind kind, String idOrder) {
        var sort = order(idOrder);
        return operations.run(() -> callsigns.requireAccessible(actor, callsignId).flatMap(instance -> {
            if (page < 1 || size < 1 || size > 100) {
                throw InputText.invalid("页码须大于0，每页条数须为1–100");
            }
            return client.listBy(EyeballExchange.class, options(callsignId, kind),
                    PageRequestImpl.of(page, size, sort))
                .map(result -> new EyeballModels.Page(result.getItems().stream()
                    .map(EyeballModels.Summary::from).toList(), page, size, result.getTotal()));
        }));
    }

    public Mono<List<EyeballModels.View>> selectForExport(Actor actor, String callsignId,
            EyeballExchange.Kind kind, String idOrder) {
        var sort = order(idOrder);
        return operations.run(() -> requireExportRead(actor, callsignId).then(Mono.defer(() ->
            client.listAll(EyeballExchange.class, options(callsignId, kind), sort)
                .take(CsvExports.LIMIT + 1L).collectList().map(values -> {
                    CsvExports.requireCount(values.size());
                    return values.stream().map(value -> {
                        if (!callsignId.equals(value.getSpec().callsignId()) || kind != null && value.kind() != kind) {
                            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "眼球登记索引与实例或类型不一致，请重新核对");
                        }
                        return EyeballModels.View.from(value);
                    }).toList();
                }))));
    }

    public Mono<Void> requireExportRead(Actor actor, String callsignId) {
        return callsigns.requireAccessible(actor, callsignId).then();
    }

    private static Sort order(String idOrder) {
        return idOrder == null ? TableOrder.by("metadata.creationTimestamp", Sort.Direction.DESC)
            : TableOrder.by("metadata.name", TableOrder.direction(idOrder));
    }

    private static ListOptions options(String callsignId, EyeballExchange.Kind kind) {
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", callsignId));
        if (kind != null) { options.andQuery(equal("kind", kind.name())); }
        return options.build();
    }

    public Mono<EyeballModels.View> get(Actor actor, String callsignId, String id) {
        return operations.run(() -> callsigns.requireAccessible(actor, callsignId)
            .then(Mono.defer(() -> fetch(callsignId, id)))
            .flatMap(value -> readContent(actor, value)).map(EyeballModels.View::from));
    }

    public Mono<EyeballModels.Summary> status(Actor actor, String callsignId, String id) {
        // Direct summaries remain available after an uncertain write has paused the index gate.
        return callsigns.requireAccessible(actor, callsignId).then(Mono.defer(() -> fetch(callsignId, id)))
            .map(EyeballModels.Summary::from);
    }

    public Mono<EyeballModels.View> create(Actor actor, String callsignId, EyeballModels.Create input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .flatMap(instance -> {
                String activityId = input.activityId() == null ? null
                    : InputText.required(input.activityId(), "换卡活动ID", 100);
                var data = data(input.kind() == null ? EyeballExchange.Kind.ONLINE : input.kind(),
                    input.source(), input.fields(), input.offline(), activityId);
                String id = RequestIdentity.name("eyeball-exchange", callsignId + ":" + actor.username(),
                    input.requestId());
                return client.fetch(EyeballExchange.class, id).flatMap(value -> {
                    if (!value.getSpec().callsignId().equals(callsignId)
                        || !value.getSpec().createdBy().equals(actor.username())
                        || !data.digest().equals(value.getCreationDigest())) {
                        return Mono.error(conflict("请求编号已用于其他眼球交换内容，请重新发起"));
                    }
                    // Replaying creation must never resume a later edit or overwrite its facts.
                    return (value.getPendingAudit() != null && "CREATE".equals(value.getPendingAudit().action())
                        ? finishAudit(value) : Mono.just(value)).flatMap(current -> readContent(actor, current));
                }).switchIfEmpty(Mono.defer(() -> {
                    if (activityId == null) { return createRegistration(actor, callsignId, id, data, null); }
                    return activities.requireSnapshot(callsignId, activityId)
                        .flatMap(activity -> createRegistration(actor, callsignId, id, data, activity));
                })).map(EyeballModels.View::from);
            }));
    }

    private Mono<EyeballExchange> createRegistration(Actor actor, String callsignId, String id, Data data,
                                                      EyeballActivity.Snapshot activity) {
        Instant now = Instant.now();
        var value = new EyeballExchange();
        value.setMetadata(RequestIdentity.metadata(id));
        value.setSpec(new EyeballExchange.Spec(callsignId, data.source(), data.fields(),
            actor.username(), now, actor.username(), now));
        value.setOffline(data.offline());
        value.setActivity(activity);
        value.setCreationDigest(data.digest());
        return save(value, null, actor, now, "CREATE", "create");
    }

    public Mono<EyeballModels.View> edit(Actor actor, String callsignId, String id, EyeballModels.Edit input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .then(Mono.defer(() -> fetch(callsignId, id))).flatMap(value -> {
                if (input.version() == null || input.version() < 0) {
                    throw InputText.invalid("须提供当前眼球交换登记版本");
                }
                if (value.getPendingAudit() != null) { throw conflict("登记尚有审计待补记，请先补记"); }
                if (!input.version().equals(value.getMetadata().getVersion())) {
                    throw conflict("登记已修改，请重新读取后操作");
                }
                var before = Data.from(value);
                var inputData = data(value.kind(), input.source(), input.fields(), input.offline(), before.activityId());
                var data = new Data(inputData.source(), inputData.fields().preserveSubjectFrom(before.fields()),
                    inputData.offline(), inputData.activityId());
                if (data.equals(before)) { return readContent(actor, value); }
                Instant now = Instant.now();
                var s = value.getSpec();
                value.setSpec(new EyeballExchange.Spec(callsignId, data.source(), data.fields(),
                    s.createdBy(), s.createdAt(), actor.username(), now));
                value.setOffline(data.offline());
                return save(value, before, actor, now, "UPDATE", "edit:" + UUID.randomUUID());
            }).map(EyeballModels.View::from));
    }

    public Mono<EyeballModels.Summary> retryAudit(Actor actor, String callsignId, String id) {
        return operations.run(() -> callsigns.requireAuditRecovery(actor, callsignId, PermissionNode.P03)
            .then(Mono.defer(() -> fetch(callsignId, id))).flatMap(this::finishAudit)
            .map(EyeballModels.Summary::from));
    }

    private Mono<EyeballExchange> fetch(String callsignId, String id) {
        return client.fetch(EyeballExchange.class, id)
            .filter(value -> value.getSpec().callsignId().equals(callsignId))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "本实例中不存在此眼球交换登记")));
    }

    private Mono<EyeballExchange> save(EyeballExchange value, Data before, Actor actor, Instant now,
                                      String action, String command) {
        value.setPendingAudit(event(value, actor, now, action, command, changes(before, Data.from(value))));
        return operations.write(before == null ? client.create(value) : client.update(value))
            .flatMap(this::finishAudit);
    }

    private Mono<EyeballExchange> finishAudit(EyeballExchange value) {
        if (value.getPendingAudit() == null) { return Mono.just(value); }
        return audit.append(value.getPendingAudit()).then(Mono.defer(() -> {
            value.setPendingAudit(null);
            return operations.write(client.update(value));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "眼球交换登记已保存，审计追加或确认失败；请查询登记状态并补记，勿重复新建", error));
    }

    private Mono<EyeballExchange> readContent(Actor actor, EyeballExchange value) {
        return audit.append(event(value, actor, Instant.now(), "READ_CONTENT", "read:" + UUID.randomUUID(), List.of()))
            .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "本次查看未能记入操作记录，暂时无法显示交换详情。请稍后重新打开", error)).thenReturn(value);
    }

    private static AuditEvent event(EyeballExchange value, Actor actor, Instant now, String action,
                                     String command, List<AuditEvent.Change> changes) {
        String id = value.getMetadata().getName();
        return new AuditEvent(id + ":" + command, now, actor.username(), value.getSpec().callsignId(),
            "EyeballExchange", id, action, changes);
    }

    private static Data data(EyeballExchange.Kind kind, String source, EyeballFields fields,
                             EyeballExchange.Offline offline, String activityId) {
        String normalizedSource = InputText.optional(source, "来源说明", 2000);
        if (kind == EyeballExchange.Kind.ONLINE && offline != null) {
            throw InputText.invalid("线上登记不能包含线下交换资料，创建后不能转换类型");
        }
        if (kind == EyeballExchange.Kind.OFFLINE) {
            if (offline == null) { throw InputText.invalid("线下交换资料不能为空，创建后不能转换类型"); }
            if (normalizedSource != null) { throw InputText.invalid("线下登记请将说明填写在独立备注中"); }
            offline = new EyeballExchange.Offline(InputText.required(offline.occasion(), "交换场合名称", 500),
                offline.ownGiving() == null ? EyeballExchange.Giving.UNKNOWN : offline.ownGiving(),
                offline.partnerGiving() == null ? EyeballExchange.Giving.UNKNOWN : offline.partnerGiving(),
                InputText.optional(offline.note(), "线下登记备注", 2000));
        }
        return new Data(normalizedSource, EyeballFields.validate(fields), offline, activityId);
    }

    private static List<AuditEvent.Change> changes(Data before, Data after) {
        String[] names = {"source", "fields.stationCallsign", "fields.call", "fields.exchangeDate",
            "fields.exchangeTime", "fields.location", "fields.message", "fields.myCity", "fields.myCityIntl",
            "activity.id", "fields.callSubject"};
        var old = before == null ? new String[names.length] : before.auditValues();
        var next = after.auditValues();
        var result = new ArrayList<AuditEvent.Change>();
        for (int index = 0; index < names.length; index++) {
            if (!Objects.equals(old[index], next[index])) {
                result.add(new AuditEvent.Change(names[index], old[index], next[index]));
            }
        }
        if (before == null) {
            result.add(new AuditEvent.Change("kind", null, after.offline() == null ? "ONLINE" : "OFFLINE"));
        }
        var previous = before == null ? null : before.offline();
        var current = after.offline();
        addChange(result, "offline.occasion", previous == null ? null : previous.occasion(),
            current == null ? null : current.occasion());
        addChange(result, "offline.ownGiving", previous == null ? null : previous.ownGiving().name(),
            current == null ? null : current.ownGiving().name());
        addChange(result, "offline.partnerGiving", previous == null ? null : previous.partnerGiving().name(),
            current == null ? null : current.partnerGiving().name());
        addChange(result, "offline.note", previous == null ? null : previous.note(),
            current == null ? null : current.note());
        return result;
    }

    private static void addChange(List<AuditEvent.Change> changes, String field, String before, String after) {
        if (!Objects.equals(before, after)) { changes.add(new AuditEvent.Change(field, before, after)); }
    }

    private record Data(String source, EyeballFields fields, EyeballExchange.Offline offline, String activityId) {
        static Data from(EyeballExchange value) {
            return new Data(value.getSpec().source(), value.getSpec().fields(), value.getOffline(),
                value.getActivity() == null ? null : value.getActivity().id());
        }
        String[] auditValues() {
            return new String[] {source, fields.stationCallsign(), fields.call(), fields.exchangeDate(),
                fields.exchangeTime(), fields.location(), fields.message(), fields.myCity(), fields.myCityIntl(),
                activityId, fields.callSubject()};
        }
        String[] publishedValues() {
            return new String[] {source, fields.stationCallsign(), fields.call(), fields.exchangeDate(),
                fields.exchangeTime(), fields.location(), fields.message()};
        }
        String digest() {
            // Preserve published online and offline command identities for input with no new data.
            var parts = new ArrayList<>(java.util.Arrays.asList(publishedValues()));
            if (offline != null) {
                parts.add("offline-v1");
                parts.add(offline.occasion());
                parts.add(offline.ownGiving().name());
                parts.add(offline.partnerGiving().name());
                parts.add(offline.note());
            }
            if (activityId != null || fields.myCity() != null || fields.myCityIntl() != null) {
                parts.add("activity-and-qth-v1");
                parts.add(activityId);
                parts.add(fields.myCity());
                parts.add(fields.myCityIntl());
            }
            if (fields.callSubject() != null) {
                parts.add("counterpart-subject-v1");
                parts.add(fields.callSubject());
            }
            return RequestIdentity.digest(parts.toArray(String[]::new));
        }
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
