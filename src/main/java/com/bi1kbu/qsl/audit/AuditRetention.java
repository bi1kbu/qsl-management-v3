package com.bi1kbu.qsl.audit;

import com.bi1kbu.qsl.QslStorage;
import java.time.Instant;
import java.time.LocalDate;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "AuditRetention",
    plural = "auditretentions", singular = "auditretention")
public class AuditRetention extends AbstractExtension {
    public static final String NAME = "audit-retention";
    private Spec spec;
    private AuditEvent pendingAudit;
    private Cleanup lastCleanup;
    private LocalDate lastAutomaticCheck;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }
    public Cleanup getLastCleanup() { return lastCleanup; }
    public void setLastCleanup(Cleanup value) { lastCleanup = value; }
    public LocalDate getLastAutomaticCheck() { return lastAutomaticCheck; }
    public void setLastAutomaticCheck(LocalDate value) { lastAutomaticCheck = value; }

    /** Null days means permanent retention. Updated fields describe policy edits only. */
    public record Spec(Integer days, String updatedBy, Instant updatedAt) { }

    public enum Status { RUNNING, COMPLETED, FAILED, INTERRUPTED }

    public record Cleanup(String id, String actor, boolean automatic, Instant startedAt,
                          Instant finishedAt, LocalDate keepFrom, long deletedDocuments,
                          Status status, String message) { }
}
