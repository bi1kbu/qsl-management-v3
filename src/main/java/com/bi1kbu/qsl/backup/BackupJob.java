package com.bi1kbu.qsl.backup;

import com.bi1kbu.qsl.QslStorage;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/** Maintenance history is separate from the business data included in an archive. */
@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "BackupJob",
    plural = "backupjobs", singular = "backupjob")
public class BackupJob extends AbstractExtension {
    public enum Kind { BACKUP, RESTORE }
    public enum State { PREPARING, READY, RESTORING, PAUSED, COMPLETED, FAILED, CLEANED }

    private Spec spec;
    private State state;
    private String reason;
    private String sha256;
    private long size;
    private int completed;
    private int total;
    private Boolean detachAccounts;
    private Instant finishedAt;
    private String policyName;
    private boolean dataRestored;
    private boolean restoreInitialized;
    private String manifestSha256;

    public record Spec(Kind kind, String actor, Instant accountCreatedAt, Instant createdAt) { }
    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public State getState() { return state; }
    public void setState(State value) { state = value; }
    public String getReason() { return reason; }
    public void setReason(String value) { reason = value; }
    public String getSha256() { return sha256; }
    public void setSha256(String value) { sha256 = value; }
    public long getSize() { return size; }
    public void setSize(long value) { size = value; }
    public int getCompleted() { return completed; }
    public void setCompleted(int value) { completed = value; }
    public int getTotal() { return total; }
    public void setTotal(int value) { total = value; }
    public Boolean getDetachAccounts() { return detachAccounts; }
    public void setDetachAccounts(Boolean value) { detachAccounts = value; }
    public Instant getFinishedAt() { return finishedAt; }
    public void setFinishedAt(Instant value) { finishedAt = value; }
    public String getPolicyName() { return policyName; }
    public void setPolicyName(String value) { policyName = value; }
    public boolean isDataRestored() { return dataRestored; }
    public void setDataRestored(boolean value) { dataRestored = value; }
    public boolean isRestoreInitialized() { return restoreInitialized; }
    public void setRestoreInitialized(boolean value) { restoreInitialized = value; }
    public String getManifestSha256() { return manifestSha256; }
    public void setManifestSha256(String value) { manifestSha256 = value; }
}
