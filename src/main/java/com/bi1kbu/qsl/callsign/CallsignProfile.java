package com.bi1kbu.qsl.callsign;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record CallsignProfile(@Schema(nullable = true) String grid,
                              @Schema(nullable = true) String address,
                              @Schema(nullable = true) String recipient,
                              @Schema(nullable = true) String postalCode,
                              @Schema(nullable = true) String country,
                              @Schema(nullable = true) String phone,
                              @Schema(nullable = true) String email) {
    public static CallsignProfile empty() {
        return new CallsignProfile(null, null, null, null, null, null, null);
    }

    public static CallsignProfile validate(ApiModels.EditProfile input) {
        String email = InputText.optional(input.email(), "邮箱", 320);
        if (email != null && (!email.matches("[^\\s@]+@[^\\s@]+"))) {
            throw InputText.invalid("邮箱须包含完整的用户名和域名，且不能含空白");
        }
        return new CallsignProfile(InputText.grid(input.grid(), "所在网格"),
            InputText.optional(input.address(), "通信地址", 2000),
            InputText.optional(input.recipient(), "收件人", 200),
            InputText.optional(input.postalCode(), "邮编", 32),
            InputText.optional(input.country(), "国家/地区", 200),
            InputText.optional(input.phone(), "电话", 64), email);
    }

    public static String mainCallsign(String value) {
        String callsign = InputText.required(value, "主呼号", 64);
        if (callsign.contains("/")) {
            throw InputText.invalid("基本资料仅维护主呼号，活动后缀在活动中配置");
        }
        return callsign;
    }
}
