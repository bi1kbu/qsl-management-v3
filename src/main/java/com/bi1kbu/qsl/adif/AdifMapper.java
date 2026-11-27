package com.bi1kbu.qsl.adif;

import com.bi1kbu.qsl.api.QsoInput;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.qso.AdifValues;
import com.bi1kbu.qsl.qso.QsoDetails;
import com.bi1kbu.qsl.qso.QsoFields;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.web.server.ResponseStatusException;

/** Maps recognized ADIF QSO facts to the domain model while retaining the complete source record. */
public final class AdifMapper {
    private static final DateTimeFormatter ADIF_DATE = DateTimeFormatter.ofPattern("uuuuMMdd")
            .withResolverStyle(ResolverStyle.STRICT);
    private static final List<String> REQUIRED = List.of("CALL", "QSO_DATE", "TIME_ON", "MODE");
    private static final Set<String> MAPPED_FIELDS = Set.of(
            "CALL", "QSO_DATE", "TIME_ON", "STATION_CALLSIGN", "MODE", "BAND", "FREQ", "MY_CITY",
            "MY_GRIDSQUARE", "QTH", "ADDRESS", "GRIDSQUARE", "MY_RIG", "MY_ANTENNA", "TX_PWR", "RIG",
            "ANTENNA", "RX_PWR", "OPERATOR", "OWNER_CALLSIGN", "QSO_DATE_OFF", "TIME_OFF", "SUBMODE",
            "FREQ_RX", "BAND_RX", "RST_SENT", "RST_RCVD", "NAME", "AGE", "COMMENT", "NOTES", "QSLMSG",
            "QSL_VIA", "PROP_MODE", "SAT_MODE", "SAT_NAME", "CONTEST_ID", "SRX", "STX", "ARRL_SECT", "CNTY",
            "CONT", "CQZ", "DXCC", "IOTA", "ITUZ", "PFX", "STATE", "TEN_TEN", "QTH_INTL", "ADDRESS_INTL",
            "MY_CITY_INTL", "MY_RIG_INTL", "MY_ANTENNA_INTL", "RIG_INTL", "NAME_INTL", "COMMENT_INTL",
            "NOTES_INTL", "QSLMSG_INTL");

    public Mapping map(AdifDocument document, AdifDocument.Record record) {
        return map(document, record, AdifParser.Format.ADI);
    }

    /** Maps a record parsed in the explicitly selected wire format. */
    public Mapping map(AdifDocument document, AdifDocument.Record record, AdifParser.Format format) {
        if (document == null || record == null || format == null) {
            throw new IllegalArgumentException("document, record, and format are required");
        }
        return mapRecord(document, record, format, context(document), true);
    }

    /** Maps all records using file-wide APP type declarations and one validated definition index. */
    public List<Mapping> mapAll(AdifDocument document, AdifParser.Format format) {
        return mapAll(document, format, true);
    }

    /** An already confirmed batch retains the mapping rule it started with. */
    public List<Mapping> mapAll(AdifDocument document, AdifParser.Format format, boolean deriveBands) {
        if (document == null || format == null) {
            throw new IllegalArgumentException("document and format are required");
        }
        var context = context(document);
        return document.records().stream().map(record -> mapRecord(document, record, format, context, deriveBands)).toList();
    }

    /** Extracts valid source values that have no mapped QSO field, using the complete file context. */
    public List<List<AdifRetainedValues.Value>> retainedValuesAll(AdifDocument document, AdifParser.Format format) {
        var context = context(document);
        return document.records().stream().map(record -> retainedValues(record.fields(), context, format)).toList();
    }

    public List<AdifRetainedValues.Value> retainedValues(AdifDocument document, AdifDocument.Record record,
            AdifParser.Format format) {
        if (document == null || record == null || format == null) {
            throw new IllegalArgumentException("document, record, and format are required");
        }
        Context context = context(document);
        return retainedValues(record.fields(), context, format);
    }

    /** Rebuilds retained values from persisted source fields and a file-wide APP type context. */
    public List<AdifRetainedValues.Value> retainedValues(List<AdifDocument.Field> fields,
            List<AdifDocument.Definition> definitions, Map<String, String> appTypes, AdifParser.Format format) {
        if (fields == null || definitions == null || appTypes == null || format == null) {
            throw new IllegalArgumentException("fields, definitions, appTypes, and format are required");
        }
        var definitionIssues = new ArrayList<AdifDocument.Issue>();
        Map<String, AdifDocument.Definition> definitionIndex = validateDefinitions(
                new AdifDocument(List.of(), definitions, List.of(), List.of()), definitionIssues);
        var normalizedAppTypes = new LinkedHashMap<String, String>();
        appTypes.forEach((name, type) -> normalizedAppTypes.put(name.toUpperCase(Locale.ROOT),
                type == null ? "M" : type.toUpperCase(Locale.ROOT)));
        Context context = new Context(definitionIndex, List.copyOf(definitionIssues), Map.copyOf(normalizedAppTypes));
        return retainedValues(fields, context, format);
    }

    public static boolean isMappedField(String name) {
        return name != null && MAPPED_FIELDS.contains(name.toUpperCase(Locale.ROOT));
    }

    public static boolean isStandardField(String name) {
        return name != null && AdifFieldCatalog.find(name.toUpperCase(Locale.ROOT)) != null;
    }

    /** Validates a manually entered value with the same ADIF rules as Unicode imports. */
    public static void validateEntryField(AdifDocument.Field field, AdifDocument.Definition definition) {
        var issues = new ArrayList<AdifDocument.Issue>();
        if (definition != null) {
            validateDefinitions(new AdifDocument(List.of(), List.of(definition), List.of(), List.of()), issues);
        }
        validateSourceField(field, field.name(), definition, null, true, issues);
        if (!issues.isEmpty()) {
            throw InputText.invalid("字段 " + field.name() + " 不符合 ADIF 约定：" + issues.getFirst().message());
        }
    }

    private List<AdifRetainedValues.Value> retainedValues(List<AdifDocument.Field> fields, Context context,
            AdifParser.Format format) {
        boolean allowUnicode = format == AdifParser.Format.ADI_UTF8;
        var retained = new ArrayList<AdifRetainedValues.Value>();
        for (var field : fields) {
            String name = field.name().toUpperCase(Locale.ROOT);
            if (isMappedField(name)) continue;
            if (field.value().isEmpty()) continue;
            AdifDocument.Definition definition = context.definitions().get(name);
            var fieldIssues = new ArrayList<AdifDocument.Issue>();
            AdifDocument.Field checkedField = definition == null ? field
                    : new AdifDocument.Field(field.name(), field.value(), null, field.attributes());
            validateSourceField(checkedField, name, definition, context.appTypes().get(name), allowUnicode,
                    fieldIssues);
            if (!fieldIssues.isEmpty()) continue;
            String type = definitionType(definition);
            if (name.startsWith("APP_")) type = context.appTypes().get(name);
            if (type == null) {
                AdifFieldCatalog.FieldType standard = AdifFieldCatalog.find(name);
                if (standard != null) type = standard.indicator();
            }
            retained.add(new AdifRetainedValues.Value(field, definition, type));
        }
        return List.copyOf(retained);
    }

    private static String definitionType(AdifDocument.Definition definition) {
        if (definition == null) return null;
        if (definition.type() != null) return definition.type();
        if (definition.enumeration() != null) return "E";
        if (definition.range() != null) return "N";
        return null;
    }

    private Mapping mapRecord(AdifDocument document, AdifDocument.Record record, AdifParser.Format format,
            Context context, boolean deriveBands) {
        boolean allowUnicode = format == AdifParser.Format.ADI_UTF8;

        var issues = new ArrayList<AdifDocument.Issue>();
        addUnique(issues, document.issues().stream().filter(issue -> isDocumentWideIssue(issue.code())).toList());
        addUnique(issues, record.issues());
        addUnique(issues, context.definitionIssues());

        var values = new LinkedHashMap<String, String>();
        var seen = new HashSet<String>();
        var standardNames = new HashSet<String>();
        var seenApps = new HashSet<String>();
        for (var field : record.fields()) {
            String name = field.name().toUpperCase(Locale.ROOT);
            var definition = context.definitions().get(name);
            if (AdifFieldCatalog.find(name) != null && !standardNames.add(name) && !MAPPED_FIELDS.contains(name)) {
                issues.add(issue("DUPLICATE_STANDARD_FIELD", "Standard field appears more than once", name));
            }
            if (name.startsWith("APP_")) {
                if (!seenApps.add(name)) {
                    issues.add(issue("DUPLICATE_APP_FIELD", "APP field appears more than once", name));
                }
                String declaredType = field.type() == null ? null : field.type().toUpperCase(Locale.ROOT);
                String effectiveType = context.appTypes().get(name);
                if (declaredType != null && !java.util.Objects.equals(declaredType, effectiveType)) {
                    issues.add(issue("APP_TYPE_CONFLICT", "APP field occurrences use different type indicators", name));
                }
            }
            validateSourceField(field, name, definition, context.appTypes().get(name), allowUnicode, issues);
            if (MAPPED_FIELDS.contains(name) && !seen.add(name)) {
                issues.add(issue("DUPLICATE_MAPPED_FIELD", "Mapped QSO field appears more than once", name));
                continue;
            }
            if (MAPPED_FIELDS.contains(name)) {
                values.put(name, field.value());
            }
        }

        var missing = REQUIRED.stream().filter(name -> !hasValue(values.get(name))).toList();
        QsoFields fields = null;
        if (issues.isEmpty()) {
            try {
                fields = QsoInput.validateHistorical(input(values));
                if (deriveBands) { fields = fields.withDerivedBands(); }
            } catch (ResponseStatusException | IllegalArgumentException invalid) {
                issues.add(issue("INVALID_QSO_VALUE", invalid.getMessage(), null));
            }
        }
        return new Mapping(fields, issues, missing, record.fields(), document.definitions());
    }

    private static Context context(AdifDocument document) {
        var definitionIssues = new ArrayList<AdifDocument.Issue>();
        Map<String, AdifDocument.Definition> definitions = validateDefinitions(document, definitionIssues);
        var appTypes = new LinkedHashMap<String, String>();
        for (var field : document.headerFields()) {
            String name = field.name().toUpperCase(Locale.ROOT);
            if (name.startsWith("APP_")) {
                appTypes.putIfAbsent(name, field.type() == null ? "M" : field.type().toUpperCase(Locale.ROOT));
            }
        }
        for (var record : document.records()) {
            for (var field : record.fields()) {
                String name = field.name().toUpperCase(Locale.ROOT);
                if (name.startsWith("APP_")) {
                    appTypes.putIfAbsent(name, field.type() == null ? "M" : field.type().toUpperCase(Locale.ROOT));
                }
            }
        }
        return new Context(definitions, List.copyOf(definitionIssues), Map.copyOf(appTypes));
    }

    private QsoInput.Fields input(Map<String, String> value) {
        QsoDetails.Input details = details(value);
        return new QsoInput.Fields() {
            @Override public QsoDetails.Input details() { return details; }
            @Override public String qsoDate() { return date(value.get("QSO_DATE")); }
            @Override public String timeOn() { return time(value.get("TIME_ON")); }
            @Override public String stationCallsign() { return value.get("STATION_CALLSIGN"); }
            @Override public String call() { return value.get("CALL"); }
            @Override public String mode() { return value.get("MODE"); }
            @Override public String band() { return value.get("BAND"); }
            @Override public String freq() { return value.get("FREQ"); }
            @Override public String myCity() { return value.get("MY_CITY"); }
            @Override public String myGridsquare() { return value.get("MY_GRIDSQUARE"); }
            @Override public String qth() { return value.get("QTH"); }
            @Override public String address() { return value.get("ADDRESS"); }
            @Override public String gridsquare() { return value.get("GRIDSQUARE"); }
            @Override public String callSubject() { return null; }
            @Override public String myRig() { return value.get("MY_RIG"); }
            @Override public String myAntenna() { return value.get("MY_ANTENNA"); }
            @Override public String myFeedline() { return value.get("MY_FEEDLINE"); }
            @Override public String txPwr() { return value.get("TX_PWR"); }
            @Override public String rig() { return value.get("RIG"); }
            @Override public String antenna() { return value.get("ANTENNA"); }
            @Override public String feedline() { return value.get("FEEDLINE"); }
            @Override public String rxPwr() { return value.get("RX_PWR"); }
        };
    }

    private QsoDetails.Input details(Map<String, String> value) {
        return new QsoDetails.Input(
                value.get("OPERATOR"), value.get("OWNER_CALLSIGN"), date(value.get("QSO_DATE_OFF")),
                time(value.get("TIME_OFF")), value.get("SUBMODE"), value.get("FREQ_RX"),
                value.get("BAND_RX"), value.get("RST_SENT"), value.get("RST_RCVD"), value.get("NAME"),
                value.get("AGE"), value.get("COMMENT"), value.get("NOTES"), value.get("QSLMSG"),
                value.get("QSL_VIA"), value.get("PROP_MODE"), value.get("SAT_MODE"),
                value.get("SAT_NAME"), value.get("CONTEST_ID"), value.get("SRX"), value.get("STX"),
                value.get("ARRL_SECT"), value.get("CNTY"), value.get("CONT"), value.get("CQZ"),
                value.get("DXCC"), value.get("IOTA"), value.get("ITUZ"), value.get("PFX"),
                value.get("STATE"), value.get("TEN_TEN"), value.get("QTH_INTL"),
                value.get("ADDRESS_INTL"), value.get("MY_CITY_INTL"), value.get("MY_RIG_INTL"),
                value.get("MY_ANTENNA_INTL"), value.get("RIG_INTL"), value.get("NAME_INTL"),
                value.get("COMMENT_INTL"), value.get("NOTES_INTL"), value.get("QSLMSG_INTL"),
                null, null, null, null);
    }

    private static String date(String raw) {
        if (raw == null || raw.isBlank()) return raw;
        try {
            LocalDate parsed = LocalDate.parse(raw, ADIF_DATE);
            return parsed.toString();
        } catch (DateTimeParseException invalid) {
            return raw;
        }
    }

    private static String time(String raw) {
        if (raw == null || raw.isBlank()) return raw;
        if (raw.matches("[0-9]{4}")) return raw.substring(0, 2) + ":" + raw.substring(2);
        if (raw.matches("[0-9]{6}")) {
            return raw.substring(0, 2) + ":" + raw.substring(2, 4) + ":" + raw.substring(4);
        }
        return raw;
    }

    private static boolean hasValue(String value) {
        return value != null && !value.isBlank();
    }

    private static AdifDocument.Issue issue(String code, String message, String field) {
        return new AdifDocument.Issue(code, message, field, null);
    }

    private static void addUnique(List<AdifDocument.Issue> target, List<AdifDocument.Issue> incoming) {
        for (var issue : incoming) if (!target.contains(issue)) target.add(issue);
    }

    private static boolean isDocumentWideIssue(String code) {
        return code.startsWith("INVALID_USERDEF") || Set.of("INVALID_FIELD_LOCATION", "MISSING_EOH",
                "UNEXPECTED_EOH", "EOR_IN_HEADER", "INVALID_ROOT", "MISSING_ROOT", "MISSING_HEADER",
                "MISSING_RECORDS", "INVALID_ORDER", "DUPLICATE_HEADER", "DUPLICATE_RECORDS",
                "DTD_FORBIDDEN", "ENTITY_FORBIDDEN", "MALFORMED_XML").contains(code);
    }

    private static Map<String, AdifDocument.Definition> validateDefinitions(AdifDocument document,
            List<AdifDocument.Issue> issues) {
        var definitions = new java.util.LinkedHashMap<String, AdifDocument.Definition>();
        var ids = new HashSet<String>();
        for (var definition : document.definitions()) {
            String fieldName = definition.name() == null ? "" : definition.name();
            String id = definition.fieldId() == null ? "" : definition.fieldId();
            String sourceName = definition.sourceField() == null ? "USERDEF" : definition.sourceField().name();
            if (!validUserDefinitionName(fieldName) || !id.matches("[1-9][0-9]*")
                    || definition.type() != null && !validIndicator(definition.type())
                    || !validConstraintShape(definition) || AdifFieldCatalog.find(fieldName.toUpperCase(Locale.ROOT)) != null
                    || fieldName.toUpperCase(Locale.ROOT).startsWith("APP_")) {
                issues.add(issue("INVALID_USERDEF_DEFINITION", "Invalid user-defined field name, id, type, or constraint",
                        sourceName));
                continue;
            }
            String key = fieldName.toUpperCase(Locale.ROOT);
            AdifDocument.Definition prior = definitions.putIfAbsent(key, definition);
            boolean duplicateId = !ids.add(id);
            if (prior != null || duplicateId) {
                issues.add(issue("DUPLICATE_USERDEF_DEFINITION", "User-defined field name or id is duplicated", sourceName));
                if (prior != null && !sameDefinition(prior, definition)) {
                    issues.add(issue("CONFLICTING_USERDEF_DEFINITION", "User-defined field definitions conflict", sourceName));
                }
            }
        }
        return Map.copyOf(definitions);
    }

    private static boolean sameDefinition(AdifDocument.Definition left, AdifDocument.Definition right) {
        return left.fieldId().equals(right.fieldId()) && java.util.Objects.equals(
                    left.type() == null ? null : left.type().toUpperCase(Locale.ROOT),
                    right.type() == null ? null : right.type().toUpperCase(Locale.ROOT))
                && java.util.Objects.equals(left.enumeration(), right.enumeration())
                && java.util.Objects.equals(left.range(), right.range());
    }

    private static boolean validUserDefinitionName(String name) {
        if (name == null || name.isEmpty() || !name.equals(name.strip())) return false;
        if (name.codePoints().anyMatch(codePoint -> codePoint < 0x20 || codePoint > 0x7E
                || codePoint == ',' || codePoint == ':' || codePoint == '<' || codePoint == '>'
                || codePoint == '{' || codePoint == '}')) return false;
        String upper = name.toUpperCase(Locale.ROOT);
        return AdifFieldCatalog.find(upper) == null && !upper.startsWith("APP_");
    }

    private static boolean validConstraintShape(AdifDocument.Definition definition) {
        boolean hasEnum = definition.enumeration() != null;
        boolean hasRange = definition.range() != null;
        if (hasEnum && hasRange) return false;
        if (hasEnum) {
            if (definition.type() != null && !definition.type().equalsIgnoreCase("E")) return false;
            if (!definition.enumeration().matches("\\{[^{}]+\\}")) return false;
            String body = definition.enumeration().substring(1, definition.enumeration().length() - 1);
            return java.util.Arrays.stream(body.split(",", -1)).allMatch(value -> !value.isBlank());
        }
        if (hasRange) {
            if (definition.type() != null && !definition.type().equalsIgnoreCase("N")
                    || !definition.range().matches("\\{[^{}:]+:[^{}:]+\\}")) return false;
            try {
                String[] bounds = definition.range().substring(1, definition.range().length() - 1).split(":", -1);
                return new BigDecimal(bounds[0]).compareTo(new BigDecimal(bounds[1])) <= 0;
            } catch (NumberFormatException invalid) {
                return false;
            }
        }
        return true;
    }

    private static void validateSourceField(AdifDocument.Field field, String name,
            AdifDocument.Definition userDefinition, String inheritedAppType, boolean allowUnicode,
            List<AdifDocument.Issue> issues) {
        var standard = AdifFieldCatalog.find(name);
        if (standard != null) {
            String expected = standard.indicator();
            if (field.type() != null && expected != null && !expected.equalsIgnoreCase(field.type())) {
                issues.add(issue("INVALID_FIELD_TYPE", "Field type does not match ADIF 3.1.8", name));
            } else if (field.type() != null && expected == null && !validIndicator(field.type())) {
                issues.add(issue("INVALID_FIELD_TYPE", "Unknown ADIF data type indicator", name));
            }
            if (!validStandardValue(name, standard.name(), field.value(), allowUnicode)) {
                issues.add(issue("INVALID_FIELD_VALUE", "Value does not match the ADIF 3.1.8 field type", name));
            }
            return;
        }
        if (name.startsWith("APP_")) {
            if (!validAppName(name)) {
                issues.add(issue("INVALID_APP_FIELD", "APP field name is malformed", name));
            }
            if (field.type() == null && !field.attributes().isEmpty()) {
                issues.add(issue("INVALID_APP_TYPE", "ADX APP field requires a type indicator", name));
            } else if (field.type() != null && !validIndicator(field.type())) {
                issues.add(issue("INVALID_APP_TYPE", "APP field has an unknown ADIF type indicator", name));
            } else if (inheritedAppType != null
                    && !validIndicatorValue(inheritedAppType, field.value(), allowUnicode)) {
                issues.add(issue("INVALID_APP_VALUE", "APP value does not match its ADIF type", name));
            }
            return;
        }
        if (userDefinition != null) {
            if (field.type() != null && userDefinition.type() != null
                    && !userDefinition.type().equalsIgnoreCase(field.type())) {
                issues.add(issue("USERDEF_TYPE_MISMATCH", "User-defined field type differs from its declaration", name));
            }
            String effectiveType = userDefinition.type() == null ? field.type() : userDefinition.type();
            if (effectiveType != null && !validIndicatorValue(effectiveType, field.value(), allowUnicode)) {
                issues.add(issue("INVALID_USERDEF_VALUE", "Value does not match its declared ADIF type", name));
            }
            validateUserDefinitionValue(userDefinition, field, issues);
            return;
        }
        issues.add(issue("UNKNOWN_FIELD", "Field is not defined by ADIF 3.1.8 or a declared USERDEF", name));
    }

    private static boolean validAppName(String name) {
        int separator = name.indexOf('_', 4);
        if (!name.startsWith("APP_") || separator <= 4 || separator == name.length() - 1 || name.endsWith(" ")) {
            return false;
        }
        return name.codePoints().noneMatch(codePoint -> codePoint < 0x20 || codePoint > 0x7E
                || codePoint == ',' || codePoint == ':' || codePoint == '<' || codePoint == '>'
                || codePoint == '{' || codePoint == '}');
    }

    private static void validateUserDefinitionValue(AdifDocument.Definition definition, AdifDocument.Field field,
            List<AdifDocument.Issue> issues) {
        if (definition.enumeration() != null && validConstraintShape(definition)) {
            String allowed = definition.enumeration().substring(1, definition.enumeration().length() - 1);
            boolean matches = java.util.Arrays.stream(allowed.split(",", -1))
                    .map(String::strip).anyMatch(value -> value.equalsIgnoreCase(field.value()));
            if (!matches) issues.add(issue("INVALID_USERDEF_VALUE", "Value is outside its user-defined enumeration",
                    field.name()));
        } else if (definition.range() != null && validConstraintShape(definition)) {
            String[] bounds = definition.range().substring(1, definition.range().length() - 1).split(":", -1);
            try {
                var number = new BigDecimal(field.value());
                if (number.compareTo(new BigDecimal(bounds[0])) < 0 || number.compareTo(new BigDecimal(bounds[1])) > 0) {
                    issues.add(issue("INVALID_USERDEF_VALUE", "Value is outside its user-defined range", field.name()));
                }
            } catch (NumberFormatException invalid) {
                issues.add(issue("INVALID_USERDEF_VALUE", "Value is not numeric as required by its range", field.name()));
            }
        }
    }

    private static boolean validStandardValue(String field, String type, String value, boolean allowUnicode) {
        if (value == null) return false;
        if (value.isEmpty()) return true;
        return switch (type) {
            case "Boolean" -> value.matches("(?i)[YN]");
            case "Date" -> validDate(value);
            case "Time" -> validTime(value);
            case "Number" -> value.matches("-?[0-9]+(\\.[0-9]+)?");
            case "Integer" -> value.matches("-?[0-9]+");
            case "PositiveInteger" -> value.matches("[0-9]+") && new BigDecimal(value).signum() > 0;
            case "String" -> validText(value, false, allowUnicode);
            case "MultilineString" -> validText(value, true, allowUnicode);
            case "IntlString" -> international(value, false);
            case "IntlMultilineString" -> international(value, true);
            case "Enumeration" -> validEnumeration(field, value);
            case "GridSquare" -> value.matches("(?i)[A-R]{2}([0-9]{2}([A-X]{2}([0-9]{2})?)?)?");
            case "GridSquareExt" -> value.matches("(?i)[A-X]{2}([0-9]{2})?");
            case "IOTARefNo" -> value.matches("(?i)(AF|AN|AS|EU|NA|OC|SA)-[0-9]{3}");
            case "Location" -> validLocation(value);
            case "GridSquareList" -> java.util.Arrays.stream(value.split(",", -1))
                    .allMatch(item -> item.matches("(?i)[A-R]{2}([0-9]{2}([A-X]{2}([0-9]{2})?)?)?"));
            default -> ascii(value, false);
        };
    }

    private static boolean validEnumeration(String field, String value) {
        if (value.isEmpty() || !ascii(value, false)) return false;
        return switch (field) {
            case "MODE" -> AdifValues.isMode(value) || AdifValues.isImportOnlyMode(value);
            case "SUBMODE" -> AdifValues.isSubmode(value);
            case "BAND", "BAND_RX" -> AdifValues.isBand(value);
            case "PROP_MODE" -> AdifValues.isPropMode(value);
            case "CONT" -> AdifValues.isCont(value);
            case "ARRL_SECT", "MY_ARRL_SECT" -> AdifValues.isArrlSect(value);
            case "DXCC", "MY_DXCC" -> AdifValues.isDxcc(value);
            case "QSL_RCVD", "LOTW_QSL_RCVD", "EQSL_QSL_RCVD", "DCL_QSL_RCVD" -> oneOf(value, "Y", "N", "R", "I", "V");
            case "QSL_SENT", "LOTW_QSL_SENT", "EQSL_QSL_SENT", "DCL_QSL_SENT" -> oneOf(value, "Y", "N", "R", "Q", "I");
            case "QSL_RCVD_VIA", "QSL_SENT_VIA" -> oneOf(value, "B", "D", "E", "M");
            case "CLUBLOG_QSO_UPLOAD_STATUS", "HAMLOGEU_QSO_UPLOAD_STATUS", "HAMQTH_QSO_UPLOAD_STATUS",
                    "HRDLOG_QSO_UPLOAD_STATUS", "QRZCOM_QSO_UPLOAD_STATUS" -> oneOf(value, "Y", "N", "M");
            case "QRZCOM_QSO_DOWNLOAD_STATUS" -> oneOf(value, "Y", "N", "I");
            case "QSO_COMPLETE" -> oneOf(value, "Y", "N", "NIL", "?");
            default -> true;
        };
    }

    private static boolean oneOf(String value, String... allowed) {
        return java.util.Arrays.stream(allowed).anyMatch(candidate -> candidate.equalsIgnoreCase(value));
    }

    private static boolean validIndicator(String type) {
        return type != null && type.length() == 1 && "BDEGILMNST".contains(type.toUpperCase(Locale.ROOT));
    }

    private static boolean validIndicatorValue(String type, String value, boolean allowUnicode) {
        if (!validIndicator(type) || value == null) return false;
        if (value.isEmpty()) return true;
        return switch (type.toUpperCase(Locale.ROOT)) {
            case "B" -> value.matches("(?i)[YN]");
            case "D" -> validDate(value);
            case "E" -> !value.isEmpty() && ascii(value, false);
            case "G" -> international(value, true);
            case "I" -> international(value, false);
            case "L" -> validLocation(value);
            case "M" -> validText(value, true, allowUnicode);
            case "N" -> value.matches("-?[0-9]+(\\.[0-9]+)?");
            case "S" -> validText(value, false, allowUnicode);
            case "T" -> validTime(value);
            default -> false;
        };
    }

    private static boolean validDate(String value) {
        try {
            return value.matches("[0-9]{8}") && LocalDate.parse(value, ADIF_DATE).getYear() >= 1930;
        } catch (DateTimeParseException invalid) {
            return false;
        }
    }

    private static boolean validLocation(String value) {
        var matcher = java.util.regex.Pattern.compile("(?i)([NSEW])([0-9]{3}) ([0-5][0-9])\\.[0-9]{3}")
                .matcher(value);
        if (!matcher.matches()) return false;
        int degrees = Integer.parseInt(matcher.group(2));
        int minutes = Integer.parseInt(matcher.group(3));
        boolean latitude = "NS".contains(matcher.group(1).toUpperCase(Locale.ROOT));
        int maximum = latitude ? 90 : 180;
        return degrees <= maximum && (degrees < maximum || minutes == 0
                && matcher.group().endsWith(".000"));
    }

    private static boolean validTime(String value) {
        if (!value.matches("[0-9]{4}([0-9]{2})?")) return false;
        try {
            String normalized = value.length() == 4 ? value + "00" : value;
            java.time.LocalTime.parse(normalized, DateTimeFormatter.ofPattern("HHmmss")
                    .withResolverStyle(ResolverStyle.STRICT));
            return true;
        } catch (DateTimeParseException invalid) {
            return false;
        }
    }

    private static boolean ascii(String value, boolean multiline) {
        if (value.isEmpty()) return true;
        String allowed = multiline ? "[\\x20-\\x7E]|\\r\\n" : "[\\x20-\\x7E]";
        return value.matches("(?:" + allowed + ")+");
    }

    private static boolean validText(String value, boolean multiline, boolean allowUnicode) {
        return allowUnicode ? international(value, multiline) : ascii(value, multiline);
    }

    private static boolean international(String value, boolean multiline) {
        if (value.isEmpty()) return true;
        if (multiline) {
            for (int index = 0; index < value.length(); index++) {
                char character = value.charAt(index);
                if (character == '\r') {
                    if (index + 1 >= value.length() || value.charAt(index + 1) != '\n') return false;
                    index++;
                } else if (character == '\n') {
                    return false;
                }
            }
            return true;
        }
        return value.codePoints().noneMatch(codePoint -> codePoint == '\r' || codePoint == '\n');
    }

    private record Context(Map<String, AdifDocument.Definition> definitions,
                           List<AdifDocument.Issue> definitionIssues, Map<String, String> appTypes) {}

    /** A row-ready historical QSO plus source values and issues that must be reviewed before writing. */
    public record Mapping(QsoFields fields, List<AdifDocument.Issue> issues, List<String> missing,
                         List<AdifDocument.Field> sourceFields, List<AdifDocument.Definition> definitions) {
        public Mapping {
            issues = List.copyOf(issues);
            missing = List.copyOf(missing);
            sourceFields = List.copyOf(sourceFields);
            definitions = List.copyOf(definitions);
        }

        public boolean valid() {
            return issues.isEmpty() && fields != null;
        }
    }
}
