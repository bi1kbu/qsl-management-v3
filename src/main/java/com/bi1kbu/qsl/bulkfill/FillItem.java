package com.bi1kbu.qsl.bulkfill;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.qso.QsoFieldMerge;
import java.time.Instant;
import java.util.List;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "QsoFillItem",
    plural = "qsofillitems", singular = "qsofillitem")
public class FillItem extends AbstractExtension {
    public enum State { READY, NO_CHANGE, INVALID, APPLIED, SKIPPED, FAILED }
    public record Spec(String taskId, String callsignId, int number, String qsoId,
                       List<QsoFieldMerge.Diff> preview, String previewError) { }

    private Spec spec;
    private State state;
    private List<String> changedFields = List.of();
    private String error;
    private String actor;
    private Instant actorIdentity;
    private Instant attemptedAt;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public State getState() { return state; }
    public void setState(State value) { state = value; }
    public List<String> getChangedFields() { return changedFields; }
    public void setChangedFields(List<String> value) { changedFields = List.copyOf(value); }
    public String getError() { return error; }
    public void setError(String value) { error = value; }
    public String getActor() { return actor; }
    public void setActor(String value) { actor = value; }
    public Instant getActorIdentity() { return actorIdentity; }
    public void setActorIdentity(Instant value) { actorIdentity = value; }
    public Instant getAttemptedAt() { return attemptedAt; }
    public void setAttemptedAt(Instant value) { attemptedAt = value; }
}
