package com.bi1kbu.qsl.adif;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Parsed ADIF syntax without applying QSO or business rules. */
public record AdifDocument(
        List<Field> headerFields,
        List<Definition> definitions,
        List<Record> records,
        List<Issue> issues) {

    public AdifDocument {
        headerFields = List.copyOf(headerFields);
        definitions = List.copyOf(definitions);
        records = List.copyOf(records);
        issues = List.copyOf(issues);
    }

    public record Field(String name, String value, String type, Map<String, String> attributes) {
        public Field {
            attributes = Collections.unmodifiableMap(new LinkedHashMap<>(attributes));
        }
    }

    /** A user-defined field declaration, with its original source field retained. */
    public record Definition(
            String fieldId,
            String name,
            String type,
            String enumeration,
            String range,
            Map<String, String> attributes,
            Field sourceField) {
        public Definition {
            attributes = Collections.unmodifiableMap(new LinkedHashMap<>(attributes));
        }
    }

    /** Record numbers are one-based, including records that contain parse issues. */
    public record Record(int number, List<Field> fields, List<Issue> issues) {
        public Record {
            fields = List.copyOf(fields);
            issues = List.copyOf(issues);
        }
    }

    public record Issue(String code, String message, String fieldName, Integer offset) {}
}
