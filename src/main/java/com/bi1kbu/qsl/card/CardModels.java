package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.api.IntegerInput;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.api.QsoInput;
import com.bi1kbu.qsl.qso.QsoDetails;
import com.bi1kbu.qsl.qso.QsoFields;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class CardModels {
    private CardModels() {
    }

    public record CreateCard(String requestId, String cardDesignId, List<String> qsoIds,
                             @JsonDeserialize(contentUsing = IntegerInput.class) Map<String, Long> qsoVersions,
                             @JsonDeserialize(using = IntegerInput.class) Long designVersion) {
        public CreateCard(String requestId, String cardDesignId, List<String> qsoIds) {
            this(requestId, cardDesignId, qsoIds, null, null);
        }

        public CreateCard(String requestId, String cardDesignId, List<String> qsoIds,
                          Map<String, Long> qsoVersions) {
            this(requestId, cardDesignId, qsoIds, qsoVersions, null);
        }
    }

    public record CreateEyeball(String requestId, String cardDesignId, String exchangeId,
                               @JsonDeserialize(using = IntegerInput.class) Long exchangeVersion,
                               @JsonDeserialize(using = IntegerInput.class) Long designVersion) { }

    /** Frozen background-plan expectations, separate from one-request Halo versions. */
    public record PlannedCard(String requestId, String cardDesignId, List<String> qsoIds,
                              Map<String, String> qsoBusinessRevisions,
                              String designBusinessRevision) { }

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

    public record ConfirmPostalReceipt(String requestId,
                                       @JsonDeserialize(using = IntegerInput.class) Long version) { }
    public record RecallPostalDelivery(String requestId,
                                       @JsonDeserialize(using = IntegerInput.class) Long version, String note) { }
    public record CancelPostalRecall(String requestId,
                                     @JsonDeserialize(using = IntegerInput.class) Long version,
                                     String recallId, String reason) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PostalReceiptView(String actor, Instant at) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PostalRecallCancellationView(String reason, String actor, Instant at) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PostalRecallView(String requestId, String actor, Instant at, String note,
                                   PostalRecallCancellationView cancellation) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PostalDeliveryView(Instant dispatchedAt, PostalReceiptView receipt,
                                     List<PostalRecallView> recalls) {
        static PostalDeliveryView from(Card.PostalDelivery delivery) {
            return delivery == null ? null : new PostalDeliveryView(delivery.dispatchedAt(),
                delivery.receipt() == null ? null : new PostalReceiptView(delivery.receipt().actor(), delivery.receipt().at()),
                delivery.recalls().stream().map(recall -> new PostalRecallView(recall.requestId(), recall.actor(),
                    recall.at(), recall.note(), recall.cancellation() == null ? null
                        : new PostalRecallCancellationView(recall.cancellation().reason(), recall.cancellation().actor(),
                            recall.cancellation().at()))).toList());
        }
    }

    public record VoidCard(@JsonDeserialize(using = IntegerInput.class) Long version, String reason) { }

    public record CompleteCard(@JsonDeserialize(using = IntegerInput.class) Long version,
                               @JsonDeserialize(using = ProductionMethodInput.class) Card.ProductionMethod method,
                               String notificationEmail) {
        public CompleteCard(Long version, Card.ProductionMethod method) { this(version, method, null); }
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
                           String designName, Card.Stage stage, boolean released,
                           boolean deleted, List<String> currentQsoIds,
                           List<QsoSnapshotView> qsoSnapshots, Card.Action release,
                           Card.Action deletion, String createdBy, Instant createdAt,
                           String updatedBy, Instant updatedAt, boolean auditPending,
                           CardImageService.ImageView image, Card.Production production,
                           Card.Type type,
                           Card.EyeballSnapshot eyeball, String currentExchangeId, Card.Handover handover, Card.Voiding voiding,
                           PostalDeliveryView postalDelivery, Card.Preissue preissue) {
        public static CardView from(Card card, CardImageService.ImageView image) {
            var spec = card.getSpec();
            return new CardView(card.getMetadata().getName(), card.getMetadata().getVersion(),
                spec.callsignId(), spec.cardDesignId(), spec.designName(), spec.stage(),
                spec.released(), spec.deleted(), card.currentQsoIds().stream().sorted().toList(),
                spec.qsoSnapshots().stream().map(QsoSnapshotView::from).toList(),
                spec.release(), spec.deletion(), spec.createdBy(), spec.createdAt(),
                spec.updatedBy(), spec.updatedAt(), card.getPendingAudit() != null, image,
                card.getProduction(), card.type(), card.getEyeball(),
                card.currentExchangeId(), card.getHandover(), card.getVoiding(), PostalDeliveryView.from(card.getPostalDelivery()), card.getPreissue());
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record CardSummary(String cardId, Long version, String callsignId, String cardDesignId,
                              String designName, Card.Stage stage, boolean released,
                              boolean deleted, int qsoCount, String createdBy, Instant createdAt,
                              String updatedBy, Instant updatedAt, boolean auditPending,
                              Card.Production production, Card.Type type, Card.Handover handover, Card.Voiding voiding,
                              PostalDeliveryView postalDelivery) {
        public static CardSummary from(Card card) {
            var spec = card.getSpec();
            return new CardSummary(card.getMetadata().getName(), card.getMetadata().getVersion(),
                spec.callsignId(), spec.cardDesignId(), spec.designName(), spec.stage(),
                spec.released(), spec.deleted(), spec.qsoSnapshots().size(), spec.createdBy(),
                spec.createdAt(), spec.updatedBy(), spec.updatedAt(), card.getPendingAudit() != null,
                card.getProduction(), card.type(), card.getHandover(), card.getVoiding(), PostalDeliveryView.from(card.getPostalDelivery()));
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record CardActivity(String activityId, String activityName) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record SingleQso(String qsoDate, String timeOn, String band, String mode) {
        static SingleQso from(QsoFields fields) {
            return new SingleQso(fields.qsoDate() == null ? null : fields.qsoDate().toString(),
                fields.timeOn(), fields.band(), fields.mode());
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record QsoDateRange(String firstDate, String lastDate, int datedCount) {
        static QsoDateRange from(List<Card.QsoSnapshot> snapshots) {
            LocalDate first = null;
            LocalDate last = null;
            int count = 0;
            for (var snapshot : snapshots) {
                var date = snapshot.fields().qsoDate();
                if (date == null) {
                    continue;
                }
                count++;
                if (first == null || date.isBefore(first)) {
                    first = date;
                }
                if (last == null || date.isAfter(last)) {
                    last = date;
                }
            }
            return count == 0 ? new QsoDateRange(null, null, 0)
                : new QsoDateRange(first.toString(), last.toString(), count);
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ExchangeTime(String exchangeDate, String exchangeTime) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record CardIdentity(List<String> calls, List<String> stationCallsigns,
                               List<CardActivity> activities, String occasion, SingleQso qso,
                               QsoDateRange qsoDateRange, ExchangeTime exchange) {
        static CardIdentity from(Card card) {
            var calls = new LinkedHashMap<String, String>();
            var stations = new LinkedHashMap<String, String>();
            var eye = card.getEyeball();
            if (eye != null) {
                var fields = eye.fields();
                addCall(calls, fields.call());
                addCall(stations, fields.stationCallsign());
                return new CardIdentity(List.copyOf(calls.values()), List.copyOf(stations.values()),
                    List.of(), eye.occasion(), null, null,
                    new ExchangeTime(fields.exchangeDate(), fields.exchangeTime()));
            }

            var activities = new LinkedHashMap<String, String>();
            var snapshots = card.getSpec().qsoSnapshots();
            for (var snapshot : snapshots) {
                addCall(calls, snapshot.fields().call());
                addCall(stations, snapshot.fields().stationCallsign());
                if (snapshot.activityId() != null) {
                    activities.putIfAbsent(snapshot.activityId(), snapshot.activityName());
                }
            }
            return new CardIdentity(List.copyOf(calls.values()), List.copyOf(stations.values()),
                activities.entrySet().stream().map(entry -> new CardActivity(entry.getKey(), entry.getValue()))
                    .toList(), null,
                snapshots.size() == 1 ? SingleQso.from(snapshots.getFirst().fields()) : null,
                snapshots.size() > 1 ? QsoDateRange.from(snapshots) : null, null);
        }

        private static void addCall(Map<String, String> values, String call) {
            String key = ReceivedCardLinks.key(call);
            if (key != null) {
                values.putIfAbsent(key, call);
            }
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record CardListItem(String cardId, Long version, String callsignId, String cardDesignId,
                               String designName, Card.Stage stage, boolean released,
                               boolean deleted, int qsoCount, String createdBy, Instant createdAt,
                               String updatedBy, Instant updatedAt, boolean auditPending,
                               Card.Production production, CardQuery.Delivery delivery, Card.Type type,
                               Card.Voiding voiding, CardIdentity identity) {
        public static CardListItem from(Card card, CardQuery.Delivery delivery) {
            var summary = CardSummary.from(card);
            return new CardListItem(summary.cardId(), summary.version(), summary.callsignId(),
                summary.cardDesignId(), summary.designName(), summary.stage(),
                summary.released(), summary.deleted(), summary.qsoCount(), summary.createdBy(),
                summary.createdAt(), summary.updatedBy(), summary.updatedAt(), summary.auditPending(),
                summary.production(), delivery, summary.type(), summary.voiding(), CardIdentity.from(card));
        }
    }

    public record Cards(List<CardListItem> items, int page, int size, long total) {
    }
}
