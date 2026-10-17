package com.bi1kbu.qsl.callsign;

import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = "qsl.halo.run", version = "v1alpha1", kind = "Activity",
    plural = "activities", singular = "activity")
public class Activity extends AbstractExtension {
    private Spec spec;

    public Spec getSpec() {
        return spec;
    }

    public void setSpec(Spec spec) {
        this.spec = spec;
    }

    public record Spec(String callsignId, String name, boolean defaultActivity,
                       String createdBy, Instant createdAt, String updatedBy, Instant updatedAt) {
    }
}
