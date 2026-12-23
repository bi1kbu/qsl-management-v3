package com.bi1kbu.qsl.printing;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignOperations;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.printing.PrintConfiguration.Kind;
import com.bi1kbu.qsl.printing.PrintConfiguration.Spec;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonRawValue;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
final class PrintConfigurationService {
    private final ReactiveExtensionClient client;
    private final CallsignOperations operations;
    private final PrintAccess access;
    private final CallsignService callsigns;
    private final AuditWriter audit;

    PrintConfigurationService(ReactiveExtensionClient client, CallsignOperations operations, PrintAccess access,
                              CallsignService callsigns, AuditWriter audit) {
        this.client = client;
        this.operations = operations;
        this.access = access;
        this.callsigns = callsigns;
        this.audit = audit;
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    record Summary(String id, String callsignId, long version, String name, int formatVersion,
                   String printerModel, double widthMm, double heightMm, String orientation, String paperSource,
                   String feedMode, Instant updatedAt, String updatedBy, boolean auditPending, boolean deleted,
                   @JsonInclude(JsonInclude.Include.NON_NULL) String templateRevision,
                   @JsonInclude(JsonInclude.Include.NON_NULL) PrintTemplateMetadata.BindingHints bindingHints) {
        static Summary of(PrintConfiguration item) {
            var spec = item.getSpec();
            var document = spec.document();
            var template = spec.kind() == Kind.TEMPLATE ? PrintTemplateMetadata.of(item) : null;
            return new Summary(item.getMetadata().getName(), spec.callsignId(), item.getMetadata().getVersion(),
                document.name(), document.formatVersion(), document.printerModel(), document.widthMm(),
                document.heightMm(), document.orientation(), document.paperSource(), document.feedMode(),
                spec.updatedAt(), spec.updatedBy(), item.getPendingAudit() != null, spec.deleted(),
                template == null ? null : template.templateRevision(), template == null ? null : template.bindingHints());
        }
    }

    record Listing(List<Summary> items, boolean canWrite, boolean canDelete) { }
    record Detail(Summary summary, @JsonRawValue String content) { }

    private record Context(Actor actor, ApiModels.Instance instance) {
        boolean canWrite() { return !instance.blocked(); }
        boolean canDelete() { return canWrite() && instance.permissions().p03Manage(); }
        String username() { return actor.username(); }

        void requireWrite() {
            if (!canWrite()) { throw forbidden("封锁实例不能修改打印配置"); }
        }

        void requireDelete() {
            if (!canDelete()) { throw forbidden("需要本实例 P03 管理权限才能删除打印配置"); }
        }
    }

    // 与实例授权调整在同一队列中执行，不能凭上传开始时的权限提交写入。
    private <T> Mono<T> inScope(String scope, Function<Context, Mono<T>> work) {
        return operations.run(() -> access.currentActor().flatMap(actor -> callsigns.cardContext(actor, scope)
            .flatMap(instance -> work.apply(new Context(actor, instance)))));
    }

    Mono<Listing> list(String scope, Kind kind) {
        return inScope(scope, context -> {
            var options = ListOptions.builder().andQuery(equal("spec.callsignId", scope)).build();
            return client.listAll(PrintConfiguration.class, options, Sort.by("metadata.name"))
                .filter(item -> belongs(item, scope, kind))
                .filter(item -> !item.getSpec().deleted() || item.getPendingAudit() != null && context.canDelete())
                .map(Summary::of)
                .sort(Comparator.comparing(Summary::updatedAt).reversed().thenComparing(Summary::id))
                .collectList().map(items -> new Listing(items, context.canWrite(), context.canDelete()));
        });
    }

    Mono<Detail> get(String scope, Kind kind, String id) {
        return inScope(scope, context -> find(scope, kind, id).flatMap(item -> {
            requireActive(item);
            var event = new AuditEvent(id + ":read:" + UUID.randomUUID(), Instant.now(), context.username(),
                scope, "PrintConfiguration", id, "READ", List.of());
            return audit.append(event)
                .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "打印配置读取未能记入操作记录，请稍后重试", error))
                .thenReturn(new Detail(Summary.of(item), item.getSpec().document().json()));
        }));
    }

    Mono<Summary> create(String scope, Kind kind, PrintUpload.Create input) {
        return inScope(scope, context -> {
            context.requireWrite();
            String id = RequestIdentity.name("print-config", scope + ":" + kind + ":" + context.username(),
                input.requestId());
            String digest = RequestIdentity.digest(input.document().json());
            return client.fetch(PrintConfiguration.class, id).flatMap(existing -> {
                if (!belongs(existing, scope, kind) || existing.getSpec().deleted()
                    || !digest.equals(existing.getCreationDigest())) {
                    return Mono.error(conflict("此请求编号已用于其他内容或记录已删除，请重新发起"));
                }
                return finishAudit(existing);
            }).switchIfEmpty(Mono.defer(() -> {
                var item = new PrintConfiguration();
                item.setMetadata(RequestIdentity.metadata(id));
                item.setCreationDigest(digest);
                Instant now = Instant.now();
                var spec = new Spec(scope, kind, input.document(), false, context.username(), now, context.username(), now);
                return requireAvailable(spec).then(Mono.defer(() -> save(item, spec, "CREATE")));
            })).map(Summary::of);
        });
    }

    private Mono<Void> requireAvailable(Spec spec) {
        String key = spec.calibrationKey();
        if (key == null) { return Mono.empty(); }
        var options = ListOptions.builder().andQuery(equal("spec.calibrationKey", key)).build();
        return client.listAll(PrintConfiguration.class, options, Sort.unsorted())
            .any(item -> key.equals(item.getSpec().calibrationKey()))
            .flatMap(duplicate -> duplicate ? Mono.error(conflict("该型号和纸型已有标定，请选择原记录更新")) : Mono.empty());
    }

    Mono<Summary> update(String scope, Kind kind, String id, PrintUpload.Update input) {
        return inScope(scope, context -> {
            context.requireWrite();
            return find(scope, kind, id).flatMap(item -> {
                requireActive(item);
                requireVersion(item, input.version());
                var previous = item.getSpec();
                var next = new Spec(scope, kind, input.document(), false, previous.createdBy(), previous.createdAt(),
                    context.username(), Instant.now());
                if (kind == Kind.CALIBRATION && !previous.calibrationKey().equals(next.calibrationKey())) {
                    throw conflict("型号、物理尺寸、方向、纸源或进纸方式不一致，请另行新增标定");
                }
                if (previous.document().equals(next.document())) { return Mono.just(item); }
                return save(item, next, "UPDATE");
            }).map(Summary::of);
        });
    }

    Mono<Summary> delete(String scope, Kind kind, String id, long version) {
        return inScope(scope, context -> {
            context.requireDelete();
            return find(scope, kind, id).flatMap(item -> {
                requireActive(item);
                requireVersion(item, version);
                var previous = item.getSpec();
                return save(item, new Spec(scope, kind, previous.document(), true, previous.createdBy(),
                    previous.createdAt(), context.username(), Instant.now()), "DELETE");
            }).map(Summary::of);
        });
    }

    Mono<Summary> retry(String scope, Kind kind, String id, long version) {
        return inScope(scope, context -> {
            context.requireWrite();
            return find(scope, kind, id).flatMap(item -> {
                if (item.getSpec().deleted()) { context.requireDelete(); }
                requireVersion(item, version);
                if (item.getPendingAudit() == null) { throw conflict("该记录无需补记审计"); }
                return finishAudit(item);
            }).map(Summary::of);
        });
    }

    private Mono<PrintConfiguration> save(PrintConfiguration item, Spec next, String action) {
        String id = item.getMetadata().getName();
        var previous = item.getSpec();
        item.setSpec(next);
        item.setPendingAudit(new AuditEvent(id + ":" + UUID.randomUUID(), next.updatedAt(), next.updatedBy(),
            next.callsignId(), "PrintConfiguration", id, action, List.of(
                new AuditEvent.Change("kind", previous == null ? null : previous.kind().name(), next.kind().name()),
                new AuditEvent.Change("contentDigest", previous == null ? null : RequestIdentity.digest(previous.document().json()),
                    next.deleted() ? null : RequestIdentity.digest(next.document().json())))));
        return operations.write(previous == null ? client.create(item) : client.update(item)).flatMap(this::finishAudit);
    }

    private Mono<PrintConfiguration> finishAudit(PrintConfiguration item) {
        if (item.getPendingAudit() == null) { return Mono.just(item); }
        return audit.append(item.getPendingAudit()).then(Mono.defer(() -> {
            item.setPendingAudit(null);
            return operations.write(client.update(item));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "打印配置已保存，审计追加或确认失败。请刷新列表并补记，勿重复提交", error));
    }

    private Mono<PrintConfiguration> find(String scope, Kind kind, String id) {
        return client.fetch(PrintConfiguration.class, id).filter(item -> belongs(item, scope, kind))
            .switchIfEmpty(Mono.error(missing()));
    }

    private static boolean belongs(PrintConfiguration item, String scope, Kind kind) {
        return scope.equals(item.getSpec().callsignId()) && item.getSpec().kind() == kind;
    }

    private static void requireActive(PrintConfiguration item) {
        if (item.getSpec().deleted()) { throw missing(); }
        if (item.getPendingAudit() != null) { throw conflict("打印配置尚有待补审计，请先补记"); }
    }

    private static void requireVersion(PrintConfiguration item, long version) {
        if (version != item.getMetadata().getVersion()) { throw conflict("打印配置已变更，请刷新并重新核对"); }
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到本实例的打印配置");
    }

    private static ResponseStatusException forbidden(String reason) {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, reason);
    }

    private static ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }
}
