package com.bi1kbu.qsl.eyeball;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;
import tools.jackson.databind.annotation.JsonDeserialize;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "EyeballExchange",
    plural = "eyeballexchanges", singular = "eyeballexchange")
public class EyeballExchange extends AbstractExtension {
    private Spec spec;
    private String creationDigest;
    private AuditEvent pendingAudit;
    @Schema(nullable = true)
    private Offline offline;
    @Schema(nullable = true)
    private EyeballActivity.Snapshot activity;

    @JsonDeserialize(using = ExchangeKindInput.class)
    public enum Kind { ONLINE, OFFLINE }
    @JsonDeserialize(using = GivingInput.class)
    public enum Giving { GIVEN, NOT_GIVEN, UNKNOWN }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Offline(String occasion, Giving ownGiving, Giving partnerGiving,
                          @Schema(nullable = true) String note) { }

    public Offline getOffline() { return offline; }
    public void setOffline(Offline offline) { this.offline = offline; }
    public EyeballActivity.Snapshot getActivity() { return activity; }
    public void setActivity(EyeballActivity.Snapshot activity) { this.activity = activity; }

    /** Published online registrations have no offline branch. */
    public Kind kind() { return offline == null ? Kind.ONLINE : Kind.OFFLINE; }

    public Spec getSpec() { return spec; }
    public void setSpec(Spec spec) { this.spec = spec; }
    public String getCreationDigest() { return creationDigest; }
    public void setCreationDigest(String creationDigest) { this.creationDigest = creationDigest; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent pendingAudit) { this.pendingAudit = pendingAudit; }

    public record Spec(String callsignId, @Schema(nullable = true) String source, EyeballFields fields,
                       String createdBy, Instant createdAt, String updatedBy, Instant updatedAt) {
    }
}
