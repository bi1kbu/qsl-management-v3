package com.bi1kbu.qsl.card;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.ApplicationReservations;
import com.bi1kbu.qsl.application.CardApplication;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class StockService {
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final CardOperations operations;
    private final AuditWriter audit;
    private final CardImageService images;
    private final CardDesignOrdering ordering;
    private final ApplicationReservations reservations;

    @Autowired
    public StockService(ReactiveExtensionClient client, CallsignService callsigns,
                        CardOperations operations, AuditWriter audit, CardImageService images,
                        CardDesignOrdering ordering, ApplicationReservations reservations) {
        this.client = client;
        this.callsigns = callsigns;
        this.operations = operations;
        this.audit = audit;
        this.images = images;
        this.ordering = ordering;
        this.reservations = reservations;
    }

    public StockService(ReactiveExtensionClient client, CallsignService callsigns,
                        CardOperations operations, AuditWriter audit, CardImageService images,
                        ApplicationReservations reservations) {
        this(client, callsigns, operations, audit, images,
            new CardDesignOrdering(client, callsigns, operations, audit), reservations);
    }

    public Mono<StockModels.DesignView> createDesign(Actor actor, String callsignId,
                                                    StockModels.CreateDesign input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .flatMap(instance -> {
                String name = InputText.required(input.name(), "卡款名称", 128);
                var selection = DesignImageSelection.of(null, input.imageAttachmentName(), input.frontImageAttachmentName(),
                    input.backImageAttachmentName(), input.displaySide(), input.printSide());
                var usages = requireUsages(input.usages());
                String designVersion = InputText.optional(input.designVersion(), "设计版本", 128);
                boolean enabled = input.enabled() == null || input.enabled();
                long qsoCapacity = qsoCapacity(input.qsoCapacity(), 1);
                long totalQuantity = totalQuantity(input.totalQuantity());
                String digest = designDigest(name, usages, designVersion, enabled, selection,
                    qsoCapacity, totalQuantity);
                String id = RequestIdentity.name("card-design",
                    callsignId + ":" + actor.username(), input.requestId());
                return client.fetch(CardDesign.class, id)
                    .flatMap(design -> {
                        var spec = design.getSpec();
                        String originalDigest = design.getCreationDigest();
                        if (!spec.callsignId().equals(callsignId)
                            || !spec.createdBy().equals(actor.username()) || !originalDigest.equals(digest)) {
                            return Mono.error(conflict("此请求编号已用于其他卡款创建内容，请重新发起"));
                        }
                        return (spec.isDeleted()
                            ? requireHiddenAccess(actor, callsignId).thenReturn(design)
                            : Mono.just(design)).flatMap(this::savePendingAudit);
                    })
                    .switchIfEmpty(Mono.defer(() -> {
                        var design = new CardDesign();
                        Instant now = Instant.now();
                        design.setMetadata(RequestIdentity.metadata(id));
                        design.setSpec(new CardDesign.Spec(callsignId, name, usages, designVersion,
                            enabled, false, qsoCapacity, totalQuantity, actor.username(), now, actor.username(), now));
                        design.setCreationDigest(digest);
                        design.setBusinessRevision(UUID.randomUUID().toString());
                        return applyImages(actor, design, selection).flatMap(imageChanges -> {
                            var changes = new ArrayList<AuditEvent.Change>();
                            changes.add(new AuditEvent.Change("name", null, name));
                            addUsageChanges(changes, null, usages);
                            changes.add(new AuditEvent.Change("designVersion", null, designVersion));
                            changes.add(new AuditEvent.Change("enabled", null, Boolean.toString(enabled)));
                            changes.add(new AuditEvent.Change("qsoCapacity", null, Long.toString(qsoCapacity)));
                            changes.add(new AuditEvent.Change("totalQuantity", null, Long.toString(totalQuantity)));
                            changes.addAll(imageChanges);
                            design.setPendingAudit(new AuditEvent(id + ":create", now, actor.username(),
                                callsignId, "CardDesign", id, "CREATE", changes));
                            return operations.write(client.create(design)).flatMap(this::savePendingAudit);
                        });
                    }))
                    .flatMap(this::designView);
            }));
    }

    public Mono<StockModels.DesignView> getDesign(Actor actor, String callsignId, String designId) {
        return callsigns.requireAccessible(actor, callsignId)
            .then(Mono.defer(() -> requireDesign(callsignId, designId)))
            .flatMap(design -> design.getSpec().isDeleted()
                ? requireHiddenAccess(actor, callsignId).thenReturn(design)
                : Mono.just(design))
            .flatMap(this::designView);
    }

    public Mono<StockModels.DesignView> updateDesign(Actor actor, String callsignId, String designId,
                                                     StockModels.UpdateDesign input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .then(Mono.defer(() -> requireDesign(callsignId, designId))).flatMap(design -> {
                requireEditable(design.getPendingAudit(), design.getSpec().isDeleted(), input.version(),
                    design.getMetadata().getVersion());
                String name = InputText.required(input.name(), "卡款名称", 128);
                var usages = requireUsages(input.usages());
                String designVersion = InputText.optional(input.designVersion(), "设计版本", 128);
                boolean enabled = input.enabled() == null || input.enabled();
                var selection = DesignImageSelection.of(design, input.imageAttachmentName(), input.frontImageAttachmentName(),
                    input.backImageAttachmentName(), input.displaySide(), input.printSide());
                var previous = design.getSpec();
                long qsoCapacity = qsoCapacity(input.qsoCapacity(), previous.effectiveQsoCapacity());
                long totalQuantity = totalQuantity(input.totalQuantity());
                return inventory(design).flatMap(current -> {
                    if (totalQuantity < current.occupied() || totalQuantity - current.occupied() < current.reserved()) {
                        return Mono.error(conflict("卡款总数不能小于卡片占用与申请预占之和"));
                    }
                    return requireReservationCompatibility(design, usages, enabled, qsoCapacity)
                    .then(Mono.defer(() -> applyImages(actor, design, selection)))
                    .flatMap(imageChanges -> {
                        Instant now = Instant.now();
                        design.setSpec(new CardDesign.Spec(previous.callsignId(), name, usages,
                            designVersion, enabled, false, qsoCapacity, totalQuantity, previous.createdBy(), previous.createdAt(),
                            actor.username(), now));
                        var changes = new ArrayList<AuditEvent.Change>();
                        addChange(changes, "name", previous.name(), name);
                        addUsageChanges(changes, previous.usages(), usages);
                        addChange(changes, "designVersion", previous.designVersion(), designVersion);
                        addChange(changes, "enabled", Boolean.toString(previous.isEnabled()), Boolean.toString(enabled));
                        addChange(changes, "qsoCapacity", Long.toString(previous.effectiveQsoCapacity()),
                            Long.toString(qsoCapacity));
                        addChange(changes, "totalQuantity", Long.toString(previous.totalQuantity()),
                            Long.toString(totalQuantity));
                        changes.addAll(imageChanges);
                        if (changes.isEmpty()) { return Mono.just(design); }
                        design.setBusinessRevision(UUID.randomUUID().toString());
                        design.setPendingAudit(stockEvent(designId, callsignId, "CardDesign", "UPDATE",
                            actor, now, changes));
                        return operations.write(client.update(design)).flatMap(this::savePendingAudit);
                    });
                }).flatMap(this::designView);
            }));
    }

    public Mono<StockModels.DesignView> softDeleteDesign(Actor actor, String callsignId,
                                                         String designId, StockModels.ChangeStock input) {
        return operations.run(() -> callsigns.requireManagement(actor, callsignId, PermissionNode.P03)
            .then(Mono.defer(() -> requireDesign(callsignId, designId))).flatMap(design -> {
                requireVersion(input.version());
                if (design.getSpec().isDeleted()) { return savePendingAudit(design); }
                requireEditable(design.getPendingAudit(), false, input.version(), design.getMetadata().getVersion());
                return reservations.unconverted(callsignId, designId).flatMap(remaining -> {
                    if (!remaining.isEmpty()) {
                        return Mono.error(conflict("卡款仍有未完成申请预占，不能删除"));
                    }
                    var old = design.getSpec();
                    Instant now = Instant.now();
                    design.setSpec(new CardDesign.Spec(old.callsignId(), old.name(), old.usages(),
                        old.designVersion(), old.enabled(), true, old.qsoCapacity(), old.totalQuantity(), old.createdBy(), old.createdAt(),
                        actor.username(), now));
                    design.setBusinessRevision(UUID.randomUUID().toString());
                    design.setPendingAudit(stockEvent(designId, callsignId, "CardDesign", "SOFT_DELETE",
                        actor, now, List.of(new AuditEvent.Change("deleted", "false", "true"))));
                    return operations.write(client.update(design)).flatMap(this::savePendingAudit);
                });
            }).flatMap(this::designView));
    }

    private Mono<Void> requireReservationCompatibility(CardDesign design, CardDesign.Usages usages,
                                                       boolean enabled, long qsoCapacity) {
        var previous = design.getSpec();
        boolean disabling = previous.isEnabled() && !enabled;
        boolean changingUsages = !previous.usages().equals(usages);
        boolean changingCapacity = previous.effectiveQsoCapacity() != qsoCapacity;
        if (!disabling && !changingUsages && !changingCapacity) { return Mono.empty(); }
        return reservations.unconverted(previous.callsignId(), design.getMetadata().getName()).doOnNext(remaining -> {
            if (disabling && !remaining.isEmpty()) {
                throw conflict("卡款仍有未完成申请预占，不能停用");
            }
            for (var item : remaining) {
                Card.Type usage = item.kind() == CardApplication.Kind.QSL ? Card.Type.QSL : Card.Type.EYEBALL_ONLINE;
                if (changingUsages && !usages.allows(usage)) {
                    throw conflict("卡款用途须保留未完成申请的类型");
                }
                if (changingCapacity && item.kind() == CardApplication.Kind.QSL
                    && item.allocation().qsos().size() > qsoCapacity) {
                    throw conflict("卡款通联容量不能小于未完成申请的原定合卡分组");
                }
            }
        }).then();
    }

    public Mono<StockModels.Designs> listDesigns(Actor actor, String callsignId, int page, int size) {
        return listDesigns(actor, callsignId, page, size, false, false);
    }

    public Mono<StockModels.Designs> listDesigns(Actor actor, String callsignId, int page, int size,
                                                  boolean deleted, boolean selectable) {
        return listDesigns(actor, callsignId, page, size, deleted, selectable, Card.Type.QSL);
    }

    public Mono<StockModels.Designs> listDesigns(Actor actor, String callsignId, int page, int size,
                                                  boolean deleted, boolean selectable, Card.Type usage) {
        return designsPage(actor, callsignId, page, size, false, deleted, selectable, usage);
    }

    public Mono<StockModels.Designs> pendingDesigns(Actor actor, String callsignId, int page, int size) {
        return designsPage(actor, callsignId, page, size, true, false, false, Card.Type.QSL);
    }

    private Mono<StockModels.Designs> designsPage(Actor actor, String callsignId, int page, int size,
                                                  boolean pendingOnly, boolean deleted,
                                                  boolean selectable, Card.Type usage) {
        validatePage(page, size);
        if (deleted && selectable) { throw InputText.invalid("可选卡款不包含已删除记录"); }
        return operations.run(() -> (deleted
            ? requireHiddenAccess(actor, callsignId)
            : callsigns.requireAccessible(actor, callsignId)).flatMap(instance -> {
            var options = ListOptions.builder().andQuery(equal("spec.callsignId", callsignId))
                .andQuery(equal("deleted", Boolean.toString(deleted)));
            if (pendingOnly) {
                options.andQuery(equal("auditPending", "true"));
            }
            if (selectable) {
                options.andQuery(equal("enabled", "true"))
                    .andQuery(equal("usages", usage.name()))
                    .andQuery(equal("auditPending", "false"));
            }
            return client.listAll(CardDesign.class, options.build(), Sort.unsorted()).collectList()
                .flatMap(values -> ordering.sort(values, callsignId))
                .flatMap(sorted -> Flux.fromIterable(sorted.stream()
                        .skip((long) (page - 1) * size).limit(size).toList())
                    .concatMap(this::designView).collectList()
                    .map(items -> new StockModels.Designs(items, page, size, sorted.size())));
        }));
    }

    public Mono<StockModels.DesignView> retryDesignAudit(Actor actor, String callsignId, String designId) {
        return operations.run(() -> callsigns.requireAuditRecovery(actor, callsignId, PermissionNode.P03)
            .flatMap(instance ->
            requireDesign(callsignId, designId).flatMap(design -> design.getSpec().isDeleted()
                    ? requireHiddenAccess(actor, callsignId).thenReturn(design)
                    : Mono.just(design)).flatMap(this::savePendingAudit)
                .flatMap(this::designView)));
    }

    private Mono<StockModels.DesignView> designView(CardDesign design) {
        return CardImageService.Views.load(images, design.getImage(), design.getBackImage())
            .map(views -> StockModels.DesignView.from(design, views.first(), views.second()));
    }

    public record CardBuildStock(StockModels.DesignView design, StockModels.DesignInventory inventory,
                                 String designBusinessRevision) { }

    public Mono<CardBuildStock> forCardBuild(Actor actor, String callsignId, String designId) {
        return operations.run(() -> callsigns.requireAccessible(actor, callsignId)
            .then(Mono.defer(() -> requireDesign(callsignId, designId)))
            .flatMap(design -> design.getSpec().isDeleted()
                ? requireHiddenAccess(actor, callsignId).thenReturn(design) : Mono.just(design))
            .flatMap(design -> inventory(design).flatMap(inventory -> designView(design)
                .map(view -> new CardBuildStock(view, inventory, design.getBusinessRevision())))));
    }

    Mono<CardDesign> requireDesign(String callsignId, String designId) {
        return client.fetch(CardDesign.class, designId)
            .filter(design -> design.getSpec().callsignId().equals(callsignId))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "当前呼号实例中不存在此卡款")));
    }

    public Mono<StockModels.DesignInventories> summaries(Actor actor, String callsignId,
                                                         List<String> designIds) {
        if (designIds == null || designIds.isEmpty() || designIds.size() > 100) {
            throw InputText.invalid("须指定 1–100 个卡款编号");
        }
        var ids = designIds.stream().map(id -> InputText.required(id, "卡款编号", 128)).toList();
        if (new java.util.HashSet<>(ids).size() != ids.size()) {
            throw InputText.invalid("卡款编号不能重复");
        }
        return operations.run(() -> callsigns.requireAccessible(actor, callsignId)
            .thenMany(Flux.fromIterable(ids).concatMap(id -> requireDesign(callsignId, id)
                .flatMap(design -> design.getSpec().isDeleted()
                    ? requireHiddenAccess(actor, callsignId).thenReturn(design) : Mono.just(design))
                .flatMap(this::inventory)))
            .collectList().map(StockModels.DesignInventories::new));
    }

    /** The submission caller holds CardOperations until the complete reservation is persisted. */
    public Mono<Void> requireReservationCapacityWithinOperation(String callsignId, Map<String, Long> quantities) {
        return Flux.fromIterable(quantities.entrySet()).concatMap(entry -> {
            Long quantity = entry.getValue();
            if (quantity == null || quantity < 1) {
                return Mono.error(InputText.invalid("申请预占数量须为正整数"));
            }
            return requireDesign(callsignId, entry.getKey()).flatMap(this::inventory).flatMap(stock ->
                stock.creatable() >= quantity ? Mono.<Void>empty()
                    : Mono.error(conflict("所选卡款当前可用库存不足或不可申请，请重新选择")));
        }).then();
    }

    /** Caller validates access and holds CardOperations through every count and any following write. */
    public Mono<StockModels.DesignInventory> inventory(CardDesign design) {
        var spec = design.getSpec();
        String id = design.getMetadata().getName();
        return occupancyCount(occupancyOptions(design, null)).flatMap(occupied ->
            occupancyCount(occupancyOptions(design, Card.Type.EYEBALL_ONLINE)).flatMap(online ->
                occupancyCount(occupancyOptions(design, Card.Type.EYEBALL_OFFLINE)).flatMap(offline ->
                    Mono.defer(() -> reservations.remaining(spec.callsignId(), id))
                        .switchIfEmpty(Mono.error(new IllegalStateException("申请预占查询未返回数量")))
                        .map(reserved -> {
                            if (occupied < 0 || online < 0 || offline < 0 || online > occupied
                                || offline > occupied - online) {
                                throw new IllegalStateException("卡片分类占用计数与总占用不一致");
                            }
                            if (reserved < 0 || spec.totalQuantity() < 0) {
                                throw new IllegalStateException("卡款总数或申请预占数量无效");
                            }
                            long available = Math.subtractExact(Math.subtractExact(spec.totalQuantity(), occupied), reserved);
                            boolean anomaly = available < 0;
                            boolean usable = spec.isEnabled() && !spec.isDeleted() && spec.usages().any()
                                && design.getPendingAudit() == null;
                            return new StockModels.DesignInventory(id, spec.totalQuantity(), occupied,
                                occupied - online - offline, online, offline, reserved, available,
                                usable && !anomaly ? available : 0, anomaly);
                        }))))
            .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "库存统计暂不可用，请稍后重试；本次未取得可用数量", error));
    }

    private static ListOptions occupancyOptions(CardDesign design, Card.Type usage) {
        var options = ListOptions.builder()
            .andQuery(equal("spec.callsignId", design.getSpec().callsignId()))
            .andQuery(equal("spec.cardDesignId", design.getMetadata().getName()))
            .andQuery(equal("spec.released", "false"));
        if (usage != null) { options.andQuery(equal("type", usage.name())); }
        return options.build();
    }

    private Mono<Long> occupancyCount(ListOptions options) {
        return Mono.defer(() -> client.countBy(Card.class, options))
            .switchIfEmpty(Mono.error(new IllegalStateException("库存索引未返回计数")));
    }

    record CardStock(CardDesign design) { }

    // Creation owns CardOperations; availability validation and the Card write stay in that gate.
    Mono<CardStock> forNewCard(String callsignId, String designId, Long designVersion, Card.Type type) {
        return forNewCards(callsignId, designId, designVersion, type, 1);
    }

    // Batch creation owns the same gate until every successful Card write has updated the index.
    Mono<CardStock> forNewCards(String callsignId, String designId, Long designVersion, Card.Type type, int quantity) {
        if (quantity < 1) { throw InputText.invalid("预制数量须为正整数"); }
        return creationDesign(callsignId, designId, designVersion, type).flatMap(design ->
            creationInventory(design).map(inventory -> {
                if (inventory.available() < quantity) {
                    throw creationConflict(CardCreationConflict.Reason.STOCK_UNAVAILABLE,
                        "卡款可用库存不足，申请预占不可用于普通建卡");
                }
                return new CardStock(design);
            }));
    }

    // The caller first validates the application's own unconverted allocation inside this same gate.
    Mono<CardStock> forReservedCard(String callsignId, String designId,
                                    String designBusinessRevision, Card.Type type) {
        return creationDesign(callsignId, designId, null, type).flatMap(design -> {
            requireBusinessRevision(design, designBusinessRevision);
            return creationInventory(design).map(inventory -> {
                if (inventory.reserved() <= 0 || inventory.totalQuantity() <= inventory.occupied()) {
                    throw creationConflict(CardCreationConflict.Reason.STOCK_UNAVAILABLE,
                        "申请预占已不存在或没有可转换的实体卡库存，请核对办理结果");
                }
                return new CardStock(design);
            });
        });
    }

    private Mono<CardDesign> creationDesign(String callsignId, String designId, Long designVersion, Card.Type type) {
        return requireDesign(callsignId, designId)
            .onErrorMap(ResponseStatusException.class, error -> error.getStatusCode() == HttpStatus.NOT_FOUND
                ? new CardCreationConflict(HttpStatus.NOT_FOUND, CardCreationConflict.Reason.STOCK_UNAVAILABLE,
                    "当前实例中不存在此卡款") : error)
            .flatMap(design -> {
                if (designVersion != null && !designVersion.equals(design.getMetadata().getVersion())) {
                    return Mono.error(creationConflict(CardCreationConflict.Reason.STOCK_CHANGED,
                        "卡款已变化，请刷新预览"));
                }
                if (design.getPendingAudit() != null) {
                    return Mono.error(creationConflict(CardCreationConflict.Reason.STOCK_UNAVAILABLE,
                        "卡款审计尚待补记，请先在库存管理中完成补记"));
                }
                if (!design.getSpec().isEnabled() || design.getSpec().isDeleted()) {
                    return Mono.error(creationConflict(CardCreationConflict.Reason.STOCK_UNAVAILABLE,
                        "卡款已禁用或删除，不能新建卡片"));
                }
                if (!design.getSpec().usages().allows(type)) {
                    return Mono.error(creationConflict(CardCreationConflict.Reason.STOCK_UNAVAILABLE,
                        type == Card.Type.QSL ? "此卡款未开放 QSL 卡片"
                            : type == Card.Type.EYEBALL_OFFLINE
                                ? "此卡款未开放线下眼球卡片"
                                : "此卡款未开放线上眼球卡片"));
                }
                return Mono.just(design);
            });
    }

    private Mono<StockModels.DesignInventory> creationInventory(CardDesign design) {
        return inventory(design).map(inventory -> {
            if (inventory.anomaly()) {
                throw creationConflict(CardCreationConflict.Reason.STOCK_UNAVAILABLE,
                    "卡款库存出现负数，已暂停建卡，请人工核对");
            }
            return inventory;
        });
    }

    // Planned commands retain business revisions while Halo versions remain request-local.
    Mono<CardStock> forNewCardRevisions(String callsignId, String designId,
                                       String designBusinessRevision, Card.Type type) {
        return forNewCard(callsignId, designId, null, type).map(stock -> {
            requireBusinessRevision(stock.design(), designBusinessRevision);
            return stock;
        });
    }

    private static void requireBusinessRevision(CardDesign design, String revision) {
        if (revision == null || revision.isBlank() || !revision.equals(design.getBusinessRevision())) {
            throw creationConflict(CardCreationConflict.Reason.STOCK_CHANGED,
                "卡款已变化或缺少业务修订标识，请重新预览");
        }
    }

    private static CardDesign.Usages requireUsages(CardDesign.Usages usages) {
        if (usages == null) { throw InputText.invalid("须明确指定卡款的三个可用标记"); }
        return usages;
    }

    private Mono<List<AuditEvent.Change>> applyImages(Actor actor, CardDesign design, DesignImageSelection selection) {
        return selectImage(actor, design, selection.front()).singleOptional().flatMap(front -> {
            var back = Objects.equals(selection.front(), selection.back())
                ? Mono.just(front) : selectImage(actor, design, selection.back()).singleOptional();
            return back.map(selected -> {
                var a = front.orElse(null);
                var b = selected.orElse(null);
                requireDistinctPath(a, b);
                for (var retained : design.imagesForRetention()) {
                    requireDistinctPath(retained, a);
                    requireDistinctPath(retained, b);
                }
                var changes = new ArrayList<AuditEvent.Change>();
                addImageChanges(changes, "image", design.getImage(), a);
                addImageChanges(changes, "backImage", design.getBackImage(), b);
                if (!changes.isEmpty()) {
                    design.retainCurrentImage();
                    design.setImage(a);
                    design.setBackImage(b);
                }
                boolean creating = design.getMetadata().getVersion() == null;
                addChange(changes, "displaySide", creating ? null : design.getDisplaySide().name(), selection.displaySide().name());
                addChange(changes, "printSide", creating ? null : design.getPrintSide().name(), selection.printSide().name());
                design.setDisplaySide(selection.displaySide());
                design.setPrintSide(selection.printSide());
                return changes;
            });
        });
    }

    private Mono<CardImage> selectImage(Actor actor, CardDesign design, String name) {
        if (name == null) { return Mono.empty(); }
        if (design.getImage() != null && name.equals(design.getImage().attachmentName())) {
            return Mono.just(design.getImage());
        }
        if (design.getBackImage() != null && name.equals(design.getBackImage().attachmentName())) {
            return Mono.just(design.getBackImage());
        }
        return images.select(actor, name);
    }

    private static void requireDistinctPath(CardImage a, CardImage b) {
        if (a != null && b != null && !a.equals(b) && a.path().equals(b.path())) {
            throw conflict("更换卡款图片须选择不同路径的文件");
        }
    }

    private static void addImageChanges(List<AuditEvent.Change> changes, String prefix, CardImage before, CardImage after) {
        addChange(changes, prefix + "AttachmentName", before == null ? null : before.attachmentName(),
            after == null ? null : after.attachmentName());
        addChange(changes, prefix + "Path", before == null ? null : before.path(), after == null ? null : after.path());
    }

    private static void addUsageChanges(List<AuditEvent.Change> changes, CardDesign.Usages before,
                                       CardDesign.Usages after) {
        addChange(changes, "usages.qsl", before == null ? null : Boolean.toString(before.qsl()),
            Boolean.toString(after.qsl()));
        addChange(changes, "usages.eyeballOnline", before == null ? null : Boolean.toString(before.eyeballOnline()),
            Boolean.toString(after.eyeballOnline()));
        addChange(changes, "usages.eyeballOffline", before == null ? null : Boolean.toString(before.eyeballOffline()),
            Boolean.toString(after.eyeballOffline()));
    }

    private static CardCreationConflict creationConflict(CardCreationConflict.Reason reason, String message) {
        return new CardCreationConflict(reason, message);
    }

    private Mono<CardDesign> savePendingAudit(CardDesign design) {
        if (design.getPendingAudit() == null) {
            return Mono.just(design);
        }
        return audit.append(design.getPendingAudit()).then(Mono.defer(() -> {
            design.setPendingAudit(null);
            return operations.write(client.update(design));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "卡款已保存，审计追加或确认失败；请查询当前记录并补记，勿重新新增", error));
    }

    private static void requireVersion(Long version) {
        if (version == null || version < 0) { throw InputText.invalid("须提供当前库存记录版本"); }
    }

    private Mono<CallsignInstance> requireHiddenAccess(Actor actor, String callsignId) {
        return callsigns.requireAccessible(actor, callsignId).flatMap(instance ->
            instance.getSpec().blocked() && actor.superuser()
                ? Mono.just(instance)
                : callsigns.requireManagement(actor, callsignId, PermissionNode.P03));
    }

    private static void requireEditable(AuditEvent pending, boolean deleted, Long version, Long current) {
        requireVersion(version);
        if (deleted) { throw conflict("已删除记录不能编辑"); }
        if (pending != null) { throw conflict("库存记录有审计待补记，请先补记"); }
        if (!version.equals(current)) { throw conflict("库存记录已被修改，请重新读取后操作"); }
    }

    private static void addChange(List<AuditEvent.Change> changes, String field,
                                  String before, String after) {
        if (!java.util.Objects.equals(before, after)) {
            changes.add(new AuditEvent.Change(field, before, after));
        }
    }

    private static AuditEvent stockEvent(String id, String callsignId, String kind,
                                         String action, Actor actor,
                                         Instant now, List<AuditEvent.Change> changes) {
        return new AuditEvent(id + ":" + action.toLowerCase() + ":" + UUID.randomUUID(),
            now, actor.username(), callsignId, kind, id, action, changes);
    }

    private static String designDigest(String name, CardDesign.Usages usages, String designVersion,
                                       boolean enabled, DesignImageSelection selection, long qsoCapacity,
                                       long totalQuantity) {
        // 单图默认选面沿用旧摘要，升级前的新增请求仍可安全重试。
        String base = RequestIdentity.digest(name, Boolean.toString(usages.qsl()), Boolean.toString(usages.eyeballOnline()),
            Boolean.toString(usages.eyeballOffline()), designVersion, Boolean.toString(enabled),
            selection.front(), Long.toString(qsoCapacity), Long.toString(totalQuantity));
        if (selection.back() == null && selection.displaySide() == CardDesign.Side.FRONT
            && selection.printSide() == CardDesign.Side.BACK) { return base; }
        return RequestIdentity.digest(base, selection.back(), selection.displaySide().name(), selection.printSide().name());
    }

    private static long totalQuantity(Long requested) {
        if (requested == null || requested < 0) { throw InputText.invalid("卡款总数须填写非负整数"); }
        return requested;
    }

    private static long qsoCapacity(Long requested, long fallback) {
        long value = requested == null ? fallback : requested;
        if (value < 1) { throw InputText.invalid("卡款通联容量须为正整数"); }
        return value;
    }

    private static void validatePage(int page, int size) {
        if (page < 1 || size < 1 || size > 100) {
            throw InputText.invalid("页码须大于 0，每页条数须为 1–100");
        }
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

}
