package com.bi1kbu.qsl.printing;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.card.Card;
import java.time.Instant;
import java.util.Objects;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "PrintTemplateBinding",
    plural = "printtemplatebindings", singular = "printtemplatebinding")
public class PrintTemplateBinding extends AbstractExtension {
    private Spec spec;
    private String creationDigest;
    private AuditEvent pendingAudit;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public String getCreationDigest() { return creationDigest; }
    public void setCreationDigest(String value) { creationDigest = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }

    public record Spec(String callsignId, String cardDesignId, Card.Type cardType,
                       String designLayoutKey, String templateId, String templateRevision,
                       String createdBy, Instant createdAt, String updatedBy, Instant updatedAt, boolean deleted) { }

    // 解除的审计完成前仍占用该用途，避免新旧两项同时等待确认。
    public String activeKey() {
        return spec.deleted() && pendingAudit == null ? null
            : key(spec.callsignId(), spec.cardDesignId(), spec.cardType());
    }

    static String key(String scope, String design, Card.Type type) {
        return RequestIdentity.digest(scope, design, type.name());
    }

    public void validateStored() {
        if (spec == null || spec.callsignId() == null || spec.cardDesignId() == null || spec.cardType() == null
            || spec.templateId() == null || spec.templateRevision() == null || spec.designLayoutKey() == null
            || !spec.templateRevision().matches("tr1-[a-f0-9]{64}") || !spec.designLayoutKey().matches("dl1-[a-f0-9]{64}")
            || spec.createdBy() == null || spec.createdBy().isBlank() || spec.createdAt() == null
            || spec.updatedBy() == null || spec.updatedBy().isBlank() || spec.updatedAt() == null
            || creationDigest == null || !creationDigest.matches("[a-f0-9]{64}")) {
            throw InputText.invalid("卡款套打关联资料不完整");
        }
        PrintAccess.id(spec.callsignId());
        PrintAccess.id(spec.cardDesignId());
        PrintAccess.id(spec.templateId());
        if (pendingAudit != null && (!spec.callsignId().equals(pendingAudit.callsignId())
            || !"PrintTemplateBinding".equals(pendingAudit.resource())
            || !Objects.equals(getMetadata().getName(), pendingAudit.objectId())
            || !spec.updatedBy().equals(pendingAudit.actor())
            || spec.deleted() != "DELETE".equals(pendingAudit.action()))) {
            throw InputText.invalid("卡款套打关联的待补审计不一致");
        }
    }
}
