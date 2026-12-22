package com.bi1kbu.qsl.api;

import java.util.regex.Pattern;

/** 邮寄地址的两行独立录入，国家或地区、邮编另列。 */
public record PostalAddress(String addressLine1, String addressLine2) {
    private static final int MAX_LENGTH = 2000;
    private static final Pattern LINE_BREAK = Pattern.compile("\\R");

    public static PostalAddress required(String first, String second) {
        var address = optional(first, second);
        if (address.addressLine2() == null) {
            throw InputText.invalid("街道、门牌号等详细地址不能为空");
        }
        return address;
    }

    public static PostalAddress optional(String first, String second) {
        String region = line(first, "行政区", MAX_LENGTH);
        String street = line(second, "详细地址", MAX_LENGTH);
        if (region != null && street != null && region.length() + street.length() > MAX_LENGTH) {
            throw InputText.invalid("两行地址合计超过 " + MAX_LENGTH + " 个字符");
        }
        return new PostalAddress(region, street);
    }

    public static String country(String value) {
        return line(value, "国家或地区", 200);
    }

    public static String requiredCountry(String value) {
        String country = country(value);
        if (country == null) {
            throw InputText.invalid("国家或地区不能为空");
        }
        return country;
    }

    private static String line(String value, String label, int maxLength) {
        String text = InputText.optional(value, label, maxLength);
        if (text != null && LINE_BREAK.matcher(text).find()) {
            throw InputText.invalid(label + "只能填写一行");
        }
        return text;
    }

    /** 仅供整段文本的外部接口和展示使用。 */
    public String text() {
        if (addressLine1 == null) { return addressLine2; }
        if (addressLine2 == null) { return addressLine1; }
        return addressLine1 + "\n" + addressLine2;
    }
}
