package com.bi1kbu.qsl.adif;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** Serializes an already selected ADIF exchange document without applying export policy. */
public final class AdifWriter {
    private static final Pattern USERDEF_HEADER = Pattern.compile("USERDEF[1-9][0-9]*");
    private static final Set<String> TYPES = Set.of("B", "D", "E", "G", "I", "L", "M", "N", "S", "T");

    public enum Format { ADI, ADX }

    public byte[] write(Format format, AdifDocument document) {
        Objects.requireNonNull(format, "format");
        Objects.requireNonNull(document, "document");
        if (!document.issues().isEmpty()) {
            throw new IllegalArgumentException("Cannot export a document with parse issues");
        }
        if (format == Format.ADI && document.records().isEmpty()) {
            throw new IllegalArgumentException("ADI requires at least one record");
        }
        Map<String, AdifDocument.Definition> definitions = definitions(document.definitions(), format);
        validateHeader(document.headerFields(), format);
        var appSignatures = new LinkedHashMap<String, AppSignature>();
        for (AdifDocument.Record record : document.records()) {
            validateRecord(record, definitions, appSignatures, format);
        }
        String output = format == Format.ADI
                ? adi(document, definitions) : adx(document, definitions);
        return output.getBytes(format == Format.ADI ? StandardCharsets.US_ASCII : StandardCharsets.UTF_8);
    }

    private Map<String, AdifDocument.Definition> definitions(List<AdifDocument.Definition> input, Format format) {
        var result = new LinkedHashMap<String, AdifDocument.Definition>();
        for (AdifDocument.Definition definition : input) {
            Objects.requireNonNull(definition, "definition");
            String name = name(definition.name());
            if (AdifFieldCatalog.find(name) != null || name.startsWith("APP_")
                    || Set.of("ADIF_VER", "PROGRAMID", "PROGRAMVERSION", "CREATED_TIMESTAMP").contains(name)
                    || USERDEF_HEADER.matcher(name).matches() || name.equals("USERDEF")) {
                throw invalid(name, "USERDEF name collides with a reserved field");
            }
            String type = definition.type() == null ? null : requiredType(definition.type(), name);
            if (type == null && format == Format.ADX) {
                throw invalid(name, "USERDEF TYPE is required for ADX");
            }
            if (format == Format.ADI && ("I".equals(type) || "G".equals(type))) {
                throw invalid(name, "type " + type + " cannot be used in " + format);
            }
            if (definition.enumeration() != null && definition.range() != null) {
                throw invalid(name, "USERDEF cannot declare both ENUM and RANGE");
            }
            if (definition.enumeration() != null) {
                String enumeration = definition.enumeration();
                if (!enumeration.matches("\\{[^{},:]+(,[^{},:]+)*}")) {
                    throw invalid(name, "invalid USERDEF enumeration");
                }
                ascii(enumeration, name, false);
            }
            if (definition.range() != null) {
                String range = definition.range();
                if (!range.matches("\\{-?[0-9]+(?:\\.[0-9]+)?:-?[0-9]+(?:\\.[0-9]+)?}")) {
                    throw invalid(name, "invalid USERDEF range");
                }
                String[] bounds = range.substring(1, range.length() - 1).split(":", 2);
                if (new BigDecimal(bounds[0]).compareTo(new BigDecimal(bounds[1])) >= 0) {
                    throw invalid(name, "USERDEF range upper bound must exceed lower bound");
                }
            }
            if (result.putIfAbsent(name, definition) != null) {
                throw invalid(name, "duplicate USERDEF definition");
            }
        }
        return result;
    }

    private void validateHeader(List<AdifDocument.Field> header, Format format) {
        var seen = new java.util.HashSet<String>();
        for (AdifDocument.Field field : header) {
            String name = name(field.name());
            if (USERDEF_HEADER.matcher(name).matches() || name.equals("USERDEF")) continue;
            if (!Set.of("ADIF_VER", "PROGRAMID", "PROGRAMVERSION", "CREATED_TIMESTAMP").contains(name)) {
                throw invalid(name, "unsupported header field");
            }
            if (!seen.add(name)) throw invalid(name, "duplicate header field");
            if (!field.attributes().isEmpty()) throw invalid(name, "unexpected header attributes");
            if (field.type() != null && !requiredType(field.type(), name).equals("S")) {
                throw invalid(name, "header type must be String");
            }
            value(field.value(), "S", name, format);
        }
    }

    private void validateRecord(AdifDocument.Record record, Map<String, AdifDocument.Definition> definitions,
            Map<String, AppSignature> appSignatures, Format format) {
        if (!record.issues().isEmpty()) throw new IllegalArgumentException("Cannot export record " + record.number() + " with parse issues");
        if (record.fields().isEmpty()) throw new IllegalArgumentException("Cannot export empty record " + record.number());
        var seen = new java.util.HashSet<String>();
        for (AdifDocument.Field field : record.fields()) {
            String name = name(field.name());
            if (!seen.add(name)) throw invalid(name, "duplicate field in record " + record.number());
            String type;
            if (name.startsWith("APP_")) {
                String[] parts = appParts(field, format);
                type = appType(field, name);
                if (format == Format.ADI && (type.equals("I") || type.equals("G"))) {
                    throw invalid(name, "type " + type + " cannot be used in " + format);
                }
                AppSignature signature = new AppSignature(parts[0], parts[1], type);
                AppSignature prior = appSignatures.putIfAbsent(name, signature);
                if (prior != null && !prior.equals(signature)) {
                    throw invalid(name, "APP definition conflicts with an earlier record");
                }
            } else if (definitions.containsKey(name)) {
                String declaredType = definitions.get(name).type();
                type = declaredType == null
                        ? field.type() == null ? "M" : requiredType(field.type(), name)
                        : requiredType(declaredType, name);
                if (declaredType != null && field.type() != null && !field.attributes().containsKey("TYPE")
                        && !requiredType(field.type(), name).equals(type)) {
                    throw invalid(name, "record type conflicts with USERDEF definition");
                }
                if (!field.attributes().isEmpty() && !(field.attributes().keySet().stream()
                        .allMatch(Set.of("FIELDNAME", "TYPE")::contains)
                        && name.equalsIgnoreCase(field.attributes().getOrDefault("FIELDNAME", "")))) {
                    throw invalid(name, "unexpected USERDEF record attributes");
                }
            } else {
                AdifFieldCatalog.FieldType known = AdifFieldCatalog.find(name);
                if (known == null) throw invalid(name, "field has no ADIF or USERDEF definition");
                type = known.indicator();
                if (type == null) throw invalid(name, "field type cannot be serialized");
                if (field.type() != null && !requiredType(field.type(), name).equals(type)) {
                    throw invalid(name, "type conflicts with standard field definition");
                }
                if (!field.attributes().isEmpty()) throw invalid(name, "unexpected standard field attributes");
            }
            value(field.value(), type, name, format);
        }
    }

    private String adi(AdifDocument document, Map<String, AdifDocument.Definition> definitions) {
        var out = new StringBuilder("ADIF export\r\n");
        for (AdifDocument.Field field : document.headerFields()) {
            String name = name(field.name());
            if (!USERDEF_HEADER.matcher(name).matches() && !name.equals("USERDEF")) {
                adiField(out, name, field.value(), field.type());
                out.append("\r\n");
            }
        }
        int index = 0;
        for (AdifDocument.Definition definition : definitions.values()) {
            String declaration = name(definition.name());
            if (definition.enumeration() != null) declaration += "," + definition.enumeration();
            if (definition.range() != null) declaration += "," + definition.range();
            adiField(out, "USERDEF" + ++index, declaration, definition.type());
            out.append("\r\n");
        }
        out.append("<EOH>\r\n");
        for (AdifDocument.Record record : document.records()) {
            for (AdifDocument.Field field : record.fields()) {
                String name = name(field.name());
                String type = field.type();
                if (name.startsWith("APP_")) type = appType(field, name);
                else if (definitions.containsKey(name) && definitions.get(name).type() != null) {
                    type = definitions.get(name).type();
                }
                adiField(out, name, field.value(), type);
                out.append("\r\n");
            }
            out.append("<EOR>\r\n");
        }
        return out.toString();
    }

    private void adiField(StringBuilder out, String name, String value, String type) {
        out.append('<').append(name).append(':').append(value.length());
        if (type != null) out.append(':').append(requiredType(type, name));
        out.append('>').append(value);
    }

    private String adx(AdifDocument document, Map<String, AdifDocument.Definition> definitions) {
        var out = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n<ADX>\r\n<HEADER>\r\n");
        for (AdifDocument.Field field : document.headerFields()) {
            String name = name(field.name());
            if (!USERDEF_HEADER.matcher(name).matches() && !name.equals("USERDEF")) {
                element(out, name, field.value());
            }
        }
        int index = 0;
        for (AdifDocument.Definition definition : definitions.values()) {
            String name = name(definition.name());
            out.append("<USERDEF FIELDID=\"").append(++index).append("\" TYPE=\"")
                    .append(requiredType(definition.type(), name)).append('"');
            if (definition.enumeration() != null) attribute(out, "ENUM", definition.enumeration());
            if (definition.range() != null) attribute(out, "RANGE", definition.range());
            out.append('>').append(escape(name)).append("</USERDEF>\r\n");
        }
        out.append("</HEADER>\r\n<RECORDS>\r\n");
        for (AdifDocument.Record record : document.records()) {
            out.append("<RECORD>\r\n");
            for (AdifDocument.Field field : record.fields()) {
                String name = name(field.name());
                if (name.startsWith("APP_")) {
                    String[] parts = appParts(field, Format.ADX);
                    out.append("<APP");
                    attribute(out, "PROGRAMID", parts[0]);
                    attribute(out, "FIELDNAME", parts[1]);
                    attribute(out, "TYPE", appType(field, name));
                    out.append('>').append(escape(field.value())).append("</APP>\r\n");
                } else if (definitions.containsKey(name)) {
                    out.append("<USERDEF");
                    attribute(out, "FIELDNAME", name);
                    out.append('>').append(escape(field.value())).append("</USERDEF>\r\n");
                } else {
                    element(out, name, field.value());
                }
            }
            out.append("</RECORD>\r\n");
        }
        return out.append("</RECORDS>\r\n</ADX>\r\n").toString();
    }

    private String[] appParts(AdifDocument.Field field, Format format) {
        String name = name(field.name());
        String body = name.substring(4);
        int split = body.indexOf('_');
        if (split <= 0 || split == body.length() - 1) {
            throw invalid(name, "APP name must contain PROGRAMID and FIELDNAME");
        }
        Map<String, String> attributes = field.attributes();
        String program = attributes.get("PROGRAMID");
        String suffix = attributes.get("FIELDNAME");
        if (program != null || suffix != null) {
            if (program == null || suffix == null || attributes.keySet().stream()
                    .anyMatch(key -> !Set.of("PROGRAMID", "FIELDNAME", "TYPE").contains(key))) {
                throw invalid(name, "incomplete or unexpected APP attributes");
            }
            if (!name.equalsIgnoreCase("APP_" + program + "_" + suffix)) {
                throw invalid(name, "APP attributes do not match field name");
            }
            if (attributes.containsKey("TYPE") && field.type() != null
                    && !attributes.get("TYPE").equalsIgnoreCase(field.type())) {
                throw invalid(name, "APP TYPE attribute conflicts with field type");
            }
        } else if (format == Format.ADX) {
            if (attributes.size() > 0) throw invalid(name, "unexpected APP attributes");
            if (body.indexOf('_', split + 1) >= 0) {
                throw invalid(name, "APP PROGRAMID and FIELDNAME cannot be uniquely recovered for ADX");
            }
            program = body.substring(0, split);
            suffix = body.substring(split + 1);
        } else if (!attributes.isEmpty()) {
            throw invalid(name, "unexpected APP attributes");
        }
        if (program != null) {
            ascii(program, name, false);
            ascii(suffix, name, false);
            if (program.isBlank() || suffix.isBlank()) throw invalid(name, "empty APP identifier");
        }
        return new String[] {program, suffix};
    }

    private String appType(AdifDocument.Field field, String name) {
        String type = field.type() != null ? field.type() : field.attributes().get("TYPE");
        return type == null ? "M" : requiredType(type, name);
    }

    private void value(String value, String type, String name, Format format) {
        Objects.requireNonNull(value, "value for " + name);
        if (format == Format.ADI && (type.equals("I") || type.equals("G"))) {
            throw invalid(name, "international field cannot be written to ADI");
        }
        if (type.equals("I") || type.equals("G")) {
            xmlCharacters(value, name);
            if (type.equals("I") && (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0)) {
                throw invalid(name, "single-line value contains a line break");
            }
            if (type.equals("G")) lineBreaks(value, name);
        } else {
            ascii(value, name, type.equals("M"));
        }
    }

    private void ascii(String value, String name, boolean multiline) {
        Objects.requireNonNull(value, "value for " + name);
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch >= 32 && ch <= 126) continue;
            if (multiline && ch == '\r' && i + 1 < value.length() && value.charAt(i + 1) == '\n') {
                i++;
                continue;
            }
            throw invalid(name, "value is not representable in ASCII " + (multiline ? "MultilineString" : "String"));
        }
    }

    private void lineBreaks(String value, String name) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '\r' && i + 1 < value.length() && value.charAt(i + 1) == '\n') i++;
            else if (ch == '\r' || ch == '\n') throw invalid(name, "multiline value requires CRLF line breaks");
        }
    }

    private void xmlCharacters(String value, String name) {
        for (int i = 0; i < value.length();) {
            int codePoint = value.codePointAt(i);
            if (!(codePoint == 9 || codePoint == 10 || codePoint == 13
                    || codePoint >= 32 && codePoint <= 0xd7ff
                    || codePoint >= 0xe000 && codePoint <= 0xfffd
                    || codePoint >= 0x10000 && codePoint <= 0x10ffff)) {
                throw invalid(name, "value contains an illegal XML character");
            }
            i += Character.charCount(codePoint);
        }
    }

    private String escape(String value) {
        var out = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&apos;");
                case '\r' -> out.append("&#13;");
                case '\n' -> out.append("&#10;");
                default -> out.append(ch);
            }
        }
        return out.toString();
    }

    private void element(StringBuilder out, String name, String value) {
        out.append('<').append(name).append('>').append(escape(value)).append("</").append(name).append(">\r\n");
    }

    private void attribute(StringBuilder out, String name, String value) {
        out.append(' ').append(name).append("=\"").append(escape(value)).append('"');
    }

    private String name(String value) {
        if (value == null) throw new IllegalArgumentException("Field name is required");
        if (value.isEmpty() || value.charAt(0) == ' ' || value.charAt(value.length() - 1) == ' ') {
            throw invalid(value, "invalid ADIF field name");
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < 32 || ch > 126 || ch == ',' || ch == ':' || ch == '<' || ch == '>'
                    || ch == '{' || ch == '}') {
                throw invalid(value, "invalid ADIF field name");
            }
        }
        String normalized = value.toUpperCase(Locale.ROOT);
        return normalized;
    }

    private String requiredType(String type, String name) {
        if (type == null || type.length() != 1) throw invalid(name, "valid type indicator is required");
        String normalized = type.toUpperCase(Locale.ROOT);
        if (!TYPES.contains(normalized)) throw invalid(name, "invalid type indicator " + type);
        return normalized;
    }

    private IllegalArgumentException invalid(String field, String reason) {
        return new IllegalArgumentException("Cannot export field " + field + ": " + reason);
    }

    private record AppSignature(String programId, String fieldName, String type) {}
}
