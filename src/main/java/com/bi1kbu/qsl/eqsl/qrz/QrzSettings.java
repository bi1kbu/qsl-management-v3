package com.bi1kbu.qsl.eqsl.qrz;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "QrzSettings",
    plural = "qrzsettings", singular = "qrzsetting")
public class QrzSettings extends AbstractExtension {
    private Spec spec;
    private String businessRevision;
    private AuditEvent pendingAudit;
    private List<String> retiredCredentialRefs = new ArrayList<>();

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public String getBusinessRevision() { return businessRevision; }
    public void setBusinessRevision(String value) { businessRevision = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }
    public List<String> getRetiredCredentialRefs() { return retiredCredentialRefs; }
    public void setRetiredCredentialRefs(List<String> value) {
        retiredCredentialRefs = value == null ? new ArrayList<>() : new ArrayList<>(value);
    }

    /** Apply to the exported copy and again on restore; never reconnect a surviving host Secret. */
    public void clearCredentialReferences() {
        if (spec != null) {
            spec = new Spec(spec.scope(), spec.method(), null, null, spec.updatedBy(), spec.updatedAt(), spec.batchIntervalSeconds());
        }
        retiredCredentialRefs.clear();
    }

    public record Spec(@JsonAlias("callsignId") String scope, QrzSettingsModels.Method method, String xmlCredentialRef,
                       String webCredentialRef, String updatedBy, Instant updatedAt,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Long batchIntervalSeconds) { }
}
