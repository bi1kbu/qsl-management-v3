package com.bi1kbu.qsl.eyeball;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;

/** Independent eyeball card fields; dates and times are UTC. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record EyeballFields(@Schema(nullable = true) String stationCallsign,
                            @Schema(nullable = true) String call, @Schema(nullable = true) String exchangeDate,
                            @Schema(nullable = true) String exchangeTime, @Schema(nullable = true) String location,
                            @Schema(nullable = true) String message, @Schema(nullable = true) String myCity,
                            @Schema(nullable = true) String myCityIntl,
                            @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true) String callSubject) {
    private static final DateTimeFormatter APPLICATION_TIME = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT);

    public EyeballFields(String stationCallsign, String call, String exchangeDate, String exchangeTime,
                         String location, String message) {
        this(stationCallsign, call, exchangeDate, exchangeTime, location, message, null, null);
    }

    public EyeballFields(String stationCallsign, String call, String exchangeDate, String exchangeTime,
                         String location, String message, String myCity, String myCityIntl) {
        this(stationCallsign, call, exchangeDate, exchangeTime, location, message, myCity, myCityIntl, null);
    }

    /** Uses the recorded application instant, never the later approval or card creation time. */
    public static EyeballFields fromApplication(String stationCallsign, String call, Instant submittedAt, String message) {
        return fromApplication(stationCallsign, call, submittedAt, message, null);
    }

    public static EyeballFields fromApplication(String stationCallsign, String call,
                                               Instant submittedAt, String message, String callSubject) {
        var utc = submittedAt.atOffset(ZoneOffset.UTC);
        return validate(new EyeballFields(stationCallsign, call, utc.toLocalDate().toString(),
            utc.format(APPLICATION_TIME), null, message,
            EyeballActivity.ONLINE_DEFAULTS.myCity(), EyeballActivity.ONLINE_DEFAULTS.myCityIntl(), callSubject));
    }

    public static EyeballFields validate(EyeballFields value) {
        if (value == null) { throw InputText.invalid("眼球交换资料不能为空"); }
        String call = callsign(value.call(), "对方完整呼号");
        String subject = InputText.optional(value.callSubject(), "对方呼号主体", 64);
        return new EyeballFields(callsign(value.stationCallsign(), "我方完整呼号"),
            call,
            validatedDate(InputText.required(value.exchangeDate(), "交换日期", 10)),
            validatedTime(InputText.required(value.exchangeTime(), "UTC交换时间", 8)),
            InputText.optional(value.location(), "交换地点", 500),
            InputText.optional(value.message(), "留言", 2000),
            InputText.optional(value.myCity(), "我方 QTH（中文）", 500),
            InputText.optional(value.myCityIntl(), "我方 QTH（英文）", 500),
            subject == null ? null : CallsignSubject.resolve(call, subject));
    }

    public String counterpartSubject() {
        return callSubject == null ? CallsignSubject.suggestion(call) : callSubject;
    }

    /** A client editing unrelated facts may omit the previously confirmed subject. */
    public EyeballFields preserveSubjectFrom(EyeballFields previous) {
        if (callSubject != null || previous.callSubject() == null
            || !call.equalsIgnoreCase(previous.call()) && !previous.callSubject().equals(counterpartSubject())) {
            return this;
        }
        return new EyeballFields(stationCallsign, call, exchangeDate, exchangeTime, location, message,
            myCity, myCityIntl, previous.callSubject());
    }

    static String validatedDate(String date) {
        if (date == null) { return null; }
        try {
            if (!date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || LocalDate.parse(date).getYear() < 1) {
                throw InputText.invalid("交换日期无效");
            }
            return date;
        } catch (DateTimeParseException error) {
            throw InputText.invalid("交换日期无效");
        }
    }

    static String validatedTime(String time) {
        if (time == null) { return null; }
        try {
            if (!time.matches("[0-9]{2}:[0-9]{2}(:[0-9]{2})?")) {
                throw InputText.invalid("UTC交换时间无效");
            }
            LocalTime.parse(time);
            return time;
        } catch (DateTimeParseException error) {
            throw InputText.invalid("UTC交换时间无效");
        }
    }

    private static String callsign(String raw, String label) {
        String value = InputText.required(raw, label, 64);
        return value.toUpperCase(Locale.ROOT);
    }
}
