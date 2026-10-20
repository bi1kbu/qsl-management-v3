package com.bi1kbu.qsl.api;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public final class InputText {
    private InputText() {
    }

    public static String required(String value, String label, int maxLength) {
        String text = optional(value, label, maxLength);
        if (text == null) {
            throw invalid(label + "不能为空");
        }
        return text;
    }

    public static String optional(String value, String label, int maxLength) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String text = value.strip();
        if (text.length() > maxLength) {
            throw invalid(label + "超过 " + maxLength + " 个字符");
        }
        return text;
    }

    public static String grid(String value, String label) {
        String text = optional(value, label, 8);
        if (text != null && !text.matches("(?i)[A-R]{2}([0-9]{2}([A-X]{2}([0-9]{2})?)?)?")) {
            throw invalid(label + "须为 2、4、6 或 8 位 Maidenhead 网格");
        }
        return text;
    }

    public static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
