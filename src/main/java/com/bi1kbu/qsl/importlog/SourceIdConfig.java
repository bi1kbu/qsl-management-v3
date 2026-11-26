package com.bi1kbu.qsl.importlog;

import com.bi1kbu.qsl.adif.AdifDocument;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.qso.SourceIdentity;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Explicit source identity configuration; source IDs remain opaque original text. */
final class SourceIdConfig {
    private SourceIdConfig() { }

    record Selection(String library, String field) { }

    static List<String> fieldNames(AdifDocument document) {
        return document.records().stream().flatMap(record -> record.fields().stream())
            .map(field -> canonical(field.name())).distinct().sorted().toList();
    }

    static Selection validate(String rawLibrary, String rawField, AdifDocument document) {
        String library = InputText.optional(rawLibrary, "来源日志库", 200);
        String field = InputText.optional(rawField, "来源记录ID字段", 255);
        if (library == null && field == null) { return null; }
        if (library == null || field == null) {
            throw InputText.invalid("来源日志库与记录ID字段须同时选择");
        }
        field = canonical(field);
        if (!fieldNames(document).contains(field)) {
            throw InputText.invalid("所选记录ID字段不在文件通联条目中");
        }
        Map<String, Integer> firstRowById = new LinkedHashMap<>();
        for (var record : document.records()) {
            String value = value(record, field);
            if (value == null) { continue; }
            Integer prior = firstRowById.putIfAbsent(value, record.number());
            if (prior != null) {
                throw InputText.invalid("来源记录ID在第 " + prior + "、" + record.number() + " 行重复");
            }
        }
        return new Selection(library, field);
    }

    static SourceIdentity identity(ImportBatch batch, AdifDocument.Record record) {
        return identity(batch, record.number(), record.fields());
    }

    static SourceIdentity identity(ImportBatch batch, int number, List<AdifDocument.Field> fields) {
        String library = batch.getSourceLibrary();
        String field = batch.getSourceIdField();
        if (library == null && field == null) { return null; }
        if (library == null || field == null) {
            throw new IllegalStateException("Confirmed source identity configuration is incomplete");
        }
        String id = value(number, fields, field);
        return id == null ? null : new SourceIdentity(library, field, id);
    }

    private static String value(AdifDocument.Record record, String field) {
        return value(record.number(), record.fields(), field);
    }

    private static String value(int number, List<AdifDocument.Field> fields, String field) {
        String found = null;
        boolean seen = false;
        for (var source : fields) {
            if (!canonical(source.name()).equals(field)) { continue; }
            if (seen) { throw InputText.invalid("第 " + number + " 行记录ID字段重复"); }
            seen = true;
            found = source.value();
        }
        return found == null || found.isBlank() ? null : found;
    }

    private static String canonical(String name) {
        return name.toUpperCase(Locale.ROOT);
    }
}
