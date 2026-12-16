package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.QslStorage;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/** A frozen target and its write intent; business objects carry no migration annotations. */
@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "V2MigrationItem",
    plural = "v2migrationitems", singular = "v2migrationitem")
public class V2MigrationItem extends AbstractExtension {
    public enum State { PENDING, WRITING, WRITTEN }

    private Spec spec;
    private State state;

    public record Spec(String taskId, int ordinal, String targetKind, String targetName,
                       String expectedJson, String sha256) {
        @Override public String toString() { return "Spec[private migration target]"; }
    }

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public State getState() { return state; }
    public void setState(State value) { state = value; }
    @Override public String toString() { return "V2MigrationItem[private migration target]"; }
}
