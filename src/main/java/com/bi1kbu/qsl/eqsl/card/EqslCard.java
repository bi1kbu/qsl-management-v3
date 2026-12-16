package com.bi1kbu.qsl.eqsl.card;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.eqsl.template.EqslTemplate;
import com.bi1kbu.qsl.qso.CallsignSubject;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "EqslCard", plural = "eqslcards", singular = "eqslcard")
public class EqslCard extends AbstractExtension {
    public record Spec(String callsignId, String qsoId, String createdBy, Instant createdAt) { }
    public record QsoSnapshot(String qsoId, String businessRevision, ApiModels.QsoView data) {
        public String counterpartSubject() {
            return data.callSubject() == null || data.callSubject().isBlank()
                ? CallsignSubject.suggestion(data.call()) : data.callSubject();
        }

        public String stationSubject() { return CallsignSubject.suggestion(data.stationCallsign()); }
    }
    public record Png(CardImage image, String sha256, long bytes) { }
    @Schema(name = "EqslCardSnapshot")
    public record Snapshot(String snapshotId, String requestDigest, QsoSnapshot qso, EqslTemplate.Snapshot template,
                           Png png, String createdBy, Instant createdAt) { }

    private Spec spec;
    private Snapshot currentSnapshot;
    private List<Snapshot> retainedSnapshots = List.of();
    private String businessRevision;
    private boolean voided;
    private String voidReason;
    private String voidedBy;
    private Instant voidedAt;
    private AuditEvent pendingAudit;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public Snapshot getCurrentSnapshot() { return currentSnapshot; }
    public void setCurrentSnapshot(Snapshot value) { currentSnapshot = value; }
    public List<Snapshot> getRetainedSnapshots() { return retainedSnapshots; }
    public void setRetainedSnapshots(List<Snapshot> value) { retainedSnapshots = List.copyOf(value); }
    public String getBusinessRevision() { return businessRevision; }
    public void setBusinessRevision(String value) { businessRevision = value; }
    public boolean getVoided() { return voided; }
    public void setVoided(boolean value) { voided = value; }
    public String getVoidReason() { return voidReason; }
    public void setVoidReason(String value) { voidReason = value; }
    public String getVoidedBy() { return voidedBy; }
    public void setVoidedBy(String value) { voidedBy = value; }
    public Instant getVoidedAt() { return voidedAt; }
    public void setVoidedAt(Instant value) { voidedAt = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }

    public String activeQsoKey() { return voided ? null : spec.callsignId() + ":" + spec.qsoId(); }

    public void retainCurrentSnapshot() {
        var retained = new ArrayList<>(retainedSnapshots);
        if (currentSnapshot != null && !retained.contains(currentSnapshot)) { retained.add(currentSnapshot); }
        retainedSnapshots = List.copyOf(retained);
    }

    public List<CardImage> imagesForRetention() {
        var snapshots = new ArrayList<>(retainedSnapshots);
        if (currentSnapshot != null) { snapshots.add(currentSnapshot); }
        return snapshots.stream().flatMap(snapshot -> java.util.stream.Stream.of(
            snapshot.template().image(), snapshot.png().image())).distinct().toList();
    }
}
