package com.bi1kbu.qsl.reference;

import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Component
public class ReferenceAudit {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> VALUES = new TypeReference<>() { };
    private final ReactiveExtensionClient client;
    private final ReferenceOperations operations;
    private final AuditWriter audit;

    public ReferenceAudit(ReactiveExtensionClient client, ReferenceOperations operations, AuditWriter audit) {
        this.client = client;
        this.operations = operations;
        this.audit = audit;
    }

    public AuditEvent event(String resource, String id, String command, String actor, Instant at,
                            String action, Object before, Object after) {
        return new AuditEvent(id + ":" + command, at, actor, null, resource, id, action, changes(before, after));
    }

    private static List<AuditEvent.Change> changes(Object before, Object after) {
        Map<String, Object> previous = before == null ? Map.of() : JSON.convertValue(before, VALUES);
        Map<String, Object> next = JSON.convertValue(after, VALUES);
        var changes = new ArrayList<AuditEvent.Change>();
        next.forEach((name, value) -> {
            if (!Objects.equals(previous.get(name), value)) {
                changes.add(new AuditEvent.Change(name,
                    previous.get(name) == null ? null : JSON.writeValueAsString(previous.get(name)),
                    value == null ? null : JSON.writeValueAsString(value)));
            }
        });
        return changes;
    }

    public Mono<EquipmentModel> finish(EquipmentModel value) {
        if (value.getPendingAudit() == null) { return Mono.just(value); }
        return audit.append(value.getPendingAudit()).then(Mono.defer(() -> {
            value.setPendingAudit(null);
            return operations.write(client.update(value));
        })).onErrorMap(error -> incomplete(error));
    }

    public Mono<SharedProfile> finish(SharedProfile value) {
        if (value.getPendingAudit() == null) { return Mono.just(value); }
        return audit.append(value.getPendingAudit()).then(Mono.defer(() -> {
            value.setPendingAudit(null);
            return operations.write(client.update(value));
        })).onErrorMap(error -> incomplete(error));
    }

    public Mono<EquipmentBrand> finish(EquipmentBrand value) {
        if (value.getPendingAudit() == null) { return Mono.just(value); }
        return audit.append(value.getPendingAudit()).then(Mono.defer(() -> {
            value.setPendingAudit(null);
            return operations.write(client.update(value));
        })).onErrorMap(ReferenceAudit::incomplete);
    }

    public Mono<Bureau> finish(Bureau value) {
        if (value.getPendingAudit() == null) { return Mono.just(value); }
        return audit.append(value.getPendingAudit()).then(Mono.defer(() -> {
            value.setPendingAudit(null);
            return operations.write(client.update(value));
        })).onErrorMap(error -> incomplete(error));
    }

    public static void editable(Long version, Long actual, AuditEvent pending) {
        if (version == null || version < 0) {
            throw com.bi1kbu.qsl.api.InputText.invalid("须提供当前资料版本");
        }
        if (pending != null) { throw conflict("资料尚有审计待补记，请先补记"); }
        if (!version.equals(actual)) { throw conflict("资料已修改，请重新读取后操作"); }
    }

    public static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    private static ResponseStatusException incomplete(Throwable error) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "共享资料已保存，审计追加或确认失败；请查询当前记录并补记，勿重复新建", error);
    }
}
