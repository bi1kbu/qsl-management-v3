package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.qso.Qso;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import run.halo.app.extension.Unstructured;

/** Builds independent physical cards from a frozen source and explicitly resolved target objects. */
public final class V2CardConversion {
    private static final ObjectMapper JSON = new ObjectMapper();

    private V2CardConversion() { }

    public record Destination(String targetId, CardDesign design) { }

    /** cardsByVersion contains exactly the distinct original versions of this source card. */
    public record Target(String sourceCardId, String callsignId, String stationCallsign,
                         String browserTimeZone, Map<String, Destination> cardsByVersion,
                         Map<String, Qso> qsos, Map<String, String> activityNames) { }

    public record Converted(String cardVersion, Card card) { }

    /** Source identity and time interpretation belong to migration reconciliation, not daily queries. */
    public record Result(String sourceCardId, List<Converted> cards,
                         V2EyeballTime.Plan eyeballTime, V2CardSelection.Result selection) {
        public Result { cards = List.copyOf(cards); }
        public V2CardSuppression.Suppression suppression() { return selection.suppression(); }
    }

    public static Result convert(Unstructured source, Target target) {
        JsonNode raw = JSON.valueToTree(source.getData());
        String sourceId = text(raw, "/metadata/name");
        if (!(V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION).equals(text(raw, "/apiVersion"))
            || !"CardRecord".equals(text(raw, "/kind")) || blank(sourceId) || !raw.at("/spec").isObject()) {
            throw invalid("/metadata", "SOURCE_IDENTITY_MISMATCH");
        }
        if (target == null || !sourceId.equals(target.sourceCardId()) || blank(target.callsignId())) {
            throw invalid("/target", "TARGET_IDENTITY_MISMATCH");
        }
        V2CardSelection.Result selection;
        try { selection = V2CardSelection.inspect(source, target.activityNames()); }
        catch (V2CardSelection.InvalidSelection error) { throw invalid(error.path(), error.code()); }
        if (selection.disposition() != V2CardSelection.Disposition.PHYSICAL) {
            return new Result(sourceId, List.of(), null, selection);
        }
        var type = selection.type();
        var versions = V2ApplicationInspection.versions(text(raw, "/spec/cardVersion"));
        if (versions.isEmpty()) { throw invalid("/spec/cardVersion", "CARD_VERSION_REQUIRED"); }
        if (type == Card.Type.QSL && versions.size() > 1) {
            throw invalid("/spec/cardVersion", "MULTIPLE_QSL_DESIGNS_REQUIRE_REVIEW");
        }
        if (target.cardsByVersion() == null || !versions.equals(target.cardsByVersion().keySet())) {
            throw invalid("/target/cardsByVersion", "CARD_DESTINATIONS_MISMATCH");
        }
        var state = selection.lifecycle();
        Instant createdAt = creationTime(raw);
        List<Card.QsoSnapshot> qsos = type == Card.Type.QSL ? List.of(qso(raw, target)) : List.of();
        V2EyeballTime.Plan time = null;
        Card.EyeballSnapshot eyeball = null;
        if (type != Card.Type.QSL) {
            if (text(raw, "/spec/qsoRecordName") != null) {
                throw invalid("/spec/qsoRecordName", "EYEBALL_QSO_RELATION_REQUIRES_REVIEW");
            }
            time = V2EyeballTime.inspect(source, target.browserTimeZone());
            if (time.time().problem() != null) {
                throw invalid("/spec/cardDate,cardTime", time.time().problem().name());
            }
            var fields = new EyeballFields(callsign(target.stationCallsign(), "/target/stationCallsign"),
                callsign(text(raw, "/spec/callSign"), "/spec/callSign"), time.time().utcDate(), time.time().utcTime(),
                null, limited(text(raw, "/spec/cardRemarks"), "/spec/cardRemarks", 2000));
            eyeball = new Card.EyeballSnapshot(null, fields,
                type == Card.Type.EYEBALL_OFFLINE ? EyeballExchange.Kind.OFFLINE : EyeballExchange.Kind.ONLINE,
                occasion(raw, target, type));
        }
        String note = notes(raw, type, state);
        var cards = new ArrayList<Converted>();
        var targetIds = new HashSet<String>();
        var designIds = new HashSet<String>();
        for (String version : versions) {
            var destination = target.cardsByVersion().get(version);
            var design = destination == null ? null : destination.design();
            if (destination == null || blank(destination.targetId()) || !targetIds.add(destination.targetId())
                || design == null || design.getMetadata() == null || blank(design.getMetadata().getName())
                || design.getSpec() == null || !target.callsignId().equals(design.getSpec().callsignId())
                || blank(design.getSpec().name()) || !designIds.add(design.getMetadata().getName())) {
                throw invalid("/target/cardsByVersion", "TARGET_CARD_DESIGN_MISMATCH");
            }
            var card = new Card();
            card.setMetadata(RequestIdentity.metadata(destination.targetId()));
            card.setSpec(new Card.Spec(target.callsignId(), design.getMetadata().getName(), design.getSpec().name(),
                qsos, state.made() ? Card.Stage.MADE : Card.Stage.CREATION, false, false,
                null, null, null, createdAt, null, null));
            card.setEyeball(eyeball);
            card.setImage(design.getImage());
            if (state.made()) { card.setProduction(new Card.Production(null, null, null)); }
            if (type == Card.Type.EYEBALL_OFFLINE) {
                card.setHandover(new Card.Handover(state.made() ? Card.HandoverStatus.UNKNOWN
                    : Card.HandoverStatus.NOT_HANDED_OVER, null, null, null, null));
            } else if (state.sent() || state.receipt()) {
                card.setPostalDelivery(new Card.PostalDelivery(null,
                    state.receipt() ? new Card.PostalReceipt(null, null, null, null) : null, List.of()));
            }
            if (note != null) { card.setNote(new Card.Note(note, null, null)); }
            cards.add(new Converted(version, card));
        }
        return new Result(sourceId, cards, time, selection);
    }

    private static Card.QsoSnapshot qso(JsonNode raw, Target target) {
        String reference = text(raw, "/spec/qsoRecordName");
        var qso = reference == null || target.qsos() == null ? null : target.qsos().get(reference.trim());
        if (qso == null || qso.getMetadata() == null || blank(qso.getMetadata().getName()) || qso.getSpec() == null
            || !target.callsignId().equals(qso.getSpec().callsignId()) || qso.getSpec().fields() == null
            || qso.getCardSuppressed()) {
            throw invalid("/spec/qsoRecordName", "TARGET_QSO_MISMATCH");
        }
        String sourceCall = callsign(text(raw, "/spec/callSign"), "/spec/callSign");
        String currentCall = callsign(qso.getSpec().fields().call(), "/target/qso/call");
        if (sourceCall != null && !sourceCall.equals(currentCall)) {
            throw invalid("/spec/callSign", "QSO_CALLSIGN_MISMATCH");
        }
        return new Card.QsoSnapshot(qso.getMetadata().getName(), qso.getSpec().activityId(),
            qso.getSpec().fields(), qso.getActivityName());
    }

    private static String occasion(JsonNode raw, Target target, Card.Type type) {
        String reference = text(raw, "/spec/offlineActivityName");
        if (reference == null) { return null; }
        if (type != Card.Type.EYEBALL_OFFLINE || target.activityNames() == null
            || blank(target.activityNames().get(reference.trim()))) {
            throw invalid("/spec/offlineActivityName", "ACTIVITY_REFERENCE_UNRESOLVED");
        }
        return limited(target.activityNames().get(reference.trim()), "/target/activityName", 500);
    }

    private static String notes(JsonNode raw, Card.Type type, V2CardSelection.Lifecycle state) {
        var notes = new ArrayList<String>();
        addNote(notes, raw, "businessRemarks", "业务备注");
        addNote(notes, raw, "createdRemarks", "制卡说明");
        addNote(notes, raw, "sentRemarks", "发信说明");
        addNote(notes, raw, "receivedRemarks", "收卡说明");
        addNote(notes, raw, "publicReceiptRemarks", "签收说明");
        // Old actions could backfill these strings; retain the declaration without claiming an actual event time.
        addNote(notes, raw, "cardIssuedAt", "原制卡时间文字");
        addNote(notes, raw, "sentAt", "原寄出时间文字");
        addNote(notes, raw, "receivedAt", "原收到对方卡时间文字");
        if (type == Card.Type.QSL) { addNote(notes, raw, "cardRemarks", "卡面留言"); }
        if (type == Card.Type.EYEBALL_OFFLINE) {
            if (state.packed()) { notes.add("原线下卡片已标记打包。"); }
            if (state.sent()) { notes.add("原线下卡片已标记发卡。"); }
            if (state.receipt()) { notes.add("原线下卡片已标记签收。"); }
        } else if (state.packed() && !state.sent() && !state.receipt()) {
            notes.add("原卡片已打包，投递前需重新核对并打包。");
        }
        return limited(notes.isEmpty() ? null : String.join("\n", notes), "/spec/remarks", 2000);
    }

    private static void addNote(List<String> notes, JsonNode raw, String field, String label) {
        String value = text(raw, "/spec/" + field);
        if (value != null) { notes.add(label + "：" + value); }
    }

    private static Instant creationTime(JsonNode raw) {
        String value = text(raw, "/metadata/creationTimestamp");
        if (value == null) { return null; }
        try { return Instant.parse(value); }
        catch (DateTimeException error) { throw invalid("/metadata/creationTimestamp", "INVALID_CREATION_TIME"); }
    }

    private static String text(JsonNode raw, String path) {
        var value = raw.at(path);
        if (value.isMissingNode() || value.isNull()) { return null; }
        if (!value.isTextual()) { throw invalid(path, "INVALID_FIELD_TYPE"); }
        return value.textValue().isBlank() ? null : value.textValue();
    }

    private static String callsign(String value, String path) {
        return blank(value) ? null : limited(value.trim().toUpperCase(Locale.ROOT), path, 64);
    }

    private static String limited(String value, String path, int maximum) {
        if (value != null && value.length() > maximum) { throw invalid(path, "FIELD_TOO_LONG"); }
        return value;
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }
    private static InvalidConversion invalid(String path, String code) { return new InvalidConversion(path, code); }

    public static final class InvalidConversion extends IllegalArgumentException {
        private final String path;
        private final String code;
        private InvalidConversion(String path, String code) {
            super("2.3.35 card requires review: " + path + " (" + code + ")");
            this.path = path;
            this.code = code;
        }
        public String path() { return path; }
        public String code() { return code; }
    }
}
