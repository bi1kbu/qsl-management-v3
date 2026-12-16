package com.bi1kbu.qsl.papermail;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;
import tools.jackson.databind.annotation.JsonDeserialize;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "PaperMailSettings",
    plural = "papermailsettings", singular = "papermailsettings")
public class PaperMailSettings extends AbstractExtension {
    private Spec spec;
    private AuditEvent pendingAudit;
    @JsonDeserialize(using = PaperMailPolicyInput.class)
    public enum Policy { AUTO_SEND, MANUAL, AUTO_SKIP }
    public record Spec(String callsignId, Policy produced, Policy dispatched, Policy received,
                       String updatedBy, Instant updatedAt) {
        public Policy policy(PaperMailEvent.Scene scene) {
            return switch (scene) { case PRODUCED -> produced; case DISPATCHED -> dispatched; case RECEIVED -> received; };
        }
    }
    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }
    public static String idFor(String scope) { return "paper-mail-settings-" + RequestIdentity.digest(scope); }
}
