package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.api.IntegerInput;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.api.QsoInput;
import com.bi1kbu.qsl.qso.QsoDetails;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class CardModels {
    private CardModels() {
    }

    public record CreateCard(String requestId, String batchId, List<String> qsoIds,
                             @JsonDeserialize(contentUsing = IntegerInput.class) Map<String, Long> qsoVersions,
                             @JsonDeserialize(using = IntegerInput.class) Long designVersion,
                             @JsonDeserialize(using = IntegerInput.class) Long batchVersion) {
        public CreateCard(String requestId, String batchId, List<String> qsoIds) {
            this(requestId, batchId, qsoIds, null, null, null);
        }

        public CreateCard(String requestId, String batchId, List<String> qsoIds,
                          Map<String, Long> qsoVersions) {
            this(requestId, batchId, qsoIds, qsoVersions, null, null);
        }
    }

    public record CreateEyeball(String requestId, String batchId, String exchangeId,
                               @JsonDeserialize(using = IntegerInput.class) Long exchangeVersion,
                               @JsonDeserialize(using = IntegerInput.class) Long designVersion,
                               @JsonDeserialize(using = IntegerInput.class) Long batchVersion) { }

    /** Frozen background-plan expectations, separate from one-request Halo versions. */
    public record PlannedCard(String requestId, String batchId, List<String> qsoIds,
                              Map<String, String> qsoBusinessRevisions,
                              String designBusinessRevision, String batchBusinessRevision) { }

    public record EditEyeball(@JsonDeserialize(using = IntegerInput.class) Long version,
                              EyeballFields fields, String occasion) {
        public EditEyeball(Long version, EyeballFields fields) { this(version, fields, null); }
    }

    public record ChangeHandover(@JsonDeserialize(using = IntegerInput.class) Long version,
                                 @JsonDeserialize(using = HandoverStatusInput.class) Card.HandoverStatus status,
                                 String date, String time) { }

    public record EyeballCardSummary(String exchangeId, long unreleased, long notHandedOver,
                                     long handedOver, long unknown, long released, long voided) { }

    public record ChangeCard(@JsonDeserialize(using = IntegerInput.class) Long version) {
    }

    public record EditNote(@JsonDeserialize(using = IntegerInput.class) Long version, String text) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record NoteView(String cardId, Long version, String text, String updatedBy,
                           Instant updatedAt, boolean auditPending) {
        public static NoteView from(Card card) {
            var note = card.getNote();
            return new NoteView(card.getMetadata().getName(), card.getMetadata().getVersion(),
                note == null ? null : note.text(), note == null ? null : note.actor(),
                note == null ? null : note.at(), card.getPendingAudit() != null);
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record CardActions(String cardId, Long version, Set<String> allowed, String blocking,
                              String parcelId, boolean operationPending) { }

    public record EditCard(@JsonDeserialize(using = IntegerInput.class) Long version,
                           String qsoDate, String timeOn, String stationCallsign, String call,
                           String mode, String band, String freq, String myCity,
                           String myGridsquare, String qth, String address, String gridsquare,
                           String callSubject, String myRig, String myAntenna, String myFeedline,
                           String txPwr, String rig, String antenna, String feedline, String rxPwr, QsoDetails.Input details, Boolean confirmFrequencyConflict, Boolean confirmIncomplete) implements QsoInput.Fields {
        public EditCard(Long version, String qsoDate, String timeOn, String stationCallsign, String call,
                        String mode, String band, String freq, String myCity, String myGridsquare,
                        String qth, String address, String gridsquare, String callSubject, String myRig,
                        String myAntenna, String myFeedline, String txPwr, String rig, String antenna,
                        String feedline, String rxPwr, QsoDetails.Input details, Boolean confirmFrequencyConflict) {
            this(version, qsoDate, timeOn, stationCallsign, call, mode, band, freq, myCity, myGridsquare,
                qth, address, gridsquare, callSubject, myRig, myAntenna, myFeedline, txPwr, rig, antenna,
                feedline, rxPwr, details, confirmFrequencyConflict, false);
        }
        public EditCard(@JsonDeserialize(using = IntegerInput.class) Long version,
                           String qsoDate, String timeOn, String stationCallsign, String call,
                           String mode, String band, String freq, String myCity,
                           String myGridsquare, String qth, String address, String gridsquare,
                           String callSubject, String myRig, String myAntenna, String myFeedline,
                           String txPwr, String rig, String antenna, String feedline, String rxPwr) {
            this(version, qsoDate, timeOn, stationCallsign, call, mode, band, freq, myCity, myGridsquare, qth, address, gridsquare, callSubject, myRig, myAntenna, myFeedline, txPwr, rig, antenna, feedline, rxPwr, null, false);
        }
    }

    public record VoidCard(@JsonDeserialize(using = IntegerInput.class) Long version, String reason) { }

    public record CompleteCard(@JsonDeserialize(using = IntegerInput.class) Long version,
                               @JsonDeserialize(using = ProductionMethodInput.class) Card.ProductionMethod method) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record QsoSnapshotView(String qsoId, String activityId, String qsoDate, String timeOn,
                                  String stationCallsign, String call, String mode, String band,
                                  String freq, String myCity, String myGridsquare, String qth,
                                  String address, String gridsquare, String callSubject, String myRig,
                                  String myAntenna, String myFeedline, String txPwr, String rig,
                                  String antenna, String feedline, String rxPwr, String activityName,
                                  QsoDetails.Input details) {
        public static QsoSnapshotView from(Card.QsoSnapshot snapshot) {
            var fields = snapshot.fields();
            return new QsoSnapshotView(snapshot.qsoId(), snapshot.activityId(),
                fields.qsoDate() == null ? null : fields.qsoDate().toString(), fields.timeOn(),
                fields.stationCallsign(), fields.call(),
                fields.mode(), fields.band(), fields.freq() == null ? null : fields.freq().toPlainString(),
                fields.myCity(), fields.myGridsquare(), fields.qth(), fields.address(), fields.gridsquare(),
                fields.callSubject(), fields.myRig(), fields.myAntenna(), fields.myFeedline(),
                fields.txPwr() == null ? null : fields.txPwr().toPlainString(), fields.rig(),
                fields.antenna(), fields.feedline(), fields.rxPwr() == null ? null : fields.rxPwr().toPlainString(),
                snapshot.activityName(), QsoDetails.Input.from(fields.details()));
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record CardView(String cardId, Long version, String callsignId, String cardDesignId,
                           String batchId, String designName, Card.Stage stage, boolean released,
                           boolean deleted, List<String> currentQsoIds,
                           List<QsoSnapshotView> qsoSnapshots, Card.Action release,
                           Card.Action deletion, String createdBy, Instant createdAt,
                           String updatedBy, Instant updatedAt, boolean auditPending,
                           CardImageService.ImageView image, Card.Production production,
                           Card.Type type,
                           Card.EyeballSnapshot eyeball, String currentExchangeId, Card.Handover handover, Card.Voiding voiding) {
        public static CardView from(Card card, CardImageService.ImageView image) {
            var spec = card.getSpec();
            return new CardView(card.getMetadata().getName(), card.getMetadata().getVersion(),
                spec.callsignId(), spec.cardDesignId(), spec.batchId(), spec.designName(), spec.stage(),
                spec.released(), spec.deleted(), card.currentQsoIds().stream().sorted().toList(),
                spec.qsoSnapshots().stream().map(QsoSnapshotView::from).toList(),
                spec.release(), spec.deletion(), spec.createdBy(), spec.createdAt(),
                spec.updatedBy(), spec.updatedAt(), card.getPendingAudit() != null, image,
                card.getProduction(), card.type(), card.getEyeball(),
                card.currentExchangeId(), card.getHandover(), card.getVoiding());
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record CardSummary(String cardId, Long version, String callsignId, String cardDesignId,
                              String batchId, String designName, Card.Stage stage, boolean released,
                              boolean deleted, int qsoCount, String createdBy, Instant createdAt,
                              String updatedBy, Instant updatedAt, boolean auditPending,
                              Card.Production production, Card.Type type, Card.Handover handover, Card.Voiding voiding) {
        public static CardSummary from(Card card) {
            var spec = card.getSpec();
            return new CardSummary(card.getMetadata().getName(), card.getMetadata().getVersion(),
                spec.callsignId(), spec.cardDesignId(), spec.batchId(), spec.designName(), spec.stage(),
                spec.released(), spec.deleted(), spec.qsoSnapshots().size(), spec.createdBy(),
                spec.createdAt(), spec.updatedBy(), spec.updatedAt(), card.getPendingAudit() != null,
                card.getProduction(), card.type(), card.getHandover(), card.getVoiding());
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record CardListItem(String cardId, Long version, String callsignId, String cardDesignId,
                               String batchId, String designName, Card.Stage stage, boolean released,
                               boolean deleted, int qsoCount, String createdBy, Instant createdAt,
                               String updatedBy, Instant updatedAt, boolean auditPending,
                               Card.Production production, CardQuery.Delivery delivery, Card.Type type, Card.Voiding voiding) {
        public static CardListItem from(Card card, CardQuery.Delivery delivery) {
            var summary = CardSummary.from(card);
            return new CardListItem(summary.cardId(), summary.version(), summary.callsignId(),
                summary.cardDesignId(), summary.batchId(), summary.designName(), summary.stage(),
                summary.released(), summary.deleted(), summary.qsoCount(), summary.createdBy(),
                summary.createdAt(), summary.updatedBy(), summary.updatedAt(), summary.auditPending(),
                summary.production(), delivery, summary.type(), summary.voiding());
        }
    }

    public record Cards(List<CardListItem> items, int page, int size, long total) {
    }
}
