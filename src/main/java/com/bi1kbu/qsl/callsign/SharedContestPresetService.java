package com.bi1kbu.qsl.callsign;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.IntegerInput;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.security.AccessControl;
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
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.json.JsonMapper;

@Component
public class SharedContestPresetService {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ReactiveExtensionClient client;
    private final CallsignOperations operations;
    private final ActivityService activities;
    private final AccessControl access;
    private final AuditWriter audit;

    public SharedContestPresetService(ReactiveExtensionClient client, CallsignOperations operations,
                                      ActivityService activities, AccessControl access, AuditWriter audit) {
        this.client = client;
        this.operations = operations;
        this.activities = activities;
        this.access = access;
        this.audit = audit;
    }

    public record Input(String requestId, @JsonDeserialize(using = IntegerInput.class) Long version,
                        String name, ContestPreset preset, boolean archived) { }

    public record View(String id, long version, String name, ContestPreset preset, boolean archived, boolean auditPending) {
        static View of(SharedContestPreset item) {
            var spec = item.getSpec();
            return new View(item.getMetadata().getName(), item.getMetadata().getVersion(), spec.name(), spec.preset(),
                spec.archived(), item.getPendingAudit() != null);
        }
    }

    public record Page(List<View> items, int page, int size, long total) { }

    public Mono<Page> list(Actor actor, int page, int size) {
        return operations.run(() -> requireAdmin(actor).then(Mono.defer(() -> page(page, size, true))));
    }

    public Mono<Page> listForActivity(Actor actor, String callsignId, int page, int size) {
        return operations.run(() -> activities.requireContestManager(actor, callsignId)
            .then(Mono.defer(() -> page(page, size, false))));
    }

    private Mono<Page> page(int page, int size, boolean administration) {
        if (page < 1 || size < 1 || size > 100) throw InputText.invalid("页码须大于 0，每页条数须为 1–100");
        var options = ListOptions.builder();
        if (!administration) options.andQuery(equal("available", "true"));
        return client.listBy(SharedContestPreset.class, options.build(), PageRequestImpl.of(page, size,
            Sort.by(Sort.Order.asc("spec.name"), Sort.Order.asc("metadata.name"))))
            .map(result -> new Page(result.getItems().stream().map(View::of).toList(), page, size, result.getTotal()));
    }

    public Mono<View> create(Actor actor, Input input) {
        return operations.run(() -> requireAdmin(actor).then(Mono.defer(() -> {
            var data = data(input);
            String id = RequestIdentity.name("contest-preset", actor.username(), input.requestId());
            String digest = RequestIdentity.digest(data.name(), JSON.writeValueAsString(data.preset()), Boolean.toString(data.archived()));
            return client.fetch(SharedContestPreset.class, id).flatMap(item -> {
                if (!actor.username().equals(item.getSpec().createdBy()) || !digest.equals(item.getCreationDigest())) {
                    return Mono.error(conflict("请求编号已用于其他预设内容，请重新发起"));
                }
                return item.getPendingAudit() != null && "CREATE".equals(item.getPendingAudit().action())
                    ? finishAudit(item) : Mono.just(item);
            }).switchIfEmpty(Mono.defer(() -> {
                var item = new SharedContestPreset();
                item.setMetadata(RequestIdentity.metadata(id));
                item.setCreationDigest(digest);
                return save(actor, item, data, "CREATE", "create");
            })).map(View::of);
        })));
    }

    public Mono<View> edit(Actor actor, String id, Input input) {
        return operations.run(() -> requireAdmin(actor).then(Mono.defer(() -> require(id).flatMap(item -> {
            if (input.version() == null || input.version() < 0) throw InputText.invalid("须提供预设的当前版本");
            if (!input.version().equals(item.getMetadata().getVersion())) throw conflict("预设已修改，请重新读取后操作");
            if (item.getPendingAudit() != null) throw conflict("预设尚有审计待补记，请先补记");
            var data = data(input);
            if (data.equals(Data.from(item.getSpec()))) return Mono.just(item);
            return save(actor, item, data, "MANUAL_UPDATE", "edit:" + UUID.randomUUID());
        }).map(View::of))));
    }

    public Mono<View> retryAudit(Actor actor, String id) {
        return operations.run(() -> requireAdmin(actor).then(Mono.defer(() -> require(id)))
            .flatMap(this::finishAudit).map(View::of));
    }

    private Mono<Void> requireAdmin(Actor actor) {
        return access.actorFor(actor.username()).filter(Actor::superuser).switchIfEmpty(Mono.error(forbidden())).then();
    }

    private Mono<SharedContestPreset> require(String id) {
        return client.fetch(SharedContestPreset.class, id).switchIfEmpty(Mono.error(
            new ResponseStatusException(HttpStatus.NOT_FOUND, "共享竞赛预设不存在")));
    }

    private Mono<SharedContestPreset> save(Actor actor, SharedContestPreset item, Data data, String action, String command) {
        var previous = item.getSpec();
        Instant now = Instant.now();
        item.setSpec(new SharedContestPreset.Spec(data.name(), data.preset(), data.archived(),
            previous == null ? actor.username() : previous.createdBy(), previous == null ? now : previous.createdAt(),
            actor.username(), now));
        var changes = new ArrayList<AuditEvent.Change>();
        change(changes, "name", previous == null ? null : previous.name(), data.name());
        change(changes, "preset", previous == null ? null : JSON.writeValueAsString(previous.preset()), JSON.writeValueAsString(data.preset()));
        change(changes, "archived", previous == null ? null : Boolean.toString(previous.archived()), Boolean.toString(data.archived()));
        String id = item.getMetadata().getName();
        item.setPendingAudit(new AuditEvent(id + ":" + command, now, actor.username(), null,
            "SharedContestPreset", id, action, changes));
        return operations.write(previous == null ? client.create(item) : client.update(item)).flatMap(this::finishAudit);
    }

    private Mono<SharedContestPreset> finishAudit(SharedContestPreset item) {
        if (item.getPendingAudit() == null) return Mono.just(item);
        return audit.append(item.getPendingAudit()).then(Mono.defer(() -> {
            item.setPendingAudit(null);
            return operations.write(client.update(item));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "共享竞赛预设已保存，审计待补记，请读取原记录后继续", error));
    }

    private static void change(List<AuditEvent.Change> changes, String field, String before, String after) {
        if (!Objects.equals(before, after)) changes.add(new AuditEvent.Change(field, before, after));
    }

    public static String available(SharedContestPreset item) {
        return Boolean.toString(!item.getSpec().archived() && item.getPendingAudit() == null);
    }

    private static Data data(Input input) {
        return new Data(InputText.required(input.name(), "共享预设名称", 120), ContestPreset.validated(input.preset()), input.archived());
    }

    private record Data(String name, ContestPreset preset, boolean archived) {
        static Data from(SharedContestPreset.Spec value) { return new Data(value.name(), value.preset(), value.archived()); }
    }

    private static ResponseStatusException forbidden() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "共享竞赛预设管理仅限超级管理员");
    }

    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
}
