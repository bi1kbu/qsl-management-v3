package com.bi1kbu.qsl.printing;

import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.in;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignOperations;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.printing.PrintTemplateBinding.Spec;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
final class PrintTemplateBindingService {
    private final ReactiveExtensionClient client;
    private final CardOperations cards;
    private final CallsignOperations operations;
    private final PrintAccess access;
    private final CallsignService callsigns;
    private final AuditWriter audit;

    PrintTemplateBindingService(ReactiveExtensionClient client, CardOperations cards, CallsignOperations operations,
                                PrintAccess access, CallsignService callsigns, AuditWriter audit) {
        this.client = client;
        this.cards = cards;
        this.operations = operations;
        this.access = access;
        this.callsigns = callsigns;
        this.audit = audit;
    }

    record Target(String templateId, long templateVersion, String designLayoutKey) { }
    record Create(String requestId, String cardDesignId, Card.Type cardType, Target target) { }
    record Listing(boolean canManage, List<Summary> items) { }
    enum State {
        AUDIT_PENDING, DESIGN_UNAVAILABLE, TEMPLATE_UNAVAILABLE, DESIGN_CHANGED, TEMPLATE_CHANGED, READY, DELETED
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    record Summary(String id, String callsignId, String cardDesignId, Card.Type cardType,
                   String designLayoutKey, String templateId, Long templateVersion, String templateRevision,
                   long version, State state, boolean deleted, boolean auditPending, String updatedBy, Instant updatedAt) { }

    private record Context(String username, boolean canManage) {
        void requireManage() {
            if (!canManage) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "需要未封锁实例的 P03 管理权限才能修改套打关联");
            }
        }
    }

    // 沿用卡款可见范围。按卡片、实例的既有顺序串行复核卡款、模板和当前授权。
    private <T> Mono<T> inScope(String scope, Function<Context, Mono<T>> work) {
        return cards.run(() -> operations.run(() -> access.currentActor().flatMap(actor ->
            callsigns.get(actor, scope).flatMap(instance -> work.apply(new Context(actor.username(),
                !instance.blocked() && instance.permissions().p03Manage()))))));
    }

    Mono<Listing> list(String scope) {
        return inScope(scope, context -> {
            var options = ListOptions.builder().andQuery(equal("spec.callsignId", scope)).build();
            return client.listAll(PrintTemplateBinding.class, options, Sort.by("metadata.name"))
                .filter(binding -> scope.equals(binding.getSpec().callsignId()))
                .filter(binding -> !binding.getSpec().deleted() || binding.getPendingAudit() != null && context.canManage())
                .collectList().flatMap(items -> {
                    if (items.isEmpty()) { return Mono.just(new Listing(context.canManage(), List.of())); }
                    var designs = items.stream().map(item -> item.getSpec().cardDesignId()).collect(Collectors.toSet());
                    var templates = items.stream().map(item -> item.getSpec().templateId()).collect(Collectors.toSet());
                    return lookup(scope, designs, templates).map(targets ->
                        new Listing(context.canManage(), items.stream().map(targets::summary).toList()));
                });
        });
    }

    private record Template(long version, boolean deleted, boolean pending, PrintTemplateMetadata metadata) {
        static Template of(PrintConfiguration config) {
            return new Template(config.getMetadata().getVersion(), config.getSpec().deleted(),
                config.getPendingAudit() != null, PrintTemplateMetadata.of(config));
        }

        boolean supports(Card.Type type, CardDesign design) {
            var hints = metadata.bindingHints();
            return hints.supportedTypes().contains(type) && (type != Card.Type.QSL
                || hints.qsoCapacity() != null && hints.qsoCapacity() == design.getSpec().effectiveQsoCapacity());
        }
    }

    private record Targets(Map<String, CardDesign> designs, Map<String, Template> templates) {
        Summary summary(PrintTemplateBinding binding) {
            var spec = binding.getSpec();
            var design = designs.get(spec.cardDesignId());
            var template = templates.get(spec.templateId());
            var version = template == null || template.deleted() || template.pending() ? null : template.version();
            return new Summary(binding.getMetadata().getName(), spec.callsignId(), spec.cardDesignId(),
                spec.cardType(), spec.designLayoutKey(), spec.templateId(), version, spec.templateRevision(),
                binding.getMetadata().getVersion(), state(binding, design, template), spec.deleted(),
                binding.getPendingAudit() != null, spec.updatedBy(), spec.updatedAt());
        }

        private State state(PrintTemplateBinding binding, CardDesign design, Template template) {
            var spec = binding.getSpec();
            if (binding.getPendingAudit() != null) { return State.AUDIT_PENDING; }
            if (spec.deleted()) { return State.DELETED; }
            if (design != null && design.getPendingAudit() != null || template != null && template.pending()) {
                return State.AUDIT_PENDING;
            }
            if (design == null || design.getSpec().isDeleted() || !design.getSpec().isEnabled()
                || !design.getSpec().usages().allows(spec.cardType())) { return State.DESIGN_UNAVAILABLE; }
            if (template == null || template.deleted()) { return State.TEMPLATE_UNAVAILABLE; }
            if (!design.designLayoutKey().equals(spec.designLayoutKey())) { return State.DESIGN_CHANGED; }
            if (!template.metadata().templateRevision().equals(spec.templateRevision())
                || !template.supports(spec.cardType(), design)) { return State.TEMPLATE_CHANGED; }
            return State.READY;
        }

        String confirm(String designId, Card.Type type, Target target) {
            var design = designs.get(designId);
            var template = templates.get(target.templateId());
            if (design == null || design.getSpec().isDeleted() || template == null || template.deleted()) {
                throw missing();
            }
            if (design.getPendingAudit() != null || template.pending()) { throw conflict("请先补记卡款或模板审计"); }
            if (!design.getSpec().isEnabled() || !design.getSpec().usages().allows(type)) {
                throw conflict("卡款已停用或未开启此用途");
            }
            if (!design.designLayoutKey().equals(target.designLayoutKey()) || template.version() != target.templateVersion()) {
                throw conflict("卡款版式或模板已变更，请刷新后重新核对");
            }
            if (!template.supports(type, design)) {
                throw conflict("模板不支持该卡片用途，或模板与卡款的 QSO 容量不一致");
            }
            return template.metadata().templateRevision();
        }
    }

    private Mono<Targets> lookup(String scope, Set<String> designs, Set<String> templates) {
        var designOptions = ListOptions.builder().andQuery(equal("spec.callsignId", scope))
            .andQuery(in("metadata.name", designs)).build();
        var templateOptions = ListOptions.builder().andQuery(equal("spec.callsignId", scope))
            .andQuery(in("metadata.name", templates)).build();
        var byDesign = client.listAll(CardDesign.class, designOptions, Sort.unsorted())
            .filter(item -> scope.equals(item.getSpec().callsignId()) && designs.contains(item.getMetadata().getName()))
            .collectMap(item -> item.getMetadata().getName());
        var byTemplate = client.listAll(PrintConfiguration.class, templateOptions, Sort.unsorted())
            .filter(item -> scope.equals(item.getSpec().callsignId()) && templates.contains(item.getMetadata().getName())
                && item.getSpec().kind() == PrintConfiguration.Kind.TEMPLATE)
            .collectMap(item -> item.getMetadata().getName(), Template::of);
        return Mono.zip(byDesign, byTemplate, Targets::new);
    }

    private Mono<Summary> current(PrintTemplateBinding binding) {
        var spec = binding.getSpec();
        return lookup(spec.callsignId(), Set.of(spec.cardDesignId()), Set.of(spec.templateId()))
            .map(targets -> targets.summary(binding));
    }

    Mono<Summary> create(String scope, Create input) {
        return inScope(scope, context -> {
            context.requireManage();
            var target = input.target();
            String id = RequestIdentity.name("print-binding", scope + ":" + context.username(), input.requestId());
            String digest = RequestIdentity.digest(input.cardDesignId(), input.cardType().name(),
                target.designLayoutKey(), target.templateId(), Long.toString(target.templateVersion()));
            return client.fetch(PrintTemplateBinding.class, id).flatMap(existing -> {
                if (!scope.equals(existing.getSpec().callsignId()) || !digest.equals(existing.getCreationDigest())) {
                    return Mono.error(conflict("此请求编号已用于其他关联"));
                }
                // 重放只返回当前结果，不能复活已解除的关联或代为完成另一次写入的审计。
                return current(existing);
            }).switchIfEmpty(Mono.defer(() -> {
                var binding = new PrintTemplateBinding();
                binding.setMetadata(RequestIdentity.metadata(id));
                binding.setCreationDigest(digest);
                String key = PrintTemplateBinding.key(scope, input.cardDesignId(), input.cardType());
                var options = ListOptions.builder().andQuery(equal("activeKey", key)).build();
                return client.listAll(PrintTemplateBinding.class, options, Sort.unsorted())
                    .any(item -> key.equals(item.activeKey())).flatMap(duplicate -> duplicate
                        ? Mono.error(conflict("此卡款用途已有关联，请更新原关联或先补记解除审计"))
                        : confirm(binding, scope, context.username(), input.cardDesignId(), input.cardType(), target));
            }));
        });
    }

    Mono<Summary> update(String scope, String id, long version, Target target) {
        return inScope(scope, context -> {
            context.requireManage();
            return find(scope, id, version).flatMap(binding -> {
                var spec = binding.getSpec();
                requireActive(binding);
                return confirm(binding, scope, context.username(), spec.cardDesignId(), spec.cardType(), target);
            });
        });
    }

    private Mono<Summary> confirm(PrintTemplateBinding binding, String scope, String actor,
                                  String designId, Card.Type type, Target target) {
        return lookup(scope, Set.of(designId), Set.of(target.templateId())).flatMap(targets -> {
            var revision = targets.confirm(designId, type, target);
            var previous = binding.getSpec();
            Instant now = Instant.now();
            var next = new Spec(scope, designId, type, target.designLayoutKey(), target.templateId(), revision,
                previous == null ? actor : previous.createdBy(), previous == null ? now : previous.createdAt(),
                actor, now, false);
            String action = previous == null ? "CREATE"
                : previous.templateId().equals(next.templateId()) ? "CONFIRM" : "UPDATE";
            return save(binding, next, action).map(targets::summary);
        });
    }

    Mono<Summary> delete(String scope, String id, long version) {
        return inScope(scope, context -> {
            context.requireManage();
            return find(scope, id, version).flatMap(binding -> {
                requireActive(binding);
                var old = binding.getSpec();
                return save(binding, new Spec(scope, old.cardDesignId(), old.cardType(), old.designLayoutKey(),
                    old.templateId(), old.templateRevision(), old.createdBy(), old.createdAt(), context.username(),
                    Instant.now(), true), "DELETE").flatMap(this::current);
            });
        });
    }

    Mono<Summary> retry(String scope, String id, long version) {
        return inScope(scope, context -> {
            context.requireManage();
            return find(scope, id, version).flatMap(binding -> {
                if (binding.getPendingAudit() == null) { throw conflict("该关联无需补记审计"); }
                return finishAudit(binding).flatMap(this::current);
            });
        });
    }

    private Mono<PrintTemplateBinding> find(String scope, String id, long version) {
        return client.fetch(PrintTemplateBinding.class, id).filter(item -> scope.equals(item.getSpec().callsignId()))
            .switchIfEmpty(Mono.error(missing())).map(item -> {
                if (item.getMetadata().getVersion() != version) { throw conflict("关联已变更，请刷新并重新核对"); }
                return item;
            });
    }

    private static void requireActive(PrintTemplateBinding binding) {
        if (binding.getPendingAudit() != null) { throw conflict("关联尚有待补审计，请先补记"); }
        if (binding.getSpec().deleted()) { throw missing(); }
    }

    private Mono<PrintTemplateBinding> save(PrintTemplateBinding binding, Spec next, String action) {
        var previous = binding.getSpec();
        String id = binding.getMetadata().getName();
        binding.setSpec(next);
        binding.setPendingAudit(new AuditEvent(id + ":" + UUID.randomUUID(), next.updatedAt(), next.updatedBy(),
            next.callsignId(), "PrintTemplateBinding", id, action, List.of(
                change("cardDesignId", previous, next, Spec::cardDesignId),
                change("cardType", previous, next, spec -> spec.cardType().name()),
                change("designLayoutKey", previous, next, Spec::designLayoutKey),
                change("templateId", previous, next, Spec::templateId),
                change("templateRevision", previous, next, Spec::templateRevision))));
        return operations.write(previous == null ? client.create(binding) : client.update(binding))
            .flatMap(this::finishAudit);
    }

    private static AuditEvent.Change change(String field, Spec previous, Spec next, Function<Spec, String> value) {
        return new AuditEvent.Change(field, previous == null ? null : value.apply(previous),
            next.deleted() ? null : value.apply(next));
    }

    private Mono<PrintTemplateBinding> finishAudit(PrintTemplateBinding binding) {
        return audit.append(binding.getPendingAudit()).then(Mono.defer(() -> {
            binding.setPendingAudit(null);
            return operations.write(client.update(binding));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "套打关联已保存，审计追加或确认失败。请刷新列表并补记，勿重复提交", error));
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到本实例的关联、卡款或共享模板");
    }

    private static ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }
}
