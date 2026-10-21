package com.bi1kbu.qsl.qso;

import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.reference.EquipmentModel;
import com.bi1kbu.qsl.reference.ReferenceContribution;
import java.time.Instant;
import java.util.List;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = "qsl.halo.run", version = "v1alpha1", kind = "Qso",
    plural = "qsos", singular = "qso")
public class Qso extends AbstractExtension {
    private Spec spec;
    private String creationDigest;
    private String activityName;
    private AuditEvent pendingAudit;
    private ReferenceContribution pendingReference;
    private String contactProfileId;
    private List<String> referenceWarnings = List.of();
    private List<EquipmentReference> equipmentReferences = List.of();

    public String getActivityName() { return activityName; }
    public void setActivityName(String value) { activityName = value; }

    public ReferenceContribution getPendingReference() { return pendingReference; }
    public void setPendingReference(ReferenceContribution value) { pendingReference = value; }
    public String getContactProfileId() { return contactProfileId; }
    public void setContactProfileId(String value) { contactProfileId = value; }
    public List<String> getReferenceWarnings() { return referenceWarnings; }
    public void setReferenceWarnings(List<String> value) { referenceWarnings = List.copyOf(value); }
    public List<EquipmentReference> getEquipmentReferences() { return equipmentReferences; }
    public void setEquipmentReferences(List<EquipmentReference> value) { equipmentReferences = List.copyOf(value); }

    /** How equipment was classified when selected; later library adoption is not retroactive. */
    public record EquipmentReference(EquipmentModel.Category category, boolean counterpart,
                                      String modelId, boolean deletedMatch) { }

    public Spec getSpec() {
        return spec;
    }

    public void setSpec(Spec spec) {
        this.spec = spec;
    }

    public String getCreationDigest() {
        return creationDigest;
    }

    public void setCreationDigest(String creationDigest) {
        this.creationDigest = creationDigest;
    }

    public AuditEvent getPendingAudit() {
        return pendingAudit;
    }

    public void setPendingAudit(AuditEvent pendingAudit) {
        this.pendingAudit = pendingAudit;
    }

    public record Spec(String callsignId, String activityId, QsoFields fields,
                       String createdBy, Instant createdAt, String updatedBy, Instant updatedAt) {
    }
}
