package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.QslStorage;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/** Durable authority for a reviewed source archive and its immutable target manifest. */
@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "V2MigrationJob",
    plural = "v2migrationjobs", singular = "v2migrationjob")
public class V2MigrationJob extends AbstractExtension {
    public enum State { PREVIEWING, READY, RUNNING, PAUSED, COMPLETED, FAILED }
    public enum Stage { SOURCE, ATTACHMENTS, REVIEW, PREFLIGHT, PREPARE, WRITE, VERIFY, AUDIT, COMPLETE }

    private Spec spec;
    private State state;
    private Stage stage;
    private String reason;
    private V2MigrationSources.Descriptor source;
    private V2MigrationAttachments.Snapshot attachments;
    private V2MigrationTargets.Choices choices;
    private V2MigrationReview.Draft draft;
    private V2MigrationWriter.Descriptor targets;
    private boolean initialized;
    private int total;
    private int completed;
    private Instant finishedAt;

    public record Spec(String actor, Instant accountCreatedAt, Instant createdAt,
                       String browserTimeZone, String serverTimeZone) { }

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public State getState() { return state; }
    public void setState(State value) { state = value; }
    public Stage getStage() { return stage; }
    public void setStage(Stage value) { stage = value; }
    public String getReason() { return reason; }
    public void setReason(String value) { reason = value; }
    public V2MigrationSources.Descriptor getSource() { return source; }
    public void setSource(V2MigrationSources.Descriptor value) { source = value; }
    public V2MigrationAttachments.Snapshot getAttachments() { return attachments; }
    public void setAttachments(V2MigrationAttachments.Snapshot value) { attachments = value; }
    public V2MigrationTargets.Choices getChoices() { return choices; }
    public void setChoices(V2MigrationTargets.Choices value) { choices = value; }
    public V2MigrationReview.Draft getDraft() { return draft; }
    public void setDraft(V2MigrationReview.Draft value) { draft = value; }
    public V2MigrationWriter.Descriptor getTargets() { return targets; }
    public void setTargets(V2MigrationWriter.Descriptor value) { targets = value; }
    public boolean isInitialized() { return initialized; }
    public void setInitialized(boolean value) { initialized = value; }
    public int getTotal() { return total; }
    public void setTotal(int value) { total = value; }
    public int getCompleted() { return completed; }
    public void setCompleted(int value) { completed = value; }
    public Instant getFinishedAt() { return finishedAt; }
    public void setFinishedAt(Instant value) { finishedAt = value; }
    @Override public String toString() { return "V2MigrationJob[private migration plan]"; }
}
