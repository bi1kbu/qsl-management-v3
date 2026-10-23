package com.bi1kbu.qsl.adif;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/** Merge rules for valid ADIF values whose meaning is not mapped into QSO fields. */
public final class AdifRetainedValues {
    private AdifRetainedValues() {}

    public record Value(AdifDocument.Field field, AdifDocument.Definition definition, String effectiveType) {
        public Value {
            Objects.requireNonNull(field, "field");
            Objects.requireNonNull(field.name(), "field name");
            Objects.requireNonNull(field.value(), "field value");
            effectiveType = normalizeType(effectiveType);
        }

        public String name() { return field.name(); }
    }

    public enum Choice { EXISTING, INCOMING }

    public enum Kind { ADD, CONFLICT }

    public record Diff(String name, Value before, Value incoming, Kind kind) {}

    public record Preview(List<Value> values, List<Diff> differences) {
        public Preview {
            values = List.copyOf(values);
            differences = List.copyOf(differences);
        }
    }

    public static Preview preview(List<Value> current, List<Value> incoming) {
        Map<String, Value> currentByName = index(current);
        Map<String, Value> incomingByName = index(incoming);
        var values = new ArrayList<Value>();
        var differences = new ArrayList<Diff>();
        for (var entry : currentByName.entrySet()) {
            Value next = incomingByName.remove(entry.getKey());
            Value prior = entry.getValue();
            values.add(prior);
            if (next != null && !equivalent(prior, next)) {
                differences.add(new Diff(prior.name(), prior, next, Kind.CONFLICT));
            }
        }
        for (Value value : incomingByName.values()) {
            values.add(value);
            differences.add(new Diff(value.name(), null, value, Kind.ADD));
        }
        return new Preview(values, differences);
    }

    /** Applies explicit conflict choices to a previously prepared preview. */
    public static List<Value> resolve(Preview preview, Map<String, Choice> choices) {
        Objects.requireNonNull(preview, "preview");
        Objects.requireNonNull(choices, "choices");
        var normalizedChoices = new LinkedHashMap<String, Choice>();
        choices.forEach((name, choice) -> {
            String key = key(Objects.requireNonNull(name, "choice name"));
            if (choice == null) throw new IllegalArgumentException("A choice is required for " + name);
            if (normalizedChoices.putIfAbsent(key, choice) != null) {
                throw new IllegalArgumentException("A choice was supplied more than once: " + name);
            }
        });
        var result = new ArrayList<>(preview.values());
        for (Diff diff : preview.differences()) {
            if (diff.kind() != Kind.CONFLICT) continue;
            Choice choice = normalizedChoices.get(key(diff.name()));
            if (choice == null) throw new IllegalArgumentException("A choice is required for " + diff.name());
            Value selected = choice == Choice.EXISTING ? diff.before() : diff.incoming();
            for (int index = 0; index < result.size(); index++) {
                if (key(result.get(index).name()).equals(key(diff.name()))) {
                    result.set(index, selected);
                    break;
                }
            }
        }
        for (String choiceName : normalizedChoices.keySet()) {
            if (preview.differences().stream().noneMatch(diff -> diff.kind() == Kind.CONFLICT
                    && key(diff.name()).equals(choiceName))) {
                throw new IllegalArgumentException("A choice was supplied for a non-conflicting field: " + choiceName);
            }
        }
        return List.copyOf(result);
    }

    private static Map<String, Value> index(List<Value> values) {
        Objects.requireNonNull(values, "values");
        var result = new LinkedHashMap<String, Value>();
        for (Value value : values) {
            Objects.requireNonNull(value, "value");
            if (value.field().value().isEmpty()) continue;
            String key = key(value.name());
            if (result.putIfAbsent(key, value) != null) {
                throw new IllegalArgumentException("A retained field name occurs more than once: " + value.name());
            }
        }
        return result;
    }

    private static boolean equivalent(Value left, Value right) {
        return left.field().value().equals(right.field().value())
                && Objects.equals(left.effectiveType(), right.effectiveType())
                && sameDefinition(left.definition(), right.definition());
    }

    /** Stable canonical representation of the exact semantics used by {@link #preview(List, List)}. */
    public static String semanticKey(Value value) {
        Objects.requireNonNull(value, "value");
        var parts = new ArrayList<String>();
        parts.add(key(value.name()));
        parts.add(value.field().value());
        parts.add(normalizeType(value.effectiveType()));
        AdifDocument.Definition definition = value.definition();
        parts.add(definition == null ? "0" : "1");
        if (definition != null) {
            parts.add(definition.name() == null ? null : key(definition.name()));
            parts.add(normalizeType(definition.type()));
            parts.add(normalizeConstraint(definition.enumeration()));
            parts.add(normalizeConstraint(definition.range()));
            Map<String, String> attributes = definitionAttributes(definition);
            parts.add(Integer.toString(attributes.size()));
            attributes.forEach((name, content) -> {
                parts.add(name);
                parts.add(content);
            });
        }
        var result = new StringBuilder();
        for (String part : parts) {
            if (part == null) result.append("-;");
            else result.append(part.length()).append(':').append(part).append(';');
        }
        return result.toString();
    }

    private static boolean sameDefinition(AdifDocument.Definition left, AdifDocument.Definition right) {
        if (left == null || right == null) return left == right;
        return equalsIgnoreCase(left.name(), right.name())
                && equalsIgnoreCase(left.type(), right.type())
                && equalsConstraint(left.enumeration(), right.enumeration())
                && equalsConstraint(left.range(), right.range())
                && definitionAttributes(left).equals(definitionAttributes(right));
    }

    private static boolean equalsConstraint(String left, String right) {
        return left == null ? right == null : right != null && left.equalsIgnoreCase(right);
    }

    private static String normalizeConstraint(String value) {
        return value == null ? null : value.toUpperCase(Locale.ROOT);
    }

    private static Map<String, String> definitionAttributes(AdifDocument.Definition definition) {
        var attributes = new TreeMap<String, String>();
        definition.attributes().forEach((name, value) -> {
            String key = name.toUpperCase(Locale.ROOT);
            if (!List.of("FIELDID", "FIELDNAME", "TYPE", "ENUM", "RANGE").contains(key)) {
                attributes.put(key, value);
            }
        });
        return attributes;
    }

    private static boolean equalsIgnoreCase(String left, String right) {
        return left == null ? right == null : right != null && left.equalsIgnoreCase(right);
    }

    private static String key(String name) { return name.toUpperCase(Locale.ROOT); }

    private static String normalizeType(String type) { return type == null ? null : type.toUpperCase(Locale.ROOT); }
}
