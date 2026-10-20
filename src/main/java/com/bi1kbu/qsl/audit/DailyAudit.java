package com.bi1kbu.qsl.audit;

import java.time.LocalDate;
import java.util.List;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = "qsl.halo.run", version = "v1alpha1", kind = "DailyAudit",
    plural = "dailyaudits", singular = "dailyaudit")
public class DailyAudit extends AbstractExtension {
    private Spec spec;

    public Spec getSpec() {
        return spec;
    }

    public void setSpec(Spec spec) {
        this.spec = spec;
    }

    public record Spec(LocalDate date, List<AuditEvent> entries) {
        public Spec {
            entries = List.copyOf(entries);
        }
    }
}
