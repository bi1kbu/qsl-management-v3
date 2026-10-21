package com.bi1kbu.qsl.callsign;

import com.bi1kbu.qsl.audit.AuditEvent;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = "qsl.halo.run", version = "v1alpha1", kind = "Activity",
    plural = "activities", singular = "activity")
public class Activity extends AbstractExtension {
    private Spec spec;
    private AuditEvent pendingAudit;
    private Details details;
    private String creationDigest;

    public Details getDetails() { return details; }
    public void setDetails(Details details) { this.details = details; }
    public String getCreationDigest() { return creationDigest; }
    public void setCreationDigest(String creationDigest) { this.creationDigest = creationDigest; }

    /** Published default activities predate editable station details. */
    public Details details() { return details == null ? Details.empty() : details; }

    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent pendingAudit) { this.pendingAudit = pendingAudit; }

    public Spec getSpec() {
        return spec;
    }

    public void setSpec(Spec spec) {
        this.spec = spec;
    }

    public record Spec(String callsignId, String name, boolean defaultActivity,
                       String createdBy, Instant createdAt, String updatedBy, Instant updatedAt) {
    }

    public record Details(String description, Instant startsAt, Instant endsAt, String callsignSuffix,
                          Template template, boolean deleted) {
        public static Details empty() { return new Details(null, null, null, null, Template.empty(), false); }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Template(@Schema(nullable = true) String myRig,
                           @Schema(nullable = true) String myAntenna,
                           @Schema(nullable = true) String myFeedline,
                           @Schema(nullable = true) String txPwr,
                           @Schema(nullable = true) String myCity,
                           @Schema(nullable = true) String myGridsquare) {
        public static Template empty() { return new Template(null, null, null, null, null, null); }
    }
}
