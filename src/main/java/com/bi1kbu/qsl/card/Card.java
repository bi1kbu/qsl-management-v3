package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.qso.QsoFields;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = "qsl.halo.run", version = "v1alpha1", kind = "Card",
    plural = "cards", singular = "card")
public class Card extends AbstractExtension {
    private Spec spec;
    private AuditEvent pendingAudit;
    private CardImage image;
    private Production production;
    private Note note;
    private List<ReturnRecord> returnHistory;

    public Note getNote() { return note; }
    public void setNote(Note value) { note = value; }

    public record Note(String text, String actor, Instant at) { }

    public List<ReturnRecord> getReturnHistory() { return returnHistory == null ? List.of() : returnHistory; }
    public void setReturnHistory(List<ReturnRecord> value) { returnHistory = List.copyOf(value); }

    public record ReturnRecord(String requestId, Stage target, Long version, String actor,
                               Instant at, Production production, String parcelId) { }

    public Production getProduction() {
        return production;
    }

    public void setProduction(Production production) {
        this.production = production;
    }

    public CardImage getImage() {
        return image;
    }

    public void setImage(CardImage image) {
        this.image = image;
    }

    public Spec getSpec() {
        return spec;
    }

    public void setSpec(Spec spec) {
        this.spec = spec;
    }

    public AuditEvent getPendingAudit() {
        return pendingAudit;
    }

    public void setPendingAudit(AuditEvent pendingAudit) {
        this.pendingAudit = pendingAudit;
    }

    public enum Stage {
        CREATION, MADE, REWORK
    }

    public enum ProductionMethod {
        HANDWRITTEN, EXTERNAL_PRINT
    }

    public record Production(ProductionMethod method, String actor, Instant at) {
    }

    public record QsoSnapshot(String qsoId, String activityId, QsoFields fields, String activityName) {
    }

    public record Action(String actor, Instant at) {
    }

    public record Spec(String callsignId, String cardDesignId, String batchId, String designName,
                       List<QsoSnapshot> qsoSnapshots, Stage stage, boolean released,
                       boolean deleted, Action release, Action deletion,
                       String createdBy, Instant createdAt, String updatedBy, Instant updatedAt) {
        public Spec {
            qsoSnapshots = List.copyOf(qsoSnapshots);
        }

        // Historical snapshots stay intact. Only this predicate defines current QSO ownership;
        // business soft deletion deliberately does not participate in it.
        public Set<String> currentQsoIds() {
            return released ? Set.of() : qsoSnapshots.stream().map(QsoSnapshot::qsoId)
                .collect(Collectors.toUnmodifiableSet());
        }

        public Spec editedContentBy(String qsoId, QsoFields fields, String actor, Instant at) {
            var snapshots = qsoSnapshots.stream().map(previous -> previous.qsoId().equals(qsoId)
                ? new QsoSnapshot(previous.qsoId(), previous.activityId(), fields, previous.activityName())
                : previous).toList();
            return new Spec(callsignId, cardDesignId, batchId, designName, snapshots, stage,
                released, deleted, release, deletion, createdBy, createdAt, actor, at);
        }

        public Spec completedBy(String actor, Instant at) {
            return new Spec(callsignId, cardDesignId, batchId, designName, qsoSnapshots, Stage.MADE,
                released, deleted, release, deletion, createdBy, createdAt, actor, at);
        }

        public Spec returnedTo(Stage target, String actor, Instant at) {
            return new Spec(callsignId, cardDesignId, batchId, designName, qsoSnapshots, target,
                released, deleted, release, deletion, createdBy, createdAt, actor, at);
        }

        public Spec releasedBy(String actor, Instant at) {
            return new Spec(callsignId, cardDesignId, batchId, designName, qsoSnapshots, stage,
                true, deleted, new Action(actor, at), deletion, createdBy, createdAt, actor, at);
        }

        public Spec deletedBy(String actor, Instant at) {
            return new Spec(callsignId, cardDesignId, batchId, designName, qsoSnapshots, stage,
                released, true, release, new Action(actor, at), createdBy, createdAt, actor, at);
        }
    }
}
