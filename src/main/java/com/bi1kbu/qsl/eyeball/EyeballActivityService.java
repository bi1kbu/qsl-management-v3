package com.bi1kbu.qsl.eyeball;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.IntegerInput;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.eyeball.EyeballActivity.Defaults;
import com.bi1kbu.qsl.eyeball.EyeballActivity.Snapshot;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.annotation.JsonDeserialize;

@Component
public class EyeballActivityService {
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final CardOperations operations;
    private final AuditWriter audit;

    public EyeballActivityService(ReactiveExtensionClient client, CallsignService callsigns,
                                  CardOperations operations, AuditWriter audit) {
        this.client = client;
        this.callsigns = callsigns;
        this.operations = operations;
        this.audit = audit;
    }

    public record Create(String requestId, String name, Defaults defaults) { }
    public record Edit(@JsonDeserialize(using = IntegerInput.class) Long version, String name, Defaults defaults) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record View(String id, String name, Defaults defaults, Long version, boolean builtIn,
                       boolean auditPending) {
        static View custom(EyeballActivity value) {
            var spec = value.getSpec();
            return new View(value.getMetadata().getName(), spec.name(), spec.defaults(),
                value.getMetadata().getVersion(), false, value.getPendingAudit() != null);
        }

        static View builtIn(Snapshot snapshot, Defaults defaults) {
            return new View(snapshot.id(), snapshot.name(), defaults, null, true, false);
        }
    }

    public Mono<List<View>> list(Actor actor, String callsignId) {
        return operations.run(() -> callsigns.requireAccessible(actor, callsignId).flatMap(instance -> {
            var options = ListOptions.builder().andQuery(equal("spec.callsignId", callsignId)).build();
            return Flux.concat(Flux.fromIterable(builtIns(callsignId)),
                    client.listAll(EyeballActivity.class, options, Sort.by("metadata.name")).map(View::custom))
                .collectList();
        }));
    }

    public Mono<View> create(Actor actor, String callsignId, Create input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .flatMap(instance -> {
                var spec = spec(callsignId, input.name(), input.defaults());
                String digest = RequestIdentity.digest(values(spec));
                String id = RequestIdentity.name("eyeball-activity", callsignId + ":" + actor.username(),
                    input.requestId());
                return client.fetch(EyeballActivity.class, id).flatMap(value -> {
                    if (!value.getSpec().callsignId().equals(callsignId)
                        || !digest.equals(value.getCreationDigest())) {
                        return Mono.error(conflict("请求编号已用于其他换卡活动内容，请重新发起"));
                    }
                    return value.getPendingAudit() != null && value.getPendingAudit().action().equals("CREATE")
                        ? finishAudit(value) : Mono.just(value);
                }).switchIfEmpty(Mono.defer(() -> {
                    var value = new EyeballActivity();
                    value.setMetadata(RequestIdentity.metadata(id));
                    value.setSpec(spec);
                    value.setCreationDigest(digest);
                    return save(actor, value, null, "CREATE", "create");
                })).map(View::custom);
            }));
    }

    public Mono<View> edit(Actor actor, String callsignId, String id, Edit input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .then(Mono.defer(() -> writable(callsignId, id))).flatMap(value -> {
                if (input.version() == null || input.version() < 0) {
                    throw InputText.invalid("须提供当前换卡活动版本");
                }
                if (value.getPendingAudit() != null) { throw conflict("换卡活动尚有审计待补记，请先补记"); }
                if (!input.version().equals(value.getMetadata().getVersion())) {
                    throw conflict("换卡活动已修改，请重新读取后操作");
                }
                var before = value.getSpec();
                var after = spec(callsignId, input.name(), input.defaults());
                if (before.equals(after)) { return Mono.just(value); }
                value.setSpec(after);
                return save(actor, value, before, "UPDATE", "edit:" + UUID.randomUUID());
            }).map(View::custom));
    }

    public Mono<View> retryAudit(Actor actor, String callsignId, String id) {
        return operations.run(() -> callsigns.requireAuditRecovery(actor, callsignId, PermissionNode.P03)
            .then(Mono.defer(() -> writable(callsignId, id))).flatMap(this::finishAudit).map(View::custom));
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record DateMatch(String date, Snapshot activity, List<Snapshot> candidates) { }

    /** The caller owns CardOperations and has checked current card permissions. */
    public Mono<DateMatch> matchDateWithinOperations(String callsignId, String date) {
        String checked = EyeballFields.validatedDate(InputText.required(date, "交换日期", 10));
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", callsignId)).build();
        return client.listAll(EyeballActivity.class, options, Sort.by("metadata.name"))
            .filter(value -> callsignId.equals(value.getSpec().callsignId()))
            .filter(value -> value.getSpec().defaults() != null
                && checked.equals(value.getSpec().defaults().exchangeDate()))
            .map(value -> {
                if (value.getPendingAudit() != null) { throw conflict("匹配的换卡活动尚有审计待补记，请先补记"); }
                return value.snapshot();
            }).collectList().map(matches -> new DateMatch(checked,
                matches.isEmpty() ? EyeballActivity.defaultSnapshot(callsignId)
                    : matches.size() == 1 ? matches.getFirst() : null, matches));
    }

    /** Auto selection is resolved again at submission, including UTC midnight boundaries. */
    public Mono<Snapshot> selectForIssuanceWithinOperations(String callsignId, String id, String date) {
        String activityId = InputText.optional(id, "换卡活动ID", 100);
        if (activityId != null) { return requireSnapshot(callsignId, activityId); }
        return matchDateWithinOperations(callsignId, date).map(match -> {
            if (match.activity() == null) {
                throw conflict("此日期匹配多个换卡活动，请手动选择活动后提交："
                    + String.join("、", match.candidates().stream().map(Snapshot::name).toList()));
            }
            return match.activity();
        });
    }

    /** The caller has already checked access and holds CardOperations. */
    Mono<Snapshot> requireSnapshot(String callsignId, String id) {
        return Mono.defer(() -> {
            String activityId = InputText.required(id, "换卡活动ID", 100);
            var builtIn = builtIns(callsignId).stream().filter(value -> value.id().equals(activityId)).findFirst();
            if (builtIn.isPresent()) {
                return Mono.just(new Snapshot(activityId, builtIn.get().name()));
            }
            return fetch(callsignId, activityId).map(value -> {
                if (value.getPendingAudit() != null) {
                    throw conflict("换卡活动尚有审计待补记，请先补记");
                }
                return value.snapshot();
            });
        });
    }

    private static List<View> builtIns(String callsignId) {
        return List.of(View.builtIn(EyeballActivity.defaultSnapshot(callsignId), EyeballActivity.EMPTY_DEFAULTS),
            View.builtIn(EyeballActivity.onlineSnapshot(callsignId), EyeballActivity.ONLINE_DEFAULTS));
    }

    private Mono<EyeballActivity> writable(String callsignId, String id) {
        if (builtIns(callsignId).stream().anyMatch(value -> value.id().equals(id))) {
            return Mono.error(conflict("内置换卡活动不可编辑"));
        }
        return fetch(callsignId, id);
    }

    private Mono<EyeballActivity> fetch(String callsignId, String id) {
        return client.fetch(EyeballActivity.class, id)
            .filter(value -> value.getSpec().callsignId().equals(callsignId))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "本实例中不存在此换卡活动")));
    }

    private Mono<EyeballActivity> save(Actor actor, EyeballActivity value, EyeballActivity.Spec before,
                                      String action, String command) {
        String id = value.getMetadata().getName();
        value.setPendingAudit(new AuditEvent(id + ":" + command, Instant.now(), actor.username(),
            value.getSpec().callsignId(), "EyeballActivity", id, action, changes(before, value.getSpec())));
        return operations.write(before == null ? client.create(value) : client.update(value))
            .flatMap(this::finishAudit);
    }

    private Mono<EyeballActivity> finishAudit(EyeballActivity value) {
        var pending = value.getPendingAudit();
        if (pending == null) { return Mono.just(value); }
        return audit.append(pending).then(Mono.defer(() -> {
            value.setPendingAudit(null);
            return operations.write(client.update(value));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "换卡活动已保存，审计追加或确认失败。请刷新换卡活动列表并补记", error));
    }

    private static EyeballActivity.Spec spec(String callsignId, String name, Defaults defaults) {
        String title = InputText.required(name, "换卡活动名称", 500);
        if (builtIns(callsignId).stream().anyMatch(value -> value.name().equals(title))) {
            throw InputText.invalid("请使用与内置换卡活动不同的名称");
        }
        var input = defaults == null ? EyeballActivity.EMPTY_DEFAULTS : defaults;
        return new EyeballActivity.Spec(callsignId, title, new Defaults(
            EyeballFields.validatedDate(InputText.optional(input.exchangeDate(), "默认交换日期", 10)),
            EyeballFields.validatedTime(InputText.optional(input.exchangeTime(), "默认UTC交换时间", 8)),
            InputText.optional(input.myCity(), "默认我方 QTH（中文）", 500),
            InputText.optional(input.myCityIntl(), "默认我方 QTH（英文）", 500),
            InputText.optional(input.message(), "默认卡面留言", 2000)));
    }

    private static String[] values(EyeballActivity.Spec spec) {
        var values = spec.defaults();
        return new String[] {spec.name(), values.exchangeDate(), values.exchangeTime(), values.myCity(),
            values.myCityIntl(), values.message()};
    }

    private static List<AuditEvent.Change> changes(EyeballActivity.Spec before, EyeballActivity.Spec after) {
        String[] fields = {"name", "defaults.exchangeDate", "defaults.exchangeTime", "defaults.myCity",
            "defaults.myCityIntl", "defaults.message"};
        var previous = before == null ? new String[fields.length] : values(before);
        var next = values(after);
        var result = new ArrayList<AuditEvent.Change>();
        for (int index = 0; index < fields.length; index++) {
            if (!Objects.equals(previous[index], next[index])) {
                result.add(new AuditEvent.Change(fields[index], previous[index], next[index]));
            }
        }
        return result;
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
