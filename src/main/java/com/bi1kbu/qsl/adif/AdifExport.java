package com.bi1kbu.qsl.adif;

import com.bi1kbu.qsl.exportlog.ExportModels;
import com.bi1kbu.qsl.qso.QsoDetails;
import com.bi1kbu.qsl.qso.QsoFields;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Pure, file-wide projection of current QSO facts and retained source values. */
public final class AdifExport {
    private static final DateTimeFormatter DATE = DateTimeFormatter.BASIC_ISO_DATE;
    private static final Set<String> IMPORT_ONLY_MODES = Set.of(
            "AMTORFEC", "ASCI", "CHIP64", "CHIP128", "DOMINOF", "FMHELL", "FSK31", "GTOR",
            "HELL80", "HFSK", "JT4A", "JT4B", "JT4C", "JT4D", "JT4E", "JT4F", "JT4G",
            "JT65A", "JT65B", "JT65C", "MFSK8", "MFSK16", "PAC2", "PAC3", "PAX2",
            "PCW", "PSK10", "PSK31", "PSK63", "PSK63F", "PSK125", "PSKAM10", "PSKAM31",
            "PSKAM50", "PSKFEC31", "PSKHELL", "QPSK31", "QPSK63", "QPSK125", "THRBX");

    private AdifExport() {}

    public record Input(String qsoId, Long version, QsoFields fields, List<AdifRetainedValues.Value> retained) {
        public Input {
            Objects.requireNonNull(qsoId, "qsoId");
            Objects.requireNonNull(fields, "fields");
            retained = List.copyOf(retained);
        }
    }

    public record Result(ExportModels.Preview preview, AdifDocument document) {}

    public static Result project(AdifWriter.Format format, List<Input> inputs,
            List<ExportModels.Correction> corrections) {
        Objects.requireNonNull(format, "format");
        Objects.requireNonNull(inputs, "inputs");
        Objects.requireNonNull(corrections, "corrections");
        var requested = new LinkedHashMap<Key, String>();
        for (var correction : corrections) {
            Key key = new Key(correction.qsoId(), correction.fieldName());
            if (requested.putIfAbsent(key, Objects.requireNonNull(correction.value(), "correction value")) != null) {
                throw new IllegalArgumentException("Duplicate export correction: " + key);
            }
        }

        var rows = new ArrayList<ExportModels.Row>();
        var records = new ArrayList<AdifDocument.Record>();
        var versions = new ArrayList<ExportModels.Version>();
        var issues = new ArrayList<ExportModels.Issue>();
        var definitions = new LinkedHashMap<String, AdifDocument.Definition>();
        var emittedDefinitions = new LinkedHashMap<String, AdifDocument.Definition>();
        var appTypes = new LinkedHashMap<String, String>();
        var consumed = new HashSet<Key>();
        var seenQso = new HashSet<String>();
        for (Input input : inputs) {
            if (!seenQso.add(input.qsoId())) throw new IllegalArgumentException("Duplicate QSO in export");
            var source = sourceFields(input.fields());
            var retained = new LinkedHashMap<String, AdifRetainedValues.Value>();
            for (var value : input.retained()) {
                String name = key(value.name());
                if (retained.putIfAbsent(name, value) != null) {
                    issue(issues, input.qsoId(), name, "DUPLICATE_SOURCE_FIELD",
                            "当前保留字段中有同名重复项", true, false);
                }
            }
            for (var entry : retained.entrySet()) {
                if (!source.containsKey(entry.getKey())) source.put(entry.getKey(), entry.getValue().field().value());
            }
            normalizeImportOnly(source, input.qsoId(), issues);
            normalizeGrid(source, input.qsoId(), issues, "GRIDSQUARE");
            normalizeGrid(source, input.qsoId(), issues, "MY_GRIDSQUARE");
            var output = new ArrayList<AdifDocument.Field>();
            var previewFields = new ArrayList<ExportModels.OutputField>();
            for (var entry : source.entrySet()) {
                String name = entry.getKey();
                String original = entry.getValue();
                if (original == null || original.isEmpty()) continue;
                AdifRetainedValues.Value extra = retained.get(name);
                if (AdifFieldCatalog.find(name) == null && extra == null) {
                    issue(issues, input.qsoId(), name, "LOCAL_FIELD_OMITTED",
                            "本地通联资料没有已确认的 ADIF 字段映射，本次未输出", false, true);
                    continue;
                }
                if (extra != null && AdifFieldCatalog.find(name) == null && !name.startsWith("APP_")
                        && extra.definition() == null) {
                    issue(issues, input.qsoId(), name, "UNDECLARED_FIELD_OMITTED",
                            "保留字段既非标准字段，也没有 USERDEF 声明，本次未输出", false, true);
                    continue;
                }
                if (extra != null && extra.definition() != null) {
                    AdifDocument.Definition prior = definitions.putIfAbsent(name, extra.definition());
                    if (prior != null && !sameDefinition(prior, extra.definition())) {
                        issue(issues, input.qsoId(), name, "USERDEF_CONFLICT",
                                "同名 USERDEF 字段在本文件中有不同定义", true, false);
                    }
                }
                String type = type(name, extra);
                if (type == null) {
                    issue(issues, input.qsoId(), name, "UNKNOWN_TYPE_OMITTED",
                            "无法确定 ADIF 字段类型，本次未输出", false, true);
                    continue;
                }
                if (format == AdifWriter.Format.ADX && extra != null && extra.definition() != null
                        && extra.definition().type() == null) {
                    issue(issues, input.qsoId(), name, "USERDEF_TYPE_OMITTED",
                            "ADX 的 USERDEF 必须声明类型，来源定义缺少类型，本次未输出", false, true);
                    continue;
                }
                if (name.startsWith("APP_")) {
                    String prior = appTypes.putIfAbsent(name, type);
                    if (prior != null && !prior.equalsIgnoreCase(type)) {
                        issue(issues, input.qsoId(), name, "APP_TYPE_CONFLICT",
                                "同名 APP 字段在本文件中有不同类型声明", true, false);
                    }
                }
                if (name.endsWith("_INTL") && format == AdifWriter.Format.ADI) {
                    if (!hasValue(source.get(name.substring(0, name.length() - 5)))) {
                        String ordinary = name.substring(0, name.length() - 5);
                        emit(format, input.qsoId(), ordinary, original, null, requested, consumed,
                                output, previewFields, issues, true);
                    } else {
                        issue(issues, input.qsoId(), name, "INTL_OMITTED",
                                "ADI 不支持单独输出国际文本表示，本次未输出该来源字段", false, true);
                    }
                    continue;
                }
                if (format == AdifWriter.Format.ADX && isOrdinaryText(type) && containsNonAscii(original)
                        && AdifFieldCatalog.find(name + "_INTL") != null) {
                    String intlName = name + "_INTL";
                    if (containsHan(original) && hasValue(source.get(intlName))
                            && !original.equals(source.get(intlName))) {
                        issue(issues, input.qsoId(), name, "INTL_SOURCE_CONFLICT",
                                "普通字段与国际字段的中文原文不同，需先人工整理通联原文",
                                true, false);
                        issue(issues, input.qsoId(), intlName, "INTL_SOURCE_CONFLICT",
                                "国际字段与普通字段的中文原文不同，需先人工整理通联原文",
                                true, false);
                    } else if (firstUnsupportedInternationalSourceCharacter(original) != null) {
                        String unsupported = firstUnsupportedInternationalSourceCharacter(original);
                        if (requested.containsKey(new Key(input.qsoId(), name))) {
                            emit(format, input.qsoId(), name, original, extra, requested, consumed,
                                    output, previewFields, issues, false);
                        } else {
                            issue(issues, input.qsoId(), name, "UNCONVERTIBLE_TEXT",
                                    "普通字段包含无法可靠转换的非汉字字符：" + unsupported, true, false);
                            previewFields.add(new ExportModels.OutputField(name, original, null, true));
                        }
                    } else if (!hasValue(source.get(intlName))) {
                        emit(format, input.qsoId(), intlName, original, null, requested, consumed,
                                output, previewFields, issues, false);
                    }
                    continue;
                }
                if (format == AdifWriter.Format.ADX && name.startsWith("APP_")
                        && !appAttributesAvailable(name, extra)) {
                    issue(issues, input.qsoId(), name, "AMBIGUOUS_APP_OMITTED",
                            "无法唯一还原 APP 的程序 ID 和字段名，本次未输出", false, true);
                    continue;
                }
                int before = output.size();
                emit(format, input.qsoId(), name, original, extra, requested, consumed,
                        output, previewFields, issues, false);
                if (output.size() > before && extra != null && extra.definition() != null) {
                    emittedDefinitions.putIfAbsent(name, extra.definition());
                }
            }
            if (output.isEmpty()) {
                issue(issues, input.qsoId(), null, "EMPTY_RECORD",
                        "该通联没有可输出的非空 ADIF 字段，不能生成空记录", true, false);
            }
            rows.add(new ExportModels.Row(input.qsoId(), input.fields().call(),
                    input.fields().qsoDate() == null ? null : input.fields().qsoDate().toString(),
                    List.copyOf(previewFields)));
            records.add(new AdifDocument.Record(records.size() + 1, output, List.of()));
            versions.add(new ExportModels.Version(input.qsoId(), input.version()));
        }
        if (!consumed.equals(requested.keySet())) {
            var unknown = new HashSet<>(requested.keySet());
            unknown.removeAll(consumed);
            throw new IllegalArgumentException("Unknown or non-editable export correction: " + unknown);
        }
        if (records.isEmpty()) {
            issue(issues, null, null, "EMPTY_EXPORT", "当前范围没有可导出的通联记录", true, false);
        }
        boolean downloadable = issues.stream().noneMatch(ExportModels.Issue::blocking);
        var preview = new ExportModels.Preview(ExportModels.Format.valueOf(format.name()), List.copyOf(versions), List.copyOf(rows),
                List.copyOf(issues), downloadable);
        return new Result(preview, new AdifDocument(List.of(), List.copyOf(emittedDefinitions.values()),
                List.copyOf(records), List.of()));
    }

    private static void emit(AdifWriter.Format format, String qsoId, String name, String original,
            AdifRetainedValues.Value retained, Map<Key, String> requested, Set<Key> consumed,
            List<AdifDocument.Field> output, List<ExportModels.OutputField> preview,
            List<ExportModels.Issue> issues, boolean fromIntl) {
        String type = type(name, retained);
        boolean standard = AdifFieldCatalog.find(name) != null;
        boolean editable = standard && isOrdinaryText(type)
                && AdifFieldCatalog.find(name + "_INTL") != null;
        Key correctionKey = new Key(qsoId, name);
        String value = original;
        if (editable) {
            String correction = requested.get(correctionKey);
            if (correction != null) {
                consumed.add(correctionKey);
                value = correction;
            } else if (format == AdifWriter.Format.ADI && containsNonAscii(original)) {
                var conversion = ExportTransliteration.convert(original);
                if (conversion.valid()) {
                    value = conversion.value();
                    issue(issues, qsoId, name, fromIntl ? "INTL_TRANSLITERATED" : "TRANSLITERATED",
                            "本次导出已将来源中文转为 ASCII 拼音，请核对读音", false, false);
                } else {
                    issue(issues, qsoId, name, "UNCONVERTIBLE_TEXT",
                            "无法可靠转换非 ASCII 字符：" + conversion.unsupported(), true, false);
                    preview.add(new ExportModels.OutputField(name, original, null, true));
                    return;
                }
            }
        }
        if (format == AdifWriter.Format.ADI && (name.endsWith("_INTL") || "I".equals(type) || "G".equals(type))) {
            issue(issues, qsoId, name, "INTL_OMITTED", "ADI 不支持国际字段，本次未输出", false, true);
            return;
        }
        if (!validCharacters(value, type, format)) {
            issue(issues, qsoId, name, standard ? "INVALID_STANDARD_VALUE" : "EXTENSION_OMITTED",
                    "字段值不符合目标格式或 ADIF 类型要求", standard, !standard);
            preview.add(new ExportModels.OutputField(name, original, value, editable));
            return;
        }
        Map<String, String> attributes = retained == null ? Map.of() : retained.field().attributes();
        if (format == AdifWriter.Format.ADX && name.startsWith("APP_") && attributes.isEmpty()) {
            int split = name.indexOf('_', 4);
            attributes = Map.of("PROGRAMID", name.substring(4, split), "FIELDNAME", name.substring(split + 1));
        }
        String outputType = retained != null && !standard ? retained.effectiveType() : null;
        output.add(new AdifDocument.Field(name, value, outputType, attributes));
        preview.add(new ExportModels.OutputField(name, original, value, editable));
    }

    /** Formats typed QSO facts with the names and spelling used by ADIF and activity presets. */
    public static LinkedHashMap<String, String> sourceFields(QsoFields fields) {
        var result = new LinkedHashMap<String, String>();
        put(result, "QSO_DATE", date(fields.qsoDate()));
        put(result, "TIME_ON", time(fields.timeOn()));
        put(result, "STATION_CALLSIGN", fields.stationCallsign());
        put(result, "CALL", fields.call());
        put(result, "MODE", fields.mode());
        put(result, "BAND", fields.band());
        put(result, "FREQ", decimal(fields.freq()));
        put(result, "MY_CITY", fields.myCity());
        put(result, "MY_GRIDSQUARE", fields.myGridsquare());
        put(result, "QTH", fields.qth());
        put(result, "ADDRESS", fields.address());
        put(result, "GRIDSQUARE", fields.gridsquare());
        put(result, "CALL_SUBJECT", fields.callSubject());
        put(result, "MY_RIG", fields.myRig());
        put(result, "MY_ANTENNA", fields.myAntenna());
        put(result, "MY_FEEDLINE", fields.myFeedline());
        put(result, "TX_PWR", decimal(fields.txPwr()));
        put(result, "RIG", fields.rig());
        put(result, "ANTENNA", fields.antenna());
        put(result, "FEEDLINE", fields.feedline());
        put(result, "RX_PWR", decimal(fields.rxPwr()));
        QsoDetails details = fields.details();
        if (details == null) return result;
        put(result, "OPERATOR", details.operator());
        put(result, "OWNER_CALLSIGN", details.ownerCallsign());
        put(result, "QSO_DATE_OFF", date(details.qsoDateOff()));
        put(result, "TIME_OFF", time(details.timeOff()));
        put(result, "SUBMODE", details.submode());
        put(result, "FREQ_RX", decimal(details.freqRx()));
        put(result, "BAND_RX", details.bandRx());
        put(result, "RST_SENT", details.rstSent());
        put(result, "RST_RCVD", details.rstRcvd());
        put(result, "NAME", details.name());
        put(result, "AGE", decimal(details.age()));
        put(result, "COMMENT", details.comment());
        put(result, "NOTES", details.notes());
        put(result, "QSLMSG", details.qslmsg());
        put(result, "QSL_VIA", details.qslVia());
        put(result, "PROP_MODE", details.propMode());
        put(result, "SAT_MODE", details.satMode());
        put(result, "SAT_NAME", details.satName());
        put(result, "CONTEST_ID", details.contestId());
        put(result, "SRX", details.srx() == null ? null : details.srx().toString());
        put(result, "STX", details.stx() == null ? null : details.stx().toString());
        put(result, "ARRL_SECT", details.arrlSect());
        put(result, "CNTY", details.cnty());
        put(result, "CONT", details.cont());
        put(result, "CQZ", details.cqz() == null ? null : details.cqz().toString());
        put(result, "DXCC", details.dxcc() == null ? null : details.dxcc().toString());
        put(result, "IOTA", details.iota());
        put(result, "ITUZ", details.ituz() == null ? null : details.ituz().toString());
        put(result, "PFX", details.pfx());
        put(result, "STATE", details.state());
        put(result, "TEN_TEN", details.tenTen() == null ? null : details.tenTen().toString());
        put(result, "QTH_INTL", details.qthIntl());
        put(result, "ADDRESS_INTL", details.addressIntl());
        put(result, "MY_CITY_INTL", details.myCityIntl());
        put(result, "MY_RIG_INTL", details.myRigIntl());
        put(result, "MY_ANTENNA_INTL", details.myAntennaIntl());
        put(result, "RIG_INTL", details.rigIntl());
        put(result, "NAME_INTL", details.nameIntl());
        put(result, "COMMENT_INTL", details.commentIntl());
        put(result, "NOTES_INTL", details.notesIntl());
        put(result, "QSLMSG_INTL", details.qslmsgIntl());
        put(result, "MY_ANTENNA_LENGTH", decimal(details.myAntennaLength()));
        put(result, "MY_FEEDLINE_LENGTH", decimal(details.myFeedlineLength()));
        put(result, "ANTENNA_LENGTH", decimal(details.antennaLength()));
        put(result, "FEEDLINE_LENGTH", decimal(details.feedlineLength()));
        return result;
    }

    private static void normalizeImportOnly(Map<String, String> source, String qsoId,
            List<ExportModels.Issue> issues) {
        replaceImportOnly(source, qsoId, issues, "GUEST_OP", "OPERATOR");
        replaceImportOnly(source, qsoId, issues, "VE_PROV", "STATE");
        String mode = source.get("MODE");
        if (mode != null) {
            String upper = key(mode);
            if (upper.equals("C4FM") || upper.equals("DSTAR")) {
                String submode = source.get("SUBMODE");
                if (submode != null && !submode.equalsIgnoreCase(mode)) {
                    issue(issues, qsoId, "MODE", "IMPORT_ONLY_MODE_CONFLICT",
                            "旧模式需改为 DIGITALVOICE，但现有子模式不同，无法自动确定输出", true, false);
                } else {
                    source.put("MODE", "DIGITALVOICE");
                    source.put("SUBMODE", upper);
                    issue(issues, qsoId, "MODE", "IMPORT_ONLY_MODE_CONVERTED",
                            "按 ADIF 规则把旧模式改为 DIGITALVOICE 加对应子模式", false, false);
                }
            } else if (IMPORT_ONLY_MODES.contains(upper)) {
                source.remove("MODE");
                issue(issues, qsoId, "MODE", "IMPORT_ONLY_MODE_UNRESOLVED",
                        "旧模式仅可导入；缺少已核实的转换规则，需人工处理后导出", true, true);
            }
        }
        for (String name : List.of("QSL_RCVD", "LOTW_QSL_RCVD", "EQSL_QSL_RCVD", "DCL_QSL_RCVD")) {
            if ("V".equalsIgnoreCase(source.get(name))) {
                source.remove(name);
                issue(issues, qsoId, name, "IMPORT_ONLY_STATUS_OMITTED",
                        "旧确认状态 V 仅可导入；无法从该值推断当前信用项，本次未输出", false, true);
            }
        }
        for (String name : List.of("QSL_RCVD_VIA", "QSL_SENT_VIA")) {
            if ("M".equalsIgnoreCase(source.get(name))) {
                source.remove(name);
                issue(issues, qsoId, name, "IMPORT_ONLY_VIA_OMITTED",
                        "旧经手人渠道 M 仅可导入，本次未输出", false, true);
            }
        }
        normalizeAngle(source, qsoId, issues, "ANT_AZ", 0, 360);
        normalizeAngle(source, qsoId, issues, "ANT_EL", -90, 90);
    }

    private static void normalizeAngle(Map<String, String> source, String qsoId,
            List<ExportModels.Issue> issues, String name, int minimum, int maximum) {
        String value = source.get(name);
        if (value == null) return;
        BigDecimal angle;
        try {
            angle = new BigDecimal(value);
        } catch (NumberFormatException invalid) {
            source.remove(name);
            issue(issues, qsoId, name, "INVALID_ANGLE",
                    "角度不是有效数字，无法按 ADIF 规则规范化", true, true);
            return;
        }
        if (angle.compareTo(BigDecimal.valueOf(minimum)) >= 0
                && angle.compareTo(BigDecimal.valueOf(maximum)) <= 0) return;
        BigDecimal normalized = angle.remainder(BigDecimal.valueOf(360));
        if (name.equals("ANT_AZ")) {
            if (normalized.signum() < 0) normalized = normalized.add(BigDecimal.valueOf(360));
        } else {
            if (normalized.compareTo(BigDecimal.valueOf(180)) > 0) {
                normalized = normalized.subtract(BigDecimal.valueOf(360));
            } else if (normalized.compareTo(BigDecimal.valueOf(-180)) < 0) {
                normalized = normalized.add(BigDecimal.valueOf(360));
            }
            if (normalized.compareTo(BigDecimal.valueOf(90)) > 0) {
                normalized = BigDecimal.valueOf(180).subtract(normalized);
            } else if (normalized.compareTo(BigDecimal.valueOf(-90)) < 0) {
                normalized = BigDecimal.valueOf(-180).subtract(normalized);
            }
        }
        source.put(name, normalized.stripTrailingZeros().toPlainString());
        issue(issues, qsoId, name, "IMPORT_ONLY_ANGLE_NORMALIZED",
                "来源角度超出 ADIF 输出范围，已按标准规范化本次文件中的数值", false, false);
    }

    private static void normalizeGrid(Map<String, String> source, String qsoId,
            List<ExportModels.Issue> issues, String fieldName) {
        String grid = source.get(fieldName);
        if (grid == null || grid.length() != 10 && grid.length() != 12) return;
        String extensionName = fieldName + "_EXT";
        String extension = grid.substring(8);
        String prior = source.putIfAbsent(extensionName, extension);
        source.put(fieldName, grid.substring(0, 8));
        if (prior != null && !prior.equalsIgnoreCase(extension)) {
            issue(issues, qsoId, extensionName, "GRID_EXTENSION_CONFLICT",
                    "长网格后缀与来源中的独立扩展字段不同，需先整理通联资料", true, false);
        } else {
            issue(issues, qsoId, fieldName, "GRID_SPLIT",
                    "长网格按 ADIF 规则拆为主体和扩展字段输出", false, false);
        }
    }

    private static void replaceImportOnly(Map<String, String> source, String qsoId,
            List<ExportModels.Issue> issues, String obsolete, String current) {
        String value = source.remove(obsolete);
        if (value == null) return;
        String existing = source.putIfAbsent(current, value);
        if (existing == null || existing.equals(value)) {
            issue(issues, qsoId, obsolete, "IMPORT_ONLY_FIELD_CONVERTED",
                    "旧字段按 ADIF 规则改为 " + current + " 输出", false, false);
        } else {
            issue(issues, qsoId, obsolete, "IMPORT_ONLY_FIELD_OMITTED",
                    "旧字段与当前 " + current + " 值冲突，保留当前值，本次未输出旧字段", false, true);
        }
    }

    private static void put(Map<String, String> result, String name, String value) {
        if (value != null && !value.isEmpty()) result.put(name, value);
    }

    private static String date(LocalDate value) { return value == null ? null : DATE.format(value); }
    private static String decimal(BigDecimal value) { return value == null ? null : value.toPlainString(); }
    private static String time(String value) { return value == null ? null : value.replace(":", ""); }
    private static boolean hasValue(String value) { return value != null && !value.isEmpty(); }
    private static boolean containsNonAscii(String value) { return value.codePoints().anyMatch(cp -> cp > 0x7e); }
    private static boolean containsHan(String value) {
        return value.codePoints().anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN);
    }
    private static String firstUnsupportedInternationalSourceCharacter(String value) {
        for (int cp : value.codePoints().toArray()) {
            if (cp <= 0x7e || Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) continue;
            if ("，。、：；！？（）“”‘’".indexOf(cp) >= 0) continue;
            return new String(Character.toChars(cp));
        }
        return null;
    }
    private static boolean isOrdinaryText(String type) { return "S".equals(type) || "M".equals(type); }
    private static String key(String value) { return value.toUpperCase(Locale.ROOT); }

    private static String type(String name, AdifRetainedValues.Value retained) {
        AdifFieldCatalog.FieldType standard = AdifFieldCatalog.find(name);
        if (standard != null) return standard.indicator();
        return retained == null ? null : retained.effectiveType();
    }

    private static boolean validCharacters(String value, String type, AdifWriter.Format format) {
        if (value.isEmpty()) return false;
        boolean international = format == AdifWriter.Format.ADX && ("I".equals(type) || "G".equals(type));
        boolean multiline = "M".equals(type) || "G".equals(type);
        for (int offset = 0; offset < value.length();) {
            int cp = value.codePointAt(offset);
            offset += Character.charCount(cp);
            if (cp == '\r') {
                if (!multiline || offset >= value.length() || value.charAt(offset) != '\n') return false;
                offset++;
            } else if (cp == '\n' || cp < 0x20 && !(international && cp == '\t')
                    || !international && cp > 0x7e
                    || international && (cp >= 0xd800 && cp <= 0xdfff
                    || cp == 0xfffe || cp == 0xffff)) {
                return false;
            }
        }
        return true;
    }

    private static boolean appAttributesAvailable(String name, AdifRetainedValues.Value value) {
        if (value == null) return false;
        Map<String, String> attrs = value.field().attributes();
        if (attrs.keySet().stream().anyMatch(key -> key.equalsIgnoreCase("PROGRAMID"))
                && attrs.keySet().stream().anyMatch(key -> key.equalsIgnoreCase("FIELDNAME"))) return true;
        return name.indexOf('_', 4) > 4 && name.indexOf('_', name.indexOf('_', 4) + 1) < 0;
    }

    private static boolean sameDefinition(AdifDocument.Definition left, AdifDocument.Definition right) {
        return Objects.equals(keyOrNull(left.name()), keyOrNull(right.name()))
                && Objects.equals(keyOrNull(left.type()), keyOrNull(right.type()))
                && Objects.equals(keyOrNull(left.enumeration()), keyOrNull(right.enumeration()))
                && Objects.equals(keyOrNull(left.range()), keyOrNull(right.range()));
    }

    private static String keyOrNull(String value) { return value == null ? null : key(value); }
    private static void issue(List<ExportModels.Issue> issues, String qsoId, String name, String code,
            String message, boolean blocking, boolean omitted) {
        issues.add(new ExportModels.Issue(qsoId, name, code, message, blocking, omitted));
    }

    private record Key(String qsoId, String fieldName) {
        Key {
            Objects.requireNonNull(qsoId, "qsoId");
            fieldName = key(Objects.requireNonNull(fieldName, "fieldName"));
        }
    }
}
