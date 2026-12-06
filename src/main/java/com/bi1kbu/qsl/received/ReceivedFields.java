package com.bi1kbu.qsl.received;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Locale;

/** Independent physical receipt facts; the UTC civil date carries no invented time. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ReceivedFields(ReceivedItem.Kind kind, @Schema(nullable = true) String call,
                             @Schema(nullable = true) String receivedDate, @Schema(nullable = true) String name,
                             @Schema(nullable = true) String note, @Schema(nullable = true) String source) {
    public ReceivedFields(ReceivedItem.Kind kind, String call, String receivedDate, String name, String note) {
        this(kind, call, receivedDate, name, note, null);
    }

    public String callSubject() { return CallsignSubject.suggestion(call); }

    public static String source(String value) {
        String source = InputText.optional(value, "收到实物来源", 32);
        if (source != null && !java.util.Set.of("QSO", "ONLINE_EYEBALL", "OFFLINE_EYEBALL").contains(source)) {
            throw InputText.invalid("收到实物来源须为QSO、线上眼球或线下眼球");
        }
        return source;
    }

    public static ReceivedFields validate(ReceivedFields value) {
        if (value == null) { throw InputText.invalid("收到实物资料不能为空"); }
        if (value.kind() == null) { throw InputText.invalid("收到实物类型不能为空"); }
        String call = value.kind() == ReceivedItem.Kind.OTHER
            ? InputText.optional(value.call(), "对方完整呼号", 64)
            : InputText.required(value.call(), "对方完整呼号", 64);
        String date = InputText.required(value.receivedDate(), "UTC收到日期", 10);
        try {
            if (!date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || LocalDate.parse(date).getYear() < 1) {
                throw InputText.invalid("UTC收到日期无效");
            }
            date = LocalDate.parse(date).toString();
        } catch (DateTimeParseException error) {
            throw InputText.invalid("UTC收到日期无效");
        }
        String name = InputText.optional(value.name(), "纪念物名称", 500);
        if (value.kind() != ReceivedItem.Kind.OTHER && name != null) {
            throw InputText.invalid("只有其他纪念物可以填写具体名称");
        }
        return new ReceivedFields(value.kind(), call == null ? null : call.toUpperCase(Locale.ROOT),
            date, name, InputText.optional(value.note(), "收到实物备注", 2000), source(value.source()));
    }
}
