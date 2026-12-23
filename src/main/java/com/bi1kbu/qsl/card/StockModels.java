package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.api.IntegerInput;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class StockModels {
    private StockModels() {
    }

    public record CreateDesign(String requestId, String name, String imageAttachmentName,
                               CardDesign.Usages usages, String designVersion, Boolean enabled,
                               @JsonDeserialize(using = IntegerInput.class) Long qsoCapacity,
                               @JsonDeserialize(using = IntegerInput.class) Long totalQuantity,
                               String frontImageAttachmentName, String backImageAttachmentName,
                               String displaySide, String printSide) {
        public CreateDesign(String requestId, String name, String imageAttachmentName, CardDesign.Usages usages,
                            String designVersion, Boolean enabled, Long qsoCapacity, Long totalQuantity) {
            this(requestId, name, imageAttachmentName, usages, designVersion, enabled, qsoCapacity, totalQuantity,
                null, null, null, null);
        }
    }

    public record UpdateDesign(Long version, String name, CardDesign.Usages usages,
                               String designVersion, Boolean enabled, String imageAttachmentName,
                               @JsonDeserialize(using = IntegerInput.class) Long qsoCapacity,
                               @JsonDeserialize(using = IntegerInput.class) Long totalQuantity,
                               String frontImageAttachmentName, String backImageAttachmentName,
                               String displaySide, String printSide) {
        public UpdateDesign(Long version, String name, CardDesign.Usages usages, String designVersion, Boolean enabled,
                            String imageAttachmentName, Long qsoCapacity, Long totalQuantity) {
            this(version, name, usages, designVersion, enabled, imageAttachmentName, qsoCapacity, totalQuantity,
                null, null, null, null);
        }
    }

    public record ChangeStock(Long version) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record DesignView(String cardDesignId, String callsignId, Long version, String name,
                             CardDesign.Usages usages, String designVersion,
                             boolean enabled, boolean deleted, long qsoCapacity,
                             String createdBy, Instant createdAt,
                             String updatedBy, Instant updatedAt, boolean auditPending,
                             CardImageService.ImageView image, long totalQuantity,
                             CardImageService.ImageView frontImage, CardImageService.ImageView backImage,
                             CardDesign.Side displaySide, CardDesign.Side printSide,
                             CardImageService.ImageView printImage, String designLayoutKey) {
        public static DesignView from(CardDesign design, CardImageService.ImageView front, CardImageService.ImageView back) {
            var spec = design.getSpec();
            var display = design.getDisplaySide() == CardDesign.Side.FRONT ? front : back;
            var print = design.getPrintSide() == CardDesign.Side.FRONT ? front : back;
            return new DesignView(design.getMetadata().getName(), spec.callsignId(),
                design.getMetadata().getVersion(), spec.name(), spec.usages(),
                spec.designVersion(), spec.isEnabled(), spec.isDeleted(), spec.effectiveQsoCapacity(),
                spec.createdBy(), spec.createdAt(),
                spec.updatedBy(), spec.updatedAt(), design.getPendingAudit() != null, display, spec.totalQuantity(),
                front, back, design.getDisplaySide(), design.getPrintSide(), print, design.designLayoutKey());
        }
    }

    public record Designs(List<DesignView> items, int page, int size, long total) {
    }

    public record DesignInventory(String cardDesignId, long totalQuantity, long occupied,
                                  long qslOccupied, long onlineEyeballOccupied, long offlineEyeballOccupied,
                                  long reserved, long available, long creatable, boolean anomaly) { }

    public record DesignInventories(List<DesignInventory> items) { }
}
