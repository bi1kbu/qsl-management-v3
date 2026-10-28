package com.bi1kbu.qsl.eyeball;

import com.bi1kbu.qsl.api.InputText;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.Locale;

/** Independent exchange facts; date and time are entered and stored in UTC. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record EyeballFields(String stationCallsign, String call, String exchangeDate,
                            String exchangeTime, @Schema(nullable = true) String location,
                            @Schema(nullable = true) String message) {
    public static EyeballFields validate(EyeballFields value) {
        if (value == null) { throw InputText.invalid("眼球交换资料不能为空"); }
        String date = InputText.required(value.exchangeDate(), "交换日期", 10);
        String time = InputText.required(value.exchangeTime(), "UTC交换时间", 8);
        try {
            if (!date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || LocalDate.parse(date).getYear() < 1
                || !time.matches("[0-9]{2}:[0-9]{2}(:[0-9]{2})?")) {
                throw InputText.invalid("交换日期或UTC交换时间无效");
            }
            date = LocalDate.parse(date).toString();
            LocalTime.parse(time);
        } catch (DateTimeParseException error) {
            throw InputText.invalid("交换日期或UTC交换时间无效");
        }
        return new EyeballFields(callsign(value.stationCallsign(), "我方完整呼号"),
            callsign(value.call(), "对方完整呼号"), date, time,
            InputText.optional(value.location(), "交换地点", 500),
            InputText.optional(value.message(), "留言", 2000));
    }

    private static String callsign(String raw, String label) {
        String value = InputText.required(raw, label, 64);
        return value.toUpperCase(Locale.ROOT);
    }
}
