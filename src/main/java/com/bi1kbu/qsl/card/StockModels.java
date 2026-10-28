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
                               CardDesign.Purpose purpose, String designVersion,
                               Boolean enabled,
                               @JsonDeserialize(using = IntegerInput.class) Long qsoCapacity) {
        public CreateDesign(String requestId, String name, String imageAttachmentName,
                            CardDesign.Purpose purpose, String designVersion, Boolean enabled) {
            this(requestId, name, imageAttachmentName, purpose, designVersion, enabled, null);
        }
        public CreateDesign(String requestId, String name, String imageAttachmentName) {
            this(requestId, name, imageAttachmentName, null, null, null, null);
        }
    }

    public record UpdateDesign(Long version, String name, CardDesign.Purpose purpose,
                               String designVersion, Boolean enabled,
                               String imageAttachmentName,
                               @JsonDeserialize(using = IntegerInput.class) Long qsoCapacity) {
        public UpdateDesign(Long version, String name, CardDesign.Purpose purpose,
                            String designVersion, Boolean enabled, String imageAttachmentName) {
            this(version, name, purpose, designVersion, enabled, imageAttachmentName, null);
        }
    }

    public record ChangeStock(Long version) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record DesignView(String cardDesignId, String callsignId, Long version, String name,
                             CardDesign.Purpose purpose, String designVersion,
                             boolean enabled, boolean deleted, long qsoCapacity,
                             String createdBy, Instant createdAt,
                             String updatedBy, Instant updatedAt, boolean auditPending,
                             CardImageService.ImageView image) {
        public static DesignView from(CardDesign design, CardImageService.ImageView image) {
            var spec = design.getSpec();
            return new DesignView(design.getMetadata().getName(), spec.callsignId(),
                design.getMetadata().getVersion(), spec.name(), spec.effectivePurpose(),
                spec.designVersion(), spec.isEnabled(), spec.isDeleted(), spec.effectiveQsoCapacity(),
                spec.createdBy(), spec.createdAt(),
                spec.updatedBy(), spec.updatedAt(), design.getPendingAudit() != null, image);
        }
    }

    public record Designs(List<DesignView> items, int page, int size, long total) {
    }

    public record DesignInventory(String cardDesignId, long creatable, boolean anomaly) { }

    public record DesignInventories(List<DesignInventory> items) { }

    public record CreateBatch(String requestId, String cardDesignId, String name,
                              @JsonDeserialize(using = IntegerInput.class) Long totalQuantity,
                              @JsonDeserialize(using = IntegerInput.class) Long initialAvailable,
                              Boolean enabled) {
        public CreateBatch(String requestId, String cardDesignId, String name,
                           Long totalQuantity, Long initialAvailable) {
            this(requestId, cardDesignId, name, totalQuantity, initialAvailable, null);
        }
    }

    public record UpdateBatch(Long version, String name,
                              @JsonDeserialize(using = IntegerInput.class) Long totalQuantity,
                              @JsonDeserialize(using = IntegerInput.class) Long initialAvailable,
                              Boolean enabled, String reason) {
    }

    public record BatchView(String batchId, String callsignId, Long version, String cardDesignId,
                            String name, long totalQuantity, long initialAvailable,
                            long occupied, long qslOccupied, long onlineEyeballOccupied, long offlineEyeballOccupied,
                            long available, boolean anomaly, boolean enabled,
                            boolean deleted,
                            String createdBy, Instant createdAt,
                            String updatedBy, Instant updatedAt, boolean auditPending) {
        public BatchView(String batchId, String callsignId, Long version, String cardDesignId,
                         String name, long totalQuantity, long initialAvailable,
                         long occupied, long available, boolean anomaly, boolean enabled,
                         boolean deleted, String createdBy, Instant createdAt,
                         String updatedBy, Instant updatedAt, boolean auditPending) {
            this(batchId, callsignId, version, cardDesignId, name, totalQuantity, initialAvailable,
                occupied, occupied, 0, 0, available, anomaly, enabled, deleted, createdBy, createdAt,
                updatedBy, updatedAt, auditPending);
        }

        public BatchView(String batchId, String callsignId, Long version, String cardDesignId,
                         String name, long totalQuantity, long initialAvailable,
                         long occupied, long available, boolean anomaly,
                         String createdBy, Instant createdAt,
                         String updatedBy, Instant updatedAt, boolean auditPending) {
            this(batchId, callsignId, version, cardDesignId, name, totalQuantity, initialAvailable,
                occupied, occupied, 0, 0, available, anomaly, true, false, createdBy, createdAt,
                updatedBy, updatedAt, auditPending);
        }
    }

    public record Batches(List<BatchView> items, int page, int size, long total) {
    }
}
