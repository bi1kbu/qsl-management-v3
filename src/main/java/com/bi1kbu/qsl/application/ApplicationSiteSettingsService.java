package com.bi1kbu.qsl.application;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.IntegerInput;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.annotation.JsonDeserialize;

@Component
public class ApplicationSiteSettingsService {
    private final ReactiveExtensionClient client;
    private final AccessControl access;
    private final ApplicationOperations operations;
    private final AuditWriter audit;

    public ApplicationSiteSettingsService(ReactiveExtensionClient client, AccessControl access,
                                           ApplicationOperations operations, AuditWriter audit) {
        this.client = client;
        this.access = access;
        this.operations = operations;
        this.audit = audit;
    }

    public record Edit(@JsonDeserialize(using = IntegerInput.class) Long version, String defaultCallsignId) { }
    public record View(long version, String defaultCallsignId, String effectiveCallsignId,
                       boolean automatic, boolean auditPending) { }
    public record GridMapEdit(@JsonDeserialize(using = IntegerInput.class) Long version, Boolean showCallsigns) { }
    public record GridMapView(long version, boolean showCallsigns, boolean auditPending) { }

    public Mono<GridMapView> getGridMap(Actor actor) {
        return operations.run(() -> superuser(actor).then(Mono.defer(this::current)).map(this::gridMapView));
    }

    public Mono<GridMapView> saveGridMap(Actor actor, GridMapEdit input) {
        return operations.run(() -> superuser(actor).flatMap(currentActor -> Mono.defer(() -> {
            if (input == null || input.version() == null || input.version() < 0 || input.showCallsigns() == null) {
                throw InputText.invalid("须提供全站地图设置当前版本及是否显示对方呼号");
            }
            return current().flatMap(value -> {
                if (input.version() != version(value)) { throw conflict("全站设置已变化，请重新读取"); }
                if (value.getPendingAudit() != null) { throw conflict("全站设置审计待完成，请先完成补记"); }
                boolean previous = Boolean.TRUE.equals(value.getGridMapShowCallsigns());
                if (previous == input.showCallsigns()) { return Mono.just(value); }
                Instant at = Instant.now();
                value.setGridMapShowCallsigns(input.showCallsigns());
                value.setSpec(new ApplicationSiteSettings.Spec(value.getSpec().defaultCallsignId(), currentActor.username(), at));
                value.setPendingAudit(new AuditEvent(ApplicationSiteSettings.NAME + ":grid-map:" + UUID.randomUUID(),
                    at, currentActor.username(), null, "ApplicationSiteSettings", ApplicationSiteSettings.NAME,
                    "UPDATE", List.of(new AuditEvent.Change("gridMapShowCallsigns", Boolean.toString(previous),
                        input.showCallsigns().toString()))));
                return operations.write(value.getMetadata().getVersion() == null
                    ? client.create(value) : client.update(value)).flatMap(this::finishAudit);
            });
        })).map(this::gridMapView));
    }

    public Mono<GridMapView> retryGridMapAudit(Actor actor) {
        return operations.run(() -> superuser(actor).then(Mono.defer(this::current))
            .flatMap(this::finishAudit).map(this::gridMapView));
    }

    /** 调用方持有 ApplicationOperations；全站地图不需要默认呼号存在。 */
    public Mono<Boolean> gridMapShowsCallsignsWithinOperation() {
        return current().map(value -> {
            if (value.getPendingAudit() != null) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "全站设置审计待完成");
            }
            return Boolean.TRUE.equals(value.getGridMapShowCallsigns());
        });
    }

    private GridMapView gridMapView(ApplicationSiteSettings value) {
        return new GridMapView(version(value), Boolean.TRUE.equals(value.getGridMapShowCallsigns()),
            value.getPendingAudit() != null);
    }

    public Mono<View> get(Actor actor) {
        return operations.run(() -> superuser(actor).then(Mono.defer(this::current)).flatMap(this::view));
    }

    public Mono<View> save(Actor actor, Edit input) {
        return operations.run(() -> superuser(actor).flatMap(currentActor -> Mono.defer(() -> {
            if (input == null || input.version() == null || input.version() < 0) {
                throw InputText.invalid("请先读取全站申请设置的当前版本");
            }
            String target = InputText.required(input.defaultCallsignId(), "默认呼号实例编号", 128);
            return current().flatMap(value -> {
                if (input.version() != version(value)) { throw conflict("全站申请设置已变化，请重新读取"); }
                if (value.getPendingAudit() != null) { throw conflict("全站申请设置审计待补记，请先完成补记"); }
                return client.fetch(CallsignInstance.class, target)
                    .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "所选呼号实例不存在")))
                    .flatMap(instance -> {
                        String previous = value.getSpec().defaultCallsignId();
                        if (target.equals(previous)) { return Mono.just(value); }
                        Instant at = Instant.now();
                        value.setSpec(new ApplicationSiteSettings.Spec(target, currentActor.username(), at));
                        // Global audit scope follows ReferenceAudit and AuditRetention: no callsignId.
                        value.setPendingAudit(new AuditEvent(ApplicationSiteSettings.NAME + ":" + UUID.randomUUID(),
                            at, currentActor.username(), null, "ApplicationSiteSettings", ApplicationSiteSettings.NAME,
                            "UPDATE", List.of(new AuditEvent.Change("defaultCallsignId", previous, target))));
                        return operations.write(value.getMetadata().getVersion() == null
                            ? client.create(value) : client.update(value)).flatMap(this::finishAudit);
                    });
            });
        })).flatMap(this::view));
    }

    public Mono<View> retryAudit(Actor actor) {
        return operations.run(() -> superuser(actor).then(Mono.defer(this::current)).flatMap(this::finishAudit).flatMap(this::view));
    }

    /** Caller already holds ApplicationOperations. Opening the resolved instance remains a separate check. */
    public Mono<String> resolveWithinOperation(String explicitId) {
        return Mono.defer(() -> {
            if (explicitId != null && !explicitId.isBlank()) {
                if (explicitId.length() > 128) { throw InputText.invalid("呼号实例编号不能超过128个字符"); }
                return Mono.just(explicitId);
            }
            return current().flatMap(settings -> {
                if (settings.getPendingAudit() != null) { return Mono.error(unavailable()); }
                String selected = settings.getSpec().defaultCallsignId();
                return selected == null ? automatic().switchIfEmpty(Mono.error(unavailable())) : Mono.just(selected);
            });
        });
    }

    private Mono<Actor> superuser(Actor actor) {
        return access.actorFor(actor.username()).filter(Actor::superuser)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "仅超管可以管理全站设置")));
    }

    private Mono<ApplicationSiteSettings> current() {
        return client.fetch(ApplicationSiteSettings.class, ApplicationSiteSettings.NAME)
            .switchIfEmpty(Mono.fromSupplier(() -> {
                var value = new ApplicationSiteSettings();
                value.setMetadata(RequestIdentity.metadata(ApplicationSiteSettings.NAME));
                value.setSpec(new ApplicationSiteSettings.Spec(null, null, null));
                return value;
            }));
    }

    private Mono<String> automatic() {
        return client.listAll(CallsignInstance.class, ListOptions.builder()
                .andQuery(equal("createdBySuperuser", "true")).build(), Sort.unsorted())
            .map(instance -> {
                if (instance.getSpec().createdAt() == null) {
                    throw new IllegalStateException("实例缺少创建时刻，无法确定初始默认目标，请超管明确指定");
                }
                return instance;
            })
            .sort(Comparator.comparing((CallsignInstance value) -> value.getSpec().createdAt())
                .thenComparing(value -> value.getMetadata().getName()))
            .next().map(value -> value.getMetadata().getName());
    }

    private Mono<View> view(ApplicationSiteSettings value) {
        String selected = value.getSpec().defaultCallsignId();
        boolean pending = value.getPendingAudit() != null;
        if (selected != null) { return Mono.just(new View(version(value), selected, selected, false, pending)); }
        return automatic().map(id -> new View(version(value), null, id, true, pending))
            .defaultIfEmpty(new View(version(value), null, null, true, pending));
    }

    private Mono<ApplicationSiteSettings> finishAudit(ApplicationSiteSettings value) {
        if (value.getPendingAudit() == null) { return Mono.just(value); }
        return audit.append(value.getPendingAudit()).then(Mono.defer(() -> {
            value.setPendingAudit(null);
            return operations.write(client.update(value));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "全站设置已保存但审计待完成；请重新读取并补记，完成前相关公开入口暂不可用", error));
    }

    private static long version(ApplicationSiteSettings value) {
        return value.getMetadata().getVersion() == null ? 0 : value.getMetadata().getVersion();
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "默认呼号暂未开放申请");
    }
}
