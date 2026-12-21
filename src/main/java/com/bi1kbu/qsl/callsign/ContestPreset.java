package com.bi1kbu.qsl.callsign;

import com.bi1kbu.qsl.adif.AdifDocument;
import com.bi1kbu.qsl.adif.AdifMapper;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.IntegerInput;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.annotation.JsonDeserialize;

/** The ordered, versioned form copied into an activity. It contains no executable rules. */
public record ContestPreset(int version, List<Field> fields) {
    public static final Set<String> CORE_KEYS = Set.of("QSO_DATE", "TIME_ON", "STATION_CALLSIGN", "CALL", "MODE", "FREQ", "BAND");
    private static final Set<String> LAYOUT_CORE_KEYS = Set.of("CALL", "QSO_DATE", "TIME_ON", "FREQ", "MODE");
    private static final int MAX_FIELDS = 48;
    private static final int MAX_VALUE_LENGTH = 500;
    private static final int MAX_OPTIONS = 40;
    private static final long MAX_ROW = 9_007_199_254_740_991L;
    private static final Set<String> FIELD_WIDTHS = Set.of("1", "1/2", "1/3", "1/4");
    private static final List<Field> STANDARD_CORE_LAYOUT = List.of(
        systemField("通联日期（UTC）", "QSO_DATE", 1L, "1/2"),
        systemField("开始时间（UTC）", "TIME_ON", 1L, "1/2"),
        systemField("对方完整呼号", "CALL", 2L, "1"),
        systemField("发射频率（MHz）", "FREQ", 3L, "1/2"),
        systemField("通联模式", "MODE", 3L, "1/2")
    );
    private static final ContestPreset STANDARD_FIELDS = new ContestPreset(1, List.of(
        optionalField("我方通联地点", "MY_CITY", Type.TEXT),
        optionalField("我方网格", "MY_GRIDSQUARE", Type.TEXT),
        optionalField("对方通联地点", "QTH", Type.TEXT),
        optionalField("对方网格", "GRIDSQUARE", Type.TEXT),
        optionalField("发出的信号报告", "RST_SENT", Type.TEXT),
        optionalField("收到的信号报告", "RST_RCVD", Type.TEXT),
        optionalField("我方发射功率（W）", "TX_PWR", Type.NUMBER),
        optionalField("对方发射功率（W）", "RX_PWR", Type.NUMBER),
        optionalField("我方设备", "MY_RIG", Type.TEXT),
        optionalField("对方设备", "RIG", Type.TEXT),
        optionalField("我方天线", "MY_ANTENNA", Type.TEXT),
        optionalField("对方天线", "ANTENNA", Type.TEXT),
        optionalField("通联备注", "COMMENT", Type.TEXT)
    )).withDefaultCoreLayout();

    public ContestPreset {
        if (fields != null) fields = java.util.Collections.unmodifiableList(new ArrayList<>(fields));
    }

    public enum Type { TEXT, INTEGER, NUMBER, CHOICE, BOOLEAN, SYSTEM }

    public static ContestPreset standardFields() { return STANDARD_FIELDS; }

    ContestPreset withDefaultCoreLayout() {
        if (fields.stream().anyMatch(field -> field.type == Type.SYSTEM || field.row != null || field.width != null)) {
            return this;
        }
        var layout = new ArrayList<>(STANDARD_CORE_LAYOUT);
        layout.addAll(fields);
        return new ContestPreset(version, layout);
    }

    private static Field systemField(String name, String key, long row, String width) {
        return new Field(name, key, Type.SYSTEM, true, null, null, null, null, List.of(), row, width);
    }

    private static Field optionalField(String name, String key, Type type) {
        return new Field(name, key, type, false, null, null, null, null, List.of());
    }

    public record Field(String name, String adifKey, Type type, boolean required, String defaultValue,
                        Integer maxLength, String min, String max, List<String> options,
                        @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true)
                        @JsonDeserialize(using = IntegerInput.class) Long row,
                        @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) String width,
                        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean hidden) {
        public Field {
            if (options != null) options = java.util.Collections.unmodifiableList(new ArrayList<>(options));
            hidden = Boolean.TRUE.equals(hidden) ? Boolean.TRUE : null;
        }

        public Field(String name, String adifKey, Type type, boolean required, String defaultValue,
                     Integer maxLength, String min, String max, List<String> options, Long row, String width) {
            this(name, adifKey, type, required, defaultValue, maxLength, min, max, options, row, width, null);
        }

        public Field(String name, String adifKey, Type type, boolean required, String defaultValue,
                     Integer maxLength, String min, String max, List<String> options) {
            this(name, adifKey, type, required, defaultValue, maxLength, min, max, options, null, null);
        }

        public String adifType() {
            return switch (type) {
                case TEXT -> "S";
                case INTEGER, NUMBER -> "N";
                case CHOICE -> "E";
                case BOOLEAN -> "B";
                case SYSTEM -> throw new IllegalStateException("System layout has no ADIF definition");
            };
        }

        public AdifDocument.Definition definition(int index) {
            if (type == Type.SYSTEM || AdifMapper.isStandardField(adifKey)) return null;
            String enumeration = type == Type.CHOICE ? "{" + String.join(",", options) + "}" : null;
            String range = min == null || max == null ? null : "{" + min + ":" + max + "}";
            return new AdifDocument.Definition(Integer.toString(index), adifKey, adifType(),
                enumeration, range, Map.of(), null);
        }
    }

    public static ContestPreset validated(ContestPreset input) {
        if (input == null || input.version != 1 || input.fields == null
            || input.fields.size() > MAX_FIELDS + LAYOUT_CORE_KEYS.size()) {
            throw InputText.invalid("活动字段预设须使用版本 1，最多可配置 " + MAX_FIELDS + " 项字段");
        }
        var fields = new ArrayList<Field>();
        var keys = new HashSet<String>();
        for (Field raw : input.fields) {
            if (raw == null) throw InputText.invalid("预设字段不能是空对象");
            String name = InputText.required(raw.name, "预设字段名称", 60);
            String key = key(raw.adifKey);
            if (!keys.add(key)) throw InputText.invalid("预设字段变量名重复：" + key);
            if (raw.type == null) throw InputText.invalid("须指定字段类型：" + key);
            boolean hidden = Boolean.TRUE.equals(raw.hidden);
            if (hidden && CORE_KEYS.contains(key)) {
                throw InputText.invalid("系统基础字段必须显示：" + name);
            }
            validateLayout(raw, key);
            if (raw.type == Type.SYSTEM) {
                if (!LAYOUT_CORE_KEYS.contains(key) || !raw.required || raw.defaultValue != null
                    || raw.maxLength != null || raw.min != null || raw.max != null
                    || raw.options != null && !raw.options.isEmpty()) {
                    throw InputText.invalid("系统固定字段只能设置录入布局：" + key);
                }
                fields.add(new Field(name, key, Type.SYSTEM, true, null, null, null, null, List.of(),
                    raw.row, raw.width));
                continue;
            }
            Integer length = raw.maxLength;
            if (length != null && (length < 1 || length > MAX_VALUE_LENGTH || raw.type != Type.TEXT)) {
                throw InputText.invalid("仅文本字段可设置 1–" + MAX_VALUE_LENGTH + " 字的长度限制：" + key);
            }
            String min = bound(raw.min, key, raw.type);
            String max = bound(raw.max, key, raw.type);
            if (min != null && max != null && new BigDecimal(min).compareTo(new BigDecimal(max)) >= 0) {
                throw InputText.invalid("数值范围的下限须小于上限：" + key);
            }
            List<String> options = choices(raw.options, key, raw.type);
            var rule = new Field(name, key, raw.type, raw.required, null, length, min, max, options);
            String defaultValue = validateValue(rule, raw.defaultValue, false, false);
            if (hidden && defaultValue == null) {
                throw InputText.invalid("隐藏字段须设置有效默认值：" + name);
            }
            fields.add(new Field(name, key, raw.type, raw.required, defaultValue, length, min, max,
                options, hidden ? null : raw.row, hidden ? null : raw.width, raw.hidden));
        }
        if (fields.stream().filter(field -> field.type != Type.SYSTEM).count() > MAX_FIELDS) {
            throw InputText.invalid("最多可配置 " + MAX_FIELDS + " 项字段");
        }
        return new ContestPreset(1, fields);
    }

    public static ContestPreset validatedRegularPreset(ContestPreset input) {
        var preset = validated(input);
        for (Field field : preset.fields) {
            if (CORE_KEYS.contains(field.adifKey) && field.type != Type.SYSTEM) {
                throw InputText.invalid("系统基础字段不能作为常规活动扩展字段提交：" + field.adifKey);
            }
        }
        return preset;
    }

    private static void validateLayout(Field field, String key) {
        if (field.row != null && (field.row < -MAX_ROW || field.row > MAX_ROW)) {
            throw InputText.invalid("行权重必须为可精确表示的整数：" + key);
        }
        if (field.width != null && !FIELD_WIDTHS.contains(field.width)) {
            throw InputText.invalid("比例只能选择 1、1/2、1/3 或 1/4：" + key);
        }
        if (CORE_KEYS.contains(key) && !LAYOUT_CORE_KEYS.contains(key)
            && (field.row != null || field.width != null)) {
            throw InputText.invalid("此基础字段不参与录入布局设置：" + key);
        }
    }

    /** Reads configured facts from explicit preset values or already validated native QSO fields. */
    public Map<String, String> validateValues(Map<String, String> supplied, Map<String, String> typed) {
        var provided = new LinkedHashMap<String, String>();
        if (supplied != null) {
            if (supplied.size() > fields.size()) throw InputText.invalid("通联提交了活动预设之外的字段");
            supplied.forEach((name, value) -> {
                String normalized = key(name);
                if (provided.containsKey(normalized)) throw InputText.invalid("预设字段重复：" + normalized);
                provided.put(normalized, value);
            });
        }
        var result = new LinkedHashMap<String, String>();
        for (Field field : fields) {
            if (field.type == Type.SYSTEM) continue;
            String raw = provided.remove(field.adifKey);
            boolean nativeValue = (raw == null || raw.isEmpty()) && AdifMapper.isMappedField(field.adifKey);
            String input = nativeValue ? typed.get(field.adifKey) : raw;
            // A level cannot attest to an explicit wattage range. Defaults still use ADIF validation.
            boolean level = ("TX_PWR".equals(field.adifKey) || "RX_PWR".equals(field.adifKey))
                && (field.type == Type.NUMBER || field.type == Type.TEXT) && field.min == null && field.max == null
                && input != null && input.matches("[HhMmLl]");
            String value = level ? input.toUpperCase(Locale.ROOT)
                : validateValue(field, input, field.required, nativeValue);
            if (value != null) result.put(field.adifKey, value);
        }
        if (!provided.isEmpty()) throw InputText.invalid("通联提交了活动预设之外的字段：" + provided.keySet());
        return java.util.Collections.unmodifiableMap(result);
    }

    private static String validateValue(Field field, String raw, boolean required, boolean nativeValue) {
        // The full form has field-specific length limits. Explicit preset limits still apply to those values.
        String value = nativeValue && field.maxLength == null ? raw
            : InputText.optional(raw, field.name, field.maxLength == null ? MAX_VALUE_LENGTH : field.maxLength);
        if (value == null) {
            if (required) throw InputText.invalid("请填写预设字段：" + field.name);
            return null;
        }
        switch (field.type) {
            case INTEGER, NUMBER -> {
                BigDecimal number = number(value, field.adifKey, field.type);
                if (field.min != null && number.compareTo(new BigDecimal(field.min)) < 0
                    || field.max != null && number.compareTo(new BigDecimal(field.max)) > 0) {
                    throw InputText.invalid("预设字段超出数值范围：" + field.name);
                }
            }
            case CHOICE -> {
                String entered = value;
                value = field.options.stream().filter(choice -> choice.equalsIgnoreCase(entered)).findFirst()
                    .orElseThrow(() -> InputText.invalid("请从候选值选择：" + field.name));
            }
            case BOOLEAN -> {
                value = value.toUpperCase(Locale.ROOT);
                if (!value.equals("Y") && !value.equals("N")) throw InputText.invalid("请选择是或否：" + field.name);
            }
            case TEXT -> { }
            case SYSTEM -> throw new IllegalStateException("System layout does not validate QSO facts");
        }
        var definition = field.definition(1);
        AdifMapper.validateEntryField(new AdifDocument.Field(field.adifKey, value,
            definition == null ? null : field.adifType(), Map.of()), definition);
        return value;
    }

    private static String key(String raw) {
        String key = InputText.required(raw, "ADIF 变量名", 64).toUpperCase(Locale.ROOT);
        if (!key.matches("[A-Z][A-Z0-9_]*") || key.startsWith("APP_")
            || key.matches("USERDEF[0-9]*") || Set.of("ADIF_VER", "PROGRAMID", "PROGRAMVERSION", "CREATED_TIMESTAMP", "EOH", "EOR").contains(key)) {
            throw InputText.invalid("不能使用此 ADIF 变量名：" + key);
        }
        return key;
    }

    private static String bound(String raw, String key, Type type) {
        String value = InputText.optional(raw, "数值边界", 40);
        if (value == null) return null;
        if (type != Type.INTEGER && type != Type.NUMBER) throw InputText.invalid("仅数值字段可设置范围：" + key);
        return number(value, key, type).stripTrailingZeros().toPlainString();
    }

    private static BigDecimal number(String value, String key, Type type) {
        if (value.length() > 40 || !value.matches(type == Type.INTEGER ? "-?[0-9]+" : "-?[0-9]+(\\.[0-9]+)?")) {
            throw InputText.invalid("预设字段须为" + (type == Type.INTEGER ? "整数" : "十进制数") + "：" + key);
        }
        return new BigDecimal(value);
    }

    private static List<String> choices(List<String> input, String key, Type type) {
        if (type != Type.CHOICE) {
            if (input != null && !input.isEmpty()) throw InputText.invalid("仅选择字段可设置候选值：" + key);
            return List.of();
        }
        if (input == null || input.isEmpty() || input.size() > MAX_OPTIONS) {
            throw InputText.invalid("选择字段需要 1–" + MAX_OPTIONS + " 个候选值：" + key);
        }
        var values = new ArrayList<String>();
        var seen = new HashSet<String>();
        for (String item : input) {
            String value = InputText.required(item, "候选值", 80);
            if (!value.matches("[ -~]+") || value.matches(".*[,{}:<>].*") || !seen.add(value.toUpperCase(Locale.ROOT))) {
                throw InputText.invalid("候选值不能重复或包含 ADIF 声明保留符号，并须使用 ASCII：" + key);
            }
            values.add(value);
        }
        return List.copyOf(values);
    }
}
