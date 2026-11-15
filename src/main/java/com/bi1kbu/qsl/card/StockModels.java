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
                               @JsonDeserialize(using = IntegerInput.class) Long totalQuantity) { }

    public record UpdateDesign(Long version, String name, CardDesign.Usages usages,
                               String designVersion, Boolean enabled, String imageAttachmentName,
                               @JsonDeserialize(using = IntegerInput.class) Long qsoCapacity,
                               @JsonDeserialize(using = IntegerInput.class) Long totalQuantity) { }

    public record ChangeStock(Long version) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record DesignView(String cardDesignId, String callsignId, Long version, String name,
                             CardDesign.Usages usages, String designVersion,
                             boolean enabled, boolean deleted, long qsoCapacity,
                             String createdBy, Instant createdAt,
                             String updatedBy, Instant updatedAt, boolean auditPending,
                             CardImageService.ImageView image, long totalQuantity) {
        public static DesignView from(CardDesign design, CardImageService.ImageView image) {
            var spec = design.getSpec();
            return new DesignView(design.getMetadata().getName(), spec.callsignId(),
                design.getMetadata().getVersion(), spec.name(), spec.usages(),
                spec.designVersion(), spec.isEnabled(), spec.isDeleted(), spec.effectiveQsoCapacity(),
                spec.createdBy(), spec.createdAt(),
                spec.updatedBy(), spec.updatedAt(), design.getPendingAudit() != null, image, spec.totalQuantity());
        }
    }

    public record Designs(List<DesignView> items, int page, int size, long total) {
    }

    public record DesignInventory(String cardDesignId, long totalQuantity, long occupied,
                                  long qslOccupied, long onlineEyeballOccupied, long offlineEyeballOccupied,
                                  long reserved, long available, long creatable, boolean anomaly) { }

    public record DesignInventories(List<DesignInventory> items) { }
}
