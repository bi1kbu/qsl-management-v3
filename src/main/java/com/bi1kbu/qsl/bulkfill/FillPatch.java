package com.bi1kbu.qsl.bulkfill;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.QsoInput;
import com.bi1kbu.qsl.qso.QsoDetails;
import com.bi1kbu.qsl.qso.QsoFields;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import tools.jackson.databind.json.JsonMapper;

/** Accepts only writable QSO facts, preserving absent fields as unknown. */
public final class FillPatch {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Set<String> MAIN = Set.of("qsoDate", "timeOn", "stationCallsign", "call",
        "mode", "band", "freq", "myCity", "myGridsquare", "qth", "address", "gridsquare",
        "callSubject", "myRig", "myAntenna", "myFeedline", "txPwr", "rig", "antenna",
        "feedline", "rxPwr", "details");
    private static final Set<String> DETAILS = Arrays.stream(QsoDetails.Input.class.getRecordComponents())
        .map(component -> component.getName()).collect(Collectors.toUnmodifiableSet());

    private FillPatch() { }

    public static QsoFields parse(Map<String, Object> input) {
        if (input == null || input.isEmpty()) { throw InputText.invalid("请填写至少一个补空字段"); }
        for (var entry : input.entrySet()) {
            if (!MAIN.contains(entry.getKey())) { throw InputText.invalid("不可补空字段：" + entry.getKey()); }
            if (entry.getKey().equals("details")) {
                if (!(entry.getValue() instanceof Map<?, ?> details) || details.isEmpty()) {
                    throw InputText.invalid("补空明细须包含字段");
                }
                for (var detail : details.entrySet()) {
                    if (!(detail.getKey() instanceof String key) || !DETAILS.contains(key)) {
                        throw InputText.invalid("不可补空明细字段：" + detail.getKey());
                    }
                    requireValue(detail.getValue(), key);
                }
            } else { requireValue(entry.getValue(), entry.getKey()); }
        }
        var details = input.get("details") == null ? null
            : JSON.convertValue(input.get("details"), QsoDetails.Input.class);
        // The call subject is validated again against each target's actual call at execution.
        // Supplying itself here allows a valid standalone subject to be reviewed as a partial patch.
        String subject = value(input, "callSubject");
        String rawCall = value(input, "call");
        String validationCall = rawCall == null ? subject : rawCall;
        QsoFields validated = QsoInput.validateHistorical(new Fields(input, validationCall, details));
        if (rawCall != null || subject == null) { return validated; }
        return new QsoFields(validated.qsoDate(), validated.timeOn(), validated.stationCallsign(),
            null, validated.mode(), validated.band(), validated.freq(), validated.myCity(),
            validated.myGridsquare(), validated.qth(), validated.address(), validated.gridsquare(),
            validated.callSubject(), validated.myRig(), validated.myAntenna(), validated.myFeedline(),
            validated.txPwr(), validated.rig(), validated.antenna(), validated.feedline(),
            validated.rxPwr(), validated.details(), validated.txLevel(), validated.rxLevel());
    }

    private static void requireValue(Object raw, String name) {
        if (!(raw instanceof String text) || text.isBlank()) {
            throw InputText.invalid("补空字段 " + name + " 须为非空文本");
        }
    }

    private static String value(Map<String, Object> values, String key) {
        return (String) values.get(key);
    }

    private record Fields(Map<String, Object> values, String validatedCall, QsoDetails.Input details)
        implements QsoInput.Fields {
        public String qsoDate() { return value(values, "qsoDate"); }
        public String timeOn() { return value(values, "timeOn"); }
        public String stationCallsign() { return value(values, "stationCallsign"); }
        public String call() { return validatedCall; }
        public String mode() { return value(values, "mode"); }
        public String band() { return value(values, "band"); }
        public String freq() { return value(values, "freq"); }
        public String myCity() { return value(values, "myCity"); }
        public String myGridsquare() { return value(values, "myGridsquare"); }
        public String qth() { return value(values, "qth"); }
        public String address() { return value(values, "address"); }
        public String gridsquare() { return value(values, "gridsquare"); }
        public String callSubject() { return value(values, "callSubject"); }
        public String myRig() { return value(values, "myRig"); }
        public String myAntenna() { return value(values, "myAntenna"); }
        public String myFeedline() { return value(values, "myFeedline"); }
        public String txPwr() { return value(values, "txPwr"); }
        public String rig() { return value(values, "rig"); }
        public String antenna() { return value(values, "antenna"); }
        public String feedline() { return value(values, "feedline"); }
        public String rxPwr() { return value(values, "rxPwr"); }
    }
}
