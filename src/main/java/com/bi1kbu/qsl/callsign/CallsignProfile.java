package com.bi1kbu.qsl.callsign;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Locale;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record CallsignProfile(@Schema(nullable = true) String grid,
                              @Schema(nullable = true) String address,
                              @Schema(nullable = true) String recipient,
                              @Schema(nullable = true) String postalCode,
                              @Schema(nullable = true) String country,
                              @Schema(nullable = true) String phone,
                              @Schema(nullable = true) String email,
                              @Schema(nullable = true) String addressEn,
                              @Schema(nullable = true) String recipientEn,
                              @Schema(nullable = true) String postalCodeEn,
                              @Schema(nullable = true) String countryEn,
                              @Schema(nullable = true) String phoneEn,
                              @Schema(nullable = true) String emailEn) {
    public static CallsignProfile empty() {
        return new CallsignProfile(null, null, null, null, null, null, null,
            null, null, null, null, null, null);
    }

    public static CallsignProfile validate(ApiModels.EditProfile input) {
        return new CallsignProfile(InputText.grid(input.grid(), "所在网格"),
            InputText.optional(input.address(), "通信地址", 2000),
            InputText.optional(input.recipient(), "收件人", 200),
            InputText.optional(input.postalCode(), "邮编", 32),
            InputText.optional(input.country(), "国家/地区", 200),
            InputText.optional(input.phone(), "电话", 64), email(input.email(), "邮箱"),
            InputText.optional(input.addressEn(), "英文通信地址", 2000),
            InputText.optional(input.recipientEn(), "英文收件人", 200),
            InputText.optional(input.postalCodeEn(), "英文资料邮编", 32),
            InputText.optional(input.countryEn(), "英文国家/地区", 200),
            InputText.optional(input.phoneEn(), "英文资料电话", 64), email(input.emailEn(), "英文资料邮箱"));
    }

    private static String email(String value, String label) {
        String email = InputText.optional(value, label, 320);
        if (email != null && !email.matches("[^\\s@]+@[^\\s@]+")) {
            throw InputText.invalid(label + "须包含完整的用户名和域名，且不能含空白");
        }
        return email;
    }

    public static String mainCallsign(String value) {
        String callsign = InputText.required(value == null ? null : mainCallsignKey(value), "主呼号", 64);
        if (callsign.contains("/")) {
            throw InputText.invalid("基本资料仅维护主呼号，活动后缀在活动中配置");
        }
        if (callsign.equals("ALL")) {
            throw InputText.invalid("all 是全站网格统计的保留路径，不能用作主呼号");
        }
        return callsign;
    }

    /** 比较存量与新输入，不改写呼号原文，也不对存量重复执行新输入校验。 */
    public static String mainCallsignKey(String value) {
        return value.strip().toUpperCase(Locale.ROOT);
    }
}
