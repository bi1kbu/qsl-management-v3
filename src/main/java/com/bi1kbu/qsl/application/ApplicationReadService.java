package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.api.TableOrder;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

/** Staff-only application reads; the progress-link boundary is separate. */
@Component
public class ApplicationReadService {
    private final ReactiveExtensionClient client;
    private final ApplicationOperations operations;
    private final CallsignService callsigns;
    private final AuditWriter audit;

    public ApplicationReadService(ReactiveExtensionClient client, ApplicationOperations operations,
                                  CallsignService callsigns, AuditWriter audit) {
        this.client = client;
        this.operations = operations;
        this.callsigns = callsigns;
        this.audit = audit;
    }

    public Mono<ApplicationReadModels.Page> list(Actor actor, String callsignId, int page, int size,
                                                 CardApplication.Kind kind, CardApplication.State state,
                                                 String call) {
        return list(actor, callsignId, page, size, kind, state, call, null);
    }

    public Mono<ApplicationReadModels.Page> list(Actor actor, String callsignId, int page, int size,
                                                 CardApplication.Kind kind, CardApplication.State state,
                                                 String call, String order) {
        return operations.run(() -> {
            String scope = InputText.required(callsignId, "实例编号", 128);
            return requireReadable(actor, scope).flatMap(instance -> {
                if (page < 1 || size < 1 || size > 100) {
                    throw InputText.invalid("每页条数须为1–100，页码须大于0");
                }
                var options = ListOptions.builder().andQuery(equal("spec.callsignId", scope));
                if (kind != null) { options.andQuery(equal("spec.kind", kind.name())); }
                if (state != null) { options.andQuery(equal("state", state.name())); }
                String normalizedCall = CallsignSubject.query(InputText.optional(call, "对方呼号", 64));
                if (normalizedCall != null) {
                    options.andQuery(equal("callSubject", normalizedCall));
                }
                return client.listBy(CardApplication.class, options.build(), PageRequestImpl.of(page, size,
                        TableOrder.by("spec.submittedAt", TableOrder.direction(order))))
                    .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        "申请列表查询未返回结果")))
                    .map(result -> new ApplicationReadModels.Page(result.getItems().stream()
                        .map(ApplicationReadModels.Summary::from).toList(), page, size, result.getTotal()));
            });
        });
    }

    public Mono<ApplicationReadModels.Detail> get(Actor actor, String callsignId, String applicationId) {
        return operations.run(() -> {
            String scope = InputText.required(callsignId, "实例编号", 128);
            return requireReadable(actor, scope).then(Mono.defer(() ->
                client.fetch(CardApplication.class, InputText.required(applicationId, "申请编号", 128))
                    .filter(value -> scope.equals(value.getSpec().callsignId()))
                    .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "本实例中不存在此申请")))))
                .flatMap(value -> audit.append(new AuditEvent(value.getMetadata().getName() + ":read:" + UUID.randomUUID(),
                        Instant.now(), actor.username(), scope, "CardApplication", value.getMetadata().getName(),
                        "READ_CONTENT", List.of()))
                    .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        "读取审计保存失败，本次未返回申请详情", error))
                    .then(Mono.fromSupplier(() -> ApplicationReadModels.Detail.from(value))));
        });
    }

    private Mono<CallsignInstance> requireReadable(Actor actor, String scope) {
        return callsigns.requireAccessible(actor, scope).flatMap(instance -> callsigns.permissions(actor, instance)
            // Current permissions retain blocked-instance reading only for the superuser.
            .flatMap(permissions -> permissions.p03Operate()
                || (instance.getSpec().blocked() && permissions.readAudit())
                ? Mono.just(instance) : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "读取申请资料须有P03操作权限；封锁实例仅超管可查看"))));
    }
}
