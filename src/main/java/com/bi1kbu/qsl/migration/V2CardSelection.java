package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.card.Card;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Locale;
import java.util.Map;
import run.halo.app.extension.Unstructured;

/** One physical-card selection rule shared by conversion, stock planning and migration preview. */
public final class V2CardSelection {
    private static final ObjectMapper JSON = new ObjectMapper();

    private V2CardSelection() { }

    public enum Disposition { PHYSICAL, NON_PHYSICAL, IGNORED }
    public enum IgnoreReason { UNMADE_OFFLINE_ACTIVITY_WITHOUT_CALLSIGN }
    public record Lifecycle(boolean made, boolean packed, boolean sent, boolean receipt) { }
    public record Result(Card.Type type, Lifecycle lifecycle, V2CardSuppression.Suppression suppression,
                         IgnoreReason ignoreReason) {
        public Disposition disposition() {
            return suppression != null ? Disposition.NON_PHYSICAL
                : ignoreReason != null ? Disposition.IGNORED : Disposition.PHYSICAL;
        }
    }

    public static Result inspect(Unstructured source, Map<String, String> activityNames) {
        JsonNode raw = JSON.valueToTree(source.getData());
        if (!(V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION).equals(text(raw, "/apiVersion"))
            || !"CardRecord".equals(text(raw, "/kind")) || text(raw, "/metadata/name") == null
            || !raw.at("/spec").isObject()) {
            throw invalid("/metadata", "SOURCE_IDENTITY_MISMATCH");
        }
        var suppression = V2CardSuppression.inspect(source);
        if (suppression.isPresent()) { return new Result(Card.Type.QSL, null, suppression.get(), null); }
        Card.Type type = type(raw);
        Boolean issued = flag(raw, "/spec/cardIssued");
        Boolean packed = flag(raw, "/spec/envelopePrinted");
        Boolean sent = flag(raw, "/spec/cardSent");
        Boolean receipt = flag(raw, "/spec/receiptConfirmed");
        flag(raw, "/spec/cardReceived");
        boolean made = Boolean.TRUE.equals(issued) || Boolean.TRUE.equals(packed)
            || Boolean.TRUE.equals(sent) || Boolean.TRUE.equals(receipt);
        String activity = text(raw, "/spec/offlineActivityName");
        boolean blankActivityCard = type == Card.Type.EYEBALL_OFFLINE
            && text(raw, "/spec/callSign") == null && activity != null;
        if (!made && blankActivityCard) {
            if (issued == null || packed == null || sent == null || receipt == null) {
                throw invalid("/spec/cardIssued,envelopePrinted,cardSent,receiptConfirmed", "OFFLINE_ACTIVITY_CARD_STATE_REQUIRED");
            }
            if (activityNames == null || activityNames.get(activity.trim()) == null
                || activityNames.get(activity.trim()).isBlank()) {
                throw invalid("/spec/offlineActivityName", "ACTIVITY_REFERENCE_UNRESOLVED");
            }
            return new Result(type, new Lifecycle(false, false, false, false), null,
                IgnoreReason.UNMADE_OFFLINE_ACTIVITY_WITHOUT_CALLSIGN);
        }
        if (!made && issued == null) { throw invalid("/spec/cardIssued", "PRODUCTION_STATE_REQUIRED"); }
        if (type != Card.Type.EYEBALL_OFFLINE && sent == null && !Boolean.TRUE.equals(receipt)) {
            throw invalid("/spec/cardSent", "DISPATCH_STATE_REQUIRED");
        }
        return new Result(type, new Lifecycle(made, Boolean.TRUE.equals(packed), Boolean.TRUE.equals(sent),
            Boolean.TRUE.equals(receipt)), null, null);
    }

    private static Card.Type type(JsonNode raw) {
        String type = text(raw, "/spec/cardType");
        String scene = text(raw, "/spec/sceneType");
        type = type == null ? "" : type.trim().toUpperCase(Locale.ROOT);
        scene = scene == null ? type : scene.trim().toUpperCase(Locale.ROOT);
        if ("QSO".equals(type) && "QSO".equals(scene)) { return Card.Type.QSL; }
        if ("EYEBALL".equals(type) && "ONLINE_EYEBALL".equals(scene)) { return Card.Type.EYEBALL_ONLINE; }
        if ("EYEBALL".equals(type) && "EYEBALL".equals(scene)) { return Card.Type.EYEBALL_OFFLINE; }
        throw invalid("/spec/cardType,sceneType", "UNSUPPORTED_CARD_SCENE");
    }

    private static Boolean flag(JsonNode raw, String path) {
        var value = raw.at(path);
        if (value.isMissingNode() || value.isNull()) { return null; }
        if (!value.isBoolean()) { throw invalid(path, "INVALID_FIELD_TYPE"); }
        return value.booleanValue();
    }

    private static String text(JsonNode raw, String path) {
        var value = raw.at(path);
        if (value.isMissingNode() || value.isNull()) { return null; }
        if (!value.isTextual()) { throw invalid(path, "INVALID_FIELD_TYPE"); }
        return value.textValue().isBlank() ? null : value.textValue();
    }

    private static InvalidSelection invalid(String path, String code) { return new InvalidSelection(path, code); }
    public static final class InvalidSelection extends IllegalArgumentException {
        private final String path;
        private final String code;
        private InvalidSelection(String path, String code) {
            super("2.3.35 card selection requires review: " + path + " (" + code + ")");
            this.path = path;
            this.code = code;
        }
        public String path() { return path; }
        public String code() { return code; }
    }
}
