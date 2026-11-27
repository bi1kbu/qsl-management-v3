package com.bi1kbu.qsl.reference;

import com.bi1kbu.qsl.api.InputText;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;

public final class ReferenceText {
    private ReferenceText() { }

    public static String key(String value) {
        return value.replaceAll("(?U)\\s+", "").toUpperCase(Locale.ROOT);
    }

    public static String id(String prefix, String key) {
        return prefix + "-" + UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
    }

    static String englishName(String value, String label, int maxLength) {
        String name = InputText.required(value, label, maxLength);
        if (!name.matches("[ -~]+")) { throw InputText.invalid(label + "须使用英文、数字或半角符号"); }
        return name;
    }

    public static String power(String value) {
        String text = InputText.optional(value, "功率（W）", 32);
        if (text == null) { return null; }
        if (!text.matches("[0-9]+(\\.[0-9]+)?")) {
            throw InputText.invalid("功率须为不小于 0 的 W 十进制数");
        }
        return new BigDecimal(text).stripTrailingZeros().toPlainString();
    }

    public static String email(String value) {
        String text = InputText.optional(value, "邮箱", 320);
        if (text != null && !text.matches("(?U)[^\\s@]+@[^\\s@]+")) {
            throw InputText.invalid("邮箱须包含完整的用户名和域名，且不能含空白");
        }
        return text;
    }

    public static String candidate(SharedProfile.Field field, String value) {
        String text = InputText.required(value, "候选值", 500);
        return switch (field) {
            case POWER -> power(text);
            case GRID -> InputText.grid(text, "网格");
            default -> text;
        };
    }
}
