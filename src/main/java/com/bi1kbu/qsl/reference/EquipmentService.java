package com.bi1kbu.qsl.reference;

import static com.bi1kbu.qsl.reference.ReferenceAudit.conflict;
import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.in;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.reference.EquipmentModel.Category;
import com.bi1kbu.qsl.reference.EquipmentModel.Review;
import com.bi1kbu.qsl.reference.ReferenceModels.BrandInput;
import com.bi1kbu.qsl.reference.ReferenceModels.BrandView;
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
import run.halo.app.extension.Extension;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class EquipmentService {
    private static final String CATALOG_IMPORT = "CATALOG_IMPORT";
    private static final Set<String> CATALOG_CATEGORIES = Set.of(Category.RIG.name(), Category.ANTENNA.name());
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
                                         boolean deleted, int page, int size, String brand) {
        return operations.run(() -> allowed(actor).then(Mono.defer(() -> {
            checkPage(page, size);
            var options = catalogOptions(query, Review.APPROVED).andQuery(equal("deleted", Boolean.toString(deleted)));
            if (category != null) { options.andQuery(equal("category", category.name())); }
            if (brand != null) { options.andQuery(equal("brand", brandKey(InputText.optional(brand, "品牌", 200)))); }
            return client.listBy(EquipmentModel.class, options.build(), pageRequest(page, size))
                .flatMap(result -> Flux.fromIterable(result.getItems()).flatMapSequential(this::view, 8)
                    .collectList().map(items -> new Page<>(items, page, size, result.getTotal())));
        })));
    }

    public Mono<Page<BrandView>> brands(Actor actor, String query, int page, int size) {
        return operations.run(() -> allowed(actor).then(Mono.defer(() -> {
            checkPage(page, size);
            return client.listBy(EquipmentBrand.class, brandOptions(query), pageRequest(page, size))
                .map(result -> new Page<>(result.getItems().stream().map(BrandView::from).toList(),
                    page, size, result.getTotal()));
        })));
    }

    public Mono<BrandView> saveBrand(Actor actor, BrandInput input) {
        return operations.run(() -> allowed(actor).flatMap(current -> {
            String name = ReferenceText.englishName(input.name(), "英文品牌", 200);
            String chinese = InputText.optional(input.chineseName(), "中文品牌", 200);
            String id = EquipmentBrand.id(name);
            var spec = new EquipmentBrand.Spec(name, chinese);
            return client.fetch(EquipmentBrand.class, id).flatMap(existing -> {
                var before = existing.getSpec();
                if (before.equals(spec)) { return audit.finish(existing); }
                if (!before.name().equals(name) || input.version() == null) {
                    throw conflict("英文品牌已存在，请选择该品牌或编辑中文品牌");
                }
                ReferenceAudit.editable(input.version(), existing.getMetadata().getVersion(), existing.getPendingAudit());
                existing.setSpec(spec);
                existing.setPendingAudit(audit.event("EquipmentBrand", id, "edit:" + UUID.randomUUID(),
                    current.username(), Instant.now(), "MANUAL_UPDATE", before, spec));
                return operations.write(client.update(existing)).flatMap(audit::finish);
            }).switchIfEmpty(Mono.defer(() -> {
                if (input.version() != null) { throw conflict("品牌已变更，请重新读取"); }
                return createBrand(id, spec, current.username(), "CREATE");
            })).map(BrandView::from);
        }));
    }

    private Mono<EquipmentBrand> createBrand(String id, EquipmentBrand.Spec spec, String actor, String action) {
        var brand = new EquipmentBrand();
        brand.setMetadata(RequestIdentity.metadata(id));
        brand.setSpec(spec);
        brand.setPendingAudit(audit.event("EquipmentBrand", id, "create", actor, Instant.now(), action, null, spec));
        return operations.write(client.create(brand)).flatMap(audit::finish);
    }

    public Mono<byte[]> exportCatalog(Actor actor) {
        return operations.run(() -> access.requireSuperuser(actor).then(catalogData())
            .map(file -> EquipmentCatalogFile.write(file.brands(), file.models())));
    }

    public record EntryOptions(List<EquipmentCatalogFile.Brand> brands, List<EntryModel> models) { }
    public record EntryModel(Category category, String brand, String model, String chineseName, List<String> aliases) { }

    public Mono<EntryOptions> entryOptions(Actor actor) {
        return operations.run(() -> allowed(actor).then(catalogData()).map(file -> new EntryOptions(file.brands(),
            file.models().stream().map(model -> new EntryModel(model.category(), model.brand(), model.model(),
                model.chineseName(), model.aliases())).toList())));
    }

    private record CatalogData(List<EquipmentCatalogFile.Brand> brands, List<EquipmentCatalogFile.Model> models) { }

    private Mono<CatalogData> catalogData() {
        return Mono.defer(() -> {
            var brands = catalogEntries(EquipmentBrand.class, ListOptions.builder().build())
                .map(EquipmentBrand::getSpec).collectList();
            var models = catalogEntries(EquipmentModel.class,
                    catalogOptions(null, Review.APPROVED).andQuery(equal("deleted", "false")).build())
                .map(value -> {
                    var spec = value.getSpec();
                    return new EquipmentCatalogFile.Model(spec.category(), spec.brand(), spec.model(), spec.chineseName(),
                        spec.aliases(), spec.ratedPower(), spec.source());
                }).collectList();
            return Mono.zip(brands, models, (stored, entries) -> {
                var declared = new LinkedHashMap<String, EquipmentCatalogFile.Brand>();
                stored.forEach(brand -> declared.put(brandKey(brand.name()),
                    new EquipmentCatalogFile.Brand(brand.name(), brand.chineseName())));
                // Older model records can still carry a brand name without its own brand entry.
                entries.forEach(model -> {
                    if (model.brand() != null) {
                        declared.putIfAbsent(brandKey(model.brand()), new EquipmentCatalogFile.Brand(model.brand(), null));
                    }
                });
                var result = List.copyOf(declared.values());
                EquipmentCatalogFile.checkSize(result, entries);
                return new CatalogData(result, entries);
            });
        });
    }

    private <T extends Extension> Flux<T> catalogEntries(Class<T> type, ListOptions options) {
        // Bulk object reads turn every indexed name into one SQL IN clause. Read by key to avoid that H2 scan.
        return client.listTopNames(type, options, Sort.by("metadata.name"), EquipmentCatalogFile.MAX_ENTRIES + 1)
            .flatMapSequential(name -> client.fetch(type, name)
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "设备目录中的资料暂时无法读取，请重试"))), 8);
    }

    public Mono<EquipmentCatalogFile.ImportResult> importCatalog(Actor actor, byte[] bytes) {
        return access.requireSuperuser(actor).flatMap(current -> {
            var file = EquipmentCatalogFile.read(bytes);
            var plan = prepareCatalog(file);
            return Flux.fromIterable(plan.brands()).concatMap(spec ->
                    operations.run(() -> importBrand(current.username(), spec)), 1)
                .collectMap(result -> brandKey(result.name()))
                .flatMap(brands -> Flux.fromIterable(plan.models()).concatMap(model -> operations.run(() -> {
                    var brand = brands.get(brandKey(model.brand()));
                    return importModel(current.username(), brand == null ? model : model.withBrand(brand.name()));
                }), 1).reduce(0, Integer::sum).map(modelsAdded -> {
                    int brandsAdded = (int) brands.values().stream().filter(ImportedBrand::added).count();
                    return new EquipmentCatalogFile.ImportResult(brandsAdded, brands.size() - brandsAdded,
                        modelsAdded, file.models().size() - modelsAdded);
                }));
        });
    }

    private static CatalogPlan prepareCatalog(EquipmentCatalogFile file) {
        var declared = new LinkedHashMap<String, EquipmentBrand.Spec>();
        for (var brand : file.brands()) {
            if (brand == null) { throw InputText.invalid("品牌清单含空条目"); }
            String name = ReferenceText.englishName(brand.name(), "英文品牌", 200);
            var spec = new EquipmentBrand.Spec(name, InputText.optional(brand.chineseName(), "中文品牌", 200));
            if (declared.putIfAbsent(brandKey(name), spec) != null) {
                throw InputText.invalid("文件中重复声明品牌 " + name);
            }
        }
        var models = new ArrayList<Data>();
        for (int index = 0; index < file.models().size(); index++) {
            var model = file.models().get(index);
            try {
                if (model == null) { throw InputText.invalid("型号条目为空"); }
                if (model.category() == Category.FEEDLINE) { continue; }
                String name = InputText.optional(model.brand(), "品牌", 200);
                var brand = declared.get(brandKey(name));
                if (name != null && brand == null) { throw InputText.invalid("品牌未在文件中声明"); }
                models.add(data(new ModelInput(null, null, model.category(), brand == null ? null : brand.name(),
                    model.model(), model.aliases(), model.ratedPower(), model.source(), model.chineseName()),
                    model.category()));
            } catch (ResponseStatusException error) {
                throw InputText.invalid("第 " + (index + 1) + " 项型号：" + error.getReason());
            }
        }
        return new CatalogPlan(List.copyOf(declared.values()), models);
    }

    private Mono<ImportedBrand> importBrand(String actor, EquipmentBrand.Spec spec) {
        String id = EquipmentBrand.id(spec.name());
        return client.fetch(EquipmentBrand.class, id)
            .flatMap(brand -> importPending(brand.getPendingAudit()) ? audit.finish(brand) : Mono.just(brand))
            .map(brand -> new ImportedBrand(brand.getSpec().name(), false))
            .switchIfEmpty(Mono.defer(() -> createBrand(id, spec, actor, CATALOG_IMPORT)
                .map(brand -> new ImportedBrand(brand.getSpec().name(), true))));
    }

    private Mono<Integer> importModel(String actor, Data data) {
        String id = ReferenceText.id("catalog-model", data.category() + ":" + ReferenceText.key(data.name()));
        return client.fetch(EquipmentModel.class, id)
            .flatMap(model -> importPending(model.getPendingAudit()) ? audit.finish(model) : Mono.just(model))
            .map(model -> 0)
            .switchIfEmpty(Mono.defer(() -> {
                Instant now = Instant.now();
                var model = new EquipmentModel();
                model.setMetadata(RequestIdentity.metadata(id));
                model.setSpec(data.spec(false, Review.APPROVED, null, null, actor, now, actor, now));
                return hasConflict(model).flatMap(conflict -> conflict ? Mono.just(0)
                    : save(model, null, actor, now, CATALOG_IMPORT, "create").thenReturn(1));
            }));
    }

    private static boolean importPending(com.bi1kbu.qsl.audit.AuditEvent audit) {
        return audit != null && CATALOG_IMPORT.equals(audit.action());
    }

    private record CatalogPlan(List<EquipmentBrand.Spec> brands, List<Data> models) { }
    private record ImportedBrand(String name, boolean added) { }

    Mono<Set<String>> matchingBrands(String query) {
        return client.listAll(EquipmentBrand.class, brandOptions(query), Sort.unsorted())
            .map(brand -> brandKey(brand.getSpec().name())).collect(java.util.stream.Collectors.toSet());
    }

    private static ListOptions brandOptions(String query) {
        var options = ListOptions.builder();
        String text = InputText.optional(query, "品牌查询", 200);
        if (text != null) { options.andQuery(contains("search", ReferenceText.key(text))); }
        return options.build();
    }

    public static String brandKey(String brand) { return brand == null ? "" : ReferenceText.key(brand); }

    private Mono<String> chineseBrand(EquipmentModel.Spec spec) {
        return spec.brand() == null ? Mono.empty() : client.fetch(EquipmentBrand.class, EquipmentBrand.id(spec.brand()))
            .flatMap(brand -> Mono.justOrEmpty(brand.getSpec().chineseName()));
    }

    Mono<String> label(EquipmentModel model) {
        var spec = model.getSpec();
        return chineseBrand(spec).map(spec::displayName).defaultIfEmpty(spec.displayName(null));
    }

    private Mono<EquipmentView> view(EquipmentModel model) {
        return chineseBrand(model.getSpec()).map(name -> EquipmentView.from(model, name))
            .defaultIfEmpty(EquipmentView.from(model, null));
    }

    private Mono<Void> requireBrand(String name) {
        if (name == null) { return Mono.empty(); }
        return client.fetch(EquipmentBrand.class, EquipmentBrand.id(name))
            .filter(brand -> name.equals(brand.getSpec().name()))
            .switchIfEmpty(Mono.error(InputText.invalid("请选择设备库中的正式品牌，或选择无品牌")))
            .flatMap(audit::finish).then();
    }

    public Mono<Page<ProposalView>> proposals(Actor actor, String query, Review status, int page, int size) {
        return operations.run(() -> allowed(actor).then(Mono.defer(() -> {
            checkPage(page, size);
            return client.listBy(EquipmentModel.class,
                    catalogOptions(query, status).andQuery(equal("proposal", "true")).build(), pageRequest(page, size))
                .map(result -> new Page<>(result.getItems().stream().map(ProposalView::from).toList(),
                    page, size, result.getTotal()));
        })));
    }

    public Mono<EquipmentView> get(Actor actor, String id) {
        return operations.run(() -> allowed(actor).then(approved(id)).flatMap(this::view));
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
                return requireBrand(data.brand()).then(unique(value))
                    .then(save(value, null, current.username(), now, "CREATE", "create"));
            })).flatMap(this::view);
        }));
    }

    public Mono<EquipmentView> edit(Actor actor, String id, ModelInput input) {
        return operations.run(() -> allowed(actor).flatMap(current -> approved(id).flatMap(value -> {
            var before = value.getSpec();
            requireCatalogCategory(before.category());
            ReferenceAudit.editable(input.version(), value.getMetadata().getVersion(), value.getPendingAudit());
            var data = data(input, input.category());
            if (before.category() != data.category()) { throw InputText.invalid("型号类别固定，请另建正确类别条目"); }
            Instant now = Instant.now();
            value.setSpec(data.spec(before.deleted(), before.review(), before.originalName(), null,
                before.createdBy(), before.createdAt(), current.username(), now));
            return requireBrand(data.brand()).then(unique(value)).then(save(value, before, current.username(), now,
                "MANUAL_UPDATE", "edit:" + UUID.randomUUID()));
        })).flatMap(this::view));
    }

    public Mono<EquipmentView> state(Actor actor, String id, ReferenceModels.State input) {
        return operations.run(() -> allowed(actor).flatMap(current -> approved(id).flatMap(value -> {
            var s = value.getSpec();
            requireCatalogCategory(s.category());
            ReferenceAudit.editable(input.version(), value.getMetadata().getVersion(), value.getPendingAudit());
            if (s.deleted() == input.deleted()) { return Mono.just(value); }
            Instant now = Instant.now();
            value.setSpec(new EquipmentModel.Spec(s.category(), s.brand(), s.model(), s.aliases(),
                s.ratedPower(), s.source(), input.deleted(), s.review(), s.originalName(), null,
                s.createdBy(), s.createdAt(), current.username(), now, s.chineseName()));
            return save(value, s, current.username(), now, input.deleted() ? "SOFT_DELETE" : "RESTORE",
                "state:" + UUID.randomUUID());
        })).flatMap(this::view));
    }

    public Mono<EquipmentView> adopt(Actor actor, String id, ModelInput input) {
        return operations.run(() -> allowed(actor).flatMap(current -> proposal(id).flatMap(value -> {
            var s = value.getSpec();
            requireCatalogCategory(s.category());
            ReferenceAudit.editable(input.version(), value.getMetadata().getVersion(), value.getPendingAudit());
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
                s.createdBy(), s.createdAt(), current.username(), now, data.chineseName()));
            return requireBrand(data.brand()).then(unique(value))
                .then(save(value, s, current.username(), now, "ADOPT", "adopt:" + UUID.randomUUID()));
        })).flatMap(this::view));
    }

    public Mono<ProposalView> link(Actor actor, String id, ReferenceModels.Link input) {
        return operations.run(() -> allowed(actor).flatMap(current -> proposal(id).flatMap(value -> {
            var s = value.getSpec();
            requireCatalogCategory(s.category());
            ReferenceAudit.editable(input.version(), value.getMetadata().getVersion(), value.getPendingAudit());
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
            var s = value.getSpec();
            requireCatalogCategory(s.category());
            ReferenceAudit.editable(input.version(), value.getMetadata().getVersion(), value.getPendingAudit());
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
        return operations.run(() -> allowed(actor).then(approved(id)).flatMap(audit::finish).flatMap(this::view));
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

    Mono<List<EquipmentModel>> suggestions(Category category, String query, Set<String> brands) {
        if (brands != null && brands.isEmpty()) { return Mono.just(List.of()); }
        var options = options(query, Review.APPROVED)
            .andQuery(equal("deleted", "false")).andQuery(equal("category", category.name()));
        if (brands != null) { options.andQuery(in("brand", brands)); }
        return client.listBy(EquipmentModel.class, options.build(), pageRequest(1, 20))
            .map(result -> result.getItems());
    }

    private Mono<Void> unique(EquipmentModel value) {
        return hasConflict(value).flatMap(found -> found ? Mono.error(conflict("同类别标准名称或别名已存在，含软删除条目；请核对或恢复原项"))
                : Mono.empty());
    }

    private Mono<Boolean> hasConflict(EquipmentModel value) {
        return Flux.fromIterable(matchKeys(value)).concatMap(key -> conflicts(key, value.getMetadata().getName()))
            .hasElements();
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

    private static ListOptions.ListOptionsBuilder catalogOptions(String query, Review review) {
        return options(query, review).andQuery(in("category", CATALOG_CATEGORIES));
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
        requireCatalogCategory(category);
        var aliases = input.aliases() == null ? List.<String>of() : input.aliases();
        if (aliases.size() > 50) { throw InputText.invalid("别名最多50项"); }
        var uniqueAliases = new LinkedHashMap<String, String>();
        for (String value : aliases) {
            String alias = InputText.required(value, "别名", 500);
            uniqueAliases.putIfAbsent(ReferenceText.key(alias), alias);
        }
        String brand = InputText.optional(input.brand(), "品牌", 200);
        String model = ReferenceText.englishName(input.model(), "英文型号", brand == null ? 500 : 499 - brand.length());
        return new Data(category, brand, model,
            List.copyOf(uniqueAliases.values()),
            ReferenceText.power(input.ratedPower()), InputText.optional(input.source(), "来源说明", 1000),
            InputText.optional(input.chineseName(), "中文名称", 500));
    }

    private static void requireCatalogCategory(Category category) {
        if (category == null) { throw InputText.invalid("须选择设备或天线类别"); }
        if (!CATALOG_CATEGORIES.contains(category.name())) { throw InputText.invalid("馈线已停止入库"); }
    }

    private record Data(Category category, String brand, String model, List<String> aliases,
                         String ratedPower, String source, String chineseName) {
        String name() { return brand == null ? model : brand + " " + model; }
        Data withBrand(String actualBrand) {
            return new Data(category, actualBrand, model, aliases, ratedPower, source, chineseName);
        }
        String digest() {
            String previousFormat = RequestIdentity.digest(category.name(), brand, model,
                String.join("\u0000", aliases), ratedPower, source);
            return chineseName == null ? previousFormat : RequestIdentity.digest(previousFormat, chineseName);
        }
        EquipmentModel.Spec spec(boolean deleted, Review review, String original, String target,
                                 String creator, Instant created, String editor, Instant updated) {
            return new EquipmentModel.Spec(category, brand, model, aliases, ratedPower, source,
                deleted, review, original, target, creator, created, editor, updated, chineseName);
        }
    }
}
