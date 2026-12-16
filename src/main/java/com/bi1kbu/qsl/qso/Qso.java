package com.bi1kbu.qsl.qso;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.reference.EquipmentModel;
import com.bi1kbu.qsl.reference.ReferenceContribution;
import java.time.Instant;
import java.util.List;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "Qso",
    plural = "qsos", singular = "qso")
public class Qso extends AbstractExtension {
    private Spec spec;
    private String businessRevision;

    public String getBusinessRevision() { return businessRevision; }
    public void setBusinessRevision(String value) { businessRevision = value; }
    private List<ImportOrigin> mergedOrigins = List.of();
    private List<SourceIdentity> sourceIdentities = List.of();
    private List<String> importedSourceVersions = List.of();
    private List<QsoMutationReceipt> mutationReceipts = List.of();
    private List<com.bi1kbu.qsl.adif.AdifRetainedValues.Value> retainedValues;

    public List<ImportOrigin> getMergedOrigins() { return mergedOrigins; }
    public void setMergedOrigins(List<ImportOrigin> value) { mergedOrigins = List.copyOf(value); }
    public List<SourceIdentity> getSourceIdentities() { return sourceIdentities; }
    public void setSourceIdentities(List<SourceIdentity> value) { sourceIdentities = List.copyOf(value); }
    public List<String> getImportedSourceVersions() { return importedSourceVersions; }
    public void setImportedSourceVersions(List<String> value) { importedSourceVersions = List.copyOf(value); }
    public List<QsoMutationReceipt> getMutationReceipts() { return mutationReceipts; }
    public void setMutationReceipts(List<QsoMutationReceipt> value) { mutationReceipts = List.copyOf(value); }
    public List<com.bi1kbu.qsl.adif.AdifRetainedValues.Value> getRetainedValues() { return retainedValues; }
    public void setRetainedValues(List<com.bi1kbu.qsl.adif.AdifRetainedValues.Value> value) {
        retainedValues = value == null ? null : List.copyOf(value);
    }
    private String creationDigest;
    private ImportOrigin importOrigin;
    private String activityName;
    private boolean deleted;
    private boolean cardSuppressed;

    public boolean getCardSuppressed() { return cardSuppressed; }
    public void setCardSuppressed(boolean value) { cardSuppressed = value; }
    public boolean cardSuppressionPending() {
        return pendingAudit != null && "ALLOW_CARD".equals(pendingAudit.action());
    }
    private AuditEvent pendingAudit;
    private ReferenceContribution pendingReference;
    private String contactProfileId;
    private List<String> referenceWarnings = List.of();
    private List<EquipmentReference> equipmentReferences = List.of();

    public String getActivityName() { return activityName; }
    public void setActivityName(String value) { activityName = value; }
    public boolean getDeleted() { return deleted; }
    public void setDeleted(boolean value) { deleted = value; }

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

    public ImportOrigin getImportOrigin() { return importOrigin; }
    public void setImportOrigin(ImportOrigin value) { importOrigin = value; }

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
