package com.bi1kbu.qsl.adif;

import static com.bi1kbu.qsl.adif.AdifDocument.Definition;
import static com.bi1kbu.qsl.adif.AdifDocument.Field;
import static com.bi1kbu.qsl.adif.AdifDocument.Issue;
import static com.bi1kbu.qsl.adif.AdifDocument.Record;

import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/** Parses ADI and ADX structure while preserving field data and reporting malformed input. */
public final class AdifParser {
    private static final Pattern USERDEF_ADI = Pattern.compile("(?i)^USERDEF([1-9][0-9]*)$");

    public enum Format {
        ADI,
        /** Explicit non-standard UTF-8 ADI variant; field lengths count Unicode code points. */
        ADI_UTF8,
        ADX
    }

    /**
      * Parses the explicitly selected wire format. ADI_UTF8 is a non-standard variant whose declared
      * value lengths count Unicode code points; it never falls back to ADI byte-length parsing.
      */
    public AdifDocument parse(byte[] bytes, Format format) {
        if (bytes == null || format == null) {
            throw new IllegalArgumentException("bytes and format are required");
        }
        return switch (format) {
            case ADI -> parseAdi(bytes, false);
            case ADI_UTF8 -> parseAdi(bytes, true);
            case ADX -> parseAdx(bytes);
        };
    }

    private AdifDocument parseAdi(byte[] bytes, boolean unicodeLengths) {
        List<Field> header = new ArrayList<>();
        List<Definition> definitions = new ArrayList<>();
        List<Record> records = new ArrayList<>();
        List<Issue> issues = new ArrayList<>();
        String input;
        if (unicodeLengths) {
            try {
                input = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes)).toString();
            } catch (CharacterCodingException ex) {
                issues.add(issue("INVALID_UTF8", "ADI_UTF8 input is not valid UTF-8", null, null));
                return document(header, definitions, records, issues);
            }
        } else {
            for (int i = 0; i < bytes.length; i++) {
                if ((bytes[i] & 0xff) > 0x7f) {
                    issues.add(issue("INVALID_ASCII", "ADI input contains a non-ASCII byte", null, i));
                    return document(header, definitions, records, issues);
                }
            }
            input = new String(bytes, StandardCharsets.US_ASCII);
        }

        boolean hasHeader = !input.isEmpty() && input.charAt(0) != '<';
        boolean inHeader = hasHeader;
        int cursor = 0;
        int recordNumber = 0;
        List<Field> currentFields = null;
        List<Issue> currentIssues = null;

        while (cursor < input.length()) {
            int open = input.indexOf('<', cursor);
            if (open < 0) {
                break;
            }
            int close = input.indexOf('>', open + 1);
            if (close < 0) {
                Issue problem = issue("UNCLOSED_TAG", "ADI tag has no closing angle bracket", null,
                        reportedOffset(input, open, unicodeLengths));
                issues.add(problem);
                if (currentIssues != null) currentIssues.add(problem);
                break;
            }

            String descriptor = input.substring(open + 1, close);
            if (descriptor.equalsIgnoreCase("EOH")) {
                if (inHeader) {
                    inHeader = false;
                } else {
                    issues.add(issue("UNEXPECTED_EOH", "EOH appears outside the ADI header or is repeated", null,
                            reportedOffset(input, open, unicodeLengths)));
                }
                cursor = close + 1;
                continue;
            }
            if (descriptor.equalsIgnoreCase("EOR")) {
                if (inHeader) {
                    issues.add(issue("EOR_IN_HEADER", "EOR appears before the ADI header ends", null,
                            reportedOffset(input, open, unicodeLengths)));
                } else if (currentFields == null) {
                    issues.add(issue("EMPTY_RECORD", "EOR encountered without record fields", null,
                            reportedOffset(input, open, unicodeLengths)));
                } else {
                    records.add(new Record(recordNumber, currentFields, currentIssues));
                    currentFields = null;
                    currentIssues = null;
                }
                cursor = close + 1;
                continue;
            }

            Descriptor parsed = parseDescriptor(descriptor);
            if (parsed == null) {
                Issue problem = issue("INVALID_DESCRIPTOR", "Invalid ADI data-specifier", null,
                        reportedOffset(input, open, unicodeLengths));
                issues.add(problem);
                if (currentIssues != null) currentIssues.add(problem);
                // The following byte boundary is unknown, so do not attempt to parse later tags.
                break;
            }

            boolean headerField = inHeader && currentFields == null;
            if (!headerField && currentFields == null) {
                recordNumber++;
                currentFields = new ArrayList<>();
                currentIssues = new ArrayList<>();
            }

            int valueStart = close + 1;
            int valueEnd;
            try {
                // Walk only this field, not the remainder of the file for every specifier.
                valueEnd = input.offsetByCodePoints(valueStart, parsed.length);
            } catch (IndexOutOfBoundsException truncated) {
                Issue problem = issue("TRUNCATED_VALUE", "ADI field value is shorter than its declared length", parsed.name,
                        reportedOffset(input, open, unicodeLengths));
                issues.add(problem);
                if (!headerField && currentIssues != null) {
                    currentIssues.add(problem);
                }
                break;
            }

            String value = input.substring(valueStart, valueEnd);
            Field field = new Field(parsed.name, value, parsed.type, Map.of());
            if (headerField) {
                header.add(field);
                DefinitionResult result = adiDefinition(field);
                if (result != null) {
                    definitions.add(result.definition());
                    if (result.problem() != null) {
                        issues.add(issue("INVALID_USERDEF_CONSTRAINT", result.problem(), field.name(),
                                reportedOffset(input, open, unicodeLengths)));
                    }
                }
            } else {
                currentFields.add(field);
            }
            cursor = valueEnd;
        }

        if (hasHeader && inHeader) {
            issues.add(issue("MISSING_EOH", "ADI header has no EOH marker", null, null));
        }
        if (currentFields != null) {
            Issue problem = issue("UNCLOSED_RECORD", "ADI record has no EOR marker", null, null);
            issues.add(problem);
            currentIssues.add(problem);
            records.add(new Record(recordNumber, currentFields, currentIssues));
        }
        return document(header, definitions, records, issues);
    }

    private int reportedOffset(String input, int charOffset, boolean utf8) {
        return utf8 ? input.substring(0, charOffset).getBytes(StandardCharsets.UTF_8).length : charOffset;
    }

    private Descriptor parseDescriptor(String descriptor) {
        String[] parts = descriptor.split(":", -1);
        if (parts.length < 2 || parts.length > 3 || parts[0].isEmpty() || parts[1].isEmpty()) return null;
        if (!parts[1].chars().allMatch(c -> c >= '0' && c <= '9')) return null;
        try {
            long length = Long.parseLong(parts[1]);
            if (length > Integer.MAX_VALUE) return null;
            return new Descriptor(parts[0], (int) length, parts.length == 3 ? parts[2] : null);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private DefinitionResult adiDefinition(Field field) {
        Matcher matcher = USERDEF_ADI.matcher(field.name());
        if (!matcher.matches()) return null;
        String name = field.value();
        String constraint = null;
        String problem = null;
        int comma = field.value().indexOf(',');
        if (comma >= 0) {
            name = field.value().substring(0, comma);
            constraint = field.value().substring(comma + 1);
        }
        String enumeration = null;
        String range = null;
        if (constraint != null && constraint.startsWith("{") && constraint.endsWith("}")) {
            String contents = constraint.substring(1, constraint.length() - 1);
            if (contents.indexOf(':') >= 0 && contents.indexOf(',') < 0) {
                problem = validateRangeContents(contents);
                if (problem == null) range = constraint;
            } else {
                problem = validateEnumerationContents(contents);
                if (problem == null) enumeration = constraint;
            }
        } else if (constraint != null) {
            problem = "USERDEF constraint must use a braced enumeration or range";
        }
        return new DefinitionResult(
                new Definition(matcher.group(1), name, field.type(), enumeration, range, field.attributes(), field),
                problem);
    }

    private AdifDocument parseAdx(byte[] bytes) {
        List<Field> header = new ArrayList<>();
        List<Definition> definitions = new ArrayList<>();
        List<Record> records = new ArrayList<>();
        List<Issue> issues = new ArrayList<>();
        try {
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes));
        } catch (CharacterCodingException ex) {
            issues.add(issue("INVALID_UTF8", "ADX input is not valid UTF-8", null, null));
            return document(header, definitions, records, issues);
        }

        XMLStreamReader reader = null;
        boolean rootSeen = false;
        boolean headerSeen = false;
        boolean recordsSeen = false;
        boolean headerActive = false;
        boolean recordsActive = false;
        List<Field> recordFields = null;
        List<Issue> recordIssues = null;
        int recordNumber = 0;
        int depth = 0;
        List<String> elements = new ArrayList<>();
        try {
            XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
            factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
            factory.setProperty("javax.xml.stream.isSupportingExternalEntities", false);
            factory.setProperty(XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, true);
            factory.setProperty("http://java.sun.com/xml/stream/properties/report-cdata-event", true);
            factory.setXMLResolver((publicID, systemID, baseURI, namespace) -> {
                throw new XMLStreamException("External entities are forbidden");
            });
            reader = factory.createXMLStreamReader(new ByteArrayInputStream(bytes), "UTF-8");
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.DTD) {
                    issues.add(issue("DTD_FORBIDDEN", "ADX document declarations are forbidden", null, null));
                    break;
                }
                if (event == XMLStreamConstants.ENTITY_REFERENCE) {
                    issues.add(issue("ENTITY_FORBIDDEN", "ADX entities other than predefined XML entities are forbidden", null, null));
                    break;
                }
                if (event == XMLStreamConstants.START_ELEMENT) {
                    depth++;
                    String name = localName(reader);
                    String parent = elements.isEmpty() ? null : elements.get(elements.size() - 1);
                    boolean recordField = depth == 4 && "RECORD".equals(parent)
                            && recordsActive && recordFields != null;
                    if (!name.equals(name.toUpperCase(Locale.ROOT))) {
                        addScopedIssue(issues, recordIssues, recordField,
                                issue("NON_UPPERCASE_NAME", "ADX element names must be uppercase", name, null));
                    }
                    validateAttributeNames(reader, issues, recordIssues, recordField, name);
                    elements.add(name);
                    if (depth == 1) {
                        if (!name.equals("ADX")) {
                            issues.add(issue("INVALID_ROOT", "ADX document root must be ADX", name, null));
                            break;
                        }
                        rootSeen = true;
                    } else if (depth == 2 && "ADX".equals(parent)) {
                        if (name.equals("HEADER")) {
                            if (headerSeen) {
                                issues.add(issue("DUPLICATE_HEADER", "ADX may contain only one HEADER", name, null));
                            } else {
                                headerSeen = true;
                                if (recordsSeen) {
                                    issues.add(issue("INVALID_ORDER", "ADX HEADER must precede RECORDS", name, null));
                                } else {
                                    headerActive = true;
                                }
                            }
                        } else if (name.equals("RECORDS")) {
                            if (recordsSeen) {
                                issues.add(issue("DUPLICATE_RECORDS", "ADX may contain only one RECORDS", name, null));
                            } else {
                                recordsSeen = true;
                                if (!headerSeen) {
                                    issues.add(issue("INVALID_ORDER", "ADX HEADER must precede RECORDS", name, null));
                                } else {
                                    recordsActive = true;
                                }
                            }
                        } else {
                            issues.add(issue("INVALID_STRUCTURE", "ADX root may contain HEADER and RECORDS", name, null));
                        }
                    } else if (depth == 3 && "RECORDS".equals(parent) && recordsActive && name.equals("RECORD")) {
                        recordNumber++;
                        recordFields = new ArrayList<>();
                        recordIssues = new ArrayList<>();
                    } else if (depth == 3 && "RECORDS".equals(parent)) {
                        issues.add(issue("INVALID_STRUCTURE", "ADX RECORDS may contain RECORD elements", name, null));
                    } else if (depth == 3 && "HEADER".equals(parent) && headerActive) {
                        Field field = readElement(reader, name, issues, recordIssues, false);
                        header.add(field);
                        if (name.equals("APP")) {
                            issues.add(issue("INVALID_FIELD_LOCATION", "ADX APP fields belong in RECORD", name, null));
                        }
                        if (name.equals("USERDEF")) {
                            Definition definition = adxDefinition(field);
                            definitions.add(definition);
                            if (!hasAttribute(field.attributes(), "FIELDID") || !hasAttribute(field.attributes(), "TYPE")) {
                                issues.add(issue("INVALID_USERDEF_DEFINITION",
                                        "ADX USERDEF requires uppercase FIELDID and TYPE attributes", name, null));
                            }
                            String constraintProblem = validateUserdefConstraint(
                                    definition.enumeration(), definition.range());
                            if (constraintProblem != null) {
                                issues.add(issue("INVALID_USERDEF_CONSTRAINT", constraintProblem, name, null));
                            }
                        }
                        elements.remove(elements.size() - 1);
                        depth--;
                    } else if (recordField) {
                        Field field = readElement(reader, name, issues, recordIssues, true);
                        recordFields.add(field);
                        elements.remove(elements.size() - 1);
                        depth--;
                    } else if (name.equals("APP") || name.equals("USERDEF")) {
                        issues.add(issue("INVALID_FIELD_LOCATION", "ADX special field appears outside a HEADER field or RECORD", name, null));
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    String name = localName(reader);
                    if (depth == 3 && name.equals("RECORD") && recordFields != null) {
                        records.add(new Record(recordNumber, recordFields, recordIssues));
                        recordFields = null;
                        recordIssues = null;
                    }
                    if (depth == 2 && name.equals("HEADER")) headerActive = false;
                    if (depth == 2 && name.equals("RECORDS")) recordsActive = false;
                    if (!elements.isEmpty()) elements.remove(elements.size() - 1);
                    depth--;
                }
            }
        } catch (XMLStreamException ex) {
            issues.add(issue("MALFORMED_XML", "ADX XML is malformed or contains a forbidden construct", null, null));
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (XMLStreamException ignored) {
                    // Closing an already-failed parser does not change the parse result.
                }
            }
        }
        if (!rootSeen) issues.add(issue("MISSING_ROOT", "ADX root element is missing", null, null));
        if (!headerSeen) issues.add(issue("MISSING_HEADER", "ADX HEADER element is missing", null, null));
        if (!recordsSeen) issues.add(issue("MISSING_RECORDS", "ADX RECORDS element is missing", null, null));
        if (recordFields != null) {
            Issue problem = issue("INCOMPLETE_RECORD", "ADX record ended before its closing element", null, null);
            recordIssues.add(problem);
            issues.add(problem);
            records.add(new Record(recordNumber, recordFields, recordIssues));
        }
        return document(header, definitions, records, issues);
    }

    private Field readElement(XMLStreamReader reader, String elementName, List<Issue> issues,
            List<Issue> recordIssues, boolean inRecord)
            throws XMLStreamException {
        Map<String, String> attributes = attributes(reader);
        String name = elementName;
        String type = attributeValue(attributes, "TYPE");
        if (elementName.equals("APP")) {
            String programId = attributeValue(attributes, "PROGRAMID");
            String fieldName = attributeValue(attributes, "FIELDNAME");
            if (programId == null || fieldName == null) {
                addScopedIssue(issues, recordIssues, inRecord,
                        issue("INVALID_APP_FIELD", "ADX APP requires PROGRAMID and FIELDNAME", elementName, null));
                name = "APP";
            } else {
                name = "APP_" + programId + "_" + fieldName;
            }
        } else if (elementName.equals("USERDEF")) {
            String fieldName = attributeValue(attributes, "FIELDNAME");
            if (fieldName == null && inRecord) {
                addScopedIssue(issues, recordIssues, true,
                        issue("INVALID_USERDEF_FIELD", "ADX record USERDEF requires FIELDNAME", elementName, null));
                name = "USERDEF";
            } else if (fieldName != null) {
                name = fieldName;
            }
        }

        StringBuilder value = new StringBuilder();
        int nested = 0;
        while (reader.hasNext()) {
            int event = reader.next();
            if (event == XMLStreamConstants.CDATA) {
                value.append(reader.getText());
                addScopedIssue(issues, recordIssues, inRecord,
                        issue("CDATA_FORBIDDEN", "CDATA sections are forbidden in ADX field elements", name, null));
            } else if (event == XMLStreamConstants.ENTITY_REFERENCE) {
                addScopedIssue(issues, recordIssues, inRecord,
                        issue("ENTITY_REFERENCE", "Unexpected entity reference in ADX field", name, null));
            } else if (event == XMLStreamConstants.START_ELEMENT) {
                nested++;
                String nestedName = localName(reader);
                if (!nestedName.equals(nestedName.toUpperCase(Locale.ROOT))) {
                    addScopedIssue(issues, recordIssues, inRecord,
                            issue("NON_UPPERCASE_NAME", "ADX element names must be uppercase", nestedName, null));
                }
                validateAttributeNames(reader, issues, recordIssues, inRecord, nestedName);
                addScopedIssue(issues, recordIssues, inRecord,
                        issue("NESTED_FIELD_CONTENT", "ADX field elements must contain text only", name, null));
            } else if (event == XMLStreamConstants.END_ELEMENT) {
                if (nested == 0) break;
                nested--;
            } else if (event == XMLStreamConstants.CHARACTERS || event == XMLStreamConstants.SPACE) {
                value.append(reader.getText());
            }
        }
        return new Field(name, value.toString(), type, attributes);
    }

    private Definition adxDefinition(Field field) {
        Map<String, String> attributes = field.attributes();
        return new Definition(attributeValue(attributes, "FIELDID"), field.value(),
                attributeValue(attributes, "TYPE"), attributeValue(attributes, "ENUM"),
                attributeValue(attributes, "RANGE"), attributes, field);
    }

    private Map<String, String> attributes(XMLStreamReader reader) {
        Map<String, String> result = new LinkedHashMap<>();
        for (int i = 0; i < reader.getAttributeCount(); i++) {
            String prefix = reader.getAttributePrefix(i);
            String key = prefix == null || prefix.isEmpty()
                    ? reader.getAttributeLocalName(i)
                    : prefix + ":" + reader.getAttributeLocalName(i);
            if (result.containsKey(key)) key = reader.getAttributeName(i).toString();
            result.put(key, reader.getAttributeValue(i));
        }
        return result;
    }

    private String attributeValue(Map<String, String> attributes, String localName) {
        for (Map.Entry<String, String> entry : attributes.entrySet()) {
            int colon = entry.getKey().lastIndexOf(':');
            String key = colon < 0 ? entry.getKey() : entry.getKey().substring(colon + 1);
            if (key.equals(localName)) return entry.getValue();
        }
        return null;
    }

    private void validateAttributeNames(XMLStreamReader reader, List<Issue> issues,
            List<Issue> recordIssues, boolean inRecord, String elementName) {
        for (int i = 0; i < reader.getAttributeCount(); i++) {
            String name = reader.getAttributeLocalName(i);
            if (!name.equals(name.toUpperCase(Locale.ROOT))) {
                addScopedIssue(issues, recordIssues, inRecord,
                        issue("NON_UPPERCASE_NAME", "ADX attribute names must be uppercase", elementName + ":" + name, null));
            }
        }
    }

    private boolean hasAttribute(Map<String, String> attributes, String expectedName) {
        for (String name : attributes.keySet()) {
            int colon = name.lastIndexOf(':');
            String key = colon < 0 ? name : name.substring(colon + 1);
            if (key.equals(expectedName)) return true;
        }
        return false;
    }

    private String validateUserdefConstraint(String enumeration, String range) {
        if (enumeration == null && range == null) return null;
        if (enumeration != null && range != null) return "USERDEF cannot specify both ENUM and RANGE";
        String value = enumeration != null ? enumeration : range;
        if (!value.startsWith("{") || !value.endsWith("}")) {
            return "USERDEF constraint must be enclosed in braces";
        }
        String contents = value.substring(1, value.length() - 1);
        return enumeration != null ? validateEnumerationContents(contents) : validateRangeContents(contents);
    }

    private String validateEnumerationContents(String contents) {
        if (contents.isBlank()) return "USERDEF enumeration is empty";
        for (String item : contents.split(",", -1)) {
            if (item.isBlank()) return "USERDEF enumeration contains an empty item";
        }
        return null;
    }

    private String validateRangeContents(String contents) {
        int colon = contents.indexOf(':');
        if (colon < 0 || colon != contents.lastIndexOf(':')
                || contents.substring(0, colon).isBlank() || contents.substring(colon + 1).isBlank()) {
            return "USERDEF range must contain two non-empty bounds separated by one colon";
        }
        return null;
    }

    private void addScopedIssue(List<Issue> issues, List<Issue> recordIssues, boolean inRecord, Issue issue) {
        if (inRecord && recordIssues != null) recordIssues.add(issue);
        else issues.add(issue);
    }

    private String localName(XMLStreamReader reader) {
        return reader.getLocalName();
    }

    private AdifDocument document(List<Field> header, List<Definition> definitions,
            List<Record> records, List<Issue> issues) {
        return new AdifDocument(header, definitions, records, issues);
    }

    private Issue issue(String code, String message, String fieldName, Integer offset) {
        return new Issue(code, message, fieldName, offset);
    }

    private record Descriptor(String name, int length, String type) {}

    private record DefinitionResult(Definition definition, String problem) {}
}
