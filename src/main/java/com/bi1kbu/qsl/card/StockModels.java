package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.api.IntegerInput;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class StockModels {
    private StockModels() {
    }

    public record CreateDesign(String requestId, String name, String imageAttachmentName) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record DesignView(String cardDesignId, String callsignId, Long version, String name,
                             String createdBy, Instant createdAt,
                             String updatedBy, Instant updatedAt, boolean auditPending,
                             CardImageService.ImageView image) {
        public static DesignView from(CardDesign design, CardImageService.ImageView image) {
            var spec = design.getSpec();
            return new DesignView(design.getMetadata().getName(), spec.callsignId(),
                design.getMetadata().getVersion(), spec.name(), spec.createdBy(), spec.createdAt(),
                spec.updatedBy(), spec.updatedAt(), design.getPendingAudit() != null, image);
        }
    }

    public record Designs(List<DesignView> items, int page, int size, long total) {
    }

    public record CreateBatch(String requestId, String cardDesignId, String name,
                              @JsonDeserialize(using = IntegerInput.class) Long totalQuantity,
                              @JsonDeserialize(using = IntegerInput.class) Long initialAvailable) {
    }

    public record BatchView(String batchId, String callsignId, Long version, String cardDesignId,
                            String name, long totalQuantity, long initialAvailable,
                            long occupied, long available, boolean anomaly,
                            String createdBy, Instant createdAt,
                            String updatedBy, Instant updatedAt, boolean auditPending) {
    }

    public record Batches(List<BatchView> items, int page, int size, long total) {
    }
}
