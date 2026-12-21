package com.bi1kbu.qsl.qso;

import com.bi1kbu.qsl.adif.AdifDocument;
import com.bi1kbu.qsl.adif.AdifExport;
import com.bi1kbu.qsl.adif.AdifMapper;
import com.bi1kbu.qsl.adif.AdifParser;
import com.bi1kbu.qsl.adif.AdifRetainedValues;
import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.callsign.Activity;
import com.bi1kbu.qsl.callsign.ContestPreset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** Adapts the activity's declarative field layout to the usual QSO and ADIF facts. */
record QsoEntryPreset(Activity.Mode mode, Long activityVersion, Map<String, String> fields) {
    static QsoEntryPreset from(ApiModels.CreateQso input) {
        var submitted = input.contestValues();
        var regular = input.regularValues();
        if (input.activityVersion() == null && submitted == null && regular == null) { return null; }
        if (input.activityVersion() == null || input.activityVersion() < 0
            || (submitted == null) == (regular == null)) {
            throw InputText.invalid("活动预设录入须提供活动版本及对应模式的字段值");
        }
        var values = submitted == null ? regular : submitted;
        if (values.size() > 48) { throw InputText.invalid("活动预设字段最多 48 项"); }
        var fields = new TreeMap<String, String>();
        values.forEach((raw, value) -> {
            String key = InputText.required(raw, "ADIF 变量名", 64).toUpperCase(Locale.ROOT);
            String text = InputText.optional(value, key, 500);
            if (ContestPreset.CORE_KEYS.contains(key) || fields.putIfAbsent(key, text == null ? "" : text) != null) {
                throw InputText.invalid("通联重复提交字段：" + key);
            }
        });
        var mode = submitted == null ? Activity.Mode.REGULAR : Activity.Mode.CONTEST;
        return new QsoEntryPreset(mode, input.activityVersion(), java.util.Collections.unmodifiableMap(fields));
    }

    String creationDigest(QsoFields base, String activityId) {
        var digest = new ArrayList<String>();
        digest.add(QsoChanges.creationDigest(base, activityId));
        digest.add(activityVersion.toString());
        fields.forEach((key, value) -> { digest.add(key); digest.add(value); });
        String prefix = mode == Activity.Mode.CONTEST ? "activity-v1:contest-v1:" : "activity-v1:regular-v1:";
        return prefix + RequestIdentity.digest(digest.toArray(String[]::new));
    }

    record Prepared(QsoFields fields, List<AdifRetainedValues.Value> retained) { }

    Prepared prepare(QsoFields base, ContestPreset preset) {
        boolean contest = mode == Activity.Mode.CONTEST;
        var existing = AdifExport.sourceFields(base);
        if (base.txLevel() != null) existing.put("TX_PWR", base.txLevel().name());
        if (base.rxLevel() != null) existing.put("RX_PWR", base.rxLevel().name());
        boolean presetDefinesSubmode = preset.fields().stream().anyMatch(field -> field.adifKey().equals("SUBMODE"));
        if (contest && existing.keySet().stream().anyMatch(key ->
            !ContestPreset.CORE_KEYS.contains(key) && !key.equals("CALL_SUBJECT")
                && (presetDefinesSubmode || !key.equals("SUBMODE")))) {
            throw InputText.invalid("竞赛活动的补充字段须通过活动预设提交");
        }

        // A saved contest from before automatic band entry can still contain a BAND row.
        var rules = preset.fields().stream().filter(field -> !field.adifKey().equals("BAND")).toList();
        var validated = new ContestPreset(preset.version(), rules).validateValues(fields, existing);
        var canonical = new LinkedHashMap<String, String>();
        existing.forEach((key, value) -> {
            if (AdifMapper.isMappedField(key)) canonical.put(key, value);
        });
        validated.forEach((key, value) -> {
            if (!AdifMapper.isMappedField(key) && existing.containsKey(key)) {
                throw InputText.invalid("活动预设字段与完整表单中的资料重复：" + key);
            }
            canonical.put(key, value);
        });

        var definitions = new ArrayList<AdifDocument.Definition>();
        for (var field : rules) {
            var definition = field.definition(definitions.size() + 1);
            if (definition != null) definitions.add(definition);
        }
        // Device levels are local QSO facts. Never pass them through ADIF's numeric watt fields.
        var txLevel = takeLevel(canonical, "TX_PWR");
        var rxLevel = takeLevel(canonical, "RX_PWR");
        var values = canonical.entrySet().stream().filter(entry -> entry.getValue() != null)
            .map(entry -> new AdifDocument.Field(entry.getKey(), entry.getValue(), null, Map.of())).toList();
        var record = new AdifDocument.Record(1, values, List.of());
        var document = new AdifDocument(List.of(), definitions, List.of(record), List.of());
        var mapper = new AdifMapper();
        // The in-memory projection preserves internal Unicode. ADI/ADX export still applies its own wire rules.
        var mapping = mapper.mapAll(document, AdifParser.Format.ADI_UTF8, false).getFirst();
        if (!mapping.issues().isEmpty()) {
            var issue = mapping.issues().getFirst();
            throw InputText.invalid("活动预设字段不符合 ADIF：" + (issue.fieldName() == null ? "" : issue.fieldName() + "，")
                + issue.message());
        }

        var merged = QsoFieldMerge.preview(base, mapping.fields().withPowerLevels(txLevel, rxLevel));
        merged.differences().stream().filter(diff -> diff.kind() == QsoFieldMerge.DiffKind.CONFLICT)
            .findFirst().ifPresent(diff -> {
                throw InputText.invalid("活动预设与完整表单重复提交了不同的值：" + diff.field());
            });
        return new Prepared(merged.fields(), mapper.retainedValues(document, record, AdifParser.Format.ADI_UTF8));
    }

    private static QsoFields.PowerLevel takeLevel(Map<String, String> values, String key) {
        String value = values.get(key);
        if (value == null || !value.matches("[HML]")) return null;
        values.remove(key);
        return QsoFields.PowerLevel.valueOf(value);
    }
}
