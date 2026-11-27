package com.bi1kbu.qsl.qso;

import com.bi1kbu.qsl.adif.AdifDocument;
import com.bi1kbu.qsl.adif.AdifMapper;
import com.bi1kbu.qsl.adif.AdifParser;
import com.bi1kbu.qsl.adif.AdifRetainedValues;
import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.callsign.ContestPreset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** Adapts the activity's declarative field layout to the usual QSO and ADIF facts. */
record ContestQsoEntry(Long activityVersion, Map<String, String> fields) {
    static ContestQsoEntry from(ApiModels.CreateQso input) {
        if (input.activityVersion() == null && input.contestValues() == null) { return null; }
        if (input.activityVersion() == null || input.activityVersion() < 0 || input.contestValues() == null) {
            throw InputText.invalid("竞赛录入须提供活动版本及字段值");
        }
        if (input.contestValues().size() > 48) { throw InputText.invalid("竞赛字段最多 48 项"); }
        var fields = new TreeMap<String, String>();
        input.contestValues().forEach((raw, value) -> {
            String key = InputText.required(raw, "ADIF 变量名", 64).toUpperCase(Locale.ROOT);
            String text = InputText.optional(value, key, 500);
            if (ContestPreset.CORE_KEYS.contains(key) || fields.putIfAbsent(key, text == null ? "" : text) != null) {
                throw InputText.invalid("竞赛通联重复提交字段：" + key);
            }
        });
        return new ContestQsoEntry(input.activityVersion(), java.util.Collections.unmodifiableMap(fields));
    }

    String creationDigest(QsoFields base, String activityId) {
        var digest = new ArrayList<String>();
        digest.add(QsoChanges.creationDigest(base, activityId));
        digest.add(activityVersion.toString());
        fields.forEach((key, value) -> { digest.add(key); digest.add(value); });
        return "activity-v1:contest-v1:" + RequestIdentity.digest(digest.toArray(String[]::new));
    }

    record Prepared(QsoFields fields, List<AdifRetainedValues.Value> retained) { }

    Prepared prepare(QsoFields base, ContestPreset preset) {
        if (java.util.stream.Stream.of(base.myCity(), base.myGridsquare(), base.qth(), base.address(), base.gridsquare(),
            base.myRig(), base.myAntenna(), base.myFeedline(), base.txPwr(), base.rig(), base.antenna(), base.feedline(),
            base.rxPwr(), base.details()).anyMatch(java.util.Objects::nonNull)) {
            throw InputText.invalid("竞赛活动的补充字段须通过活动预设提交");
        }
        var core = coreFields(base);
        var submitted = new LinkedHashMap<>(fields);
        for (var field : preset.fields()) {
            if (core.containsKey(field.adifKey())) submitted.put(field.adifKey(), core.get(field.adifKey()));
        }
        var canonical = new LinkedHashMap<>(core);
        preset.validateValues(submitted).forEach(canonical::putIfAbsent);

        var definitions = new ArrayList<AdifDocument.Definition>();
        for (var field : preset.fields()) {
            var definition = field.definition(definitions.size() + 1);
            if (definition != null) definitions.add(definition);
        }
        var values = canonical.entrySet().stream().filter(entry -> entry.getValue() != null)
            .map(entry -> new AdifDocument.Field(entry.getKey(), entry.getValue(), null, Map.of())).toList();
        var record = new AdifDocument.Record(1, values, List.of());
        var document = new AdifDocument(List.of(), definitions, List.of(record), List.of());
        var mapper = new AdifMapper();
        // The in-memory projection preserves internal Unicode. ADI/ADX export still applies its own wire rules.
        var mapping = mapper.map(document, record, AdifParser.Format.ADI_UTF8);
        if (!mapping.valid()) {
            var issue = mapping.issues().getFirst();
            throw InputText.invalid("竞赛字段不符合 ADIF：" + (issue.fieldName() == null ? "" : issue.fieldName() + "，")
                + issue.message());
        }
        var f = mapping.fields();
        var withSubject = new QsoFields(f.qsoDate(), f.timeOn(), f.stationCallsign(), f.call(), f.mode(), f.band(), f.freq(),
            f.myCity(), f.myGridsquare(), f.qth(), f.address(), f.gridsquare(), base.callSubject(), f.myRig(),
            f.myAntenna(), f.myFeedline(), f.txPwr(), f.rig(), f.antenna(), f.feedline(), f.rxPwr(), f.details());
        return new Prepared(withSubject, mapper.retainedValues(document, record, AdifParser.Format.ADI_UTF8));
    }

    private static Map<String, String> coreFields(QsoFields fields) {
        var values = new LinkedHashMap<String, String>();
        values.put("QSO_DATE", fields.qsoDate().toString().replace("-", ""));
        values.put("TIME_ON", fields.timeOn().replace(":", ""));
        values.put("STATION_CALLSIGN", fields.stationCallsign());
        values.put("CALL", fields.call());
        values.put("MODE", fields.mode());
        values.put("FREQ", fields.freq() == null ? null : fields.freq().toPlainString());
        values.put("BAND", fields.band());
        return values;
    }
}
