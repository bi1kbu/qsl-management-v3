package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import java.util.List;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/** One atomic ordering document per instance; design and batch facts stay in their own records. */
@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "CardDesignOrder",
    plural = "carddesignorders", singular = "carddesignorder")
public class CardDesignOrder extends AbstractExtension {
    private Spec spec;
    private AuditEvent pendingAudit;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec spec) { this.spec = spec; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent pendingAudit) { this.pendingAudit = pendingAudit; }

    public record Spec(String callsignId, List<String> designIds, String updatedBy, Instant updatedAt) { }
}
