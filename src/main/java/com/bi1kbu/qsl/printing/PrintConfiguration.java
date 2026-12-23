package com.bi1kbu.qsl.printing;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "PrintConfiguration",
    plural = "printconfigurations", singular = "printconfiguration")
public class PrintConfiguration extends AbstractExtension {
    private Spec spec;
    private String creationDigest;
    private AuditEvent pendingAudit;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public String getCreationDigest() { return creationDigest; }
    public void setCreationDigest(String value) { creationDigest = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }

    public enum Kind {
        TEMPLATE, CALIBRATION;

        PrintDocument parse(JsonNode content, String model) {
            if (this == TEMPLATE && model != null) { throw InputText.invalid("模板不能指定打印机型号"); }
            var document = this == TEMPLATE ? PrintDocument.template(content)
                : PrintDocument.calibration(content, model);
            PrintUpload.requireSize(document.json());
            return document;
        }
    }

    public record Spec(String callsignId, Kind kind, PrintDocument document, boolean deleted,
                       String createdBy, Instant createdAt, String updatedBy, Instant updatedAt) {
        // 纸型取物理尺寸。模板旋转和本机队列不参与标定唯一性判断。
        public String calibrationKey() {
            if (kind != Kind.CALIBRATION || deleted) { return null; }
            return RequestIdentity.digest(callsignId, document.printerModel().toLowerCase(Locale.ROOT),
                Double.toString(document.widthMm()), Double.toString(document.heightMm()),
                document.orientation(), document.paperSource(), document.feedMode());
        }
    }

    /** 恢复时复用上传规则，防止绕过字段清理或伪造摘要和唯一键。 */
    public void validateStored() {
        if (spec == null || spec.callsignId() == null || spec.kind() == null || spec.document() == null || spec.document().json() == null
            || spec.createdBy() == null || spec.createdBy().isBlank() || spec.createdAt() == null
            || spec.updatedBy() == null || spec.updatedBy().isBlank() || spec.updatedAt() == null
            || creationDigest == null || !creationDigest.matches("[a-f0-9]{64}")) {
            throw InputText.invalid("打印配置缺少有效的内容或记录信息");
        }
        PrintAccess.id(spec.callsignId());
        var content = PrintUpload.parseJson(spec.document().json());
        if (!spec.document().equals(spec.kind().parse(content, null))) {
            throw InputText.invalid("打印配置与文档内容不一致");
        }
        if (pendingAudit != null && (!spec.callsignId().equals(pendingAudit.callsignId())
            || !"PrintConfiguration".equals(pendingAudit.resource())
            || !Objects.equals(getMetadata().getName(), pendingAudit.objectId()))) {
            throw InputText.invalid("打印配置的待补审计归属不一致");
        }
    }
}
