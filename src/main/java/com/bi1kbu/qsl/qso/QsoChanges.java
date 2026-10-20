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
        return RequestIdentity.digest(values(fields).values().toArray(String[]::new));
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
        return values;
    }
}
