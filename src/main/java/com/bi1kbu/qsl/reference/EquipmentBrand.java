package com.bi1kbu.qsl.reference;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import io.swagger.v3.oas.annotations.media.Schema;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "EquipmentBrand",
    plural = "equipmentbrands", singular = "equipmentbrand")
public class EquipmentBrand extends AbstractExtension {
    private Spec spec;
    private AuditEvent pendingAudit;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }

    public static String id(String englishName) { return ReferenceText.id("brand", ReferenceText.key(englishName)); }

    public record Spec(String name, @Schema(nullable = true) String chineseName) {
        public String label() { return chineseName == null ? name : name + "（" + chineseName + "）"; }
    }
}
