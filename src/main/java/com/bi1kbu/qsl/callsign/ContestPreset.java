package com.bi1kbu.qsl.callsign;

import com.bi1kbu.qsl.adif.AdifDocument;
import com.bi1kbu.qsl.adif.AdifMapper;
import com.bi1kbu.qsl.api.InputText;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** The ordered, versioned form copied into an activity. It contains no executable rules. */
public record ContestPreset(int version, List<Field> fields) {
    public static final Set<String> CORE_KEYS = Set.of("QSO_DATE", "TIME_ON", "STATION_CALLSIGN", "CALL", "MODE", "FREQ", "BAND");
    private static final int MAX_FIELDS = 48;
    private static final int MAX_VALUE_LENGTH = 500;
    private static final int MAX_OPTIONS = 40;

    public ContestPreset {
        if (fields != null) fields = java.util.Collections.unmodifiableList(new ArrayList<>(fields));
    }

    public enum Type { TEXT, INTEGER, NUMBER, CHOICE, BOOLEAN }

    public record Field(String name, String adifKey, Type type, boolean required, String defaultValue,
                        Integer maxLength, String min, String max, List<String> options) {
        public Field {
            if (options != null) options = java.util.Collections.unmodifiableList(new ArrayList<>(options));
        }

        public String adifType() {
            return switch (type) {
                case TEXT -> "S";
                case INTEGER, NUMBER -> "N";
                case CHOICE -> "E";
                case BOOLEAN -> "B";
            };
        }

        public AdifDocument.Definition definition(int index) {
            if (AdifMapper.isStandardField(adifKey)) return null;
            String enumeration = type == Type.CHOICE ? "{" + String.join(",", options) + "}" : null;
            String range = min == null || max == null ? null : "{" + min + ":" + max + "}";
            return new AdifDocument.Definition(Integer.toString(index), adifKey, adifType(),
                enumeration, range, Map.of(), null);
        }
    }

    public static ContestPreset validated(ContestPreset input) {
        if (input == null || input.version != 1 || input.fields == null || input.fields.size() > MAX_FIELDS) {
            throw InputText.invalid("竞赛预设须使用版本 1，最多可配置 " + MAX_FIELDS + " 项字段");
        }
        var fields = new ArrayList<Field>();
        var keys = new HashSet<String>();
        for (Field raw : input.fields) {
            if (raw == null) throw InputText.invalid("竞赛字段不能是空对象");
            String name = InputText.required(raw.name, "竞赛字段名称", 60);
            String key = key(raw.adifKey);
            if (!keys.add(key)) throw InputText.invalid("竞赛字段变量名重复：" + key);
            if (raw.type == null) throw InputText.invalid("须指定字段类型：" + key);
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
            String defaultValue = validateValue(rule, raw.defaultValue, false);
            fields.add(new Field(name, key, raw.type, raw.required, defaultValue, length, min, max, options));
        }
        return new ContestPreset(1, fields);
    }

    /** Defaults prefill the form. A submission records only the operator's actual values. */
    public Map<String, String> validateValues(Map<String, String> supplied) {
        var provided = new LinkedHashMap<String, String>();
        if (supplied != null) {
            if (supplied.size() > fields.size()) throw InputText.invalid("竞赛通联提交了预设之外的字段");
            supplied.forEach((name, value) -> {
                String normalized = key(name);
                if (provided.containsKey(normalized)) throw InputText.invalid("竞赛字段重复：" + normalized);
                provided.put(normalized, value);
            });
        }
        var result = new LinkedHashMap<String, String>();
        for (Field field : fields) {
            String value = validateValue(field, provided.remove(field.adifKey), field.required);
            if (value != null) result.put(field.adifKey, value);
        }
        if (!provided.isEmpty()) throw InputText.invalid("竞赛通联提交了预设之外的字段：" + provided.keySet());
        return java.util.Collections.unmodifiableMap(result);
    }

    private static String validateValue(Field field, String raw, boolean required) {
        String value = InputText.optional(raw, field.name, field.maxLength == null ? MAX_VALUE_LENGTH : field.maxLength);
        if (value == null) {
            if (required) throw InputText.invalid("请填写竞赛字段：" + field.name);
            return null;
        }
        switch (field.type) {
            case INTEGER, NUMBER -> {
                BigDecimal number = number(value, field.adifKey, field.type);
                if (field.min != null && number.compareTo(new BigDecimal(field.min)) < 0
                    || field.max != null && number.compareTo(new BigDecimal(field.max)) > 0) {
                    throw InputText.invalid("竞赛字段超出数值范围：" + field.name);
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
            throw InputText.invalid("竞赛字段须为" + (type == Type.INTEGER ? "整数" : "十进制数") + "：" + key);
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
