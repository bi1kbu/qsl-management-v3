package com.bi1kbu.qsl.reference;

import static com.bi1kbu.qsl.reference.ReferenceAudit.conflict;
import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.reference.EquipmentModel.Category;
import com.bi1kbu.qsl.reference.EquipmentModel.Review;
import com.bi1kbu.qsl.reference.ReferenceModels.EquipmentView;
import com.bi1kbu.qsl.reference.ReferenceModels.ModelInput;
import com.bi1kbu.qsl.reference.ReferenceModels.Page;
import com.bi1kbu.qsl.reference.ReferenceModels.ProposalView;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class EquipmentService {
    private final ReactiveExtensionClient client;
    private final ReferenceOperations operations;
    private final ReferenceAudit audit;
    private final AccessControl access;

    public EquipmentService(ReactiveExtensionClient client, ReferenceOperations operations,
                            ReferenceAudit audit, AccessControl access) {
        this.client = client;
        this.operations = operations;
        this.audit = audit;
        this.access = access;
    }

    Mono<Actor> allowed(Actor actor) {
        return access.actorFor(actor.username()).filter(Actor::operator)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "需要操作员权限")));
    }

    public Mono<Page<EquipmentView>> list(Actor actor, String query, Category category,
                                         boolean deleted, int page, int size) {
        return operations.run(() -> allowed(actor).then(Mono.defer(() -> {
            checkPage(page, size);
            var options = options(query, Review.APPROVED).andQuery(equal("deleted", Boolean.toString(deleted)));
            if (category != null) { options.andQuery(equal("category", category.name())); }
            return client.listBy(EquipmentModel.class, options.build(), pageRequest(page, size))
                .map(result -> new Page<>(result.getItems().stream().map(EquipmentView::from).toList(),
                    page, size, result.getTotal()));
        })));
    }

    public Mono<Page<ProposalView>> proposals(Actor actor, String query, Review status, int page, int size) {
        return operations.run(() -> allowed(actor).then(Mono.defer(() -> {
            checkPage(page, size);
            return client.listBy(EquipmentModel.class,
                    options(query, status).andQuery(equal("proposal", "true")).build(), pageRequest(page, size))
                .map(result -> new Page<>(result.getItems().stream().map(ProposalView::from).toList(),
                    page, size, result.getTotal()));
        })));
    }

    public Mono<EquipmentView> get(Actor actor, String id) {
        return operations.run(() -> allowed(actor).then(approved(id)).map(EquipmentView::from));
    }

    public Mono<EquipmentView> create(Actor actor, ModelInput input) {
        return operations.run(() -> allowed(actor).flatMap(current -> {
            var data = data(input, input.category());
            String id = RequestIdentity.name("model", current.username(), input.requestId());
            String digest = data.digest();
            return client.fetch(EquipmentModel.class, id).flatMap(existing -> {
                if (!digest.equals(existing.getCreationDigest())) {
                    return Mono.error(conflict("请求编号已用于其他型号内容，请重新发起"));
                }
                return audit.finish(existing);
            }).switchIfEmpty(Mono.defer(() -> {
                Instant now = Instant.now();
                var value = new EquipmentModel();
                value.setMetadata(RequestIdentity.metadata(id));
                value.setSpec(data.spec(false, Review.APPROVED, null, null, current.username(), now,
                    current.username(), now));
                value.setCreationDigest(digest);
                return unique(value).then(save(value, null, current.username(), now, "CREATE", "create"));
            })).map(EquipmentView::from);
        }));
    }

    public Mono<EquipmentView> edit(Actor actor, String id, ModelInput input) {
        return operations.run(() -> allowed(actor).flatMap(current -> approved(id).flatMap(value -> {
            ReferenceAudit.editable(input.version(), value.getMetadata().getVersion(), value.getPendingAudit());
            var before = value.getSpec();
            var data = data(input, input.category());
            if (before.category() != data.category()) { throw InputText.invalid("型号类别固定，请另建正确类别条目"); }
            Instant now = Instant.now();
            value.setSpec(data.spec(before.deleted(), before.review(), before.originalName(), null,
                before.createdBy(), before.createdAt(), current.username(), now));
            return unique(value).then(save(value, before, current.username(), now,
                "MANUAL_UPDATE", "edit:" + UUID.randomUUID()));
        })).map(EquipmentView::from));
    }

    public Mono<EquipmentView> state(Actor actor, String id, ReferenceModels.State input) {
        return operations.run(() -> allowed(actor).flatMap(current -> approved(id).flatMap(value -> {
            ReferenceAudit.editable(input.version(), value.getMetadata().getVersion(), value.getPendingAudit());
            var s = value.getSpec();
            if (s.deleted() == input.deleted()) { return Mono.just(value); }
            Instant now = Instant.now();
            value.setSpec(new EquipmentModel.Spec(s.category(), s.brand(), s.model(), s.aliases(),
                s.ratedPower(), s.source(), input.deleted(), s.review(), s.originalName(), null,
                s.createdBy(), s.createdAt(), current.username(), now));
            return save(value, s, current.username(), now, input.deleted() ? "SOFT_DELETE" : "RESTORE",
                "state:" + UUID.randomUUID());
        })).map(EquipmentView::from));
    }

    public Mono<EquipmentView> adopt(Actor actor, String id, ModelInput input) {
        return operations.run(() -> allowed(actor).flatMap(current -> proposal(id).flatMap(value -> {
            ReferenceAudit.editable(input.version(), value.getMetadata().getVersion(), value.getPendingAudit());
            var s = value.getSpec();
            if (s.review() != Review.PENDING) { throw conflict("仅待整理候选可以采纳"); }
            if (input.category() != s.category()) { throw InputText.invalid("型号类别固定，请保留候选类别"); }
            var data = data(input, s.category());
            var aliases = new ArrayList<>(data.aliases());
            if (!ReferenceText.key(data.name()).equals(ReferenceText.key(s.originalName()))
                && aliases.stream().noneMatch(alias -> ReferenceText.key(alias).equals(ReferenceText.key(s.originalName())))) {
                aliases.add(s.originalName());
            }
            if (aliases.size() > 50) { throw InputText.invalid("别名最多50项，含保留的候选原名"); }
            Instant now = Instant.now();
            value.setSpec(new EquipmentModel.Spec(s.category(), data.brand(), data.model(), aliases,
                data.ratedPower(), data.source(), false, Review.APPROVED, s.originalName(), null,
                s.createdBy(), s.createdAt(), current.username(), now));
            return unique(value).then(save(value, s, current.username(), now, "ADOPT", "adopt:" + UUID.randomUUID()));
        })).map(EquipmentView::from));
    }

    public Mono<ProposalView> link(Actor actor, String id, ReferenceModels.Link input) {
        return operations.run(() -> allowed(actor).flatMap(current -> proposal(id).flatMap(value -> {
            ReferenceAudit.editable(input.version(), value.getMetadata().getVersion(), value.getPendingAudit());
            var s = value.getSpec();
            if (s.review() != Review.PENDING) { throw conflict("仅待整理候选可以归入正式型号"); }
            return approved(InputText.required(input.modelId(), "正式型号", 100)).flatMap(target -> {
                if (target.getSpec().deleted() || target.getSpec().category() != s.category()) {
                    throw InputText.invalid("须选择同类别且未软删除的正式型号");
                }
                Instant now = Instant.now();
                value.setSpec(new EquipmentModel.Spec(s.category(), s.brand(), s.model(), s.aliases(),
                    s.ratedPower(), s.source(), false, Review.LINKED, s.originalName(),
                    target.getMetadata().getName(), s.createdBy(), s.createdAt(), current.username(), now));
                String key = s.category() + ":" + ReferenceText.key(s.originalName());
                return conflicts(key, target.getMetadata().getName()).hasElements().flatMap(found -> found
                    ? Mono.error(conflict("候选原名已对应其他正式型号，请核对名称及已有归入关系"))
                    : save(value, s, current.username(), now, "LINK_MODEL", "link:" + UUID.randomUUID()));
            });
        })).map(ProposalView::from));
    }

    public Mono<ProposalView> proposalState(Actor actor, String id, ReferenceModels.ProposalState input) {
        return operations.run(() -> allowed(actor).flatMap(current -> proposal(id).flatMap(value -> {
            ReferenceAudit.editable(input.version(), value.getMetadata().getVersion(), value.getPendingAudit());
            var s = value.getSpec();
            if (s.review() != Review.PENDING && s.review() != Review.IGNORED) {
                throw conflict("已采纳或归入的候选不能再忽略或恢复待整理");
            }
            Review next = input.ignored() ? Review.IGNORED : Review.PENDING;
            if (s.review() == next) { return Mono.just(value); }
            Instant now = Instant.now();
            value.setSpec(new EquipmentModel.Spec(s.category(), s.brand(), s.model(), s.aliases(),
                s.ratedPower(), s.source(), false, next, s.originalName(), null,
                s.createdBy(), s.createdAt(), current.username(), now));
            return save(value, s, current.username(), now, input.ignored() ? "IGNORE" : "RESTORE",
                "review:" + UUID.randomUUID());
        })).map(ProposalView::from));
    }

    public Mono<EquipmentView> retryAudit(Actor actor, String id) {
        return operations.run(() -> allowed(actor).then(approved(id)).flatMap(audit::finish).map(EquipmentView::from));
    }

    public Mono<ProposalView> retryProposalAudit(Actor actor, String id) {
        return operations.run(() -> allowed(actor).then(proposal(id)).flatMap(audit::finish).map(ProposalView::from));
    }

    /** Called under ReferenceOperations; includes deleted matches to prevent automatic resurrection. */
    public Mono<EquipmentModel> find(Category category, String value) {
        String key = category.name() + ":" + ReferenceText.key(value);
        return client.listAll(EquipmentModel.class,
                ListOptions.builder().andQuery(equal("matchKeys", key)).build(), Sort.unsorted()).next()
            .switchIfEmpty(Mono.defer(() -> client.listAll(EquipmentModel.class,
                    ListOptions.builder().andQuery(equal("proposalKey", key)).build(), Sort.unsorted()).next()
                .filter(model -> model.getSpec().review() == Review.LINKED)
                .flatMap(model -> approved(model.getSpec().linkedModelId()))));
    }

    Mono<EquipmentModel> approved(String id) {
        return client.fetch(EquipmentModel.class, id).filter(value -> value.getSpec().review() == Review.APPROVED)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "正式型号不存在")));
    }

    Mono<EquipmentModel> proposal(String id) {
        return client.fetch(EquipmentModel.class, id).filter(value -> value.getSpec().originalName() != null)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "待整理型号不存在")));
    }

    Mono<EquipmentModel> propose(ReferenceContribution contribution, ReferenceContribution.Equipment input) {
        String key = input.category().name() + ":" + ReferenceText.key(input.value());
        return client.listAll(EquipmentModel.class,
                ListOptions.builder().andQuery(equal("proposalKey", key)).build(), Sort.unsorted()).next()
            .flatMap(audit::finish).switchIfEmpty(Mono.defer(() -> {
                var value = new EquipmentModel();
                value.setMetadata(RequestIdentity.metadata(ReferenceText.id("proposal", key)));
                value.setSpec(new EquipmentModel.Spec(input.category(), null, input.value(), List.of(), null,
                    "日志录入", false, Review.PENDING, input.value(), null, contribution.actor(),
                    contribution.occurredAt(), contribution.actor(), contribution.occurredAt()));
                return save(value, null, contribution.actor(), contribution.occurredAt(),
                    "PROPOSE_FROM_QSO", "create");
            }));
    }

    Mono<List<EquipmentModel>> suggestions(Category category, String query) {
        var options = options(query, Review.APPROVED)
            .andQuery(equal("deleted", "false")).andQuery(equal("category", category.name()));
        return client.listBy(EquipmentModel.class, options.build(), pageRequest(1, 20))
            .map(result -> result.getItems());
    }

    private Mono<Void> unique(EquipmentModel value) {
        return Flux.fromIterable(matchKeys(value)).concatMap(key -> conflicts(key, value.getMetadata().getName()))
            .hasElements().flatMap(found -> found ? Mono.error(conflict("同类别标准名称或别名已存在，含软删除条目；请核对或恢复原项"))
                : Mono.empty());
    }

    private Flux<EquipmentModel> conflicts(String key, String targetId) {
        return client.listAll(EquipmentModel.class,
                ListOptions.builder().andQuery(equal("matchKeys", key)).build(), Sort.unsorted())
            .filter(other -> !other.getMetadata().getName().equals(targetId))
            .concatWith(client.listAll(EquipmentModel.class,
                    ListOptions.builder().andQuery(equal("proposalKey", key)).build(), Sort.unsorted())
                .filter(other -> other.getSpec().review() == Review.LINKED
                    && !targetId.equals(other.getSpec().linkedModelId())));
    }

    private Mono<EquipmentModel> save(EquipmentModel value, EquipmentModel.Spec before, String actor,
                                     Instant at, String action, String command) {
        value.setPendingAudit(audit.event("EquipmentModel", value.getMetadata().getName(), command,
            actor, at, action, before, value.getSpec()));
        return operations.write(before == null ? client.create(value) : client.update(value)).flatMap(audit::finish);
    }

    public static Set<String> matchKeys(EquipmentModel value) {
        var s = value.getSpec();
        if (s.review() != Review.APPROVED) { return Set.of(); }
        var keys = new LinkedHashSet<String>();
        keys.add(s.category() + ":" + ReferenceText.key(s.name()));
        s.aliases().forEach(alias -> keys.add(s.category() + ":" + ReferenceText.key(alias)));
        return keys;
    }

    private static ListOptions.ListOptionsBuilder options(String query, Review review) {
        var options = ListOptions.builder().andQuery(equal("review", review.name()));
        String text = InputText.optional(query, "查询内容", 500);
        if (text != null) { options.andQuery(contains("search", ReferenceText.key(text))); }
        return options;
    }

    static void checkPage(int page, int size) {
        if (page < 1 || size < 1 || size > 100) { throw InputText.invalid("页码须大于0，每页条数须为1–100"); }
    }

    static PageRequestImpl pageRequest(int page, int size) {
        return PageRequestImpl.of(page, size,
            Sort.by(Sort.Order.desc("metadata.creationTimestamp"), Sort.Order.asc("metadata.name")));
    }

    private static Data data(ModelInput input, Category category) {
        if (category == null) { throw InputText.invalid("须选择设备、天线或馈线类别"); }
        var aliases = input.aliases() == null ? List.<String>of() : input.aliases();
        if (aliases.size() > 50) { throw InputText.invalid("别名最多50项"); }
        var uniqueAliases = new LinkedHashMap<String, String>();
        for (String value : aliases) {
            String alias = InputText.required(value, "别名", 500);
            uniqueAliases.putIfAbsent(ReferenceText.key(alias), alias);
        }
        return new Data(category, InputText.optional(input.brand(), "品牌", 200),
            InputText.required(input.model(), "型号", 500),
            List.copyOf(uniqueAliases.values()),
            ReferenceText.power(input.ratedPower()), InputText.optional(input.source(), "来源说明", 1000));
    }

    private record Data(Category category, String brand, String model, List<String> aliases,
                         String ratedPower, String source) {
        String name() { return brand == null ? model : brand + " " + model; }
        String digest() {
            return RequestIdentity.digest(category.name(), brand, model, String.join("\u0000", aliases), ratedPower, source);
        }
        EquipmentModel.Spec spec(boolean deleted, Review review, String original, String target,
                                 String creator, Instant created, String editor, Instant updated) {
            return new EquipmentModel.Spec(category, brand, model, aliases, ratedPower, source,
                deleted, review, original, target, creator, created, editor, updated);
        }
    }
}
