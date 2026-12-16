package com.bi1kbu.qsl.eyeball;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "EyeballActivity",
    plural = "eyeballactivities", singular = "eyeballactivity")
public class EyeballActivity extends AbstractExtension {
    static final Defaults EMPTY_DEFAULTS = new Defaults(null, null, null, null, null);
    static final Defaults ONLINE_DEFAULTS = new Defaults(null, null, "线上", "online", null);

    private Spec spec;
    private String creationDigest;
    private AuditEvent pendingAudit;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec spec) { this.spec = spec; }
    public String getCreationDigest() { return creationDigest; }
    public void setCreationDigest(String creationDigest) { this.creationDigest = creationDigest; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent pendingAudit) { this.pendingAudit = pendingAudit; }

    public record Spec(String callsignId, String name, Defaults defaults) { }

    @Schema(name = "EyeballActivityDefaults")
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Defaults(@Schema(nullable = true) String exchangeDate, @Schema(nullable = true) String exchangeTime,
                           @Schema(nullable = true) String myCity, @Schema(nullable = true) String myCityIntl,
                           @Schema(nullable = true) String message) { }

    @Schema(name = "EyeballActivitySnapshot")
    public record Snapshot(String id, String name) { }

    public static Snapshot defaultSnapshot(String callsignId) {
        return new Snapshot("eyeball-activity-default-" + RequestIdentity.digest(callsignId).substring(0, 32),
            "日常换卡");
    }

    public static Snapshot onlineSnapshot(String callsignId) {
        return new Snapshot("eyeball-activity-online-" + RequestIdentity.digest(callsignId).substring(0, 32),
            "线上换卡");
    }

    Snapshot snapshot() {
        return new Snapshot(getMetadata().getName(), spec.name());
    }
}
