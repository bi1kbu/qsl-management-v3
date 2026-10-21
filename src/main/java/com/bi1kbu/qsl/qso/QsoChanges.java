package com.bi1kbu.qsl.qso;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Stable field names serve the manual edit audit and original create-command digest. */
public final class QsoChanges {
    private QsoChanges() {
    }

    static String creationDigest(QsoFields fields) {
        var values = values(fields);
        // Existing persisted create requests hashed only the original twelve fields.
        // Keep that digest when all newly introduced values are unknown.
        if (values.entrySet().stream().skip(12).allMatch(entry -> entry.getValue() == null)) {
            return RequestIdentity.digest(values.values().stream().limit(12).toArray(String[]::new));
        }
        return RequestIdentity.digest(java.util.stream.Stream.concat(
            java.util.stream.Stream.of("qso-fields-v2"), values.values().stream()).toArray(String[]::new));
    }

    static String creationDigest(QsoFields fields, String activityId) {
        return "activity-v1:" + RequestIdentity.digest(activityId, creationDigest(fields));
    }

    static boolean matchesCreation(Qso qso, QsoFields fields, String activityId) {
        String original = qso.getCreationDigest();
        if (original != null && original.startsWith("activity-v1:")) {
            return original.equals(creationDigest(fields, activityId));
        }
        // Published requests predate activity selection. Keep their saved field digest;
        // a retry must still address the original default activity, never a new choice.
        return qso.getSpec().activityId().equals(activityId)
            && (original == null ? creationDigest(qso.getSpec().fields()) : original)
                .equals(creationDigest(fields));
    }

    public static List<AuditEvent.Change> between(QsoFields before, QsoFields after) {
        Map<String, String> previous = before == null ? Map.of() : values(before);
        return values(after).entrySet().stream()
            .filter(entry -> !Objects.equals(previous.get(entry.getKey()), entry.getValue()))
            .map(entry -> new AuditEvent.Change(entry.getKey(), previous.get(entry.getKey()), entry.getValue()))
            .toList();
    }

    private static Map<String, String> values(QsoFields fields) {
        var values = new LinkedHashMap<String, String>();
        values.put("qsoDate", fields.qsoDate().toString());
        values.put("timeOn", fields.timeOn());
        values.put("stationCallsign", fields.stationCallsign());
        values.put("call", fields.call());
        values.put("mode", fields.mode());
        values.put("band", fields.band());
        values.put("freq", fields.freq() == null ? null : fields.freq().toPlainString());
        values.put("myCity", fields.myCity());
        values.put("myGridsquare", fields.myGridsquare());
        values.put("qth", fields.qth());
        values.put("address", fields.address());
        values.put("gridsquare", fields.gridsquare());
        values.put("callSubject", fields.callSubject());
        values.put("myRig", fields.myRig());
        values.put("myAntenna", fields.myAntenna());
        values.put("myFeedline", fields.myFeedline());
        values.put("txPwr", fields.txPwr() == null ? null : fields.txPwr().toPlainString());
        values.put("rig", fields.rig());
        values.put("antenna", fields.antenna());
        values.put("feedline", fields.feedline());
        values.put("rxPwr", fields.rxPwr() == null ? null : fields.rxPwr().toPlainString());
        return values;
    }
}
