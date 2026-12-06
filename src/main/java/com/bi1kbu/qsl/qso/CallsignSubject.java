package com.bi1kbu.qsl.qso;

import static com.bi1kbu.qsl.api.InputText.invalid;
import static com.bi1kbu.qsl.api.InputText.optional;
import static com.bi1kbu.qsl.api.InputText.required;

import java.util.Arrays;
import java.util.Locale;
import java.util.Set;

/** Shared profile identity is distinct from the complete callsign recorded in a QSO. */
public final class CallsignSubject {
    private static final Set<String> SUFFIXES = Set.of("P", "M", "MM", "AM", "QRP");

    private CallsignSubject() {
    }

    /** The saved subject can identify a complex call that has no automatic suggestion. */
    public static String recorded(QsoFields fields) {
        return fields.callSubject() != null ? fields.callSubject() : suggestion(fields.call());
    }

    /** Normalize a dedicated callsign filter without guessing complex recorded facts. */
    public static String query(String input) {
        String value = optional(input, "呼号", 64);
        if (value == null) { return null; }
        String subject = suggestion(value);
        if (subject != null) { return subject; }
        if (value.contains("/") || value.chars().anyMatch(Character::isISOControl)) {
            throw invalid("无法确定呼号主体，请输入不带前后缀的呼号");
        }
        return value.toUpperCase(Locale.ROOT);
    }

    /** Mixed searches still accept fragments, card numbers and non-callsign keywords. */
    public static String searchTerm(String input) {
        if (input == null || input.isBlank()) { return null; }
        String value = input.strip().toUpperCase(Locale.ROOT);
        String subject = value.length() <= 64 ? suggestion(value) : null;
        return subject == null ? value : subject;
    }

    public static String resolve(String fullCall, String supplied) {
        String call = required(fullCall, "对方完整呼号", 64).toUpperCase(Locale.ROOT);
        String subject = optional(supplied, "对方档案主体", 64);
        if (subject != null) {
            subject = subject.toUpperCase(Locale.ROOT);
            if (!isSubject(subject)) {
                throw invalid("对方档案主体须只含英文字母和数字，且两者均至少包含一位");
            }
        }
        String suggested = suggestion(call);
        if (suggested != null) {
            if (subject != null && !subject.equals(suggested)) {
                throw invalid("对方档案主体须与完整呼号的主体一致：" + suggested);
            }
            return suggested;
        }
        if (subject == null) {
            throw invalid("复杂或无法推导的对方呼号须人工指定档案主体");
        }
        if (Arrays.stream(call.split("/", -1)).noneMatch(subject::equals)) {
            throw invalid("对方档案主体须为完整呼号中由斜杠分隔的完整一段");
        }
        return subject;
    }

    public static String suggestion(String fullCall) {
        String call = optional(fullCall, "对方完整呼号", 64);
        if (call == null) {
            return null;
        }
        String[] parts = call.toUpperCase(Locale.ROOT).split("/", -1);
        if (parts.length == 1) {
            return isSubject(parts[0]) ? parts[0] : null;
        }
        return parts.length == 2 && isSubject(parts[0]) && SUFFIXES.contains(parts[1])
            ? parts[0] : null;
    }

    private static boolean isSubject(String value) {
        return value.matches("[A-Z0-9]+") && value.matches(".*[A-Z].*") && value.matches(".*[0-9].*");
    }
}
