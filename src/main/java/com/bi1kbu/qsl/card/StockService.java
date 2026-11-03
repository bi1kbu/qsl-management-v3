package com.bi1kbu.qsl.card;

import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.or;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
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
public class StockService {
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final CardOperations operations;
    private final AuditWriter audit;
    private final CardImageService images;
    private final CardDesignOrdering ordering;

    @Autowired
    public StockService(ReactiveExtensionClient client, CallsignService callsigns,
                        CardOperations operations, AuditWriter audit, CardImageService images,
                        CardDesignOrdering ordering) {
        this.client = client;
        this.callsigns = callsigns;
        this.operations = operations;
        this.audit = audit;
        this.images = images;
        this.ordering = ordering;
    }

    public StockService(ReactiveExtensionClient client, CallsignService callsigns,
                        CardOperations operations, AuditWriter audit, CardImageService images) {
        this(client, callsigns, operations, audit, images,
            new CardDesignOrdering(client, callsigns, operations, audit));
    }

    public Mono<StockModels.DesignView> createDesign(Actor actor, String callsignId,
                                                    StockModels.CreateDesign input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .flatMap(instance -> {
                String name = InputText.required(input.name(), "卡款名称", 128);
                String imageAttachmentName = InputText.optional(input.imageAttachmentName(), "图片附件编号", 253);
                var purpose = input.purpose() == null ? CardDesign.Purpose.QSL : input.purpose();
                String designVersion = InputText.optional(input.designVersion(), "设计版本", 128);
                boolean enabled = input.enabled() == null || input.enabled();
                long qsoCapacity = qsoCapacity(input.qsoCapacity(), 1);
                String digest = designDigest(name, purpose, designVersion, enabled, imageAttachmentName,
                    qsoCapacity);
                String id = RequestIdentity.name("card-design",
                    callsignId + ":" + actor.username(), input.requestId());
                return client.fetch(CardDesign.class, id)
                    .flatMap(design -> {
                        var spec = design.getSpec();
                        String originalDigest = design.getCreationDigest() == null
                            ? designDigest(spec.name(), CardDesign.Purpose.QSL, null, true,
                                design.getImage() == null ? null : design.getImage().attachmentName())
                            : design.getCreationDigest();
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
                        design.setSpec(new CardDesign.Spec(callsignId, name, purpose, designVersion,
                            enabled, false, qsoCapacity, actor.username(), now, actor.username(), now));
                        design.setCreationDigest(digest);
                        design.setBusinessRevision(UUID.randomUUID().toString());
                        Mono<CardDesign> selected = imageAttachmentName == null ? Mono.just(design)
                            : images.select(actor, imageAttachmentName).map(image -> {
                                design.setImage(image);
                                return design;
                            });
                        return selected.flatMap(draft -> {
                            var changes = new ArrayList<AuditEvent.Change>();
                            changes.add(new AuditEvent.Change("name", null, name));
                            changes.add(new AuditEvent.Change("purpose", null, purpose.name()));
                            changes.add(new AuditEvent.Change("designVersion", null, designVersion));
                            changes.add(new AuditEvent.Change("enabled", null, Boolean.toString(enabled)));
                            changes.add(new AuditEvent.Change("qsoCapacity", null, Long.toString(qsoCapacity)));
                            if (draft.getImage() != null) {
                                changes.add(new AuditEvent.Change("imageAttachmentName", null,
                                    draft.getImage().attachmentName()));
                                changes.add(new AuditEvent.Change("imagePath", null, draft.getImage().path()));
                            }
                            draft.setPendingAudit(new AuditEvent(id + ":create", now, actor.username(),
                                callsignId, "CardDesign", id, "CREATE", changes));
                            return operations.write(client.create(draft)).flatMap(this::savePendingAudit);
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
                var purpose = input.purpose() == null ? CardDesign.Purpose.QSL : input.purpose();
                String designVersion = InputText.optional(input.designVersion(), "设计版本", 128);
                boolean enabled = input.enabled() == null || input.enabled();
                String attachment = InputText.optional(input.imageAttachmentName(), "图片附件编号", 253);
                var previous = design.getSpec();
                long qsoCapacity = qsoCapacity(input.qsoCapacity(), previous.effectiveQsoCapacity());
                CardImage oldImage = design.getImage();
                Mono<CardImage> chosen = oldImage != null && oldImage.attachmentName().equals(attachment)
                    ? Mono.just(oldImage) : attachment == null ? Mono.empty() : images.select(actor, attachment);
                return chosen.map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())
                    .flatMap(selected -> {
                        CardImage nextImage = selected.orElse(null);
                        if (oldImage != null && nextImage != null && !oldImage.equals(nextImage)
                            && oldImage.path().equals(nextImage.path())) {
                            return Mono.error(conflict("更换卡款图片须选择不同路径的文件"));
                        }
                        if (design.getCreationDigest() == null) {
                            design.setCreationDigest(designDigest(previous.name(), CardDesign.Purpose.QSL,
                                null, true, oldImage == null ? null : oldImage.attachmentName()));
                        }
                        if (!java.util.Objects.equals(oldImage, nextImage)) {
                            design.retainCurrentImage();
                            design.setImage(nextImage);
                        }
                        Instant now = Instant.now();
                        design.setSpec(new CardDesign.Spec(previous.callsignId(), name, purpose,
                            designVersion, enabled, false, qsoCapacity, previous.createdBy(), previous.createdAt(),
                            actor.username(), now));
                        var changes = new ArrayList<AuditEvent.Change>();
                        addChange(changes, "name", previous.name(), name);
                        addChange(changes, "purpose", previous.effectivePurpose().name(), purpose.name());
                        addChange(changes, "designVersion", previous.designVersion(), designVersion);
                        addChange(changes, "enabled", Boolean.toString(previous.isEnabled()), Boolean.toString(enabled));
                        addChange(changes, "qsoCapacity", Long.toString(previous.effectiveQsoCapacity()),
                            Long.toString(qsoCapacity));
                        addChange(changes, "imageAttachmentName", oldImage == null ? null : oldImage.attachmentName(),
                            nextImage == null ? null : nextImage.attachmentName());
                        addChange(changes, "imagePath", oldImage == null ? null : oldImage.path(),
                            nextImage == null ? null : nextImage.path());
                        if (changes.isEmpty()) { return Mono.just(design); }
                        design.setBusinessRevision(UUID.randomUUID().toString());
                        design.setPendingAudit(stockEvent(designId, callsignId, "CardDesign", "UPDATE",
                            actor, now, changes));
                        return operations.write(client.update(design)).flatMap(this::savePendingAudit);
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
                var old = design.getSpec();
                Instant now = Instant.now();
                if (design.getCreationDigest() == null) {
                    design.setCreationDigest(designDigest(old.name(), CardDesign.Purpose.QSL,
                        null, true, design.getImage() == null ? null : design.getImage().attachmentName()));
                }
                design.setSpec(new CardDesign.Spec(old.callsignId(), old.name(), old.purpose(),
                    old.designVersion(), old.enabled(), true, old.createdBy(), old.createdAt(),
                    actor.username(), now));
                design.setBusinessRevision(UUID.randomUUID().toString());
                design.setPendingAudit(stockEvent(designId, callsignId, "CardDesign", "SOFT_DELETE",
                    actor, now, List.of(new AuditEvent.Change("deleted", "false", "true"))));
                return operations.write(client.update(design)).flatMap(this::savePendingAudit);
            }).flatMap(this::designView));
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
                    .andQuery(or(equal("purpose", usage == Card.Type.QSL ? "QSL" : "EYEBALL"),
                        equal("purpose", "BOTH")))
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
        return images.view(design.getImage()).map(image -> StockModels.DesignView.from(design, image))
            .defaultIfEmpty(StockModels.DesignView.from(design, null));
    }

    public Mono<StockModels.BatchView> createBatch(Actor actor, String callsignId,
                                                  StockModels.CreateBatch input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .flatMap(instance -> {
                String name = InputText.required(input.name(), "批次名称", 128);
                String designId = InputText.required(input.cardDesignId(), "卡款编号", 128);
                validateQuantities(input.totalQuantity(), input.initialAvailable());
                boolean enabled = input.enabled() == null || input.enabled();
                String digest = batchDigest(designId, name, input.totalQuantity(), input.initialAvailable(), enabled);
                String id = RequestIdentity.name("card-batch",
                    callsignId + ":" + actor.username(), input.requestId());
                return client.fetch(CardBatch.class, id)
                    .flatMap(batch -> {
                        var spec = batch.getSpec();
                        String originalDigest = batch.getCreationDigest() == null
                            ? batchDigest(spec.cardDesignId(), spec.name(), spec.totalQuantity(),
                                spec.initialAvailable(), true) : batch.getCreationDigest();
                        if (!spec.callsignId().equals(callsignId)
                            || !spec.createdBy().equals(actor.username()) || !originalDigest.equals(digest)) {
                            return Mono.error(conflict("此请求编号已用于其他批次创建内容，请重新发起"));
                        }
                        return (spec.isDeleted()
                            ? requireHiddenAccess(actor, callsignId).thenReturn(batch)
                            : Mono.just(batch)).flatMap(this::savePendingAudit);
                    })
                    .switchIfEmpty(Mono.defer(() -> requireDesign(callsignId, designId).flatMap(design -> {
                        if (design.getPendingAudit() != null) {
                            return Mono.error(conflict("卡款尚有审计待补记，请先补记后再新增批次"));
                        }
                        if (design.getSpec().isDeleted()) {
                            return Mono.error(conflict("已软删除卡款不能新增批次"));
                        }
                        var batch = new CardBatch();
                        Instant now = Instant.now();
                        batch.setMetadata(RequestIdentity.metadata(id));
                        batch.setSpec(new CardBatch.Spec(callsignId, designId, name,
                            input.totalQuantity(), input.initialAvailable(), enabled, false,
                            actor.username(), now, actor.username(), now));
                        batch.setCreationDigest(digest);
                        batch.setBusinessRevision(UUID.randomUUID().toString());
                        batch.setPendingAudit(new AuditEvent(id + ":create", now, actor.username(),
                            callsignId, "CardBatch", id, "CREATE", List.of(
                                new AuditEvent.Change("cardDesignId", null, designId),
                                new AuditEvent.Change("name", null, name),
                                new AuditEvent.Change("totalQuantity", null, input.totalQuantity().toString()),
                                new AuditEvent.Change("initialAvailable", null, input.initialAvailable().toString()),
                                new AuditEvent.Change("enabled", null, Boolean.toString(enabled)))));
                        return operations.write(client.create(batch)).flatMap(this::savePendingAudit);
                    })))
                    .flatMap(this::inventory);
            }));
    }

    public Mono<StockModels.BatchView> getBatch(Actor actor, String callsignId, String batchId) {
        return operations.run(() -> callsigns.requireAccessible(actor, callsignId)
            .then(Mono.defer(() -> requireBatch(callsignId, batchId)))
            .flatMap(batch -> batch.getSpec().isDeleted()
                ? requireHiddenAccess(actor, callsignId).thenReturn(batch)
                : Mono.just(batch))
            .flatMap(this::inventory));
    }

    public record CardBuildStock(StockModels.DesignView design, StockModels.BatchView batch,
                                 String designBusinessRevision, String batchBusinessRevision) { }

    public Mono<CardBuildStock> forCardBuild(Actor actor, String callsignId, String batchId) {
        return operations.run(() -> callsigns.requireAccessible(actor, callsignId)
            .then(Mono.defer(() -> requireBatch(callsignId, batchId)))
            .flatMap(batch -> batch.getSpec().isDeleted()
                ? requireHiddenAccess(actor, callsignId).thenReturn(batch) : Mono.just(batch))
            .flatMap(batch -> requireDesign(callsignId, batch.getSpec().cardDesignId())
                .flatMap(design -> design.getSpec().isDeleted()
                    ? requireHiddenAccess(actor, callsignId).thenReturn(design) : Mono.just(design))
                .flatMap(design -> inventory(batch).flatMap(batchView -> designView(design)
                    .map(designView -> new CardBuildStock(designView, batchView,
                        design.getBusinessRevision(), batch.getBusinessRevision()))))));
    }

    public Mono<StockModels.BatchView> updateBatch(Actor actor, String callsignId, String batchId,
                                                   StockModels.UpdateBatch input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .then(Mono.defer(() -> requireBatch(callsignId, batchId))).flatMap(batch -> {
                requireEditable(batch.getPendingAudit(), batch.getSpec().isDeleted(), input.version(),
                    batch.getMetadata().getVersion());
                String name = InputText.required(input.name(), "批次名称", 128);
                validateQuantities(input.totalQuantity(), input.initialAvailable());
                boolean enabled = input.enabled() == null || input.enabled();
                String reason = InputText.optional(input.reason(), "数量调整原因", 500);
                return inventory(batch).flatMap(current -> {
                    if (current.occupied() > input.initialAvailable()) {
                        return Mono.error(conflict("初始可用库存不能小于未释放卡片占用数"));
                    }
                    var old = batch.getSpec();
                    if (batch.getCreationDigest() == null) {
                        batch.setCreationDigest(batchDigest(old.cardDesignId(), old.name(),
                            old.totalQuantity(), old.initialAvailable(), true));
                    }
                    var changes = new ArrayList<AuditEvent.Change>();
                    addChange(changes, "name", old.name(), name);
                    addChange(changes, "totalQuantity", Long.toString(old.totalQuantity()),
                        input.totalQuantity().toString());
                    addChange(changes, "initialAvailable", Long.toString(old.initialAvailable()),
                        input.initialAvailable().toString());
                    addChange(changes, "enabled", Boolean.toString(old.isEnabled()), Boolean.toString(enabled));
                    if (changes.isEmpty()) { return Mono.just(batch); }
                    if (old.totalQuantity() != input.totalQuantity()
                        || old.initialAvailable() != input.initialAvailable()) {
                        changes.add(new AuditEvent.Change("quantityReason", null, reason));
                    }
                    Instant now = Instant.now();
                    batch.setSpec(new CardBatch.Spec(old.callsignId(), old.cardDesignId(), name,
                        input.totalQuantity(), input.initialAvailable(), enabled, false,
                        old.createdBy(), old.createdAt(), actor.username(), now));
                    batch.setBusinessRevision(UUID.randomUUID().toString());
                    batch.setPendingAudit(stockEvent(batchId, callsignId, "CardBatch", "UPDATE",
                        actor, now, changes));
                    return operations.write(client.update(batch)).flatMap(this::savePendingAudit);
                }).flatMap(this::inventory);
            }));
    }

    public Mono<StockModels.BatchView> softDeleteBatch(Actor actor, String callsignId,
                                                       String batchId, StockModels.ChangeStock input) {
        return operations.run(() -> callsigns.requireManagement(actor, callsignId, PermissionNode.P03)
            .then(Mono.defer(() -> requireBatch(callsignId, batchId))).flatMap(batch -> {
                requireVersion(input.version());
                if (batch.getSpec().isDeleted()) { return savePendingAudit(batch); }
                requireEditable(batch.getPendingAudit(), false, input.version(), batch.getMetadata().getVersion());
                var old = batch.getSpec();
                if (batch.getCreationDigest() == null) {
                    batch.setCreationDigest(batchDigest(old.cardDesignId(), old.name(),
                        old.totalQuantity(), old.initialAvailable(), true));
                }
                Instant now = Instant.now();
                batch.setSpec(new CardBatch.Spec(old.callsignId(), old.cardDesignId(), old.name(),
                    old.totalQuantity(), old.initialAvailable(), old.enabled(), true,
                    old.createdBy(), old.createdAt(), actor.username(), now));
                batch.setBusinessRevision(UUID.randomUUID().toString());
                batch.setPendingAudit(stockEvent(batchId, callsignId, "CardBatch", "SOFT_DELETE",
                    actor, now, List.of(new AuditEvent.Change("deleted", "false", "true"))));
                return operations.write(client.update(batch)).flatMap(this::savePendingAudit);
            }).flatMap(this::inventory));
    }

    public Mono<StockModels.Batches> listBatches(Actor actor, String callsignId, String designId,
                                                 int page, int size) {
        return listBatches(actor, callsignId, designId, page, size, false, false);
    }

    public Mono<StockModels.Batches> listBatches(Actor actor, String callsignId, String designId,
                                                 int page, int size, boolean deleted, boolean selectable) {
        return listBatches(actor, callsignId, designId, page, size, deleted, selectable, Card.Type.QSL);
    }

    public Mono<StockModels.Batches> listBatches(Actor actor, String callsignId, String designId,
                                                 int page, int size, boolean deleted, boolean selectable,
                                                 Card.Type usage) {
        return batchesPage(actor, callsignId, designId, page, size, false, deleted, selectable, usage);
    }

    public Mono<StockModels.Batches> pendingBatches(Actor actor, String callsignId, String designId,
                                                    int page, int size) {
        return batchesPage(actor, callsignId, designId, page, size, true, false, false, Card.Type.QSL);
    }

    private Mono<StockModels.Batches> batchesPage(Actor actor, String callsignId, String designId,
                                                  int page, int size, boolean pendingOnly,
                                                  boolean deleted, boolean selectable, Card.Type usage) {
        validatePage(page, size);
        if (deleted && selectable) { throw InputText.invalid("可选批次不包含已删除记录"); }
        String selectedDesign = InputText.optional(designId, "卡款编号", 128);
        if (selectable && selectedDesign == null) {
            throw InputText.invalid("筛选可选批次须指定卡款");
        }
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
                    .andQuery(equal("auditPending", "false"));
            }
            if (selectedDesign != null) {
                options.andQuery(equal("spec.cardDesignId", selectedDesign));
            }
            Mono<Void> selection = selectedDesign == null ? Mono.empty()
                : requireDesign(callsignId, selectedDesign).flatMap(design -> {
                    if (selectable && (design.getSpec().isDeleted() || !design.getSpec().isEnabled()
                        || design.getPendingAudit() != null
                        || !allowsUsage(design.getSpec().effectivePurpose(), usage))) {
                        return Mono.error(conflict(usage == Card.Type.QSL
                            ? "此卡款当前不可用于新建 QSL 卡片"
                            : usage == Card.Type.EYEBALL_OFFLINE ? "此卡款当前不可用于新建线下眼球卡片"
                                : "此卡款当前不可用于新建线上眼球卡片"));
                    }
                    return Mono.<Void>empty();
                });
            return selection.then(Mono.defer(() -> client.listBy(CardBatch.class,
                    options.build(), pageRequest(page, size))))
                .flatMap(result -> Flux.fromIterable(result.getItems()).concatMap(this::inventory)
                    .collectList().map(items -> new StockModels.Batches(items, page, size, result.getTotal())));
        }));
    }

    public Mono<StockModels.BatchView> retryBatchAudit(Actor actor, String callsignId, String batchId) {
        return operations.run(() -> callsigns.requireAuditRecovery(actor, callsignId, PermissionNode.P03)
            .flatMap(instance ->
            requireBatch(callsignId, batchId).flatMap(batch -> batch.getSpec().isDeleted()
                    ? requireHiddenAccess(actor, callsignId).thenReturn(batch)
                    : Mono.just(batch)).flatMap(this::savePendingAudit).flatMap(this::inventory)));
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
                .flatMap(this::summarizeDesign)))
            .collectList().map(StockModels.DesignInventories::new));
    }

    private Mono<StockModels.DesignInventory> summarizeDesign(CardDesign design) {
        String id = design.getMetadata().getName();
        var spec = design.getSpec();
        boolean usable = spec.isEnabled() && !spec.isDeleted() && design.getPendingAudit() == null;
        // Include hidden/disabled batches in anomaly detection, but never in new-card availability.
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", spec.callsignId()))
            .andQuery(equal("spec.cardDesignId", id)).build();
        return client.listAll(CardBatch.class, options, Sort.by("metadata.name"))
            .concatMap(this::inventory)
            .reduce(new StockModels.DesignInventory(id, 0, false), (summary, batch) -> {
                boolean contributes = usable && batch.enabled() && !batch.deleted()
                    && !batch.auditPending() && !batch.anomaly();
                return new StockModels.DesignInventory(id,
                    Math.addExact(summary.creatable(), contributes ? batch.available() : 0),
                    summary.anomaly() || batch.anomaly());
            }).onErrorMap(error -> error instanceof ResponseStatusException ? error
                : new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "卡款库存汇总暂不可用，本次未取得可用于新建的数量", error));
    }

    Mono<CardBatch> requireBatch(String callsignId, String batchId) {
        return client.fetch(CardBatch.class, batchId)
            .filter(batch -> batch.getSpec().callsignId().equals(callsignId))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "当前呼号实例中不存在此批次")));
    }

    // The caller holds CardOperations so all counts see the same local card-write boundary.
    Mono<StockModels.BatchView> inventory(CardBatch batch) {
        var spec = batch.getSpec();
        var totalOptions = occupancyOptions(batch, null);
        var onlineOptions = occupancyOptions(batch, Card.Type.EYEBALL_ONLINE);
        var offlineOptions = occupancyOptions(batch, Card.Type.EYEBALL_OFFLINE);
        // Soft deletion does not release a physical card, so no query filters deleted cards.
        return occupancyCount(totalOptions).flatMap(occupied -> occupancyCount(onlineOptions)
            .flatMap(onlineEyeballOccupied -> occupancyCount(offlineOptions)
            .map(offlineEyeballOccupied -> {
                if (occupied < 0 || onlineEyeballOccupied < 0 || offlineEyeballOccupied < 0
                    || onlineEyeballOccupied > occupied
                    || offlineEyeballOccupied > occupied - onlineEyeballOccupied) {
                    throw new IllegalStateException("卡片分类占用计数与总占用不一致");
                }
                long available = spec.initialAvailable() - occupied;
                long qslOccupied = occupied - onlineEyeballOccupied - offlineEyeballOccupied;
                return new StockModels.BatchView(batch.getMetadata().getName(), spec.callsignId(),
                    batch.getMetadata().getVersion(), spec.cardDesignId(), spec.name(),
                    spec.totalQuantity(), spec.initialAvailable(), occupied, qslOccupied,
                    onlineEyeballOccupied, offlineEyeballOccupied, available, available < 0,
                    spec.isEnabled(), spec.isDeleted(),
                    spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt(),
                    batch.getPendingAudit() != null);
            }))).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "库存统计暂不可用，请稍后重试；本次未取得可用数量", error));
    }

    private static ListOptions occupancyOptions(CardBatch batch, Card.Type usage) {
        var options = ListOptions.builder()
            .andQuery(equal("spec.callsignId", batch.getSpec().callsignId()))
            .andQuery(equal("spec.batchId", batch.getMetadata().getName()))
            .andQuery(equal("spec.released", "false"));
        if (usage != null) { options.andQuery(equal("type", usage.name())); }
        return options.build();
    }

    private Mono<Long> occupancyCount(ListOptions options) {
        return Mono.defer(() -> client.countBy(Card.class, options))
            .switchIfEmpty(Mono.error(new IllegalStateException("库存索引未返回计数")));
    }

    record CardStock(CardBatch batch, CardDesign design) { }

    // Creation owns CardOperations; stock validation and the subsequent Card write stay in that gate.
    Mono<CardStock> forNewCard(String callsignId, String batchId, Long designVersion,
                              Long batchVersion, Card.Type type) {
        return requireBatch(callsignId, batchId)
            .onErrorMap(ResponseStatusException.class, error -> error.getStatusCode() == HttpStatus.NOT_FOUND
                ? new CardCreationConflict(HttpStatus.NOT_FOUND, CardCreationConflict.Reason.STOCK_UNAVAILABLE,
                    "当前实例中不存在此批次") : error)
            .flatMap(batch -> inventory(batch).flatMap(inventory -> {
                if (batchVersion != null && !batchVersion.equals(batch.getMetadata().getVersion())) {
                    return Mono.error(creationConflict(CardCreationConflict.Reason.STOCK_CHANGED,
                        "批次已变化，请刷新预览"));
                }
                if (batch.getPendingAudit() != null) {
                    return Mono.error(creationConflict(CardCreationConflict.Reason.STOCK_UNAVAILABLE,
                        "批次创建审计尚待补记，请先在库存管理中完成补记"));
                }
                if (!batch.getSpec().isEnabled() || batch.getSpec().isDeleted()) {
                    return Mono.error(creationConflict(CardCreationConflict.Reason.STOCK_UNAVAILABLE,
                        "批次已禁用或软删除，不能新建卡片"));
                }
                if (inventory.anomaly()) {
                    return Mono.error(creationConflict(CardCreationConflict.Reason.STOCK_UNAVAILABLE,
                        "批次库存出现负数，已暂停建卡，请人工核对"));
                }
                if (inventory.available() <= 0) {
                    return Mono.error(creationConflict(CardCreationConflict.Reason.STOCK_UNAVAILABLE,
                        "批次可用库存不足"));
                }
                return requireDesign(callsignId, batch.getSpec().cardDesignId())
                    .onErrorMap(ResponseStatusException.class, error -> error.getStatusCode() == HttpStatus.NOT_FOUND
                        ? new CardCreationConflict(HttpStatus.NOT_FOUND, CardCreationConflict.Reason.STOCK_UNAVAILABLE,
                            "当前实例中不存在此卡款") : error)
                    .map(design -> {
                        if (designVersion != null && !designVersion.equals(design.getMetadata().getVersion())) {
                            throw creationConflict(CardCreationConflict.Reason.STOCK_CHANGED,
                                "卡款已变化，请刷新预览");
                        }
                        if (design.getPendingAudit() != null) {
                            throw creationConflict(CardCreationConflict.Reason.STOCK_UNAVAILABLE,
                                "卡款创建审计尚待补记，请先在库存管理中完成补记");
                        }
                        if (!design.getSpec().isEnabled() || design.getSpec().isDeleted()) {
                            throw creationConflict(CardCreationConflict.Reason.STOCK_UNAVAILABLE,
                                "卡款已禁用或软删除，不能新建卡片");
                        }
                        if (!allowsUsage(design.getSpec().effectivePurpose(), type)) {
                            throw creationConflict(CardCreationConflict.Reason.STOCK_UNAVAILABLE,
                                type == Card.Type.QSL ? "此卡款仅用于眼球业务，不能新建 QSL 卡片"
                                    : type == Card.Type.EYEBALL_OFFLINE
                                        ? "此卡款仅用于 QSL 业务，不能新建线下眼球卡片"
                                        : "此卡款仅用于 QSL 业务，不能新建线上眼球卡片");
                        }
                        return new CardStock(batch, design);
                    });
            }));
    }

    // Planned commands retain business revisions while Halo versions remain request-local.
    Mono<CardStock> forNewCardRevisions(String callsignId, String batchId, String designBusinessRevision,
                                        String batchBusinessRevision, Card.Type type) {
        return forNewCard(callsignId, batchId, null, null, type).map(stock -> {
            if (designBusinessRevision == null || designBusinessRevision.isBlank()
                || !designBusinessRevision.equals(stock.design().getBusinessRevision())) {
                throw creationConflict(CardCreationConflict.Reason.STOCK_CHANGED,
                    "卡款已变化或缺少业务修订标识，请重新预览");
            }
            if (batchBusinessRevision == null || batchBusinessRevision.isBlank()
                || !batchBusinessRevision.equals(stock.batch().getBusinessRevision())) {
                throw creationConflict(CardCreationConflict.Reason.STOCK_CHANGED,
                    "批次已变化或缺少业务修订标识，请重新预览");
            }
            return stock;
        });
    }

    private static boolean allowsUsage(CardDesign.Purpose purpose, Card.Type usage) {
        return purpose == CardDesign.Purpose.BOTH || (usage == Card.Type.QSL
            ? purpose == CardDesign.Purpose.QSL : purpose == CardDesign.Purpose.EYEBALL);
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

    private Mono<CardBatch> savePendingAudit(CardBatch batch) {
        if (batch.getPendingAudit() == null) {
            return Mono.just(batch);
        }
        return audit.append(batch.getPendingAudit()).then(Mono.defer(() -> {
            batch.setPendingAudit(null);
            return operations.write(client.update(batch));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "批次已保存，审计追加或确认失败；请查询当前记录并补记，勿重新新增", error));
    }

    private static PageRequestImpl pageRequest(int page, int size) {
        return PageRequestImpl.of(page, size, Sort.by(Sort.Order.desc("metadata.creationTimestamp"),
            Sort.Order.asc("metadata.name")));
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
        if (deleted) { throw conflict("已软删除记录不能编辑"); }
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

    private static String designDigest(String name, CardDesign.Purpose purpose, String designVersion,
                                       boolean enabled, String imageAttachmentName) {
        return RequestIdentity.digest(name, purpose.name(), designVersion,
            Boolean.toString(enabled), imageAttachmentName);
    }

    private static String designDigest(String name, CardDesign.Purpose purpose, String designVersion,
                                       boolean enabled, String imageAttachmentName, long qsoCapacity) {
        String original = designDigest(name, purpose, designVersion, enabled, imageAttachmentName);
        return qsoCapacity == 1 ? original : RequestIdentity.digest(original, Long.toString(qsoCapacity));
    }

    private static long qsoCapacity(Long requested, long fallback) {
        long value = requested == null ? fallback : requested;
        if (value < 1) { throw InputText.invalid("卡款通联容量须为正整数"); }
        return value;
    }

    private static String batchDigest(String designId, String name, long total,
                                      long initial, boolean enabled) {
        return RequestIdentity.digest(designId, name, Long.toString(total), Long.toString(initial),
            Boolean.toString(enabled));
    }

    private static void validatePage(int page, int size) {
        if (page < 1 || size < 1 || size > 100) {
            throw InputText.invalid("页码须大于 0，每页条数须为 1–100");
        }
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    private static void validateQuantities(Long totalQuantity, Long initialAvailable) {
        if (totalQuantity == null || initialAvailable == null) {
            throw InputText.invalid("批次数量和初始可用库存均须填写");
        }
        if (totalQuantity < 0 || initialAvailable < 0 || initialAvailable > totalQuantity) {
            throw InputText.invalid("数量须满足 0 ≤ 初始可用库存 ≤ 批次数量");
        }
    }
}
