package com.bi1kbu.qsl.callsign;

import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class ActivityService {
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final CallsignOperations operations;
    private final AuditWriter audit;

    public ActivityService(ReactiveExtensionClient client, CallsignService callsigns,
                           CallsignOperations operations, AuditWriter audit) {
        this.client = client;
        this.callsigns = callsigns;
        this.operations = operations;
        this.audit = audit;
    }

    public Mono<ActivityModels.Page> list(Actor actor, String callsignId, String query,
                                          boolean deleted, int page, int size) {
        return operations.run(() -> callsigns.requireAccessible(actor, callsignId).flatMap(instance -> {
            if (page < 1 || size < 1 || size > 100) {
                throw InputText.invalid("页码须大于0，每页条数须为1–100");
            }
            var options = ListOptions.builder().andQuery(equal("spec.callsignId", callsignId))
                .andQuery(equal("deleted", Boolean.toString(deleted)));
            String text = InputText.optional(query, "查询内容", 500);
            if (text != null) { options.andQuery(contains("search", text.toLowerCase(Locale.ROOT))); }
            return client.listBy(Activity.class, options.build(), PageRequestImpl.of(page, size,
                    Sort.by(Sort.Order.desc("metadata.creationTimestamp"), Sort.Order.asc("metadata.name"))))
                .map(result -> new ActivityModels.Page(result.getItems().stream()
                    .map(ActivityModels.View::from).toList(), page, size, result.getTotal()));
        }));
    }

    public Mono<ActivityModels.View> get(Actor actor, String callsignId, String id) {
        return operations.run(() -> callsigns.requireAccessible(actor, callsignId)
            .then(Mono.defer(() -> fetch(callsignId, id))).map(ActivityModels.View::from));
    }

    public Mono<ActivityModels.View> create(Actor actor, String callsignId, ActivityModels.Input input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P02)
            .flatMap(instance -> {
                var data = data(input);
                String id = RequestIdentity.name("activity", callsignId + ":" + actor.username(), input.requestId());
                return client.fetch(Activity.class, id).flatMap(value -> {
                    if (!value.getSpec().callsignId().equals(callsignId)
                        || !value.getSpec().createdBy().equals(actor.username())
                        || !data.digest().equals(value.getCreationDigest())) {
                        return Mono.error(conflict("请求编号已用于其他活动内容，请重新发起"));
                    }
                    // An old create only resumes its own audit, never a later edit's pending work.
                    return value.getPendingAudit() != null && "CREATE".equals(value.getPendingAudit().action())
                        ? finishAudit(value) : Mono.just(value);
                }).switchIfEmpty(Mono.defer(() -> {
                    Instant now = Instant.now();
                    var value = new Activity();
                    value.setMetadata(RequestIdentity.metadata(id));
                    value.setSpec(new Activity.Spec(callsignId, data.name(), false,
                        actor.username(), now, actor.username(), now));
                    value.setDetails(data.details(false));
                    value.setCreationDigest(data.digest());
                    return save(value, null, actor, now, "CREATE", "create");
                })).map(ActivityModels.View::from);
            }));
    }

    public Mono<ActivityModels.View> edit(Actor actor, String callsignId, String id, ActivityModels.Input input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P02)
            .then(Mono.defer(() -> fetch(callsignId, id))).flatMap(value -> {
                editable(value, input.version());
                if (value.details().deleted()) { throw conflict("活动已软删除，请先人工恢复后再编辑"); }
                var data = data(input);
                var before = Data.from(value);
                if (data.equals(before)) { return Mono.just(value); }
                Instant now = Instant.now();
                var s = value.getSpec();
                value.setSpec(new Activity.Spec(s.callsignId(), data.name(), s.defaultActivity(),
                    s.createdBy(), s.createdAt(), actor.username(), now));
                value.setDetails(data.details(false));
                return save(value, before, actor, now, "MANUAL_UPDATE", "edit:" + input.version());
            }).map(ActivityModels.View::from));
    }

    public Mono<ActivityModels.View> state(Actor actor, String callsignId, String id, ActivityModels.State input) {
        return operations.run(() -> callsigns.requireManagement(actor, callsignId, PermissionNode.P02)
            .then(Mono.defer(() -> fetch(callsignId, id))).flatMap(value -> {
                editable(value, input.version());
                if (value.getSpec().defaultActivity() && input.deleted()) {
                    throw conflict("默认活动不能软删除");
                }
                if (value.details().deleted() == input.deleted()) { return Mono.just(value); }
                Instant now = Instant.now();
                var s = value.getSpec();
                var before = Data.from(value);
                value.setSpec(new Activity.Spec(s.callsignId(), s.name(), s.defaultActivity(),
                    s.createdBy(), s.createdAt(), actor.username(), now));
                value.setDetails(before.details(input.deleted()));
                value.setPendingAudit(event(value, actor, now, input.deleted() ? "SOFT_DELETE" : "RESTORE",
                    "state:" + input.version(), List.of(new AuditEvent.Change("deleted",
                        Boolean.toString(!input.deleted()), Boolean.toString(input.deleted())))));
                return operations.write(client.update(value)).flatMap(this::finishAudit);
            }).map(ActivityModels.View::from));
    }

    public Mono<ActivityModels.View> retryAudit(Actor actor, String callsignId, String id) {
        return operations.run(() -> callsigns.requireAuditRecovery(actor, callsignId, PermissionNode.P02)
            .then(Mono.defer(() -> fetch(callsignId, id))).flatMap(this::finishAudit).map(ActivityModels.View::from));
    }

    /** Holds the instance queue through QSO creation so deletion cannot race the selection check. */
    public <T> Mono<T> useForQso(Actor actor, String callsignId, String activityId,
                                Function<Activity, Mono<T>> create) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P02)
            .flatMap(instance -> {
                String id = InputText.optional(activityId, "活动ID", 100);
                return fetch(callsignId, id == null ? instance.getSpec().defaultActivityId() : id)
                    .flatMap(value -> {
                        if (value.details().deleted()) { return Mono.error(conflict("所选活动已软删除，请重新选择")); }
                        if (value.getPendingAudit() != null) {
                            return Mono.error(conflict("所选活动尚有审计待补记，请先补记后再使用"));
                        }
                        return create.apply(value);
                    });
            }));
    }

    private Mono<Activity> fetch(String callsignId, String id) {
        return client.fetch(Activity.class, id).filter(value -> value.getSpec().callsignId().equals(callsignId))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本实例中不存在此活动")));
    }

    private Mono<Activity> save(Activity value, Data before, Actor actor, Instant now, String action, String command) {
        value.setPendingAudit(event(value, actor, now, action, command, changes(before, Data.from(value))));
        return operations.write(before == null ? client.create(value) : client.update(value)).flatMap(this::finishAudit);
    }

    private Mono<Activity> finishAudit(Activity value) {
        if (value.getPendingAudit() == null) { return Mono.just(value); }
        return audit.append(value.getPendingAudit()).then(Mono.defer(() -> {
            value.setPendingAudit(null);
            return operations.write(client.update(value));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "活动已保存，审计追加或确认失败；请查询当前活动并补记，勿重复新建", error));
    }

    private static AuditEvent event(Activity value, Actor actor, Instant now, String action,
                                    String command, List<AuditEvent.Change> changes) {
        String id = value.getMetadata().getName();
        return new AuditEvent(id + ":" + command, now, actor.username(), value.getSpec().callsignId(),
            "Activity", id, action, changes);
    }

    private static void editable(Activity value, Long version) {
        if (version == null || version < 0) { throw InputText.invalid("须提供当前活动版本"); }
        if (value.getPendingAudit() != null) { throw conflict("活动尚有审计待补记，请先补记"); }
        if (!version.equals(value.getMetadata().getVersion())) { throw conflict("活动已修改，请重新读取后操作"); }
    }

    public static String search(Activity value) {
        return (value.getSpec().name() + " " + Objects.requireNonNullElse(value.details().description(), ""))
            .toLowerCase(Locale.ROOT);
    }

    private static Data data(ActivityModels.Input input) {
        String name = InputText.required(input.name(), "活动名称", 200);
        String description = InputText.optional(input.description(), "活动说明", 2000);
        if (input.startsAt() != null && input.endsAt() != null && input.endsAt().isBefore(input.startsAt())) {
            throw InputText.invalid("活动结束时间不能早于开始时间");
        }
        String suffix = InputText.optional(input.callsignSuffix(), "活动呼号后缀", 63);
        if (suffix != null) {
            if (!suffix.matches("/?[A-Za-z0-9]+(/[A-Za-z0-9]+)*")) {
                throw InputText.invalid("后缀须为ASCII字母、数字及分隔斜杠，不能含空段");
            }
            suffix = suffix.toUpperCase(Locale.ROOT);
            if (!suffix.startsWith("/")) { suffix = "/" + suffix; }
        }
        var t = input.template() == null ? Activity.Template.empty() : input.template();
        String power = InputText.optional(t.txPwr(), "模板发射功率（W）", 32);
        if (power != null) {
            if (!power.matches("[0-9]+(\\.[0-9]+)?")) { throw InputText.invalid("模板发射功率须为非负W十进制数"); }
            power = new BigDecimal(power).stripTrailingZeros().toPlainString();
        }
        var template = new Activity.Template(InputText.optional(t.myRig(), "模板设备", 500),
            InputText.optional(t.myAntenna(), "模板天线", 500), InputText.optional(t.myFeedline(), "模板馈线", 500),
            power, InputText.optional(t.myCity(), "模板地点", 500), InputText.grid(t.myGridsquare(), "模板网格"));
        return new Data(name, description, input.startsAt(), input.endsAt(), suffix, template);
    }

    private static List<AuditEvent.Change> changes(Data before, Data after) {
        var changes = new ArrayList<AuditEvent.Change>();
        String[] names = {"name", "description", "startsAt", "endsAt", "callsignSuffix", "template.myRig",
            "template.myAntenna", "template.myFeedline", "template.txPwr", "template.myCity", "template.myGridsquare"};
        var old = before == null ? new String[names.length] : before.values();
        var next = after.values();
        for (int i = 0; i < names.length; i++) {
            if (!Objects.equals(old[i], next[i])) { changes.add(new AuditEvent.Change(names[i], old[i], next[i])); }
        }
        return changes;
    }

    private record Data(String name, String description, Instant startsAt, Instant endsAt,
                        String callsignSuffix, Activity.Template template) {
        static Data from(Activity value) {
            var d = value.details();
            return new Data(value.getSpec().name(), d.description(), d.startsAt(), d.endsAt(), d.callsignSuffix(),
                d.template() == null ? Activity.Template.empty() : d.template());
        }
        Activity.Details details(boolean deleted) {
            return new Activity.Details(description, startsAt, endsAt, callsignSuffix, template, deleted);
        }
        String[] values() {
            return new String[] {name, description, Objects.toString(startsAt, null), Objects.toString(endsAt, null),
                callsignSuffix, template.myRig(), template.myAntenna(), template.myFeedline(), template.txPwr(),
                template.myCity(), template.myGridsquare()};
        }
        String digest() { return RequestIdentity.digest(values()); }
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
