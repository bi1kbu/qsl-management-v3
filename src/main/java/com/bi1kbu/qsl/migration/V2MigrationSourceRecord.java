package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.QslStorage;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/** Private migration archive, separate from both old sources and normal business objects. */
@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "V2MigrationSourceRecord",
    plural = "v2migrationsourcerecords", singular = "v2migrationsourcerecord")
public class V2MigrationSourceRecord extends AbstractExtension {
    private Spec spec;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }

    /** Ordinal is zero-based in the snapshot's stable GVK/name order. */
    public record Spec(String taskId, int ordinal, V2SourceSnapshot.Source source) {
        @Override public String toString() { return "Spec[private migration source]"; }
    }

    @Override public String toString() { return "V2MigrationSourceRecord[private migration source]"; }
}
