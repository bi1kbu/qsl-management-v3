package com.bi1kbu.qsl.callsign;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.IntegerInput;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.annotation.JsonDeserialize;

/** 实例地图设置与基本资料共用版本和审计，缺省公开不会在读取时创建数据。 */
@Component
public class GridMapSettingsService {
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final CallsignOperations operations;

    public GridMapSettingsService(ReactiveExtensionClient client, CallsignService callsigns,
                                  CallsignOperations operations) {
        this.client = client;
        this.callsigns = callsigns;
        this.operations = operations;
    }

    public record Edit(@JsonDeserialize(using = IntegerInput.class) Long version, Boolean enabled) { }
    public record View(long version, boolean enabled, boolean canManage, boolean auditPending) { }

    public Mono<View> get(Actor actor, String id) {
        return operations.run(() -> callsigns.requireAccessible(actor, id).flatMap(value -> view(actor, value)));
    }

    public Mono<View> save(Actor actor, String id, Edit input) {
        return operations.run(() -> callsigns.requireManagement(actor, id, PermissionNode.P01).flatMap(value -> {
            if (input == null || input.version() == null || input.version() < 0 || input.enabled() == null) {
                throw InputText.invalid("须提供地图设置当前版本和是否公开");
            }
            if (!input.version().equals(value.getMetadata().getVersion())) {
                throw conflict("呼号资料已修改，请重新读取地图设置");
            }
            if (value.getPendingAudit() != null) { throw conflict("呼号资料审计待补记，请先完成补记"); }
            boolean previous = enabled(value);
            if (previous == input.enabled()) { return Mono.just(value); }
            value.setGridMapEnabled(input.enabled());
            value.setPendingAudit(new AuditEvent(id + ":grid-map:" + UUID.randomUUID(), Instant.now(),
                actor.username(), id, "CallsignInstance", id, "UPDATE",
                List.of(new AuditEvent.Change("gridMapEnabled", Boolean.toString(previous), input.enabled().toString()))));
            return operations.write(client.update(value)).flatMap(callsigns::savePendingAudit);
        }).flatMap(value -> view(actor, value)));
    }

    public Mono<View> retryAudit(Actor actor, String id) {
        return operations.run(() -> callsigns.requireManagement(actor, id, PermissionNode.P01)
            .flatMap(callsigns::savePendingAudit).flatMap(value -> view(actor, value)));
    }

    public static boolean enabled(CallsignInstance value) { return !Boolean.FALSE.equals(value.getGridMapEnabled()); }

    private Mono<View> view(Actor actor, CallsignInstance value) {
        return callsigns.permissions(actor, value).map(permission -> new View(value.getMetadata().getVersion(),
            enabled(value), permission.p01Manage(), value.getPendingAudit() != null));
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
