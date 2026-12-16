package com.bi1kbu.qsl.reference;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "EquipmentModel",
    plural = "equipmentmodels", singular = "equipmentmodel")
public class EquipmentModel extends AbstractExtension {
    private Spec spec;
    private AuditEvent pendingAudit;
    private String creationDigest;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec spec) { this.spec = spec; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent event) { pendingAudit = event; }
    public String getCreationDigest() { return creationDigest; }
    public void setCreationDigest(String value) { creationDigest = value; }

    public enum Category { RIG, ANTENNA, FEEDLINE }
    public enum Review { APPROVED, PENDING, LINKED, IGNORED }

    public record Spec(Category category, String brand, String model, List<String> aliases,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String ratedPower,
                       String source, boolean deleted, Review review,
                       String originalName, String linkedModelId,
                       String createdBy, Instant createdAt, String updatedBy, Instant updatedAt,
                       @Schema(nullable = true) String chineseName) {
        public Spec { aliases = List.copyOf(aliases); }

        public Spec(Category category, String brand, String model, List<String> aliases,
                    String ratedPower, String source, boolean deleted, Review review,
                    String originalName, String linkedModelId, String createdBy, Instant createdAt,
                    String updatedBy, Instant updatedAt) {
            this(category, brand, model, aliases, ratedPower, source, deleted, review,
                originalName, linkedModelId, createdBy, createdAt, updatedBy, updatedAt, null);
        }

        public String name() { return brand == null ? model : brand + " " + model; }

        public String displayName(String chineseBrand) {
            if (chineseBrand == null && chineseName == null) { return name(); }
            String labelBrand = chineseBrand == null ? brand : chineseBrand;
            String labelModel = chineseName == null ? model : chineseName;
            return name() + "（" + (labelBrand == null ? labelModel : labelBrand + " " + labelModel) + "）";
        }
    }
}
