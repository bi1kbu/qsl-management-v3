package com.bi1kbu.qsl.card;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Print data only. A card always uses its saved fields, including its original design and image. */
final class PrintCards {
    private PrintCards() { }

    record Page<T>(List<T> items, int page, int size, long total) { }
    record Contents(List<Content> items) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    record Design(String cardDesignId, String name, String designVersion, long qsoCapacity,
                  boolean enabled, CardImageService.ImageView image, CardDesign.Usages usages, boolean auditPending,
                  CardImageService.ImageView frontImage, CardImageService.ImageView backImage,
                  CardDesign.Side displaySide, CardDesign.Side printSide, CardImageService.ImageView printImage,
                  String designLayoutKey) { }

    static Page<Design> designs(StockModels.Designs source) {
        var items = source.items().stream().map(design -> new Design(design.cardDesignId(),
            design.name(), design.designVersion(), design.qsoCapacity(), design.enabled(), design.image(),
            design.usages(), design.auditPending(), design.frontImage(), design.backImage(), design.displaySide(),
            design.printSide(), design.printImage(), design.designLayoutKey())).toList();
        return new Page<>(items, source.page(), source.size(), source.total());
    }

    static boolean eligible(Card card) {
        return !card.getSpec().deleted() && !card.getSpec().released() && !card.voided() && !card.isPreissuedBlank();
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    record Summary(String cardId, Long version, String callsignId, String cardDesignId, String designName,
                   Card.Type type, Card.Stage stage, Instant createdAt, boolean auditPending,
                   List<String> calls, int qsoCount, String designLayoutKey) {
        static Summary from(Card card) {
            var spec = card.getSpec();
            return new Summary(card.getMetadata().getName(), card.getMetadata().getVersion(), spec.callsignId(),
                spec.cardDesignId(), spec.designName(), card.type(), spec.stage(), spec.createdAt(),
                card.getPendingAudit() != null, card.counterpartSubjects().stream().sorted().toList(),
                spec.qsoSnapshots().size(), card.getDesignLayoutKey());
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    record Content(String cardId, Long version, String callsignId, String cardDesignId, String designName,
                   Card.Type type, Card.Stage stage, Instant createdAt, boolean auditPending,
                   CardImageService.ImageView image, List<Map<String, String>> qsos, Eyeball eyeball,
                   CardImageService.ImageView printImage, CardDesign.Side printSide, String designLayoutKey) {
        static Content from(Card card, CardImageService.Views views) {
            var spec = card.getSpec();
            return new Content(card.getMetadata().getName(), card.getMetadata().getVersion(), spec.callsignId(),
                spec.cardDesignId(), spec.designName(), card.type(), spec.stage(), spec.createdAt(),
                card.getPendingAudit() != null, views.first(), spec.qsoSnapshots().stream().map(PrintCards::qso).toList(),
                card.getEyeball() == null ? null : Eyeball.from(card.getEyeball()),
                views.second(), card.getPrintSide(), card.getDesignLayoutKey());
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    record Eyeball(String stationCallsign, String call, String exchangeDate, String exchangeTime,
                   String location, String message, String myCity, String myCityIntl,
                   String activityName, String occasion) {
        static Eyeball from(Card.EyeballSnapshot eye) {
            var fields = eye.fields();
            return new Eyeball(fields.stationCallsign(), fields.call(), fields.exchangeDate(),
                fields.exchangeTime(), fields.location(), fields.message(), fields.myCity(), fields.myCityIntl(),
                eye.activity() == null ? null : eye.activity().name(), eye.occasion());
        }
    }

    // Keep this flat for template binding. New internal QSO fields must not become printable by default.
    private static final List<String> PRINT_DETAILS = List.of(
        "operator", "ownerCallsign", "qsoDateOff", "timeOff", "submode", "freqRx", "bandRx",
        "rstSent", "rstRcvd", "name", "qslmsg", "qslVia", "propMode", "satMode", "satName",
        "contestId", "srx", "stx", "arrlSect", "cnty", "cont", "cqz", "dxcc", "iota", "ituz",
        "pfx", "state", "tenTen", "qthIntl", "myCityIntl", "myRigIntl", "myAntennaIntl", "rigIntl",
        "nameIntl", "qslmsgIntl", "myAntennaLength", "myFeedlineLength", "antennaLength", "feedlineLength");

    private static Map<String, String> qso(Card.QsoSnapshot snapshot) {
        var fields = snapshot.fields();
        var values = new LinkedHashMap<String, String>();
        values.put("activityName", snapshot.activityName());
        values.put("qsoDate", fields.qsoDate() == null ? null : fields.qsoDate().toString());
        values.put("timeOn", fields.timeOn());
        values.put("stationCallsign", fields.stationCallsign());
        values.put("call", fields.call());
        values.put("mode", fields.mode());
        values.put("band", fields.band());
        values.put("freq", fields.freq() == null ? null : fields.freq().toPlainString());
        values.put("myCity", fields.myCity());
        values.put("myGridsquare", fields.myGridsquare());
        values.put("qth", fields.qth());
        values.put("gridsquare", fields.gridsquare());
        values.put("myRig", fields.myRig());
        values.put("myAntenna", fields.myAntenna());
        values.put("myFeedline", fields.myFeedline());
        values.put("txPwr", fields.txPowerText());
        values.put("rig", fields.rig());
        values.put("antenna", fields.antenna());
        values.put("feedline", fields.feedline());
        values.put("rxPwr", fields.rxPowerText());
        var details = fields.details() == null ? Map.<String, String>of() : fields.details().values();
        for (String key : PRINT_DETAILS) { values.put(key, details.get(key)); }
        return values;
    }
}
