package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.received.ReceivedFields;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Map;
import run.halo.app.extension.Unstructured;

/** Converts one physical receipt. Current card links are resolved separately, never inferred here. */
public final class V2ReceivedConversion {
    private static final ObjectMapper JSON = new ObjectMapper();

    private V2ReceivedConversion() { }

    public record Target(String targetId, String callsignId) { }

    public static ReceivedItem convert(Unstructured source, Target target,
                                        V2ReceiptNumbering.Entry number, Map<String, String> activityNames) {
        if (target == null || blank(target.targetId()) || blank(target.callsignId())) {
            throw invalid("/target", "TARGET_ID_REQUIRED");
        }
        JsonNode raw = JSON.valueToTree(source.getData());
        if (!(V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION).equals(text(raw, "/apiVersion"))
            || !"ReceiveRecord".equals(text(raw, "/kind"))) {
            throw invalid("/apiVersion", "SOURCE_IDENTITY_MISMATCH");
        }
        String sourceName = text(raw, "/metadata/name");
        if (sourceName == null || number == null || !sourceName.equals(number.sourceName())) {
            throw invalid("/metadata/name", "NUMBER_PLAN_MISMATCH");
        }
        var expected = V2ReceiptNumbering.plan(java.util.List.of(sourceName), null).entries().getFirst();
        if (!expected.equals(number)) { throw invalid("/metadata/name", "NUMBER_PLAN_MISMATCH"); }
        String type = text(raw, "/spec/cardType");
        ReceivedItem.Kind kind = switch (type == null ? "" : type.trim().toUpperCase(Locale.ROOT)) {
            case "QSO" -> ReceivedItem.Kind.QSL;
            case "EYEBALL" -> ReceivedItem.Kind.EYEBALL;
            default -> throw invalid("/spec/cardType", "UNSUPPORTED_TYPE");
        };
        String origin = text(raw, "/spec/businessType");
        if (origin != null) {
            origin = origin.trim().toUpperCase(Locale.ROOT);
            if (!java.util.Set.of("QSO", "ONLINE_EYEBALL", "OFFLINE_EYEBALL").contains(origin)) {
                throw invalid("/spec/businessType", "UNSUPPORTED_SOURCE");
            }
        }
        String call = text(raw, "/spec/callSign");
        if (call != null) {
            call = call.trim().toUpperCase(Locale.ROOT);
            if (call.length() > 64) { throw invalid("/spec/callSign", "FIELD_TOO_LONG"); }
        }
        String date = text(raw, "/spec/receivedDate");
        if (date != null) {
            date = date.trim();
            try {
                if (!date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || LocalDate.parse(date).getYear() < 1) {
                    throw new DateTimeException("Invalid civil date");
                }
            } catch (DateTimeException error) { throw invalid("/spec/receivedDate", "INVALID_DATE"); }
        }
        var notes = new ArrayList<String>();
        String note = text(raw, "/spec/remarks");
        if (note != null) { notes.add(note); }
        String activities = text(raw, "/spec/offlineActivityName");
        if (activities != null) {
            var names = new ArrayList<String>();
            // The old migration joined activity resource names with 、; ordinary entries contain one name.
            for (String reference : activities.split("、", -1)) {
                String name = activityNames.get(reference.trim());
                if (blank(name)) {
                    if (!names.isEmpty()) {
                        notes.add("线下活动：" + String.join("、", names));
                        names.clear();
                    }
                    notes.add("原活动信息：" + reference);
                } else {
                    names.add(name);
                }
            }
            if (!names.isEmpty()) { notes.add("线下活动：" + String.join("、", names)); }
        }
        String relationNote = text(raw, "/spec/matchReason");
        if (relationNote != null) { notes.add("原关联说明：" + relationNote); }
        note = notes.isEmpty() ? null : String.join("\n", notes);
        if (note != null && note.length() > 2000) { throw invalid("/spec/remarks", "COMBINED_NOTE_TOO_LONG"); }

        var item = new ReceivedItem();
        item.setMetadata(RequestIdentity.metadata(target.targetId()));
        item.setSpec(new ReceivedItem.Spec(target.callsignId(), number.sequence(),
            new ReceivedFields(kind, call, date, null, note, origin), null, creationTime(raw), null, null));
        // receivedAt may be a generated registration time. The source remains in reconciliation;
        // neither that text nor the date embedded in the old number supplies a missing receivedDate.
        return item;
    }

    private static Instant creationTime(JsonNode raw) {
        String value = text(raw, "/metadata/creationTimestamp");
        if (value == null) { return null; }
        try { return Instant.parse(value); }
        catch (DateTimeException error) { throw invalid("/metadata/creationTimestamp", "INVALID_CREATION_TIME"); }
    }

    private static String text(JsonNode raw, String path) {
        var value = raw.at(path);
        if (value.isNull() || value.isMissingNode()) { return null; }
        if (!value.isTextual()) { throw invalid(path, "INVALID_FIELD_TYPE"); }
        return value.textValue().isBlank() ? null : value.textValue();
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }
    private static InvalidConversion invalid(String path, String code) { return new InvalidConversion(path, code); }

    public static final class InvalidConversion extends IllegalArgumentException {
        private final String path;
        private final String code;
        private InvalidConversion(String path, String code) {
            super("2.3.35 received item requires review: " + path + " (" + code + ")");
            this.path = path;
            this.code = code;
        }
        public String path() { return path; }
        public String code() { return code; }
    }
}
