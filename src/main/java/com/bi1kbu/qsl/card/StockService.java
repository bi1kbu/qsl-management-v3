package com.bi1kbu.qsl.card;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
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

    public StockService(ReactiveExtensionClient client, CallsignService callsigns,
                        CardOperations operations, AuditWriter audit, CardImageService images) {
        this.client = client;
        this.callsigns = callsigns;
        this.operations = operations;
        this.audit = audit;
        this.images = images;
    }

    public Mono<StockModels.DesignView> createDesign(Actor actor, String callsignId,
                                                    StockModels.CreateDesign input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .flatMap(instance -> {
                String name = InputText.required(input.name(), "卡款名称", 128);
                String imageAttachmentName = InputText.optional(input.imageAttachmentName(), "图片附件编号", 253);
                String id = RequestIdentity.name("card-design",
                    callsignId + ":" + actor.username(), input.requestId());
                return client.fetch(CardDesign.class, id)
                    .flatMap(design -> {
                        var spec = design.getSpec();
                        if (!spec.callsignId().equals(callsignId)
                            || !spec.createdBy().equals(actor.username()) || !spec.name().equals(name)
                            || !Objects.equals(design.getImage() == null ? null : design.getImage().attachmentName(),
                                imageAttachmentName)) {
                            return Mono.error(conflict("此请求编号已用于其他卡款创建内容，请重新发起"));
                        }
                        return savePendingAudit(design);
                    })
                    .switchIfEmpty(Mono.defer(() -> {
                        var design = new CardDesign();
                        Instant now = Instant.now();
                        design.setMetadata(RequestIdentity.metadata(id));
                        design.setSpec(new CardDesign.Spec(callsignId, name,
                            actor.username(), now, actor.username(), now));
                        Mono<CardDesign> selected = imageAttachmentName == null ? Mono.just(design)
                            : images.select(actor, imageAttachmentName).map(image -> {
                                design.setImage(image);
                                return design;
                            });
                        return selected.flatMap(draft -> {
                            var changes = new ArrayList<AuditEvent.Change>();
                            changes.add(new AuditEvent.Change("name", null, name));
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
            .flatMap(this::designView);
    }

    public Mono<StockModels.Designs> listDesigns(Actor actor, String callsignId, int page, int size) {
        return designsPage(actor, callsignId, page, size, false);
    }

    public Mono<StockModels.Designs> pendingDesigns(Actor actor, String callsignId, int page, int size) {
        return designsPage(actor, callsignId, page, size, true);
    }

    private Mono<StockModels.Designs> designsPage(Actor actor, String callsignId, int page, int size,
                                                  boolean pendingOnly) {
        validatePage(page, size);
        return operations.run(() -> callsigns.requireAccessible(actor, callsignId).flatMap(instance -> {
            var options = ListOptions.builder().andQuery(equal("spec.callsignId", callsignId));
            if (pendingOnly) {
                options.andQuery(equal("auditPending", "true"));
            }
            return client.listBy(CardDesign.class, options.build(), pageRequest(page, size))
                .flatMap(result -> Flux.fromIterable(result.getItems()).concatMap(this::designView)
                    .collectList().map(items -> new StockModels.Designs(items, page, size, result.getTotal())));
        }));
    }

    public Mono<StockModels.DesignView> retryDesignAudit(Actor actor, String callsignId, String designId) {
        return operations.run(() -> callsigns.requireAuditRecovery(actor, callsignId, PermissionNode.P03)
            .flatMap(instance ->
            requireDesign(callsignId, designId).flatMap(this::savePendingAudit)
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
                String id = RequestIdentity.name("card-batch",
                    callsignId + ":" + actor.username(), input.requestId());
                return client.fetch(CardBatch.class, id)
                    .flatMap(batch -> {
                        var spec = batch.getSpec();
                        if (!spec.callsignId().equals(callsignId)
                            || !spec.createdBy().equals(actor.username())
                            || !spec.cardDesignId().equals(designId) || !spec.name().equals(name)
                            || spec.totalQuantity() != input.totalQuantity()
                            || spec.initialAvailable() != input.initialAvailable()) {
                            return Mono.error(conflict("此请求编号已用于其他批次创建内容，请重新发起"));
                        }
                        return savePendingAudit(batch);
                    })
                    .switchIfEmpty(Mono.defer(() -> requireDesign(callsignId, designId).flatMap(design -> {
                        if (design.getPendingAudit() != null) {
                            return Mono.error(conflict("卡款尚有审计待补记，请先补记后再新增批次"));
                        }
                        var batch = new CardBatch();
                        Instant now = Instant.now();
                        batch.setMetadata(RequestIdentity.metadata(id));
                        batch.setSpec(new CardBatch.Spec(callsignId, designId, name,
                            input.totalQuantity(), input.initialAvailable(),
                            actor.username(), now, actor.username(), now));
                        batch.setPendingAudit(new AuditEvent(id + ":create", now, actor.username(),
                            callsignId, "CardBatch", id, "CREATE", List.of(
                                new AuditEvent.Change("cardDesignId", null, designId),
                                new AuditEvent.Change("name", null, name),
                                new AuditEvent.Change("totalQuantity", null, input.totalQuantity().toString()),
                                new AuditEvent.Change("initialAvailable", null, input.initialAvailable().toString()))));
                        return operations.write(client.create(batch)).flatMap(this::savePendingAudit);
                    })))
                    .flatMap(this::inventory);
            }));
    }

    public Mono<StockModels.BatchView> getBatch(Actor actor, String callsignId, String batchId) {
        return operations.run(() -> callsigns.requireAccessible(actor, callsignId).flatMap(instance -> requireBatch(callsignId, batchId)
                .flatMap(this::inventory)));
    }

    public Mono<StockModels.Batches> listBatches(Actor actor, String callsignId, String designId,
                                                 int page, int size) {
        return batchesPage(actor, callsignId, designId, page, size, false);
    }

    public Mono<StockModels.Batches> pendingBatches(Actor actor, String callsignId, String designId,
                                                    int page, int size) {
        return batchesPage(actor, callsignId, designId, page, size, true);
    }

    private Mono<StockModels.Batches> batchesPage(Actor actor, String callsignId, String designId,
                                                  int page, int size, boolean pendingOnly) {
        validatePage(page, size);
        String selectedDesign = InputText.optional(designId, "卡款编号", 128);
        return operations.run(() -> callsigns.requireAccessible(actor, callsignId).flatMap(instance -> {
            var options = ListOptions.builder().andQuery(equal("spec.callsignId", callsignId));
            if (pendingOnly) {
                options.andQuery(equal("auditPending", "true"));
            }
            if (selectedDesign != null) {
                options.andQuery(equal("spec.cardDesignId", selectedDesign));
            }
            Mono<Void> selection = selectedDesign == null ? Mono.empty()
                : requireDesign(callsignId, selectedDesign).then();
            return selection.then(Mono.defer(() -> client.listBy(CardBatch.class,
                    options.build(), pageRequest(page, size))))
                .flatMap(result -> Flux.fromIterable(result.getItems()).concatMap(this::inventory)
                    .collectList().map(items -> new StockModels.Batches(items, page, size, result.getTotal())));
        }));
    }

    public Mono<StockModels.BatchView> retryBatchAudit(Actor actor, String callsignId, String batchId) {
        return operations.run(() -> callsigns.requireAuditRecovery(actor, callsignId, PermissionNode.P03)
            .flatMap(instance ->
            requireBatch(callsignId, batchId).flatMap(this::savePendingAudit).flatMap(this::inventory)));
    }

    Mono<CardDesign> requireDesign(String callsignId, String designId) {
        return client.fetch(CardDesign.class, designId)
            .filter(design -> design.getSpec().callsignId().equals(callsignId))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "当前呼号实例中不存在此卡款")));
    }

    Mono<CardBatch> requireBatch(String callsignId, String batchId) {
        return client.fetch(CardBatch.class, batchId)
            .filter(batch -> batch.getSpec().callsignId().equals(callsignId))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "当前呼号实例中不存在此批次")));
    }

    // The caller holds CardOperations so the count cannot observe an in-flight card write.
    Mono<StockModels.BatchView> inventory(CardBatch batch) {
        var spec = batch.getSpec();
        var options = ListOptions.builder()
            .andQuery(equal("spec.callsignId", spec.callsignId()))
            .andQuery(equal("spec.batchId", batch.getMetadata().getName()))
            .andQuery(equal("spec.released", "false"))
            .build();
        // Soft deletion does not release a physical card, so it must not filter this count.
        return Mono.defer(() -> client.countBy(Card.class, options))
            .switchIfEmpty(Mono.error(new IllegalStateException("库存索引未返回计数")))
            .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "库存统计暂不可用，请稍后重试；本次未取得可用数量", error))
            .map(occupied -> {
                long available = spec.initialAvailable() - occupied;
                return new StockModels.BatchView(batch.getMetadata().getName(), spec.callsignId(),
                    batch.getMetadata().getVersion(), spec.cardDesignId(), spec.name(),
                    spec.totalQuantity(), spec.initialAvailable(), occupied, available, available < 0,
                    spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt(),
                    batch.getPendingAudit() != null);
            });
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
